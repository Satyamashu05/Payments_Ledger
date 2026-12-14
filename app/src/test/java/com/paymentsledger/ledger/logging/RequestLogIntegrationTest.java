package com.paymentsledger.ledger.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.tenant.NewTenantRequest;
import com.paymentsledger.ledger.tenant.TenantService;

// The per-request JSON log line: what Filebeat ships to Elasticsearch and Kibana charts.
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class RequestLogIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    TenantService tenants;

    private String slug;
    private String key;
    private long riya;
    private long aman;

    @BeforeEach
    void setUp() throws Exception {
        slug = "log-" + UUID.randomUUID().toString().substring(0, 8);
        key = tenants.create(new NewTenantRequest(slug, slug, null, null, null)).apiKey().key();
        riya = createWallet("riya");
        aman = createWallet("aman");
        send(post("/v1/topups"), "{\"walletId\":" + riya + ",\"amountPaise\":50000}", "seed");
    }

    @Test
    void aTransferIsLoggedAsOneJsonLineWithEveryLedgerField(CapturedOutput output) throws Exception {
        MvcResult result = transfer(20_000, "pay-1");

        Map<String, Object> line = onlyLineFor(output, result);
        assertThat(field(line, "log.logger")).isEqualTo("ledger.request");
        assertThat(field(line, "service.version")).isEqualTo("local"); // app.commit: the git commit in Kubernetes
        assertThat(field(line, "tenant.slug")).isEqualTo(slug);
        assertThat(field(line, "ledger.operation")).isEqualTo("TRANSFER");
        assertThat(number(line, "ledger.from_account")).isEqualTo(riya);
        assertThat(number(line, "ledger.to_account")).isEqualTo(aman);
        assertThat(number(line, "ledger.amount_paise")).isEqualTo(20_000);
        assertThat(number(line, "ledger.fee_paise")).isEqualTo(100);
        assertThat(field(line, "ledger.idempotency_key")).isEqualTo("pay-1");
        assertThat(field(line, "ledger.replayed")).isEqualTo(false);
        assertThat(field(line, "ledger.rate_limited")).isEqualTo(false);
        assertThat(field(line, "ledger.result")).isEqualTo("OK");
        assertThat(number(line, "ledger.transaction_id")).isPositive();
        assertThat(number(line, "http.response.status_code")).isEqualTo(201);
        assertThat(field(line, "url.path")).isEqualTo("/v1/transfers");
        assertThat(number(line, "event.duration")).isPositive();
        assertThat(field(line, "message").toString()).startsWith("POST /v1/transfers 201 OK TRANSFER");
    }

    @Test
    void aRetryIsLoggedAsAnIdempotentReplayOfTheSameTransaction(CapturedOutput output) throws Exception {
        MvcResult first = transfer(20_000, "pay-1");
        MvcResult retry = transfer(20_000, "pay-1");

        Map<String, Object> original = onlyLineFor(output, first);
        Map<String, Object> replay = onlyLineFor(output, retry);
        assertThat(field(replay, "ledger.replayed")).isEqualTo(true);
        assertThat(field(replay, "ledger.result")).isEqualTo("OK");
        assertThat(number(replay, "ledger.transaction_id")).isEqualTo(number(original, "ledger.transaction_id"));
    }

    @Test
    void aRefusedTransferIsLoggedWithItsErrorCode(CapturedOutput output) throws Exception {
        MvcResult result = transfer(10_000_000, "too-much");

        Map<String, Object> line = onlyLineFor(output, result);
        assertThat(number(line, "http.response.status_code")).isEqualTo(422);
        assertThat(field(line, "ledger.result")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(number(line, "ledger.amount_paise")).isEqualTo(10_000_000);
        assertThat(field(line, "ledger.transaction_id")).isNull();
    }

    @Test
    void aRejectedApiKeyIsLoggedWithoutATenant(CapturedOutput output) throws Exception {
        MvcResult result = mvc.perform(get("/v1/wallets/" + riya).header("Authorization", "Bearer plk_wrong_key_123456789012345"))
                .andExpect(status().isUnauthorized()).andReturn();

        Map<String, Object> line = onlyLineFor(output, result);
        assertThat(field(line, "ledger.result")).isEqualTo("UNAUTHORIZED");
        assertThat(field(line, "tenant.slug")).isNull();
    }

    @Test
    void theCallersRequestIdIsKeptAndEchoed(CapturedOutput output) throws Exception {
        MvcResult result = mvc.perform(get("/v1/wallets/" + riya).header("Authorization", "Bearer " + key)
                        .header("X-Request-Id", "trace-abc-123"))
                .andExpect(status().isOk()).andReturn();

        assertThat(result.getResponse().getHeader("X-Request-Id")).isEqualTo("trace-abc-123");
        Map<String, Object> line = onlyLineFor(output, result);
        assertThat(field(line, "ledger.operation")).isEqualTo("GET_WALLET");
        assertThat(number(line, "ledger.wallet_id")).isEqualTo(riya);
    }

    @Test
    void healthProbesAreNotLogged(CapturedOutput output) throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());

        assertThat(requestLines(output)).noneMatch(line -> "/actuator/health".equals(field(line, "url.path")));
    }

    @Test
    void theApiKeyIsNeverWrittenToTheLog(CapturedOutput output) throws Exception {
        transfer(1_000, "pay-2");

        assertThat(output.getAll()).doesNotContain(key);
    }

    // ---------- helpers ----------

    private MvcResult transfer(long amount, String idempotencyKey) throws Exception {
        return send(post("/v1/transfers"),
                "{\"fromWalletId\":" + riya + ",\"toWalletId\":" + aman + ",\"amountPaise\":" + amount + "}",
                idempotencyKey);
    }

    private MvcResult send(MockHttpServletRequestBuilder request, String json, String idempotencyKey)
            throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + key).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn();
    }

    private long createWallet(String externalRef) throws Exception {
        String body = mvc.perform(post("/v1/wallets").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"externalRef\":\"" + externalRef + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    // Exactly one log line per request: found through the X-Request-Id the filter put on the response.
    private static Map<String, Object> onlyLineFor(CapturedOutput output, MvcResult result) {
        String requestId = result.getResponse().getHeader("X-Request-Id");
        List<Map<String, Object>> lines = requestLines(output).stream()
                .filter(line -> requestId.equals(field(line, "http.request.id")))
                .toList();
        assertThat(lines).as("log lines for request " + requestId).hasSize(1);
        return lines.get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> requestLines(CapturedOutput output) {
        return output.getOut().lines()
                .filter(line -> line.startsWith("{") && line.contains("\"logger\":\"" + RequestLogFilter.LOGGER_NAME + "\""))
                .map(line -> (Map<String, Object>) JsonPath.parse(line).read("$", Map.class))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static Object field(Map<String, Object> line, String dottedPath) {
        Object node = line;
        for (String part : dottedPath.split("\\.")) {
            if (!(node instanceof Map)) {
                return null;
            }
            node = ((Map<String, Object>) node).get(part);
        }
        return node;
    }

    private static long number(Map<String, Object> line, String dottedPath) {
        return ((Number) field(line, dottedPath)).longValue();
    }
}

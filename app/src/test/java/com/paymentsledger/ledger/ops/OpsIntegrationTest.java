package com.paymentsledger.ledger.ops;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.tenant.NewTenantRequest;
import com.paymentsledger.ledger.tenant.TenantService;

// Usage metering and the ops console's read endpoints, through HTTP.
// Same configuration as AdminApiIntegrationTest, so the Spring context is shared.
@SpringBootTest(properties = "app.admin-token=" + OpsIntegrationTest.ADMIN_TOKEN)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OpsIntegrationTest {

    static final String ADMIN_TOKEN = "test-admin-token-not-a-secret";

    @Autowired
    MockMvc mvc;

    @Autowired
    TenantService tenants;

    private long tenant;
    private String key;
    private long riya;
    private long aman;

    @BeforeEach
    void setUp() throws Exception {
        String slug = "ops-" + UUID.randomUUID().toString().substring(0, 8);
        TenantService.CreatedTenant created = tenants.create(new NewTenantRequest(slug, "Ops Co", 50, null, null));
        tenant = created.tenant().id();
        key = created.apiKey().key();
        riya = createWallet("riya");
        aman = createWallet("aman");
        money("/v1/topups", "{\"walletId\":" + riya + ",\"amountPaise\":100000}", "seed").andExpect(status().isCreated());
        transfer(20_000, "t1").andExpect(status().isCreated());                 // fee 100
        transfer(30_000, "t2").andExpect(status().isCreated());                 // fee 150
        transfer(30_000, "t2").andExpect(status().isCreated());                 // a replay: not counted twice
        transfer(90_000_000, "t3").andExpect(status().isUnprocessableContent()); // refused: not counted
    }

    @Test
    void aTenantSeesItsOwnUsage() throws Exception {
        mvc.perform(get("/v1/usage").header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value(tenant))
                .andExpect(jsonPath("$.transfers").value(2))
                .andExpect(jsonPath("$.transferVolumePaise").value(50_000))
                .andExpect(jsonPath("$.feesPaise").value(250))
                .andExpect(jsonPath("$.topUps").value(1))
                .andExpect(jsonPath("$.topUpVolumePaise").value(100_000))
                .andExpect(jsonPath("$.transfersLast24h").value(2))
                .andExpect(jsonPath("$.feesLast24hPaise").value(250));
    }

    @Test
    void theOperatorSeesEveryTenantsUsage() throws Exception {
        admin(get("/admin/usage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.tenantId == " + tenant + ")].transfers").value(2));
        mvc.perform(get("/admin/usage").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
    }

    @Test
    void accountsListSystemAccountsFirstWithBalances() throws Exception {
        admin(get("/admin/tenants/" + tenant + "/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].kind").value("SETTLEMENT"))
                .andExpect(jsonPath("$[0].balancePaise").value(-100_000))
                .andExpect(jsonPath("$[1].kind").value("FEE"))
                .andExpect(jsonPath("$[1].balancePaise").value(250))
                .andExpect(jsonPath("$[?(@.id == " + aman + ")].balancePaise").value(50_000))
                .andExpect(jsonPath("$[?(@.id == " + riya + ")].externalRef").value("riya"));
        admin(get("/admin/tenants/999999999/accounts")).andExpect(status().isNotFound());
    }

    @Test
    void transactionsAreNewestFirstWithTheirEntriesAndCanBePaged() throws Exception {
        String page = admin(get("/admin/transactions").param("tenantId", String.valueOf(tenant)).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].kind").value("TRANSFER"))
                .andExpect(jsonPath("$[0].amountPaise").value(30_000))
                .andExpect(jsonPath("$[0].entries.length()").value(3))
                .andExpect(jsonPath("$[0].appVersion").value("local"))
                .andReturn().getResponse().getContentAsString();
        Number oldestOnPage = JsonPath.read(page, "$[1].id");

        admin(get("/admin/transactions").param("tenantId", String.valueOf(tenant)).param("beforeId", oldestOnPage.toString()))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].kind").value("TOPUP"));
    }

    // ---------- helpers ----------

    private ResultActions transfer(long amount, String idempotencyKey) throws Exception {
        return money("/v1/transfers",
                "{\"fromWalletId\":" + riya + ",\"toWalletId\":" + aman + ",\"amountPaise\":" + amount + "}", idempotencyKey);
    }

    private ResultActions money(String path, String json, String idempotencyKey) throws Exception {
        return mvc.perform(post(path).header("Authorization", "Bearer " + key).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private long createWallet(String externalRef) throws Exception {
        String body = mvc.perform(post("/v1/wallets").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"externalRef\":\"" + externalRef + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions admin(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + ADMIN_TOKEN));
    }
}

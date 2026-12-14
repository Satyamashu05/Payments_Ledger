package com.paymentsledger.ledger.tenant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;

// The auth filter end to end: real HTTP requests through the filter chain, real Postgres.
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ApiKeyAuthIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    TenantService tenants;

    @Test
    void noKeyIsRefusedWithAProblemResponse() throws Exception {
        mvc.perform(get("/v1/wallets/1"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"payments-ledger\""))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void wrongSchemeUnknownKeyAndEmptyBearerAreRefused() throws Exception {
        for (String header : new String[] {
                "Basic dXNlcjpwYXNz", "Bearer " + ApiKeys.generate(), "Bearer ", "Bearer", "plk_no_scheme"}) {
            mvc.perform(get("/v1/wallets/1").header("Authorization", header))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        }
    }

    @Test
    void theOldDevelopmentTenantHeaderNoLongerWorks() throws Exception {
        long tenantId = newTenant().tenant().id();

        mvc.perform(post("/v1/wallets").header("X-Tenant-Id", tenantId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"externalRef\":\"riya\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aValidKeyActsAsItsOwnTenantOnly() throws Exception {
        String quickmart = newTenant().apiKey().key();
        String ridenow = newTenant().apiKey().key();

        long wallet = createWallet(quickmart, "riya");

        getWallet(quickmart, wallet).andExpect(status().isOk()).andExpect(jsonPath("$.externalRef").value("riya"));
        getWallet(ridenow, wallet).andExpect(status().isNotFound());
    }

    @Test
    void theSchemeNameIsCaseInsensitive() throws Exception {
        String key = newTenant().apiKey().key();
        long wallet = createWallet(key, "aman");

        mvc.perform(get("/v1/wallets/" + wallet).header("Authorization", "bearer " + key))
                .andExpect(status().isOk());
    }

    @Test
    void aRevokedKeyIsRefusedImmediately() throws Exception {
        TenantService.CreatedTenant created = newTenant();
        String key = created.apiKey().key();
        long wallet = createWallet(key, "riya");

        tenants.revokeKey(created.tenant().id(), created.apiKey().info().id());

        getWallet(key, wallet)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("The API key is not valid or has been revoked"));
    }

    @Test
    void moneyEndpointsNeedAKeyToo() throws Exception {
        mvc.perform(post("/v1/topups").header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"walletId\":1,\"amountPaise\":100}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/transfers").header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromWalletId\":1,\"toWalletId\":2,\"amountPaise\":100}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void unknownPathsAreRefusedBeforeTheyAreLookedUp() throws Exception {
        // Deny by default: without a key you cannot even learn which paths exist.
        mvc.perform(get("/v2/secret-report")).andExpect(status().isUnauthorized());
    }

    @Test
    void theAdminApiIsTurnedOffWhenNoAdminTokenIsConfigured() throws Exception {
        String tenantKey = newTenant().apiKey().key();

        mvc.perform(get("/admin/tenants").header("Authorization", "Bearer " + tenantKey))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("The admin API is turned off: set ADMIN_TOKEN to turn it on"));
    }

    @Test
    void theConsoleVersionAndHealthChecksAreOpen() throws Exception {
        mvc.perform(get("/version")).andExpect(status().isOk()).andExpect(jsonPath("$.commit").exists());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        // The console's files are only built into the Docker image, so here they are 404 rather than
        // 200. What matters is that they are public: never 401.
        for (String consolePath : new String[] {"/", "/index.html", "/assets/index.js"}) {
            mvc.perform(get(consolePath))
                    .andExpect(result -> org.assertj.core.api.Assertions.assertThat(result.getResponse().getStatus())
                            .as(consolePath).isNotEqualTo(401));
        }
    }

    // ---------- helpers ----------

    private TenantService.CreatedTenant newTenant() {
        String slug = "a-" + UUID.randomUUID().toString().substring(0, 8);
        return tenants.create(new NewTenantRequest(slug, slug, null, null, null));
    }

    private long createWallet(String key, String externalRef) throws Exception {
        String body = mvc.perform(post("/v1/wallets").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + externalRef + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions getWallet(String key, long wallet) throws Exception {
        return mvc.perform(get("/v1/wallets/" + wallet).header("Authorization", "Bearer " + key));
    }
}

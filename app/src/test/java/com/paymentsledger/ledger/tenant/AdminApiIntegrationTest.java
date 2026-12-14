package com.paymentsledger.ledger.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;

// The operator API (/admin/**) end to end, with an admin token configured.
@SpringBootTest(properties = "app.admin-token=" + AdminApiIntegrationTest.ADMIN_TOKEN)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AdminApiIntegrationTest {

    static final String ADMIN_TOKEN = "test-admin-token-not-a-secret";

    @Autowired
    MockMvc mvc;

    @Test
    void onboardingATenantReturnsAWorkingKeyExactlyOnce() throws Exception {
        String slug = newSlug();

        String body = createTenant("{\"slug\":\"" + slug + "\",\"name\":\"QuickMart\",\"feeBps\":25}")
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.tenant.slug").value(slug))
                .andExpect(jsonPath("$.tenant.feeBps").value(25))
                .andExpect(jsonPath("$.tenant.rateLimitRps").value(TenantService.DEFAULT_RATE_LIMIT_RPS))
                .andExpect(jsonPath("$.apiKey.key").exists())
                .andReturn().getResponse().getContentAsString();
        String key = JsonPath.read(body, "$.apiKey.key");
        Number tenantId = JsonPath.read(body, "$.tenant.id");

        // The new key works on the tenant API straight away...
        mvc.perform(post("/v1/wallets").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"externalRef\":\"cust-1\"}"))
                .andExpect(status().isCreated());

        // ...and is never shown again: listing keys gives the prefix only, never the key or its hash.
        String keys = admin(get("/admin/tenants/" + tenantId + "/api-keys"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].prefix").value(ApiKeys.prefix(key)))
                .andReturn().getResponse().getContentAsString();
        assertThat(keys).doesNotContain(key).doesNotContain(ApiKeys.hash(key));
    }

    @Test
    void listingTenantsShowsTheNewTenant() throws Exception {
        String slug = newSlug();
        createTenant("{\"slug\":\"" + slug + "\",\"name\":\"RideNow\"}").andExpect(status().isCreated());

        admin(get("/admin/tenants"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.slug == '" + slug + "')].name").value("RideNow"));
    }

    @Test
    void rotatingAKeyIssuesANewOneAndRevokingTheOldOneLocksItOut() throws Exception {
        String slug = newSlug();
        String created = createTenant("{\"slug\":\"" + slug + "\",\"name\":\"Rotator\"}")
                .andReturn().getResponse().getContentAsString();
        Number tenantId = JsonPath.read(created, "$.tenant.id");
        Number oldKeyId = JsonPath.read(created, "$.apiKey.id");
        String oldKey = JsonPath.read(created, "$.apiKey.key");

        String issued = admin(post("/admin/tenants/" + tenantId + "/api-keys"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        String newKey = JsonPath.read(issued, "$.key");
        assertThat(newKey).isNotEqualTo(oldKey);

        admin(delete("/admin/tenants/" + tenantId + "/api-keys/" + oldKeyId)).andExpect(status().isNoContent());

        mvc.perform(get("/v1/wallets/1").header("Authorization", "Bearer " + oldKey))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/wallets/1").header("Authorization", "Bearer " + newKey))
                .andExpect(status().isNotFound()); // authenticated; the wallet just is not theirs
        admin(delete("/admin/tenants/" + tenantId + "/api-keys/" + oldKeyId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("API_KEY_NOT_FOUND"));
    }

    @Test
    void duplicateSlugAndUnknownTenantAreReported() throws Exception {
        String slug = newSlug();
        String body = "{\"slug\":\"" + slug + "\",\"name\":\"Twice\"}";
        createTenant(body).andExpect(status().isCreated());

        createTenant(body).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TENANT_EXISTS"));
        admin(post("/admin/tenants/999999999/api-keys"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TENANT_NOT_FOUND"));
    }

    @Test
    void invalidTenantDetailsAreRefused() throws Exception {
        createTenant("{\"slug\":\"Not Valid\",\"name\":\"x\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void theAdminApiNeedsTheAdminToken() throws Exception {
        mvc.perform(get("/admin/tenants")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/tenants").header("Authorization", "Bearer wrong-token-but-long-enough"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("A valid admin token is required"));
    }

    @Test
    void aTenantKeyCannotUseTheAdminApi() throws Exception {
        String slug = newSlug();
        String created = createTenant("{\"slug\":\"" + slug + "\",\"name\":\"Sneaky\"}")
                .andReturn().getResponse().getContentAsString();
        String tenantKey = JsonPath.read(created, "$.apiKey.key");

        mvc.perform(get("/admin/tenants").header("Authorization", "Bearer " + tenantKey))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void aShortAdminTokenIsRefusedAtStartUp() {
        assertThatThrownBy(() -> new ApiKeyAuthFilter(null, null, "too-short"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 16");
    }

    // ---------- helpers ----------

    private ResultActions admin(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + ADMIN_TOKEN));
    }

    private ResultActions createTenant(String json) throws Exception {
        return admin(post("/admin/tenants").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String newSlug() {
        return "adm-" + UUID.randomUUID().toString().substring(0, 8);
    }
}

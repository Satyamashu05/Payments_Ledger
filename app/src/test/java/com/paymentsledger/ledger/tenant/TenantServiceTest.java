package com.paymentsledger.ledger.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.common.ApiException;

// Tenants and API keys against a real Postgres (Testcontainers).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TenantServiceTest {

    @Autowired
    TenantService tenants;

    @Autowired
    JdbcClient jdbc;

    @Test
    void creatingATenantIssuesAKeyThatAuthenticatesAsThatTenant() {
        TenantService.CreatedTenant created = tenants.create(newTenant("QuickMart"));

        assertThat(created.tenant().feeBps()).isEqualTo(TenantService.DEFAULT_FEE_BPS);
        assertThat(created.apiKey().key()).startsWith("plk_");
        assertThat(tenants.authenticate(created.apiKey().key()))
                .hasValueSatisfying(t -> assertThat(t.id()).isEqualTo(created.tenant().id()));
    }

    @Test
    void onlyTheHashOfTheKeyIsStored() {
        TenantService.CreatedTenant created = tenants.create(newTenant("RideNow"));
        String key = created.apiKey().key();

        String storedHash = jdbc.sql("SELECT key_hash FROM api_keys WHERE id = :id")
                .param("id", created.apiKey().info().id()).query(String.class).single();
        long rowsContainingTheKey = jdbc.sql("""
                SELECT count(*) FROM api_keys WHERE key_hash = :key OR key_prefix = :key
                """).param("key", key).query(Long.class).single();

        assertThat(storedHash).isEqualTo(ApiKeys.hash(key)).isNotEqualTo(key);
        assertThat(rowsContainingTheKey).isZero();
    }

    @Test
    void unknownAndMalformedKeysDoNotAuthenticate() {
        assertThat(tenants.authenticate(ApiKeys.generate())).isEmpty();
        assertThat(tenants.authenticate("plk_short")).isEmpty();
        assertThat(tenants.authenticate("x".repeat(500))).isEmpty();
        assertThat(tenants.authenticate(null)).isEmpty();
    }

    @Test
    void aRevokedKeyStopsWorkingButOtherKeysKeepWorking() {
        TenantService.CreatedTenant created = tenants.create(newTenant("Revoker"));
        long tenantId = created.tenant().id();
        TenantService.IssuedKey second = tenants.issueKey(tenantId);

        tenants.revokeKey(tenantId, created.apiKey().info().id());

        assertThat(tenants.authenticate(created.apiKey().key())).isEmpty();
        assertThat(tenants.authenticate(second.key())).isPresent();
        List<ApiKeyInfo> keys = tenants.keys(tenantId);
        assertThat(keys).hasSize(2);
        assertThat(keys.get(0).revokedAt()).isNotNull();
        assertThat(keys.get(1).revokedAt()).isNull();
    }

    @Test
    void revokingTwiceOrAnotherTenantsKeyIsRefused() {
        TenantService.CreatedTenant mine = tenants.create(newTenant("Mine"));
        TenantService.CreatedTenant theirs = tenants.create(newTenant("Theirs"));
        long theirKey = theirs.apiKey().info().id();

        assertThatThrownBy(() -> tenants.revokeKey(mine.tenant().id(), theirKey))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("API_KEY_NOT_FOUND");
        tenants.revokeKey(theirs.tenant().id(), theirKey);
        assertThatThrownBy(() -> tenants.revokeKey(theirs.tenant().id(), theirKey))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("API_KEY_NOT_FOUND");
    }

    @Test
    void duplicateSlugIsRefused() {
        NewTenantRequest request = newTenant("Twice");
        tenants.create(request);

        assertThatThrownBy(() -> tenants.create(request))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("TENANT_EXISTS");
    }

    @Test
    void invalidTenantDetailsAreRefused() {
        for (NewTenantRequest bad : List.of(
                new NewTenantRequest("Has Capitals", "x", null, null, null),
                new NewTenantRequest("a", "x", null, null, null),
                new NewTenantRequest("ok-slug", " ", null, null, null),
                new NewTenantRequest("ok-slug", "x", 1001, null, null),
                new NewTenantRequest("ok-slug", "x", null, 0, null))) {
            assertThatThrownBy(() -> tenants.create(bad))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("VALIDATION_FAILED");
        }
    }

    @Test
    void ensureTenantWithKeyCanRunAgainAndAgain() {
        String slug = "seed-" + UUID.randomUUID().toString().substring(0, 8);
        String key = "a-demo-key-that-is-long-enough-" + slug;

        Tenant first = tenants.ensureTenantWithKey(slug, "Seeded", 25, 10, 20, key);
        Tenant again = tenants.ensureTenantWithKey(slug, "Seeded", 25, 10, 20, key);

        assertThat(again.id()).isEqualTo(first.id());
        assertThat(first.rateLimitRps()).isEqualTo(10);
        assertThat(tenants.keys(first.id())).hasSize(1);
        assertThat(tenants.authenticate(key)).hasValueSatisfying(t -> assertThat(t.slug()).isEqualTo(slug));
    }

    @Test
    void ensureTenantWithKeyRefusesAWeakKey() {
        assertThatThrownBy(() -> tenants.ensureTenantWithKey("weak", "Weak", 50, 50, 100, "too-short"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static NewTenantRequest newTenant(String name) {
        String slug = name.toLowerCase().replaceAll("[^a-z0-9]", "") + "-" + UUID.randomUUID().toString().substring(0, 8);
        return new NewTenantRequest(slug, name, null, null, null);
    }
}

package com.paymentsledger.ledger.tenant;

import java.util.List;
import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.paymentsledger.ledger.common.ApiException;

@Service
public class TenantService {

    static final int DEFAULT_FEE_BPS = 50;
    static final int DEFAULT_RATE_LIMIT_RPS = 50;
    static final int DEFAULT_RATE_LIMIT_BURST = 100;
    static final int MIN_KEY_LENGTH = 24;
    static final int MAX_KEY_LENGTH = 200;

    // A key that has just been issued. The plaintext key is returned to the caller exactly once.
    public record IssuedKey(ApiKeyInfo info, String key) {
    }

    public record CreatedTenant(Tenant tenant, IssuedKey apiKey) {
    }

    private final TenantRepository tenants;

    public TenantService(TenantRepository tenants) {
        this.tenants = tenants;
    }

    // Onboards a business: creates the tenant and its first API key in one database transaction.
    @Transactional
    public CreatedTenant create(NewTenantRequest request) {
        String slug = request.slug();
        if (slug == null || !slug.matches("[a-z0-9-]{2,40}")) {
            throw validation("slug must be 2 to 40 characters: lowercase letters, digits and '-'");
        }
        String name = request.name();
        if (name == null || name.isBlank() || name.length() > 100) {
            throw validation("name must be 1 to 100 characters");
        }
        int feeBps = orDefault(request.feeBps(), DEFAULT_FEE_BPS);
        if (feeBps < 0 || feeBps > 1000) {
            throw validation("feeBps must be between 0 and 1000");
        }
        int rps = orDefault(request.rateLimitRps(), DEFAULT_RATE_LIMIT_RPS);
        int burst = orDefault(request.rateLimitBurst(), DEFAULT_RATE_LIMIT_BURST);
        if (rps < 1 || burst < 1) {
            throw validation("rateLimitRps and rateLimitBurst must be at least 1");
        }

        Tenant tenant = tenants.insert(slug, name.strip(), feeBps, rps, burst)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "TENANT_EXISTS",
                        "A tenant with slug '" + slug + "' already exists"));
        return new CreatedTenant(tenant, store(tenant.id(), ApiKeys.generate()));
    }

    // Issues an additional key, e.g. to rotate: issue a new key, switch the client, revoke the old one.
    @Transactional
    public IssuedKey issueKey(long tenantId) {
        requireTenant(tenantId);
        return store(tenantId, ApiKeys.generate());
    }

    public void revokeKey(long tenantId, long keyId) {
        requireTenant(tenantId);
        if (!tenants.revokeKey(tenantId, keyId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "API_KEY_NOT_FOUND",
                    "Tenant " + tenantId + " has no active API key " + keyId);
        }
    }

    public List<Tenant> list() {
        return tenants.findAll();
    }

    public List<ApiKeyInfo> keys(long tenantId) {
        requireTenant(tenantId);
        return tenants.findKeys(tenantId);
    }

    // Who is calling? Empty if the key is unknown, revoked, or obviously not one of our keys.
    public Optional<Tenant> authenticate(String key) {
        if (key == null || key.length() < MIN_KEY_LENGTH || key.length() > MAX_KEY_LENGTH) {
            return Optional.empty();
        }
        return tenants.findByActiveKeyHash(ApiKeys.hash(key));
    }

    // Makes sure the tenant exists and accepts the given key, creating either one if needed.
    // Safe to run on every start-up and from several replicas at once (both inserts are
    // "ON CONFLICT DO NOTHING"). Used to set up the demo tenants from keys kept in a Secret.
    @Transactional
    public Tenant ensureTenantWithKey(String slug, String name, int feeBps, int rateLimitRps, int rateLimitBurst,
                                      String key) {
        if (key.length() < MIN_KEY_LENGTH || key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException("The API key for tenant '" + slug + "' must be "
                    + MIN_KEY_LENGTH + " to " + MAX_KEY_LENGTH + " characters long");
        }
        Tenant tenant = tenants.insert(slug, name, feeBps, rateLimitRps, rateLimitBurst)
                .or(() -> tenants.findBySlug(slug))
                .orElseThrow();
        tenants.insertKey(tenant.id(), ApiKeys.prefix(key), ApiKeys.hash(key));
        return tenant;
    }

    private IssuedKey store(long tenantId, String key) {
        ApiKeyInfo info = tenants.insertKey(tenantId, ApiKeys.prefix(key), ApiKeys.hash(key)).orElseThrow();
        return new IssuedKey(info, key);
    }

    private Tenant requireTenant(long tenantId) {
        return tenants.findById(tenantId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND",
                        "Tenant " + tenantId + " was not found"));
    }

    private static int orDefault(Integer value, int fallback) {
        return value == null ? fallback : value;
    }

    private static ApiException validation(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", detail);
    }
}

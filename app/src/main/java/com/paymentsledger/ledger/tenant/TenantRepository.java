package com.paymentsledger.ledger.tenant;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TenantRepository {

    private static final String TENANT_COLUMNS =
            "t.id, t.slug, t.name, t.fee_bps, t.rate_limit_rps, t.rate_limit_burst, t.created_at";

    private static final RowMapper<Tenant> TENANT = (rs, rowNum) -> new Tenant(
            rs.getLong("id"),
            rs.getString("slug"),
            rs.getString("name"),
            rs.getInt("fee_bps"),
            rs.getInt("rate_limit_rps"),
            rs.getInt("rate_limit_burst"),
            rs.getObject("created_at", OffsetDateTime.class));

    private static final RowMapper<ApiKeyInfo> API_KEY = (rs, rowNum) -> new ApiKeyInfo(
            rs.getLong("id"),
            rs.getLong("tenant_id"),
            rs.getString("key_prefix"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("revoked_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public TenantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Creates the tenant. Returns empty, and writes nothing, if the slug is already taken.
    public Optional<Tenant> insert(String slug, String name, int feeBps, int rateLimitRps, int rateLimitBurst) {
        return jdbc.sql("""
                INSERT INTO tenants AS t (slug, name, fee_bps, rate_limit_rps, rate_limit_burst)
                VALUES (:slug, :name, :feeBps, :rateLimitRps, :rateLimitBurst)
                ON CONFLICT (slug) DO NOTHING
                RETURNING %s
                """.formatted(TENANT_COLUMNS))
                .param("slug", slug)
                .param("name", name)
                .param("feeBps", feeBps)
                .param("rateLimitRps", rateLimitRps)
                .param("rateLimitBurst", rateLimitBurst)
                .query(TENANT)
                .optional();
    }

    public Optional<Tenant> findById(long tenantId) {
        return jdbc.sql("SELECT %s FROM tenants t WHERE t.id = :id".formatted(TENANT_COLUMNS))
                .param("id", tenantId)
                .query(TENANT)
                .optional();
    }

    public Optional<Tenant> findBySlug(String slug) {
        return jdbc.sql("SELECT %s FROM tenants t WHERE t.slug = :slug".formatted(TENANT_COLUMNS))
                .param("slug", slug)
                .query(TENANT)
                .optional();
    }

    public List<Tenant> findAll() {
        return jdbc.sql("SELECT %s FROM tenants t ORDER BY t.id".formatted(TENANT_COLUMNS))
                .query(TENANT)
                .list();
    }

    // The tenant that owns this key hash, as long as the key has not been revoked.
    // One lookup on the unique key_hash index: this runs on every API request.
    public Optional<Tenant> findByActiveKeyHash(String keyHash) {
        return jdbc.sql("""
                SELECT %s
                FROM api_keys k
                JOIN tenants t ON t.id = k.tenant_id
                WHERE k.key_hash = :keyHash AND k.revoked_at IS NULL
                """.formatted(TENANT_COLUMNS))
                .param("keyHash", keyHash)
                .query(TENANT)
                .optional();
    }

    // Stores a key's prefix and hash. Returns empty if this exact key is already stored, so the
    // same key can be registered again (e.g. on every start-up) without creating duplicates.
    public Optional<ApiKeyInfo> insertKey(long tenantId, String keyPrefix, String keyHash) {
        return jdbc.sql("""
                INSERT INTO api_keys (tenant_id, key_prefix, key_hash)
                VALUES (:tenantId, :keyPrefix, :keyHash)
                ON CONFLICT (key_hash) DO NOTHING
                RETURNING id, tenant_id, key_prefix, created_at, revoked_at
                """)
                .param("tenantId", tenantId)
                .param("keyPrefix", keyPrefix)
                .param("keyHash", keyHash)
                .query(API_KEY)
                .optional();
    }

    public List<ApiKeyInfo> findKeys(long tenantId) {
        return jdbc.sql("""
                SELECT id, tenant_id, key_prefix, created_at, revoked_at
                FROM api_keys
                WHERE tenant_id = :tenantId
                ORDER BY id
                """)
                .param("tenantId", tenantId)
                .query(API_KEY)
                .list();
    }

    // Marks the key as revoked. Returns false if this tenant has no such active key.
    public boolean revokeKey(long tenantId, long keyId) {
        return jdbc.sql("""
                UPDATE api_keys SET revoked_at = now()
                WHERE id = :keyId AND tenant_id = :tenantId AND revoked_at IS NULL
                """)
                .param("keyId", keyId)
                .param("tenantId", tenantId)
                .update() == 1;
    }
}

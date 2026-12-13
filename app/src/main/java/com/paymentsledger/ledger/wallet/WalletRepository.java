package com.paymentsledger.ledger.wallet;

import java.time.OffsetDateTime;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class WalletRepository {

    private static final RowMapper<Wallet> WALLET = (rs, rowNum) -> new Wallet(
            rs.getLong("id"),
            rs.getString("external_ref"),
            rs.getLong("balance_paise"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public WalletRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Creates the wallet. Returns empty if this tenant already has a wallet with this externalRef.
    public Optional<Wallet> insert(long tenantId, String externalRef) {
        return jdbc.sql("""
                INSERT INTO accounts (tenant_id, kind, external_ref)
                VALUES (:tenantId, 'WALLET', :externalRef)
                ON CONFLICT (tenant_id, external_ref) WHERE kind = 'WALLET' DO NOTHING
                RETURNING id, external_ref, balance_paise, created_at
                """)
                .param("tenantId", tenantId)
                .param("externalRef", externalRef)
                .query(WALLET)
                .optional();
    }

    public Optional<Wallet> findByExternalRef(long tenantId, String externalRef) {
        return jdbc.sql("""
                SELECT id, external_ref, balance_paise, created_at
                FROM accounts
                WHERE tenant_id = :tenantId AND kind = 'WALLET' AND external_ref = :externalRef
                """)
                .param("tenantId", tenantId)
                .param("externalRef", externalRef)
                .query(WALLET)
                .optional();
    }

    public Optional<Wallet> findById(long tenantId, long walletId) {
        return jdbc.sql("""
                SELECT id, external_ref, balance_paise, created_at
                FROM accounts
                WHERE tenant_id = :tenantId AND kind = 'WALLET' AND id = :walletId
                """)
                .param("tenantId", tenantId)
                .param("walletId", walletId)
                .query(WALLET)
                .optional();
    }
}
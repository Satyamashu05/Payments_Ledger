package com.paymentsledger.ledger.money;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class LedgerRepository {

    private final JdbcClient jdbc;

    public LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Returns the id of the tenant's SETTLEMENT or FEE account, creating it the first time it is needed.
    public long systemAccountId(long tenantId, String kind) {
        jdbc.sql("""
                INSERT INTO accounts (tenant_id, kind)
                VALUES (:tenantId, :kind)
                ON CONFLICT (tenant_id, kind) WHERE kind IN ('SETTLEMENT', 'FEE') DO NOTHING
                """)
                .param("tenantId", tenantId)
                .param("kind", kind)
                .update();
        return jdbc.sql("SELECT id FROM accounts WHERE tenant_id = :tenantId AND kind = :kind")
                .param("tenantId", tenantId)
                .param("kind", kind)
                .query(Long.class)
                .single();
    }

    // Writes one transaction row and its entry rows. Returns the saved transaction.
    public Transaction insertTransaction(long tenantId, String kind, String idempotencyKey, String requestHash,
                                         long amountPaise, long feePaise, String appVersion, List<Entry> entries) {
        record Saved(long id, OffsetDateTime createdAt) {}

        Saved saved = jdbc.sql("""
                INSERT INTO transactions
                    (tenant_id, kind, idempotency_key, request_hash, amount_paise, fee_paise, app_version)
                VALUES (:tenantId, :kind, :idempotencyKey, :requestHash, :amountPaise, :feePaise, :appVersion)
                RETURNING id, created_at
                """)
                .param("tenantId", tenantId)
                .param("kind", kind)
                .param("idempotencyKey", idempotencyKey)
                .param("requestHash", requestHash)
                .param("amountPaise", amountPaise)
                .param("feePaise", feePaise)
                .param("appVersion", appVersion)
                .query((rs, rowNum) -> new Saved(rs.getLong("id"), rs.getObject("created_at", OffsetDateTime.class)))
                .single();

        for (Entry entry : entries) {
            jdbc.sql("""
                    INSERT INTO entries (tenant_id, transaction_id, account_id, amount_paise)
                    VALUES (:tenantId, :transactionId, :accountId, :amountPaise)
                    """)
                    .param("tenantId", tenantId)
                    .param("transactionId", saved.id())
                    .param("accountId", entry.accountId())
                    .param("amountPaise", entry.amountPaise())
                    .update();
        }

        return new Transaction(saved.id(), kind, idempotencyKey, amountPaise, feePaise,
                entries, appVersion, saved.createdAt());
    }

    public void addToBalance(long accountId, long deltaPaise) {
        jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + :delta WHERE id = :accountId")
                .param("delta", deltaPaise)
                .param("accountId", accountId)
                .update();
    }
}
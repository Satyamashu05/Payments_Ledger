package com.paymentsledger.ledger.money;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class LedgerRepository {

    // A saved transaction together with the fingerprint of the request that created it.
    public record StoredTransaction(Transaction transaction, String requestHash) {
    }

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

    // Locks the given accounts until the database transaction ends, ALWAYS in ascending ID order.
    // Because every request takes its locks in the same order, two requests can never wait for
    // each other in a circle (a deadlock). Returns each account's balance, read under the lock.
    public Map<Long, Long> lockAccounts(Collection<Long> accountIds) {
        Map<Long, Long> balances = new LinkedHashMap<>();
        for (long accountId : new TreeSet<>(accountIds)) {
            long balance = jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :accountId FOR UPDATE")
                    .param("accountId", accountId)
                    .query(Long.class)
                    .single();
            balances.put(accountId, balance);
        }
        return balances;
    }

    // Finds the transaction this tenant already made with this Idempotency-Key, if any.
    public Optional<StoredTransaction> findByIdempotencyKey(long tenantId, String idempotencyKey) {
        record Header(long id, String kind, long amountPaise, long feePaise, String appVersion,
                      OffsetDateTime createdAt, String requestHash) {}

        Optional<Header> header = jdbc.sql("""
                SELECT id, kind, amount_paise, fee_paise, app_version, created_at, request_hash
                FROM transactions
                WHERE tenant_id = :tenantId AND idempotency_key = :idempotencyKey
                """)
                .param("tenantId", tenantId)
                .param("idempotencyKey", idempotencyKey)
                .query((rs, rowNum) -> new Header(rs.getLong("id"), rs.getString("kind"),
                        rs.getLong("amount_paise"), rs.getLong("fee_paise"), rs.getString("app_version"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("request_hash")))
                .optional();

        return header.map(h -> {
            List<Entry> entries = jdbc.sql("""
                    SELECT e.account_id, a.kind, e.amount_paise
                    FROM entries e
                    JOIN accounts a ON a.id = e.account_id
                    WHERE e.transaction_id = :transactionId
                    ORDER BY e.id
                    """)
                    .param("transactionId", h.id())
                    .query((rs, rowNum) -> new Entry(rs.getLong("account_id"), rs.getString("kind"),
                            rs.getLong("amount_paise")))
                    .list();
            Transaction transaction = new Transaction(h.id(), h.kind(), idempotencyKey, h.amountPaise(),
                    h.feePaise(), entries, h.appVersion(), h.createdAt());
            return new StoredTransaction(transaction, h.requestHash());
        });
    }

    // Writes one transaction row and its entry rows. Returns empty, and writes nothing, if this
    // tenant already has a transaction with this Idempotency-Key (another request got there first).
    public Optional<Transaction> insertTransaction(long tenantId, String kind, String idempotencyKey,
                                                   String requestHash, long amountPaise, long feePaise,
                                                   String appVersion, List<Entry> entries) {
        return insertTransaction(tenantId, kind, idempotencyKey, requestHash, amountPaise, feePaise, appVersion,
                entries, null);
    }

    // Same, for a correcting ADJUSTMENT that offsets an earlier, broken transaction.
    public Optional<Transaction> insertTransaction(long tenantId, String kind, String idempotencyKey,
                                                   String requestHash, long amountPaise, long feePaise,
                                                   String appVersion, List<Entry> entries,
                                                   Long correctsTransactionId) {
        record Saved(long id, OffsetDateTime createdAt) {}

        Optional<Saved> saved = jdbc.sql("""
                INSERT INTO transactions
                    (tenant_id, kind, idempotency_key, request_hash, amount_paise, fee_paise, app_version,
                     corrects_transaction_id)
                VALUES (:tenantId, :kind, :idempotencyKey, :requestHash, :amountPaise, :feePaise, :appVersion,
                        :correctsTransactionId)
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
                RETURNING id, created_at
                """)
                .param("tenantId", tenantId)
                .param("kind", kind)
                .param("idempotencyKey", idempotencyKey)
                .param("requestHash", requestHash)
                .param("amountPaise", amountPaise)
                .param("feePaise", feePaise)
                .param("appVersion", appVersion)
                .param("correctsTransactionId", correctsTransactionId)
                .query((rs, rowNum) -> new Saved(rs.getLong("id"), rs.getObject("created_at", OffsetDateTime.class)))
                .optional();
        if (saved.isEmpty()) {
            return Optional.empty();
        }

        for (Entry entry : entries) {
            jdbc.sql("""
                    INSERT INTO entries (tenant_id, transaction_id, account_id, amount_paise)
                    VALUES (:tenantId, :transactionId, :accountId, :amountPaise)
                    """)
                    .param("tenantId", tenantId)
                    .param("transactionId", saved.get().id())
                    .param("accountId", entry.accountId())
                    .param("amountPaise", entry.amountPaise())
                    .update();
        }

        return Optional.of(new Transaction(saved.get().id(), kind, idempotencyKey, amountPaise, feePaise,
                entries, appVersion, saved.get().createdAt()));
    }

    // A transaction's tenant, and the transaction it corrects (null for an ordinary one).
    public record TransactionRef(long id, long tenantId, Long correctsTransactionId) {
    }

    public Optional<TransactionRef> findTransaction(long transactionId) {
        return jdbc.sql("SELECT id, tenant_id, corrects_transaction_id FROM transactions WHERE id = :id")
                .param("id", transactionId)
                .query((rs, rowNum) -> new TransactionRef(rs.getLong("id"), rs.getLong("tenant_id"),
                        rs.getObject("corrects_transaction_id", Long.class)))
                .optional();
    }

    // How far a transaction and all corrections posted for it are from summing to zero.
    public long imbalance(long transactionId) {
        return jdbc.sql("""
                SELECT coalesce(sum(e.amount_paise), 0)
                FROM transactions t
                JOIN entries e ON e.transaction_id = t.id
                WHERE t.id = :id OR t.corrects_transaction_id = :id
                """)
                .param("id", transactionId)
                .query(Long.class)
                .single();
    }

    public record AccountRef(long id, long tenantId, String kind) {
    }

    public Optional<AccountRef> findAccount(long accountId) {
        return jdbc.sql("SELECT id, tenant_id, kind FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query((rs, rowNum) -> new AccountRef(rs.getLong("id"), rs.getLong("tenant_id"), rs.getString("kind")))
                .optional();
    }

    public int feeBps(long tenantId) {
        return jdbc.sql("SELECT fee_bps FROM tenants WHERE id = :tenantId")
                .param("tenantId", tenantId)
                .query(Integer.class)
                .single();
    }

    // Adds one more entry to an existing transaction.
    public void addEntry(long tenantId, long transactionId, long accountId, long amountPaise) {
        jdbc.sql("""
                INSERT INTO entries (tenant_id, transaction_id, account_id, amount_paise)
                VALUES (:tenantId, :transactionId, :accountId, :amountPaise)
                """)
                .param("tenantId", tenantId)
                .param("transactionId", transactionId)
                .param("accountId", accountId)
                .param("amountPaise", amountPaise)
                .update();
    }

    public void addToBalance(long accountId, long deltaPaise) {
        jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + :delta WHERE id = :accountId")
                .param("delta", deltaPaise)
                .param("accountId", accountId)
                .update();
    }
}

package com.paymentsledger.ledger.reconciler;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ReconcilerRepository {

    // Something the checks found right now. key() identifies the subject, so a finding that is
    // still there on the next pass is recognised as the same open violation.
    public record Finding(String kind, long tenantId, Long transactionId, Long accountId, String appVersion,
                          long amountPaise, String detail) {

        String key() {
            return kind + "|" + transactionId + "|" + accountId;
        }
    }

    // Any fixed number works; every replica uses the same one, so only one checks at a time.
    private static final long LOCK_KEY = 0x4C45444745524CL; // "LEDGERL"

    // The app version that last wrote to an account: who to blame for an account-level problem.
    private static final String LAST_VERSION_FOR_ACCOUNT = """
            coalesce((SELECT t.app_version FROM entries e JOIN transactions t ON t.id = e.transaction_id
                      WHERE e.account_id = a.id ORDER BY e.id DESC LIMIT 1), 'unknown')""";

    private static final RowMapper<Violation> VIOLATION = (rs, rowNum) -> new Violation(
            rs.getLong("id"),
            rs.getString("kind"),
            rs.getLong("tenant_id"),
            rs.getObject("transaction_id", Long.class),
            rs.getObject("account_id", Long.class),
            rs.getString("app_version"),
            rs.getLong("amount_paise"),
            rs.getString("detail"),
            rs.getObject("found_at", OffsetDateTime.class),
            rs.getObject("resolved_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    public ReconcilerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Waits for the cluster-wide reconciler lock; released when the database transaction ends.
    public void lock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(:key)").param("key", LOCK_KEY).query().singleRow();
    }

    // Runs every rule over the whole ledger and returns everything that is broken right now.
    public List<Finding> findProblems() {
        List<Finding> findings = new ArrayList<>();

        // Rule 1: every transaction, together with any corrections posted for it, sums to zero.
        findings.addAll(jdbc.sql("""
                SELECT t.id, t.tenant_id, t.app_version, g.total
                FROM (SELECT coalesce(c.corrects_transaction_id, c.id) AS root_id, sum(e.amount_paise) AS total
                      FROM transactions c
                      JOIN entries e ON e.transaction_id = c.id
                      GROUP BY coalesce(c.corrects_transaction_id, c.id)) g
                JOIN transactions t ON t.id = g.root_id
                WHERE g.total <> 0
                """)
                .query((rs, rowNum) -> new Finding("UNBALANCED_TRANSACTION", rs.getLong("tenant_id"),
                        rs.getLong("id"), null, rs.getString("app_version"), rs.getLong("total"),
                        "Entries of transaction " + rs.getLong("id") + " sum to " + rs.getLong("total")
                                + " paise instead of 0"))
                .list());

        // Rule 2: no account goes negative except the settlement account (money owed to the tenant's bank).
        findings.addAll(jdbc.sql("""
                SELECT a.id, a.tenant_id, a.kind, a.balance_paise, %s AS app_version
                FROM accounts a
                WHERE a.kind <> 'SETTLEMENT' AND a.balance_paise < 0
                """.formatted(LAST_VERSION_FOR_ACCOUNT))
                .query((rs, rowNum) -> new Finding("NEGATIVE_BALANCE", rs.getLong("tenant_id"), null,
                        rs.getLong("id"), rs.getString("app_version"), rs.getLong("balance_paise"),
                        rs.getString("kind") + " account " + rs.getLong("id") + " has a negative balance of "
                                + rs.getLong("balance_paise") + " paise"))
                .list());

        // Rule 3: every stored balance equals the sum of that account's entries.
        findings.addAll(jdbc.sql("""
                SELECT a.id, a.tenant_id, a.balance_paise, coalesce(s.total, 0) AS entries_total, %s AS app_version
                FROM accounts a
                LEFT JOIN (SELECT account_id, sum(amount_paise) AS total FROM entries GROUP BY account_id) s
                       ON s.account_id = a.id
                WHERE a.balance_paise <> coalesce(s.total, 0)
                """.formatted(LAST_VERSION_FOR_ACCOUNT))
                .query((rs, rowNum) -> new Finding("BALANCE_MISMATCH", rs.getLong("tenant_id"), null,
                        rs.getLong("id"), rs.getString("app_version"),
                        rs.getLong("balance_paise") - rs.getLong("entries_total"),
                        "Account " + rs.getLong("id") + " shows " + rs.getLong("balance_paise")
                                + " paise but its entries add up to " + rs.getLong("entries_total")))
                .list());

        // Rule 4: one transaction per Idempotency-Key and tenant. The UNIQUE constraint already
        // guarantees this; the check is there in case a future migration ever weakens it.
        findings.addAll(jdbc.sql("""
                SELECT t.id, t.tenant_id, t.app_version, d.copies, d.idempotency_key
                FROM (SELECT tenant_id, idempotency_key, max(id) AS last_id, count(*) AS copies
                      FROM transactions GROUP BY tenant_id, idempotency_key HAVING count(*) > 1) d
                JOIN transactions t ON t.id = d.last_id
                """)
                .query((rs, rowNum) -> new Finding("DUPLICATE_IDEMPOTENCY_KEY", rs.getLong("tenant_id"),
                        rs.getLong("id"), null, rs.getString("app_version"), rs.getLong("copies"),
                        rs.getLong("copies") + " transactions share Idempotency-Key '"
                                + rs.getString("idempotency_key") + "'"))
                .list());

        return findings;
    }

    public List<Violation> findOpen() {
        return jdbc.sql("SELECT * FROM violations WHERE resolved_at IS NULL ORDER BY id").query(VIOLATION).list();
    }

    // Records a new open violation. Empty if the same one is already open.
    public Optional<Violation> insert(Finding f) {
        return jdbc.sql("""
                INSERT INTO violations (kind, tenant_id, transaction_id, account_id, app_version, amount_paise, detail)
                VALUES (:kind, :tenantId, :transactionId, :accountId, :appVersion, :amountPaise, :detail)
                ON CONFLICT (kind, coalesce(transaction_id, 0), coalesce(account_id, 0)) WHERE resolved_at IS NULL
                DO NOTHING
                RETURNING *
                """)
                .param("kind", f.kind())
                .param("tenantId", f.tenantId())
                .param("transactionId", f.transactionId())
                .param("accountId", f.accountId())
                .param("appVersion", f.appVersion())
                .param("amountPaise", f.amountPaise())
                .param("detail", f.detail())
                .query(VIOLATION)
                .optional();
    }

    public void resolve(long violationId) {
        jdbc.sql("UPDATE violations SET resolved_at = now() WHERE id = :id AND resolved_at IS NULL")
                .param("id", violationId)
                .update();
    }

    public List<Violation> find(String appVersion, boolean openOnly) {
        return jdbc.sql("""
                SELECT * FROM violations
                WHERE (CAST(:version AS TEXT) IS NULL OR app_version = :version)
                  AND (NOT :openOnly OR resolved_at IS NULL)
                ORDER BY id DESC
                LIMIT 500
                """)
                .param("version", appVersion)
                .param("openOnly", openOnly)
                .query(VIOLATION)
                .list();
    }

    public record VersionSummary(String appVersion, long open, long resolved, OffsetDateTime lastFoundAt) {
    }

    public List<VersionSummary> summaryByVersion() {
        return jdbc.sql("""
                SELECT app_version,
                       count(*) FILTER (WHERE resolved_at IS NULL)     AS open,
                       count(*) FILTER (WHERE resolved_at IS NOT NULL) AS resolved,
                       max(found_at)                                   AS last_found_at
                FROM violations
                GROUP BY app_version
                ORDER BY last_found_at DESC
                """)
                .query((rs, rowNum) -> new VersionSummary(rs.getString("app_version"), rs.getLong("open"),
                        rs.getLong("resolved"), rs.getObject("last_found_at", OffsetDateTime.class)))
                .list();
    }
}

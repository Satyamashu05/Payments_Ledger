package com.paymentsledger.ledger.ops;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.paymentsledger.ledger.money.Entry;

// Read-only queries for usage metering and the ops console.
@Repository
public class OpsRepository {

    private static final String USAGE = """
            SELECT t.id, t.slug, t.name,
                   count(x.id) FILTER (WHERE x.kind = 'TRANSFER')                              AS transfers,
                   coalesce(sum(x.amount_paise) FILTER (WHERE x.kind = 'TRANSFER'), 0)         AS transfer_volume,
                   coalesce(sum(x.fee_paise), 0)                                               AS fees,
                   count(x.id) FILTER (WHERE x.kind = 'TOPUP')                                 AS topups,
                   coalesce(sum(x.amount_paise) FILTER (WHERE x.kind = 'TOPUP'), 0)            AS topup_volume,
                   count(x.id) FILTER (WHERE x.kind = 'TRANSFER' AND x.created_at > now() - interval '24 hours')
                                                                                               AS transfers_24h,
                   coalesce(sum(x.amount_paise) FILTER (WHERE x.kind = 'TRANSFER'
                            AND x.created_at > now() - interval '24 hours'), 0)                AS transfer_volume_24h,
                   coalesce(sum(x.fee_paise) FILTER (WHERE x.created_at > now() - interval '24 hours'), 0)
                                                                                               AS fees_24h
            FROM tenants t
            LEFT JOIN transactions x ON x.tenant_id = t.id
            WHERE (CAST(:tenantId AS BIGINT) IS NULL OR t.id = :tenantId)
            GROUP BY t.id, t.slug, t.name
            ORDER BY t.id
            """;

    private static final RowMapper<Usage> USAGE_ROW = (rs, rowNum) -> new Usage(
            rs.getLong("id"), rs.getString("slug"), rs.getString("name"),
            rs.getLong("transfers"), rs.getLong("transfer_volume"), rs.getLong("fees"),
            rs.getLong("topups"), rs.getLong("topup_volume"),
            rs.getLong("transfers_24h"), rs.getLong("transfer_volume_24h"), rs.getLong("fees_24h"));

    private final JdbcClient jdbc;

    public OpsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Usage> usage() {
        return jdbc.sql(USAGE).param("tenantId", null).query(USAGE_ROW).list();
    }

    public Optional<Usage> usage(long tenantId) {
        return jdbc.sql(USAGE).param("tenantId", tenantId).query(USAGE_ROW).optional();
    }

    public List<AccountView> accounts(long tenantId) {
        return jdbc.sql("""
                SELECT id, kind, external_ref, balance_paise, created_at
                FROM accounts
                WHERE tenant_id = :tenantId
                ORDER BY CASE kind WHEN 'SETTLEMENT' THEN 0 WHEN 'FEE' THEN 1 ELSE 2 END, id
                """)
                .param("tenantId", tenantId)
                .query((rs, rowNum) -> new AccountView(rs.getLong("id"), rs.getString("kind"),
                        rs.getString("external_ref"), rs.getLong("balance_paise"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
    }

    // Newest transactions first (optionally of one tenant, optionally older than "beforeId", for
    // paging), each with its entries.
    public List<TransactionView> transactions(Long tenantId, Long beforeId, int limit) {
        record Header(long id, long tenantId, String kind, String idempotencyKey, long amountPaise, long feePaise,
                      String appVersion, Long correctsTransactionId, OffsetDateTime createdAt) {}

        List<Header> headers = jdbc.sql("""
                SELECT id, tenant_id, kind, idempotency_key, amount_paise, fee_paise, app_version,
                       corrects_transaction_id, created_at
                FROM transactions
                WHERE (CAST(:tenantId AS BIGINT) IS NULL OR tenant_id = :tenantId)
                  AND (CAST(:beforeId AS BIGINT) IS NULL OR id < :beforeId)
                ORDER BY id DESC
                LIMIT :limit
                """)
                .param("tenantId", tenantId)
                .param("beforeId", beforeId)
                .param("limit", limit)
                .query((rs, rowNum) -> new Header(rs.getLong("id"), rs.getLong("tenant_id"), rs.getString("kind"),
                        rs.getString("idempotency_key"), rs.getLong("amount_paise"), rs.getLong("fee_paise"),
                        rs.getString("app_version"), rs.getObject("corrects_transaction_id", Long.class),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();
        if (headers.isEmpty()) {
            return List.of();
        }

        Map<Long, List<Entry>> entries = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT e.transaction_id, e.account_id, a.kind, e.amount_paise
                FROM entries e
                JOIN accounts a ON a.id = e.account_id
                WHERE e.transaction_id IN (:ids)
                ORDER BY e.id
                """)
                .param("ids", headers.stream().map(Header::id).toList())
                .query(rs -> {
                    entries.computeIfAbsent(rs.getLong("transaction_id"), id -> new ArrayList<>())
                            .add(new Entry(rs.getLong("account_id"), rs.getString("kind"), rs.getLong("amount_paise")));
                });

        return headers.stream().map(h -> new TransactionView(h.id(), h.tenantId(), h.kind(), h.idempotencyKey(),
                h.amountPaise(), h.feePaise(), h.appVersion(), h.correctsTransactionId(), h.createdAt(),
                entries.getOrDefault(h.id(), List.of()))).toList();
    }
}

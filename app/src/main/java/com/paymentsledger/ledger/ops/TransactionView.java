package com.paymentsledger.ledger.ops;

import java.time.OffsetDateTime;
import java.util.List;

import com.paymentsledger.ledger.money.Entry;

// A transaction with its entries, as the ops console shows it. correctsTransactionId is set on a
// correcting ADJUSTMENT; appVersion is the git commit that wrote it.
public record TransactionView(long id, long tenantId, String kind, String idempotencyKey, long amountPaise,
                              long feePaise, String appVersion, Long correctsTransactionId,
                              OffsetDateTime createdAt, List<Entry> entries) {
}

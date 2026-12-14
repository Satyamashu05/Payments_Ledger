package com.paymentsledger.ledger.reconciler;

import java.time.OffsetDateTime;

// One broken ledger rule. transactionId / accountId say what is broken; appVersion is the git
// commit of the app that wrote the bad data; amountPaise is how far off the books are.
public record Violation(long id, String kind, long tenantId, Long transactionId, Long accountId, String appVersion,
                        long amountPaise, String detail, OffsetDateTime foundAt, OffsetDateTime resolvedAt) {
}

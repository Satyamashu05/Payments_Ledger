package com.paymentsledger.ledger.money;

// Body of POST /admin/corrections: offset what is wrong with transaction transactionId by posting
// amountPaise (positive = credit, negative = debit) to accountId, or to the tenant's SETTLEMENT
// account when accountId is left out. "reason" is kept in the log line.
public record CorrectionRequest(Long transactionId, Long accountId, Long amountPaise, String reason) {
}

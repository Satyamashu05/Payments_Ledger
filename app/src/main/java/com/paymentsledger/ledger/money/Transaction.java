package com.paymentsledger.ledger.money;

import java.time.OffsetDateTime;
import java.util.List;

public record Transaction(long id, String kind, String idempotencyKey, long amountPaise, long feePaise,
                          List<Entry> entries, String appVersion, OffsetDateTime createdAt) {
}
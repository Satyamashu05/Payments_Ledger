package com.paymentsledger.ledger.ops;

import java.time.OffsetDateTime;

// Any account of a tenant: its customers' wallets and its SETTLEMENT and FEE accounts.
public record AccountView(long id, String kind, String externalRef, long balancePaise, OffsetDateTime createdAt) {
}

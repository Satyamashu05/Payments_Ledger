package com.paymentsledger.ledger.wallet;

import java.time.OffsetDateTime;

public record Wallet(long id, String externalRef, long balancePaise, OffsetDateTime createdAt) {
}
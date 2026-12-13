package com.paymentsledger.ledger.money;

public record Entry(long accountId, String accountKind, long amountPaise) {
}
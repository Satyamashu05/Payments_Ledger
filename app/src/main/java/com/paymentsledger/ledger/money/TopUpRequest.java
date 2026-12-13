package com.paymentsledger.ledger.money;

public record TopUpRequest(Long walletId, Long amountPaise) {
}
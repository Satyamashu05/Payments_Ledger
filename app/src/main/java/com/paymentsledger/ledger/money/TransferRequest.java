package com.paymentsledger.ledger.money;

public record TransferRequest(Long fromWalletId, Long toWalletId, Long amountPaise) {
}
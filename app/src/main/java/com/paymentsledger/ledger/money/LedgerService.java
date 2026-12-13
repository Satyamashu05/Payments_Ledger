package com.paymentsledger.ledger.money;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.wallet.Wallet;
import com.paymentsledger.ledger.wallet.WalletRepository;

@Service
public class LedgerService {

    static final long MAX_AMOUNT_PAISE = 100_000_000L; // ₹10,00,000

    private final LedgerRepository ledger;
    private final WalletRepository wallets;
    private final String appVersion;

    public LedgerService(LedgerRepository ledger, WalletRepository wallets,
                         @Value("${app.commit}") String appVersion) {
        this.ledger = ledger;
        this.wallets = wallets;
        this.appVersion = appVersion;
    }

    @Transactional
    public Transaction topUp(long tenantId, String idempotencyKey, TopUpRequest request) {
        if (request.walletId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "walletId is required");
        }
        long amount = requireValidAmount(request.amountPaise());

        Wallet wallet = wallets.findById(tenantId, request.walletId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "WALLET_NOT_FOUND",
                        "Wallet " + request.walletId() + " was not found"));
        long settlementId = ledger.systemAccountId(tenantId, "SETTLEMENT");

        List<Entry> entries = List.of(
                new Entry(settlementId, "SETTLEMENT", -amount),
                new Entry(wallet.id(), "WALLET", amount));
        requireSumIsZero(entries);

        Transaction transaction = ledger.insertTransaction(tenantId, "TOPUP", idempotencyKey,
                RequestHash.of("TOPUP", wallet.id(), amount), amount, 0, appVersion, entries);
        ledger.addToBalance(settlementId, -amount);
        ledger.addToBalance(wallet.id(), amount);
        return transaction;
    }

    static long requireValidAmount(Long amountPaise) {
        if (amountPaise == null || amountPaise < 1 || amountPaise > MAX_AMOUNT_PAISE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "amountPaise must be between 1 and " + MAX_AMOUNT_PAISE);
        }
        return amountPaise;
    }

    // Safety net: the golden rule of double-entry. Should never fire; if it does, it is a bug.
    static void requireSumIsZero(List<Entry> entries) {
        long sum = entries.stream().mapToLong(Entry::amountPaise).sum();
        if (sum != 0) {
            throw new IllegalStateException("Entries must sum to zero but sum to " + sum);
        }
    }
}
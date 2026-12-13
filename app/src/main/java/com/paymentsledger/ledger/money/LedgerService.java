package com.paymentsledger.ledger.money;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    // What a money request returns: the transaction, and whether it is a replay of an earlier request.
    public record Result(Transaction transaction, boolean replayed) {
    }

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
    public Result topUp(long tenantId, String idempotencyKey, TopUpRequest request) {
        if (request.walletId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "walletId is required");
        }
        long amount = requireValidAmount(request.amountPaise());

        Wallet wallet = requireWallet(tenantId, request.walletId());
        long settlementId = ledger.systemAccountId(tenantId, "SETTLEMENT");
        String requestHash = RequestHash.of("TOPUP", wallet.id(), amount);

        ledger.lockAccounts(List.of(settlementId, wallet.id()));
        Optional<Result> replay = replayIfSeen(tenantId, idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        List<Entry> entries = List.of(
                new Entry(settlementId, "SETTLEMENT", -amount),
                new Entry(wallet.id(), "WALLET", amount));
        return record(tenantId, "TOPUP", idempotencyKey, requestHash, amount, 0, entries);
    }

    @Transactional
    public Result transfer(long tenantId, String idempotencyKey, TransferRequest request) {
        if (request.fromWalletId() == null || request.toWalletId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "fromWalletId and toWalletId are required");
        }
        long amount = requireValidAmount(request.amountPaise());
        if (request.fromWalletId().equals(request.toWalletId())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "SAME_WALLET",
                    "fromWalletId and toWalletId must be different");
        }

        Wallet from = requireWallet(tenantId, request.fromWalletId());
        Wallet to = requireWallet(tenantId, request.toWalletId());
        long feeAccountId = ledger.systemAccountId(tenantId, "FEE");
        String requestHash = RequestHash.of("TRANSFER", from.id(), to.id(), amount);

        // Lock all three accounts (ascending ID order) BEFORE reading the sender's balance,
        // so no other request can change it between our check and our write.
        Map<Long, Long> balances = ledger.lockAccounts(List.of(from.id(), to.id(), feeAccountId));
        Optional<Result> replay = replayIfSeen(tenantId, idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        long fee = fee(amount, ledger.feeBps(tenantId));
        long debit = amount + fee;
        long fromBalance = balances.get(from.id());
        if (fromBalance < debit) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_FUNDS",
                    "Wallet " + from.id() + " has " + fromBalance + " paise but needs " + debit);
        }

        List<Entry> entries = new ArrayList<>();
        entries.add(new Entry(from.id(), "WALLET", -debit));
        entries.add(new Entry(to.id(), "WALLET", amount));
        if (fee > 0) {
            entries.add(new Entry(feeAccountId, "FEE", fee));
        }
        return record(tenantId, "TRANSFER", idempotencyKey, requestHash, amount, fee, entries);
    }

    // Writes the transaction and its entries, then moves each balance by its entry.
    private Result record(long tenantId, String kind, String idempotencyKey, String requestHash,
                          long amount, long fee, List<Entry> entries) {
        requireSumIsZero(entries);
        Optional<Transaction> saved = ledger.insertTransaction(tenantId, kind, idempotencyKey, requestHash,
                amount, fee, appVersion, entries);
        if (saved.isEmpty()) {
            // Another request with the same key was saved a moment ago: answer as a replay of it.
            return replayIfSeen(tenantId, idempotencyKey, requestHash).orElseThrow();
        }
        for (Entry entry : entries) {
            ledger.addToBalance(entry.accountId(), entry.amountPaise());
        }
        return new Result(saved.get(), false);
    }

    // Idempotency: if this key was used before, return the original transaction (same request)
    // or refuse (different request with the same key). Empty means the key is new.
    private Optional<Result> replayIfSeen(long tenantId, String idempotencyKey, String requestHash) {
        return ledger.findByIdempotencyKey(tenantId, idempotencyKey).map(stored -> {
            if (!stored.requestHash().equals(requestHash)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key '" + idempotencyKey + "' was already used for a different request");
            }
            return new Result(stored.transaction(), true);
        });
    }

    private Wallet requireWallet(long tenantId, long walletId) {
        return wallets.findById(tenantId, walletId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "WALLET_NOT_FOUND",
                        "Wallet " + walletId + " was not found"));
    }

    // fee = floor(amount × fee_bps / 10000). 1 bps = 0.01%, so 50 bps = 0.5%.
    static long fee(long amountPaise, int feeBps) {
        return amountPaise * feeBps / 10_000;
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

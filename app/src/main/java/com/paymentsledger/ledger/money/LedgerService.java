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
    static final long CASHBACK_MIN_PAISE = 100_000L;    // festive cashback on transfers of ₹1,000+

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
        Result result = record(tenantId, "TRANSFER", idempotencyKey, requestHash, amount, fee, entries);

        // Festive cashback: 1% back to the sender on transfers of ₹1,000 or more.
        if (!result.replayed() && amount >= CASHBACK_MIN_PAISE) {
            long cashback = amount / 100;
            ledger.addEntry(tenantId, result.transaction().id(), from.id(), cashback);
            ledger.addToBalance(from.id(), cashback);
        }
        return result;
    }

    // Repairs the books after a bad write (e.g. the double-credit a buggy release made): posts an
    // ADJUSTMENT that points at the broken transaction and offsets exactly what is wrong with it.
    // History is append-only, so the broken transaction stays; the reconciler then sees the
    // transaction plus its correction summing to zero and resolves the violation.
    // One correction per transaction: a repeat of the same request is answered as a replay.
    @Transactional
    public Result correct(CorrectionRequest request) {
        if (request.transactionId() == null || request.amountPaise() == null || request.amountPaise() == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "transactionId and a non-zero amountPaise are required");
        }
        LedgerRepository.TransactionRef broken = ledger.findTransaction(request.transactionId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRANSACTION_NOT_FOUND",
                        "Transaction " + request.transactionId() + " was not found"));
        if (broken.correctsTransactionId() != null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "VALIDATION_FAILED",
                    "Transaction " + broken.id() + " is itself a correction; correct transaction "
                            + broken.correctsTransactionId() + " instead");
        }
        // No account given: the tenant's SETTLEMENT account takes it, i.e. the business absorbs the
        // cost of the bug and customers keep what they were shown.
        long accountId = request.accountId() != null ? request.accountId()
                : ledger.systemAccountId(broken.tenantId(), "SETTLEMENT");
        LedgerRepository.AccountRef account = ledger.findAccount(accountId)
                .filter(a -> a.tenantId() == broken.tenantId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                        "Account " + request.accountId() + " was not found for this transaction's tenant"));

        long amount = request.amountPaise();
        String idempotencyKey = "correction-of-" + broken.id();
        String requestHash = RequestHash.of("ADJUSTMENT", broken.id(), account.id(), amount);

        long balance = ledger.lockAccounts(List.of(account.id())).get(account.id());
        Optional<Result> replay = replayIfSeen(broken.tenantId(), idempotencyKey, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }

        long imbalance = ledger.imbalance(broken.id());
        if (imbalance == 0) {
            throw new ApiException(HttpStatus.CONFLICT, "NOTHING_TO_CORRECT",
                    "Transaction " + broken.id() + " already sums to zero");
        }
        if (amount != -imbalance) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "CORRECTION_DOES_NOT_BALANCE",
                    "Transaction " + broken.id() + " is off by " + imbalance + " paise, so the correction must be "
                            + (-imbalance) + " paise, not " + amount);
        }
        if (!account.kind().equals("SETTLEMENT") && balance + amount < 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "INSUFFICIENT_FUNDS",
                    "Account " + account.id() + " has only " + balance + " paise left; post the correction "
                            + "against the tenant's SETTLEMENT account to absorb the loss instead");
        }

        List<Entry> entries = List.of(new Entry(account.id(), account.kind(), amount));
        Transaction saved = ledger.insertTransaction(broken.tenantId(), "ADJUSTMENT", idempotencyKey, requestHash,
                Math.abs(amount), 0, appVersion, entries, broken.id()).orElseThrow();
        ledger.addToBalance(account.id(), amount);
        return new Result(saved, false);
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

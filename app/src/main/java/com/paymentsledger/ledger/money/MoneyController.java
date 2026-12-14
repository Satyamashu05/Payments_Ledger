package com.paymentsledger.ledger.money;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;
import com.paymentsledger.ledger.tenant.ApiKeyAuthFilter;

@RestController
public class MoneyController {

    private final LedgerService ledger;

    public MoneyController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/v1/topups")
    public ResponseEntity<Transaction> topUp(@RequestAttribute(ApiKeyAuthFilter.TENANT_ID) long tenantId,
                                             @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                             @RequestBody TopUpRequest request) {
        RequestLog.current().operation("TOPUP").accounts(null, request.walletId())
                .amount(request.amountPaise()).idempotencyKey(idempotencyKey);
        requireIdempotencyKey(idempotencyKey);
        return created(ledger.topUp(tenantId, idempotencyKey, request));
    }

    @PostMapping("/v1/transfers")
    public ResponseEntity<Transaction> transfer(@RequestAttribute(ApiKeyAuthFilter.TENANT_ID) long tenantId,
                                                @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                                @RequestBody TransferRequest request) {
        RequestLog.current().operation("TRANSFER").accounts(request.fromWalletId(), request.toWalletId())
                .amount(request.amountPaise()).idempotencyKey(idempotencyKey);
        requireIdempotencyKey(idempotencyKey);
        return created(ledger.transfer(tenantId, idempotencyKey, request));
    }

    // 201 + the transaction. "Idempotent-Replayed: true" means this repeats an earlier request
    // and no money moved this time.
    private static ResponseEntity<Transaction> created(LedgerService.Result result) {
        Transaction transaction = result.transaction();
        RequestLog log = RequestLog.current().transaction(transaction.id(), transaction.feePaise(), result.replayed());
        if (log.get(RequestLog.FROM_ACCOUNT) == null) {
            // A top-up names only the wallet; the money comes from the tenant's settlement account.
            transaction.entries().stream().filter(e -> e.amountPaise() < 0).findFirst()
                    .ifPresent(e -> log.put(RequestLog.FROM_ACCOUNT, e.accountId()));
        }
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.transaction());
    }

    private static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "Idempotency-Key header is required (1 to 255 characters)");
        }
    }
}

package com.paymentsledger.ledger.money;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.common.ApiException;

@RestController
public class MoneyController {

    private final LedgerService ledger;

    public MoneyController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/v1/topups")
    public ResponseEntity<Transaction> topUp(@RequestAttribute("tenantId") long tenantId,
                                             @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                             @RequestBody TopUpRequest request) {
        requireIdempotencyKey(idempotencyKey);
        Transaction transaction = ledger.topUp(tenantId, idempotencyKey, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotent-Replayed", "false")
                .body(transaction);
    }

    private static void requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "Idempotency-Key header is required (1 to 255 characters)");
        }
    }
}
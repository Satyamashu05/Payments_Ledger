package com.paymentsledger.ledger.money;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.logging.RequestLog;

// Operator-only repair of the books after the reconciler reports a broken transaction.
@RestController
public class CorrectionController {

    private final LedgerService ledger;

    public CorrectionController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/admin/corrections")
    public ResponseEntity<Transaction> correct(@RequestBody CorrectionRequest request) {
        RequestLog.current().operation("ADMIN_CORRECTION")
                .accounts(null, request.accountId())
                .amount(request.amountPaise())
                .put("ledger.corrects_transaction_id", request.transactionId())
                .put("ledger.reason", request.reason());
        LedgerService.Result result = ledger.correct(request);
        Transaction transaction = result.transaction();
        RequestLog.current().transaction(transaction.id(), 0, result.replayed());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(transaction);
    }
}

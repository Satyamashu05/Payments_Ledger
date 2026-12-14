package com.paymentsledger.ledger.money;

import java.util.ArrayList;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;
import com.paymentsledger.ledger.reconciler.ReconcilerRepository;
import com.paymentsledger.ledger.reconciler.Violation;

// Operator-only repair of the books after the reconciler reports a broken transaction.
@RestController
public class CorrectionController {

    // What a bulk repair did: corrections posted, and violations it could not repair automatically.
    public record BulkCorrection(String version, int corrected, List<Long> correctionIds, List<String> notCorrected) {
    }

    private final LedgerService ledger;
    private final ReconcilerRepository violations;

    public CorrectionController(LedgerService ledger, ReconcilerRepository violations) {
        this.ledger = ledger;
        this.violations = violations;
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

    // Repairs every open UNBALANCED_TRANSACTION a version wrote, each against its tenant's SETTLEMENT
    // account (demo step 7, after the release gate rolled that version back). Each correction is its
    // own database transaction and is idempotent, so running this twice is harmless. Other kinds of
    // violation need a person to decide which account is right and are only listed.
    @PostMapping("/admin/corrections/version/{version}")
    public BulkCorrection correctVersion(@PathVariable String version) {
        RequestLog.current().operation("ADMIN_BULK_CORRECTION").put("ledger.version", version);
        List<Long> ids = new ArrayList<>();
        List<String> notCorrected = new ArrayList<>();
        for (Violation v : violations.find(version, true)) {
            if (!v.kind().equals("UNBALANCED_TRANSACTION")) {
                notCorrected.add(v.kind() + ": " + v.detail());
                continue;
            }
            try {
                ids.add(ledger.correct(new CorrectionRequest(v.transactionId(), null, -v.amountPaise(),
                        "bulk repair of version " + version)).transaction().id());
            } catch (ApiException e) {
                notCorrected.add(v.kind() + " on transaction " + v.transactionId() + ": " + e.getMessage());
            }
        }
        return new BulkCorrection(version, ids.size(), ids, notCorrected);
    }
}

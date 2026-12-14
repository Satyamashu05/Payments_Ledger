package com.paymentsledger.ledger.reconciler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// Checks the books continuously. Every few seconds it runs the ledger rules over the whole ledger,
// records each newly broken rule as an open violation (tagged with the app version that wrote the
// bad data), and resolves violations that are no longer there (e.g. after a correcting
// transaction). Each change is also logged as one JSON line, so Kibana can chart violations by
// version. The release gate reads the result through /admin/violations?version=...
//
// Why not just database constraints? Postgres CHECK constraints see one row at a time, so they
// cannot say "the entries of this transaction sum to zero" or "this balance equals the sum of
// those rows". Those rules span many rows and are checked here instead.
@Service
public class Reconciler {

    public static final String LOGGER_NAME = "ledger.reconciler";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    // What one pass changed. Used by tests and logged when anything changed.
    public record Pass(int found, int resolved, int open) {
    }

    private final ReconcilerRepository repository;

    public Reconciler(ReconcilerRepository repository) {
        this.repository = repository;
    }

    @Scheduled(initialDelayString = "${app.reconciler.interval:5s}", fixedDelayString = "${app.reconciler.interval:5s}")
    public void scheduledPass() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.error("Reconciler pass failed; will try again on the next pass", e);
        }
    }

    // One full pass. Replicas take turns through a Postgres advisory lock, so two pods never
    // record the same violation twice (the unique index would also stop that).
    @Transactional
    public Pass runOnce() {
        repository.lock();

        Map<String, ReconcilerRepository.Finding> current = new HashMap<>();
        for (ReconcilerRepository.Finding finding : repository.findProblems()) {
            current.put(finding.key(), finding);
        }

        int resolved = 0;
        List<Violation> open = repository.findOpen();
        for (Violation violation : open) {
            String key = violation.kind() + "|" + violation.transactionId() + "|" + violation.accountId();
            if (current.remove(key) == null) {
                repository.resolve(violation.id());
                resolved++;
                logChange("resolved", violation);
            }
        }

        int found = 0;
        for (ReconcilerRepository.Finding finding : current.values()) {
            Violation violation = repository.insert(finding).orElse(null);
            if (violation != null) {
                found++;
                logChange("found", violation);
            }
        }
        return new Pass(found, resolved, open.size() - resolved + found);
    }

    private static void logChange(String change, Violation v) {
        (change.equals("found") ? log.atWarn() : log.atInfo())
                .addKeyValue("event.dataset", LOGGER_NAME)
                .addKeyValue("event.action", "violation-" + change)
                .addKeyValue("ledger.violation.id", v.id())
                .addKeyValue("ledger.violation.kind", v.kind())
                .addKeyValue("ledger.violation.app_version", v.appVersion())
                .addKeyValue("ledger.violation.amount_paise", v.amountPaise())
                .addKeyValue("tenant.id", v.tenantId())
                .addKeyValue("ledger.transaction_id", v.transactionId())
                .addKeyValue("ledger.account_id", v.accountId())
                .log("Ledger violation " + change + ": " + v.kind() + " (version " + v.appVersion() + "): " + v.detail());
    }
}

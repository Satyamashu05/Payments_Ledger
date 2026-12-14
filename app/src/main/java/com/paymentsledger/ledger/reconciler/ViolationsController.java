package com.paymentsledger.ledger.reconciler;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.logging.RequestLog;

// The reconciler's findings, for the release gate and the ops console. Operator-only (/admin/**):
// violations describe every tenant's accounts.
@RestController
@RequestMapping("/admin/violations")
public class ViolationsController {

    public record ViolationReport(String version, long open, long total, List<Violation> violations) {
    }

    private final ReconcilerRepository repository;

    public ViolationsController(ReconcilerRepository repository) {
        this.repository = repository;
    }

    // GET /admin/violations?version=<git commit>   what the release gate asks after a deploy
    // GET /admin/violations?status=all              including resolved ones
    @GetMapping
    public ViolationReport violations(@RequestParam(required = false) String version,
                                      @RequestParam(defaultValue = "open") String status) {
        RequestLog.current().operation("ADMIN_VIOLATIONS");
        List<Violation> violations = repository.find(version, !"all".equals(status));
        long open = violations.stream().filter(v -> v.resolvedAt() == null).count();
        return new ViolationReport(version, open, violations.size(), violations);
    }

    @GetMapping("/summary")
    public List<ReconcilerRepository.VersionSummary> summary() {
        RequestLog.current().operation("ADMIN_VIOLATIONS_SUMMARY");
        return repository.summaryByVersion();
    }
}

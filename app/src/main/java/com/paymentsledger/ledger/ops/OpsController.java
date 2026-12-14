package com.paymentsledger.ledger.ops;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;
import com.paymentsledger.ledger.tenant.ApiKeyAuthFilter;

// Usage metering and the read views behind the ops console.
//   GET /v1/usage                          a tenant's own usage (tenant API key)
//   GET /admin/usage                       every tenant's usage
//   GET /admin/tenants/{id}/accounts       wallets and system accounts with balances
//   GET /admin/transactions?tenantId=&beforeId=&limit=   newest transactions with their entries
@RestController
public class OpsController {

    private static final int MAX_PAGE = 200;

    private final OpsRepository ops;

    public OpsController(OpsRepository ops) {
        this.ops = ops;
    }

    @GetMapping("/v1/usage")
    public Usage myUsage(@RequestAttribute(ApiKeyAuthFilter.TENANT_ID) long tenantId) {
        RequestLog.current().operation("GET_USAGE");
        return ops.usage(tenantId).orElseThrow();
    }

    @GetMapping("/admin/usage")
    public List<Usage> usage() {
        RequestLog.current().operation("ADMIN_USAGE");
        return ops.usage();
    }

    @GetMapping("/admin/tenants/{tenantId}/accounts")
    public List<AccountView> accounts(@PathVariable long tenantId) {
        RequestLog.current().operation("ADMIN_ACCOUNTS").put(RequestLog.TENANT_ID, tenantId);
        if (ops.usage(tenantId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "Tenant " + tenantId + " was not found");
        }
        return ops.accounts(tenantId);
    }

    @GetMapping("/admin/transactions")
    public List<TransactionView> transactions(@RequestParam(required = false) Long tenantId,
                                              @RequestParam(required = false) Long beforeId,
                                              @RequestParam(defaultValue = "50") int limit) {
        RequestLog.current().operation("ADMIN_TRANSACTIONS");
        return ops.transactions(tenantId, beforeId, Math.max(1, Math.min(limit, MAX_PAGE)));
    }
}

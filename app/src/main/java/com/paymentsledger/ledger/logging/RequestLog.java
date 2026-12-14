package com.paymentsledger.ledger.logging;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;

// Facts about one HTTP request, collected while it runs and written out as ONE JSON log line
// when it ends (see RequestLogFilter). Filters and controllers add what they know; fields that
// were never set are left out of the line. Field names follow Elastic Common Schema where ECS
// has a name for the thing (tenant.*, http.*), and use "ledger.*" for our own domain fields.
public final class RequestLog {

    public static final String TENANT_ID = "tenant.id";
    public static final String TENANT_SLUG = "tenant.slug";
    public static final String OPERATION = "ledger.operation";
    public static final String FROM_ACCOUNT = "ledger.from_account";
    public static final String TO_ACCOUNT = "ledger.to_account";
    public static final String WALLET_ID = "ledger.wallet_id";
    public static final String AMOUNT = "ledger.amount_paise";
    public static final String FEE = "ledger.fee_paise";
    public static final String TRANSACTION_ID = "ledger.transaction_id";
    public static final String IDEMPOTENCY_KEY = "ledger.idempotency_key";
    public static final String REPLAYED = "ledger.replayed";
    public static final String RESULT = "ledger.result";

    private static final String ATTRIBUTE = RequestLog.class.getName();

    private final Map<String, Object> fields = new LinkedHashMap<>();

    static RequestLog start(HttpServletRequest request) {
        RequestLog log = new RequestLog();
        request.setAttribute(ATTRIBUTE, log);
        return log;
    }

    // The log of this request. If there is none (e.g. a test calls a service directly), a
    // throwaway instance is returned, so callers never need a null check.
    public static RequestLog of(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof RequestLog log ? log : new RequestLog();
    }

    // The log of the request this thread is serving (inside Spring MVC: controllers, advice).
    public static RequestLog current() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? of(servlet.getRequest()) : new RequestLog();
    }

    public RequestLog tenant(long tenantId, String slug) {
        return put(TENANT_ID, tenantId).put(TENANT_SLUG, slug);
    }

    public RequestLog operation(String operation) {
        return put(OPERATION, operation);
    }

    public RequestLog accounts(Long fromAccount, Long toAccount) {
        return put(FROM_ACCOUNT, fromAccount).put(TO_ACCOUNT, toAccount);
    }

    public RequestLog walletId(Long walletId) {
        return put(WALLET_ID, walletId);
    }

    public RequestLog amount(Long amountPaise) {
        return put(AMOUNT, amountPaise);
    }

    public RequestLog idempotencyKey(String key) {
        return put(IDEMPOTENCY_KEY, key);
    }

    // The money movement that was written (or found again, when replayed is true).
    public RequestLog transaction(long transactionId, long feePaise, boolean replayed) {
        return put(TRANSACTION_ID, transactionId).put(FEE, feePaise).put(REPLAYED, replayed);
    }

    // "OK", or the error code from the Problem response, e.g. "INSUFFICIENT_FUNDS".
    public RequestLog result(String result) {
        return put(RESULT, result);
    }

    public RequestLog put(String field, Object value) {
        if (value != null) {
            fields.put(field, value);
        }
        return this;
    }

    public Object get(String field) {
        return fields.get(field);
    }

    Map<String, Object> fields() {
        return Collections.unmodifiableMap(fields);
    }
}

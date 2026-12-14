package com.paymentsledger.ledger.logging;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Writes ONE JSON log line per request when the response is done: who called (tenant), what they
// asked for (operation, accounts, amount, idempotency key), what happened (status, result, replayed,
// rate limited), how long it took, and, on every line, the app version (ECS service.version =
// git commit, the same value the ledger stores in transactions.app_version).
// Runs outside ApiKeyAuthFilter, so rejected requests (401) are logged too.
@Component
@Order(RequestLogFilter.ORDER)
public class RequestLogFilter extends OncePerRequestFilter {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;
    public static final String LOGGER_NAME = "ledger.request";
    static final String REQUEST_ID_HEADER = "X-Request-Id";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    // Kubernetes probes call /actuator/health every few seconds on every pod; logging them would
    // bury the requests we care about.
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long started = System.nanoTime();
        RequestLog requestLog = RequestLog.start(request);
        String requestId = requestId(request);
        response.setHeader(REQUEST_ID_HEADER, requestId);

        int status = 500; // what the client gets if an exception escapes the chain
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            write(request, requestId, status, System.nanoTime() - started, requestLog);
        }
    }

    private static void write(HttpServletRequest request, String requestId, int status, long durationNanos,
                              RequestLog requestLog) {
        if (requestLog.get(RequestLog.RESULT) == null) {
            requestLog.result(status < 400 ? "OK" : status >= 500 ? "INTERNAL_ERROR" : "HTTP_" + status);
        }
        String path = request.getRequestURI();

        LoggingEventBuilder line = status >= 500 ? log.atError() : log.atInfo();
        line.addKeyValue("http.request.id", requestId)
                .addKeyValue("http.request.method", request.getMethod())
                .addKeyValue("url.path", path)
                .addKeyValue("http.response.status_code", status)
                .addKeyValue("event.duration", durationNanos)
                .addKeyValue("ledger.rate_limited", status == 429);
        for (Map.Entry<String, Object> field : requestLog.fields().entrySet()) {
            line.addKeyValue(field.getKey(), field.getValue());
        }
        line.log(summary(request.getMethod(), path, status, durationNanos, requestLog));
    }

    // The human-readable "message" of the line, e.g.
    // "POST /v1/transfers 201 OK TRANSFER tenant=quickmart amount=20000 fee=100 replayed=false 12ms"
    static String summary(String method, String path, int status, long durationNanos, RequestLog requestLog) {
        StringBuilder text = new StringBuilder()
                .append(method).append(' ').append(path).append(' ').append(status)
                .append(' ').append(requestLog.get(RequestLog.RESULT));
        appendIfSet(text, "", requestLog.get(RequestLog.OPERATION));
        appendIfSet(text, "tenant=", requestLog.get(RequestLog.TENANT_SLUG));
        appendIfSet(text, "amount=", requestLog.get(RequestLog.AMOUNT));
        appendIfSet(text, "fee=", requestLog.get(RequestLog.FEE));
        appendIfSet(text, "replayed=", requestLog.get(RequestLog.REPLAYED));
        return text.append(' ').append(durationNanos / 1_000_000).append("ms").toString();
    }

    private static void appendIfSet(StringBuilder text, String label, Object value) {
        if (value != null) {
            text.append(' ').append(label).append(value);
        }
    }

    // Reuse the caller's request id (so one id can follow a request across services) if it looks
    // sane; otherwise make a new one. The id is echoed back in the X-Request-Id response header.
    private static String requestId(HttpServletRequest request) {
        String given = request.getHeader(REQUEST_ID_HEADER);
        if (given != null && given.matches("[A-Za-z0-9._-]{1,64}")) {
            return given;
        }
        return UUID.randomUUID().toString();
    }
}

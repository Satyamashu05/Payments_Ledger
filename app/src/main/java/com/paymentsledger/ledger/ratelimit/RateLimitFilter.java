package com.paymentsledger.ledger.ratelimit;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;
import com.paymentsledger.ledger.tenant.ApiKeyAuthFilter;
import com.paymentsledger.ledger.tenant.Tenant;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Per-tenant rate limit on the tenant API. Runs right after ApiKeyAuthFilter (it needs to know
// the tenant) and before any database work, so a tenant over its limit costs us one Redis call.
// Each tenant has its own bucket: RideNow going over its limit never slows QuickMart down.
//
// If Redis is unreachable the request is let through (fail open) and a warning is logged at most
// every 10 seconds: a broken rate limiter should not take the payments API down with it.
@Component
@Order(ApiKeyAuthFilter.ORDER + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);
    private static final long WARN_EVERY_MILLIS = 10_000;

    private final RateLimiter limiter;
    private final HandlerExceptionResolver errorResponses;
    private final AtomicLong lastWarning = new AtomicLong();

    public RateLimitFilter(RateLimiter limiter,
                           @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errorResponses) {
        this.limiter = limiter;
        this.errorResponses = errorResponses;
    }

    // Only requests authenticated with a tenant key are limited (not the console, health or admin).
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !(request.getAttribute(ApiKeyAuthFilter.TENANT) instanceof Tenant);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Tenant tenant = (Tenant) request.getAttribute(ApiKeyAuthFilter.TENANT);

        RateLimiter.Decision decision;
        try {
            decision = limiter.tryAcquire(tenant.id(), tenant.rateLimitRps(), tenant.rateLimitBurst());
        } catch (RuntimeException e) {
            RequestLog.of(request).put("ledger.rate_limit_skipped", true);
            warnAtMostEvery10s(e);
            chain.doFilter(request, response);
            return;
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(tenant.rateLimitRps()));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        if (!decision.allowed()) {
            long retryAfterSeconds = Math.max(1, (decision.retryAfterMillis() + 999) / 1000);
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
            ApiException error = new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Tenant '" + tenant.slug() + "' is over its limit of " + tenant.rateLimitRps()
                            + " requests/second (burst " + tenant.rateLimitBurst() + "); retry after "
                            + retryAfterSeconds + " s");
            if (errorResponses.resolveException(request, response, null, error) == null) {
                response.sendError(HttpStatus.TOO_MANY_REQUESTS.value());
            }
            return;
        }
        chain.doFilter(request, response);
    }

    private void warnAtMostEvery10s(RuntimeException e) {
        long now = System.currentTimeMillis();
        long last = lastWarning.get();
        if (now - last >= WARN_EVERY_MILLIS && lastWarning.compareAndSet(last, now)) {
            log.warn("Rate limiter unavailable, letting requests through without a limit: {}", e.toString());
        }
    }
}

package com.paymentsledger.ledger.tenant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// Authentication for every route. Deny by default: a request needs a valid tenant API key
// ("Authorization: Bearer <key>") unless its path is on the short public list below.
// On success the tenant is put on the request ("tenantId", "tenant") for the controllers.
// /admin/** is different: it needs the operator's ADMIN_TOKEN, and tenant keys never work there.
@Component
@Order(ApiKeyAuthFilter.ORDER)
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;
    public static final String TENANT_ID = "tenantId";
    public static final String TENANT = "tenant";

    // Open without a key: the console page and its files, the version shown in its footer,
    // and the health endpoint that the Kubernetes probes call.
    private static final Set<String> PUBLIC_PATHS = Set.of("/", "/index.html", "/favicon.ico", "/version");
    private static final List<String> PUBLIC_PREFIXES = List.of("/actuator/health", "/assets/");

    static final int MIN_ADMIN_TOKEN_LENGTH = 16;

    private final TenantService tenants;
    private final HandlerExceptionResolver errorResponses;
    private final byte[] adminTokenHash; // null when ADMIN_TOKEN is not set: the admin API is then closed

    public ApiKeyAuthFilter(TenantService tenants,
                            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errorResponses,
                            @Value("${app.admin-token:}") String adminToken) {
        if (!adminToken.isBlank() && adminToken.length() < MIN_ADMIN_TOKEN_LENGTH) {
            throw new IllegalStateException("ADMIN_TOKEN must be at least " + MIN_ADMIN_TOKEN_LENGTH + " characters");
        }
        this.tenants = tenants;
        this.errorResponses = errorResponses;
        this.adminTokenHash = adminToken.isBlank() ? null : sha256(adminToken);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = pathOf(request);
        if (isPublic(path)) {
            chain.doFilter(request, response);
            return;
        }

        String key = bearerToken(request);
        if (isAdmin(path)) {
            if (adminTokenHash == null) {
                reject(request, response, "The admin API is turned off: set ADMIN_TOKEN to turn it on");
            } else if (key == null || !MessageDigest.isEqual(adminTokenHash, sha256(key))) {
                reject(request, response, "A valid admin token is required");
            } else {
                chain.doFilter(request, response);
            }
            return;
        }

        Optional<Tenant> tenant = tenants.authenticate(key);
        if (tenant.isEmpty()) {
            reject(request, response, key == null
                    ? "Send your API key in the header 'Authorization: Bearer <key>'"
                    : "The API key is not valid or has been revoked");
            return;
        }

        request.setAttribute(TENANT_ID, tenant.get().id());
        request.setAttribute(TENANT, tenant.get());
        RequestLog.of(request).tenant(tenant.get().id(), tenant.get().slug());
        chain.doFilter(request, response);
    }

    // 401 with the same application/problem+json body as every other error: the exception is
    // handed to Spring MVC's resolver, so ApiExceptionHandler formats it.
    private void reject(HttpServletRequest request, HttpServletResponse response, String detail) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"payments-ledger\"");
        ApiException error = new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", detail);
        if (errorResponses.resolveException(request, response, null, error) == null) {
            response.sendError(HttpStatus.UNAUTHORIZED.value(), detail);
        }
    }

    static boolean isAdmin(String path) {
        return path.equals("/admin") || path.startsWith("/admin/");
    }

    // Both sides are hashed before the constant-time comparison, so neither the token's content
    // nor its length can be learned from how long the check takes.
    private static byte[] sha256(String text) {
        return ApiKeys.hash(text).getBytes(StandardCharsets.US_ASCII);
    }

    static boolean isPublic(String path) {
        return PUBLIC_PATHS.contains(path) || PUBLIC_PREFIXES.stream().anyMatch(path::startsWith);
    }

    // The path as the servlet container resolved it: decoded and normalised ("/a/../b" -> "/b"),
    // which is also what Spring MVC uses to pick a controller. Falls back to the raw URI.
    static String pathOf(HttpServletRequest request) {
        String path = request.getServletPath() + Objects.toString(request.getPathInfo(), "");
        return path.isEmpty() ? request.getRequestURI().substring(request.getContextPath().length()) : path;
    }

    // The token from "Authorization: Bearer <token>" (the scheme name is case-insensitive), or null.
    static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || header.length() < 8 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7).strip();
        return token.isEmpty() ? null : token;
    }
}

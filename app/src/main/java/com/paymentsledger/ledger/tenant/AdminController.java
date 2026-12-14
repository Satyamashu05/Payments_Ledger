package com.paymentsledger.ledger.tenant;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.logging.RequestLog;

// Operator API for onboarding businesses and managing their keys. ApiKeyAuthFilter only lets
// requests with the ADMIN_TOKEN reach this controller.
@RestController
@RequestMapping("/admin/tenants")
public class AdminController {

    // A newly issued key. "key" is the only time the plaintext is ever returned.
    public record IssuedKeyResponse(long id, long tenantId, String prefix, String key, OffsetDateTime createdAt) {

        static IssuedKeyResponse of(TenantService.IssuedKey issued) {
            ApiKeyInfo info = issued.info();
            return new IssuedKeyResponse(info.id(), info.tenantId(), info.prefix(), issued.key(), info.createdAt());
        }
    }

    public record CreatedTenantResponse(Tenant tenant, IssuedKeyResponse apiKey) {
    }

    private final TenantService tenants;

    public AdminController(TenantService tenants) {
        this.tenants = tenants;
    }

    @GetMapping
    public List<Tenant> list() {
        RequestLog.current().operation("ADMIN_LIST_TENANTS");
        return tenants.list();
    }

    @PostMapping
    public ResponseEntity<CreatedTenantResponse> create(@RequestBody NewTenantRequest request) {
        RequestLog log = RequestLog.current().operation("ADMIN_CREATE_TENANT");
        TenantService.CreatedTenant created = tenants.create(request);
        log.tenant(created.tenant().id(), created.tenant().slug());
        return secret(new CreatedTenantResponse(created.tenant(), IssuedKeyResponse.of(created.apiKey())));
    }

    @GetMapping("/{tenantId}/api-keys")
    public List<ApiKeyInfo> keys(@PathVariable long tenantId) {
        RequestLog.current().operation("ADMIN_LIST_KEYS").put(RequestLog.TENANT_ID, tenantId);
        return tenants.keys(tenantId);
    }

    @PostMapping("/{tenantId}/api-keys")
    public ResponseEntity<IssuedKeyResponse> issueKey(@PathVariable long tenantId) {
        RequestLog.current().operation("ADMIN_ISSUE_KEY").put(RequestLog.TENANT_ID, tenantId);
        return secret(IssuedKeyResponse.of(tenants.issueKey(tenantId)));
    }

    @DeleteMapping("/{tenantId}/api-keys/{keyId}")
    public ResponseEntity<Void> revokeKey(@PathVariable long tenantId, @PathVariable long keyId) {
        RequestLog.current().operation("ADMIN_REVOKE_KEY").put(RequestLog.TENANT_ID, tenantId);
        tenants.revokeKey(tenantId, keyId);
        return ResponseEntity.noContent().build();
    }

    // 201 with "Cache-Control: no-store", so no browser or proxy keeps a copy of the key.
    private static <T> ResponseEntity<T> secret(T body) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(body);
    }
}

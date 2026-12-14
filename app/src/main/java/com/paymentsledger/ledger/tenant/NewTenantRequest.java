package com.paymentsledger.ledger.tenant;

// Body of POST /admin/tenants. feeBps and the rate limit fields are optional (defaults apply).
public record NewTenantRequest(String slug, String name, Integer feeBps, Integer rateLimitRps,
                               Integer rateLimitBurst) {
}

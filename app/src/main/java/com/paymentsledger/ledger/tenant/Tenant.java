package com.paymentsledger.ledger.tenant;

import java.time.OffsetDateTime;

// A business that uses the API, e.g. QuickMart. feeBps is the fee on each transfer in basis points
// (50 = 0.5%); the rate limit fields are used by the per-tenant rate limiter.
public record Tenant(long id, String slug, String name, int feeBps, int rateLimitRps, int rateLimitBurst,
                     OffsetDateTime createdAt) {
}

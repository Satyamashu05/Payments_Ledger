package com.paymentsledger.ledger.tenant;

import java.time.OffsetDateTime;

// What we can safely say about a stored API key: never the key, never its hash.
public record ApiKeyInfo(long id, long tenantId, String prefix, OffsetDateTime createdAt, OffsetDateTime revokedAt) {
}

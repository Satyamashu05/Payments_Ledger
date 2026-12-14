package com.paymentsledger.ledger.ops;

// Usage metering for one tenant: what it moved through the ledger and what it paid in fees,
// all time and in the last 24 hours. Computed from the ledger itself, so it can never disagree
// with the books (no separate counters to drift).
public record Usage(long tenantId, String slug, String name,
                    long transfers, long transferVolumePaise, long feesPaise,
                    long topUps, long topUpVolumePaise,
                    long transfersLast24h, long transferVolumeLast24hPaise, long feesLast24hPaise) {
}

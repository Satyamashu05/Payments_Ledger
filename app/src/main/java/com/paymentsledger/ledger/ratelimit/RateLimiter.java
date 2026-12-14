package com.paymentsledger.ledger.ratelimit;

import java.util.List;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

// Per-tenant token bucket kept in Redis, shared by every API pod. Kept in Redis rather than in
// each pod's memory because the HPA runs 2 to 5 pods: per-pod buckets would let a tenant send
// up to 5x its limit, and the limit would change whenever the HPA scaled.
@Component
public class RateLimiter {

    // allowed: may this request go ahead; retryAfterMillis: when the next token is due;
    // remaining: whole tokens left in the bucket.
    public record Decision(boolean allowed, long retryAfterMillis, long remaining) {
    }

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TOKEN_BUCKET =
            RedisScript.of(new ClassPathResource("ratelimit/token-bucket.lua"), List.class);

    private final StringRedisTemplate redis;

    public RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    // Takes one token from the tenant's bucket if there is one. Throws if Redis cannot be reached.
    public Decision tryAcquire(long tenantId, int ratePerSecond, int burst) {
        List<?> result = redis.execute(TOKEN_BUCKET, List.of("ratelimit:tenant:" + tenantId),
                String.valueOf(ratePerSecond), String.valueOf(burst));
        if (result == null || result.size() != 3) {
            throw new IllegalStateException("Unexpected reply from the rate limit script: " + result);
        }
        return new Decision(number(result.get(0)) == 1, number(result.get(1)), number(result.get(2)));
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }
}

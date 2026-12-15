package com.paymentsledger.ledger.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.tenant.ApiKeyAuthFilter;
import com.paymentsledger.ledger.tenant.NewTenantRequest;
import com.paymentsledger.ledger.tenant.Tenant;
import com.paymentsledger.ledger.tenant.TenantService;

// The per-tenant token bucket against a real Redis (Testcontainers), through real HTTP requests.
//
// The app's Redis timeouts are tight on purpose (250 ms: if Redis is slow, fail open fast). A cold
// test JVM on a slow machine can need longer than that just to open its first connection, and a
// timeout here would make the limiter fail open and these tests fail for the wrong reason. So the
// tests give Redis more time; what they check (the bucket's behaviour) does not depend on it.
@SpringBootTest(properties = {
        "spring.data.redis.timeout=5s",
        "spring.data.redis.connect-timeout=5s"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RateLimitIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    TenantService tenants;

    @Autowired
    RateLimiter limiter;

    @Test
    void aTenantOverItsLimitGets429WithRetryAfterWhileAnotherTenantIsUnaffected() throws Exception {
        String ridenow = newTenantKey(1, 3);   // 1 request/s, burst of 3
        String quickmart = newTenantKey(50, 100);

        for (int i = 0; i < 3; i++) {
            call(ridenow).andExpect(status().isNotFound()); // allowed (the wallet just doesn't exist)
        }
        call(ridenow)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(header().string("X-RateLimit-Limit", "1"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        for (int i = 0; i < 10; i++) {
            call(quickmart).andExpect(status().isNotFound()); // never limited by RideNow's traffic
        }
    }

    @Test
    void theBucketRefillsOverTime() throws Exception {
        // Warm up with another tenant first: on a cold JVM the very first request can take most of
        // a second, long enough for the bucket below to refill between its first two calls.
        call(newTenantKey(50, 100)).andExpect(status().isNotFound());

        String key = newTenantKey(1, 1); // 1 request/s, burst of 1
        call(key).andExpect(status().isNotFound());
        call(key).andExpect(status().isTooManyRequests());

        // A little over a second refills one token at 1/s. The bucket runs on Redis's wall clock,
        // which a VM (e.g. WSL under load) can step back by a second while it syncs, so instead of
        // one exact moment, check that a token does come back within a few seconds.
        Thread.sleep(1_200);
        int status = call(key).andReturn().getResponse().getStatus();
        for (int tries = 0; status == 429 && tries < 8; tries++) {
            Thread.sleep(500);
            status = call(key).andReturn().getResponse().getStatus();
        }
        assertThat(status).as("a request after the bucket refilled").isEqualTo(404);
    }

    @Test
    void parallelRequestsNeverTakeMoreThanTheBucketHolds() throws Exception {
        long tenantId = 900_000_000L + (long) (Math.random() * 1_000_000); // a fresh bucket
        limiter.tryAcquire(tenantId + 1, 1, 5); // warm up: open the Redis connection, load the script

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                results.add(pool.submit(() -> {
                    gate.await();
                    return limiter.tryAcquire(tenantId, 1, 5).allowed();
                }));
            }
            long started = System.nanoTime();
            gate.countDown();
            int allowed = 0;
            for (Future<Boolean> result : results) {
                allowed += result.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            // The bucket refills at 1 token/s, so on a slow machine a call that lands a second
            // after the start may correctly get a refilled token. A non-atomic bucket would let
            // far more through (up to all 50), which this still catches.
            long refilled = (System.nanoTime() - started) / 1_000_000_000L;
            assertThat(allowed).as("requests let through from a bucket of 5 (+%d refilled)", refilled)
                    .isBetween(5, 5 + (int) refilled);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void whenRedisIsDownRequestsAreLetThrough() throws Exception {
        RateLimiter broken = new RateLimiter(null) {
            @Override
            public Decision tryAcquire(long tenantId, int ratePerSecond, int burst) {
                throw new IllegalStateException("Redis is down");
            }
        };
        RateLimitFilter filter = new RateLimitFilter(broken, null);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/wallets/1");
        request.setAttribute(ApiKeyAuthFilter.TENANT, new Tenant(1, "quickmart", "QuickMart", 50, 1, 1, null));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("the request went on to the API").isNotNull();
    }

    // ---------- helpers ----------

    private String newTenantKey(int rps, int burst) {
        String slug = "rl-" + UUID.randomUUID().toString().substring(0, 8);
        return tenants.create(new NewTenantRequest(slug, slug, null, rps, burst)).apiKey().key();
    }

    private ResultActions call(String key) throws Exception {
        return mvc.perform(get("/v1/wallets/999999999").header("Authorization", "Bearer " + key));
    }
}

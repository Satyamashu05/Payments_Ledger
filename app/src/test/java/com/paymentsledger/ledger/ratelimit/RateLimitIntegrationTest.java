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
@SpringBootTest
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
        String key = newTenantKey(2, 1); // 2 requests/s, burst of 1
        call(key).andExpect(status().isNotFound());
        call(key).andExpect(status().isTooManyRequests());

        Thread.sleep(600); // half a second refills one token at 2/s

        call(key).andExpect(status().isNotFound());
    }

    @Test
    void parallelRequestsNeverTakeMoreThanTheBucketHolds() throws Exception {
        long tenantId = 900_000_000L + (long) (Math.random() * 1_000_000); // a fresh bucket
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
            gate.countDown();
            int allowed = 0;
            for (Future<Boolean> result : results) {
                allowed += result.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(allowed).as("requests let through from a bucket of 5").isEqualTo(5);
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

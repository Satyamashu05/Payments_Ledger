package com.paymentsledger.ledger.money;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.wallet.WalletRepository;

// Concurrency tests: many requests at the same moment must still leave a correct ledger.
// Every task waits at a starting gate, then all are released together to make them collide.
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerConcurrencyTest {

    private static final int THREADS = 8;

    @Autowired
    LedgerService ledger;

    @Autowired
    WalletRepository wallets;

    @Autowired
    JdbcClient jdbc;

    @Test
    void fiftyParallelRandomTransfersKeepTheLedgerBalanced() throws Exception {
        long tenant = newTenant();
        List<Long> walletIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long wallet = wallets.insert(tenant, "w" + i).orElseThrow().id();
            ledger.topUp(tenant, "seed-" + i, new TopUpRequest(wallet, 100_000L));
            walletIds.add(wallet);
        }

        Random random = new Random(42);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            long from = walletIds.get(random.nextInt(walletIds.size()));
            long to = walletIds.get(random.nextInt(walletIds.size()));
            while (to == from) {
                to = walletIds.get(random.nextInt(walletIds.size()));
            }
            long amount = 1 + random.nextInt(60_000);
            String key = "transfer-" + i;
            long finalTo = to;
            tasks.add(() -> {
                try {
                    ledger.transfer(tenant, key, new TransferRequest(from, finalTo, amount));
                    succeeded.incrementAndGet();
                } catch (ApiException e) {
                    assertThat(e.getCode()).isEqualTo("INSUFFICIENT_FUNDS"); // the only acceptable refusal
                    refused.incrementAndGet();
                }
                return null;
            });
        }

        runAllAtOnce(tasks); // fails if any task threw something unexpected (deadlock, constraint error...)

        assertThat(succeeded.get() + refused.get()).isEqualTo(50);
        assertThat(succeeded.get()).isPositive();
        assertThat(count("SELECT count(*) FROM transactions WHERE tenant_id = :t", tenant))
                .isEqualTo(5 + succeeded.get());
        assertThat(count("SELECT count(*) FROM accounts WHERE tenant_id = :t AND kind = 'WALLET' AND balance_paise < 0", tenant))
                .as("wallets with a negative balance").isZero();
        assertLedgerIsBalanced(tenant);
    }

    @Test
    void parallelTransfersFromOneWalletNeverOverspend() throws Exception {
        long tenant = newTenant();
        long riya = wallets.insert(tenant, "riya").orElseThrow().id();
        long aman = wallets.insert(tenant, "aman").orElseThrow().id();
        ledger.topUp(tenant, "seed", new TopUpRequest(riya, 100_500L)); // enough for exactly 10 × (₹100 + ₹0.50 fee)

        AtomicInteger succeeded = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String key = "spend-" + i;
            tasks.add(() -> {
                try {
                    ledger.transfer(tenant, key, new TransferRequest(riya, aman, 10_000L));
                    succeeded.incrementAndGet();
                } catch (ApiException e) {
                    assertThat(e.getCode()).isEqualTo("INSUFFICIENT_FUNDS");
                }
                return null;
            });
        }

        runAllAtOnce(tasks);

        assertThat(succeeded.get()).isEqualTo(10);
        assertThat(balance(riya)).isZero();
        assertThat(balance(aman)).isEqualTo(100_000);
        assertLedgerIsBalanced(tenant);
    }

    @Test
    void theSameRequestSentTenTimesAtOnceMovesMoneyOnce() throws Exception {
        long tenant = newTenant();
        long riya = wallets.insert(tenant, "riya").orElseThrow().id();
        long aman = wallets.insert(tenant, "aman").orElseThrow().id();
        ledger.topUp(tenant, "seed", new TopUpRequest(riya, 50_000L));

        Map<Long, Boolean> transactionIds = new ConcurrentHashMap<>();
        AtomicInteger fresh = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> {
                LedgerService.Result result = ledger.transfer(tenant, "retry-me", new TransferRequest(riya, aman, 20_000L));
                transactionIds.put(result.transaction().id(), true);
                if (!result.replayed()) {
                    fresh.incrementAndGet();
                }
                return null;
            });
        }

        runAllAtOnce(tasks);

        assertThat(fresh.get()).as("requests that actually moved money").isEqualTo(1);
        assertThat(transactionIds).as("distinct transactions returned").hasSize(1);
        assertThat(balance(riya)).isEqualTo(50_000 - 20_100);
        assertThat(balance(aman)).isEqualTo(20_000);
        assertLedgerIsBalanced(tenant);
    }

    // ---------- helpers ----------

    private void runAllAtOnce(List<Callable<Void>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (Callable<Void> task : tasks) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    return task.call();
                }));
            }
            gate.countDown();
            for (Future<Void> future : futures) {
                future.get(60, TimeUnit.SECONDS); // rethrows any unexpected failure inside a task
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private long newTenant() {
        String slug = "c-" + UUID.randomUUID().toString().substring(0, 8);
        return jdbc.sql("INSERT INTO tenants (slug, name) VALUES (:slug, :slug) RETURNING id")
                .param("slug", slug).query(Long.class).single();
    }

    private long balance(long accountId) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id")
                .param("id", accountId).query(Long.class).single();
    }

    private long count(String sql, long tenant) {
        return jdbc.sql(sql).param("t", tenant).query(Long.class).single();
    }

    private void assertLedgerIsBalanced(long tenant) {
        assertThat(count("""
                SELECT count(*) FROM (
                    SELECT transaction_id FROM entries WHERE tenant_id = :t
                    GROUP BY transaction_id HAVING sum(amount_paise) <> 0) x
                """, tenant)).as("transactions whose entries do not sum to zero").isZero();
        assertThat(count("SELECT coalesce(sum(balance_paise), 0) FROM accounts WHERE tenant_id = :t", tenant))
                .as("sum of all balances").isZero();
        assertThat(count("""
                SELECT count(*) FROM accounts a
                WHERE a.tenant_id = :t
                  AND a.balance_paise <> (SELECT coalesce(sum(e.amount_paise), 0) FROM entries e WHERE e.account_id = a.id)
                """, tenant)).as("accounts whose balance differs from their entries").isZero();
    }
}

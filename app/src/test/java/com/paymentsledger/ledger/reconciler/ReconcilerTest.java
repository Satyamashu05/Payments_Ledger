package com.paymentsledger.ledger.reconciler;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.money.LedgerService;
import com.paymentsledger.ledger.money.TopUpRequest;
import com.paymentsledger.ledger.money.TransferRequest;
import com.paymentsledger.ledger.wallet.WalletRepository;

// The reconciler against a real Postgres. Each test breaks the books on purpose, the way a buggy
// release would, and checks the reconciler notices, blames the right version, and doesn't repeat itself.
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ReconcilerTest {

    @Autowired
    Reconciler reconciler;

    @Autowired
    ReconcilerRepository repository;

    @Autowired
    LedgerService ledger;

    @Autowired
    WalletRepository wallets;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Test
    void aHealthyLedgerHasNoViolations() {
        Books books = newBooks();
        ledger.transfer(books.tenant, "pay-1", new TransferRequest(books.riya, books.aman, 20_000L));

        reconciler.runOnce();

        assertThat(openFor(books.tenant)).isEmpty();
    }

    @Test
    void anExtraCreditEntryIsFoundAndBlamedOnTheVersionThatWroteIt() {
        Books books = newBooks();
        long tx = ledger.transfer(books.tenant, "pay-1", new TransferRequest(books.riya, books.aman, 20_000L))
                .transaction().id();

        // The planted double-credit bug: one more credit to the receiver, with its balance moved too.
        addEntry(books.tenant, tx, books.aman, 20_000);
        jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + 20000 WHERE id = :id").param("id", books.aman).update();

        Reconciler.Pass first = reconciler.runOnce();
        Reconciler.Pass second = reconciler.runOnce();

        List<Violation> open = openFor(books.tenant);
        assertThat(open).singleElement().satisfies(v -> {
            assertThat(v.kind()).isEqualTo("UNBALANCED_TRANSACTION");
            assertThat(v.transactionId()).isEqualTo(tx);
            assertThat(v.amountPaise()).isEqualTo(20_000);
            assertThat(v.appVersion()).isEqualTo("local"); // app.commit; the git commit in Kubernetes
        });
        assertThat(first.found()).isPositive();
        assertThat(second.found()).as("the same problem is not reported twice").isZero();
        assertThat(repository.find("local", true)).extracting(Violation::id).contains(open.get(0).id());
    }

    @Test
    void anEntryWithoutTheMatchingBalanceChangeIsAMismatch() {
        Books books = newBooks();
        long tx = ledger.transfer(books.tenant, "pay-1", new TransferRequest(books.riya, books.aman, 20_000L))
                .transaction().id();

        addEntry(books.tenant, tx, books.aman, 500); // balance not moved

        reconciler.runOnce();

        assertThat(openFor(books.tenant)).extracting(Violation::kind)
                .containsExactlyInAnyOrder("UNBALANCED_TRANSACTION", "BALANCE_MISMATCH");
        assertThat(openFor(books.tenant)).filteredOn(v -> v.kind().equals("BALANCE_MISMATCH"))
                .singleElement().satisfies(v -> {
                    assertThat(v.accountId()).isEqualTo(books.aman);
                    assertThat(v.amountPaise()).isEqualTo(-500);
                });
    }

    @Test
    void aNegativeWalletIsFoundEvenIfTheDatabaseConstraintWereGone() {
        Books books = newBooks();

        // The schema forbids negative wallets, so pretend a bad migration removed that rule.
        // Everything happens in one transaction that is rolled back, so the constraint comes back.
        transactions.executeWithoutResult(status -> {
            repository.lock(); // first, so a scheduled pass can't hold it while we lock the table
            jdbc.sql("ALTER TABLE accounts DROP CONSTRAINT accounts_no_negative_balance").update();
            jdbc.sql("UPDATE accounts SET balance_paise = -100 WHERE id = :id").param("id", books.aman).update();

            reconciler.runOnce();

            assertThat(openFor(books.tenant)).filteredOn(v -> v.kind().equals("NEGATIVE_BALANCE"))
                    .singleElement().satisfies(v -> assertThat(v.amountPaise()).isEqualTo(-100));
            status.setRollbackOnly();
        });
    }

    // ---------- helpers ----------

    private record Books(long tenant, long riya, long aman) {
    }

    private Books newBooks() {
        String slug = "r-" + UUID.randomUUID().toString().substring(0, 8);
        long tenant = jdbc.sql("INSERT INTO tenants (slug, name) VALUES (:slug, :slug) RETURNING id")
                .param("slug", slug).query(Long.class).single();
        long riya = wallets.insert(tenant, "riya").orElseThrow().id();
        long aman = wallets.insert(tenant, "aman").orElseThrow().id();
        ledger.topUp(tenant, "seed", new TopUpRequest(riya, 100_000L));
        return new Books(tenant, riya, aman);
    }

    private void addEntry(long tenant, long transactionId, long accountId, long amount) {
        jdbc.sql("""
                INSERT INTO entries (tenant_id, transaction_id, account_id, amount_paise)
                VALUES (:t, :tx, :a, :amount)
                """).param("t", tenant).param("tx", transactionId).param("a", accountId).param("amount", amount).update();
    }

    private List<Violation> openFor(long tenant) {
        return repository.find(null, true).stream().filter(v -> v.tenantId() == tenant).toList();
    }
}

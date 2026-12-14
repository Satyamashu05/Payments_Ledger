package com.paymentsledger.ledger.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.tenant.NewTenantRequest;
import com.paymentsledger.ledger.tenant.TenantService;

// Integration tests: real HTTP requests into the app, backed by a real Postgres (Testcontainers).
// Each test makes its own tenant (with its own API key), so tests never see each other's data.
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LedgerApiIntegrationTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TenantService tenants;

    private final Map<Long, String> apiKeys = new HashMap<>();

    @Test
    void topUpWritesBalancedEntriesAndRaisesTheBalance() throws Exception {
        long tenant = newTenant();
        long wallet = newWallet(tenant, "riya");

        topUp(tenant, wallet, 50_000, "k1")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.kind").value("TOPUP"))
                .andExpect(jsonPath("$.entries.length()").value(2));

        assertThat(balance(wallet)).isEqualTo(50_000);
        assertThat(systemBalance(tenant, "SETTLEMENT")).isEqualTo(-50_000);
        assertLedgerIsBalanced(tenant);
    }

    @Test
    void transferMovesMoneyAndChargesTheFee() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");
        long aman = newWallet(tenant, "aman");
        topUp(tenant, riya, 50_000, "t1").andExpect(status().isCreated());

        transfer(tenant, riya, aman, 20_000, "x1")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.feePaise").value(100))
                .andExpect(jsonPath("$.entries.length()").value(3));

        assertThat(balance(riya)).isEqualTo(50_000 - 20_100);
        assertThat(balance(aman)).isEqualTo(20_000);
        assertThat(systemBalance(tenant, "FEE")).isEqualTo(100);
        assertLedgerIsBalanced(tenant);
    }

    @Test
    void insufficientFundsIsRefusedAndWritesNothing() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");
        long aman = newWallet(tenant, "aman");
        topUp(tenant, riya, 10_000, "t1").andExpect(status().isCreated());

        transfer(tenant, riya, aman, 10_000, "x1") // needs 10,050 with the fee
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));

        assertThat(balance(riya)).isEqualTo(10_000);
        assertThat(balance(aman)).isZero();
        assertThat(transactionCount(tenant)).isEqualTo(1); // only the top-up
    }

    @Test
    void sameWalletIsRefused() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");

        transfer(tenant, riya, riya, 100, "x1")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("SAME_WALLET"));
    }

    @Test
    void repeatingARequestWithTheSameKeyMovesMoneyOnce() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");
        long aman = newWallet(tenant, "aman");
        topUp(tenant, riya, 50_000, "t1").andExpect(status().isCreated());

        String first = transfer(tenant, riya, aman, 20_000, "pay-1")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andReturn().getResponse().getContentAsString();
        String second = transfer(tenant, riya, aman, 20_000, "pay-1")
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(second, "$.id")).isEqualTo(JsonPath.read(first, "$.id"));
        assertThat(balance(riya)).isEqualTo(50_000 - 20_100); // charged once, not twice
        assertThat(balance(aman)).isEqualTo(20_000);
        assertThat(transactionCount(tenant)).isEqualTo(2);    // top-up + one transfer
    }

    @Test
    void reusingAKeyForADifferentRequestIsRefused() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");
        long aman = newWallet(tenant, "aman");
        topUp(tenant, riya, 50_000, "t1").andExpect(status().isCreated());
        transfer(tenant, riya, aman, 20_000, "pay-1").andExpect(status().isCreated());

        transfer(tenant, riya, aman, 99, "pay-1")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        assertThat(balance(aman)).isEqualTo(20_000);
    }

    @Test
    void aTenantCannotSeeOrMoveAnotherTenantsWallet() throws Exception {
        long quickmart = newTenant();
        long ridenow = newTenant();
        long riya = newWallet(quickmart, "riya");

        mvc.perform(get("/v1/wallets/" + riya).header("Authorization", bearer(ridenow)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("WALLET_NOT_FOUND"));
        topUp(ridenow, riya, 100, "t1").andExpect(status().isNotFound());
        assertThat(balance(riya)).isZero();
    }

    @Test
    void missingIdempotencyKeyIsRefused() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");

        mvc.perform(post("/v1/topups").header("Authorization", bearer(tenant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"walletId\":" + riya + ",\"amountPaise\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void ledgerHistoryCannotBeEdited() throws Exception {
        long tenant = newTenant();
        long riya = newWallet(tenant, "riya");
        topUp(tenant, riya, 100, "t1").andExpect(status().isCreated());

        assertThatThrownBy(() -> jdbc.sql("UPDATE entries SET amount_paise = 999 WHERE tenant_id = :t")
                .param("t", tenant).update())
                .hasMessageContaining("append-only");
    }

    // ---------- helpers ----------

    private long newTenant() {
        String slug = "t-" + UUID.randomUUID().toString().substring(0, 8);
        TenantService.CreatedTenant created = tenants.create(new NewTenantRequest(slug, slug, null, null, null));
        apiKeys.put(created.tenant().id(), created.apiKey().key());
        return created.tenant().id();
    }

    private String bearer(long tenant) {
        return "Bearer " + apiKeys.get(tenant);
    }

    private long newWallet(long tenant, String externalRef) throws Exception {
        String body = mvc.perform(post("/v1/wallets").header("Authorization", bearer(tenant))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + externalRef + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions topUp(long tenant, long wallet, long amount, String key) throws Exception {
        return mvc.perform(post("/v1/topups").header("Authorization", bearer(tenant)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"walletId\":" + wallet + ",\"amountPaise\":" + amount + "}"));
    }

    private ResultActions transfer(long tenant, long from, long to, long amount, String key) throws Exception {
        return mvc.perform(post("/v1/transfers").header("Authorization", bearer(tenant)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fromWalletId\":" + from + ",\"toWalletId\":" + to + ",\"amountPaise\":" + amount + "}"));
    }

    private long balance(long accountId) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id")
                .param("id", accountId).query(Long.class).single();
    }

    private long systemBalance(long tenant, String kind) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE tenant_id = :t AND kind = :kind")
                .param("t", tenant).param("kind", kind).query(Long.class).single();
    }

    private long transactionCount(long tenant) {
        return jdbc.sql("SELECT count(*) FROM transactions WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single();
    }

    // The ledger rules: every transaction sums to zero, all balances sum to zero,
    // and every balance equals the sum of that account's entries.
    private void assertLedgerIsBalanced(long tenant) {
        long unbalanced = jdbc.sql("""
                SELECT count(*) FROM (
                    SELECT transaction_id FROM entries WHERE tenant_id = :t
                    GROUP BY transaction_id HAVING sum(amount_paise) <> 0) x
                """).param("t", tenant).query(Long.class).single();
        long total = jdbc.sql("SELECT coalesce(sum(balance_paise), 0) FROM accounts WHERE tenant_id = :t")
                .param("t", tenant).query(Long.class).single();
        long drifted = jdbc.sql("""
                SELECT count(*) FROM accounts a
                WHERE a.tenant_id = :t
                  AND a.balance_paise <> (SELECT coalesce(sum(e.amount_paise), 0) FROM entries e WHERE e.account_id = a.id)
                """).param("t", tenant).query(Long.class).single();
        assertThat(unbalanced).as("transactions whose entries do not sum to zero").isZero();
        assertThat(total).as("sum of all balances").isZero();
        assertThat(drifted).as("accounts whose balance differs from their entries").isZero();
    }
}

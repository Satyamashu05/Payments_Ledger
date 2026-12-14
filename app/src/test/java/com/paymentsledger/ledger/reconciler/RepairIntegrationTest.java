package com.paymentsledger.ledger.reconciler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import com.paymentsledger.ledger.TestcontainersConfiguration;
import com.paymentsledger.ledger.tenant.NewTenantRequest;
import com.paymentsledger.ledger.tenant.TenantService;

// Demo steps 6 and 7 end to end: a bad release double-credits a wallet, the reconciler reports it
// for that version, the operator posts a correction, and the violation goes away.
// Same configuration as AdminApiIntegrationTest, so the Spring context (and Postgres) is shared.
@SpringBootTest(properties = "app.admin-token=" + RepairIntegrationTest.ADMIN_TOKEN)
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RepairIntegrationTest {

    static final String ADMIN_TOKEN = "test-admin-token-not-a-secret";

    @Autowired
    MockMvc mvc;

    @Autowired
    TenantService tenants;

    @Autowired
    Reconciler reconciler;

    @Autowired
    JdbcClient jdbc;

    private long tenant;
    private String key;
    private long riya;
    private long aman;

    @BeforeEach
    void setUp() throws Exception {
        String slug = "fix-" + UUID.randomUUID().toString().substring(0, 8);
        TenantService.CreatedTenant created = tenants.create(new NewTenantRequest(slug, slug, null, null, null));
        tenant = created.tenant().id();
        key = created.apiKey().key();
        riya = createWallet("riya");
        aman = createWallet("aman");
        money("/v1/topups", "{\"walletId\":" + riya + ",\"amountPaise\":100000}", "seed").andExpect(status().isCreated());
    }

    @Test
    void aDoubleCreditIsReportedForItsVersionThenRepairedByACorrection() throws Exception {
        long tx = transfer(20_000);
        doubleCredit(tx, aman, 20_000);

        reconciler.runOnce();
        admin(get("/admin/violations").param("version", "local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("local"))
                .andExpect(jsonPath("$.violations[?(@.transactionId == " + tx + ")].kind").value("UNBALANCED_TRANSACTION"));

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON)
                        .content(correction(tx, aman, -20_000)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.kind").value("ADJUSTMENT"))
                .andExpect(jsonPath("$.entries[0].amountPaise").value(-20_000));
        reconciler.runOnce();

        assertThat(openViolationsFor(tx)).isZero();
        assertThat(balance(aman)).isEqualTo(20_000); // the extra ₹200 is gone again
        admin(get("/admin/violations").param("version", "local").param("status", "all"))
                .andExpect(jsonPath("$.violations[?(@.transactionId == " + tx + ")].resolvedAt").isNotEmpty());
    }

    @Test
    void withoutAnAccountTheSettlementAccountAbsorbsTheLoss() throws Exception {
        long tx = transfer(10_000);
        doubleCredit(tx, aman, 10_000);
        long settlementBefore = settlementBalance();

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"transactionId\":" + tx + ",\"amountPaise\":-10000}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.entries[0].accountKind").value("SETTLEMENT"));
        reconciler.runOnce();

        assertThat(openViolationsFor(tx)).isZero();
        assertThat(balance(aman)).isEqualTo(20_000);              // the customer keeps what they were shown
        assertThat(settlementBalance()).isEqualTo(settlementBefore - 10_000);
    }

    @Test
    void aWholeVersionCanBeRepairedInOneCall() throws Exception {
        long first = transfer(3_000);
        long second = transfer(4_000);
        doubleCredit(first, aman, 30);
        doubleCredit(second, riya, 40);
        reconciler.runOnce();

        admin(post("/admin/corrections/version/local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value("local"))
                .andExpect(jsonPath("$.corrected").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));
        reconciler.runOnce();

        assertThat(openViolationsFor(first)).isZero();
        assertThat(openViolationsFor(second)).isZero();
        admin(post("/admin/corrections/version/local"))   // again: nothing left to do for these two
                .andExpect(status().isOk());
        assertThat(openViolationsFor(first) + openViolationsFor(second)).isZero();
    }

    @Test
    void sendingTheSameCorrectionAgainIsAReplay() throws Exception {
        long tx = transfer(5_000);
        doubleCredit(tx, aman, 5_000);
        String body = correction(tx, aman, -5_000);

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"));

        assertThat(balance(aman)).isEqualTo(5_000);
    }

    @Test
    void aCorrectionMustOffsetExactlyWhatIsWrong() throws Exception {
        long tx = transfer(5_000);
        doubleCredit(tx, aman, 5_000);

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON).content(correction(tx, aman, -4_000)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("CORRECTION_DOES_NOT_BALANCE"));
    }

    @Test
    void aHealthyTransactionHasNothingToCorrect() throws Exception {
        long tx = transfer(5_000);

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON).content(correction(tx, aman, -1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOTHING_TO_CORRECT"));
    }

    @Test
    void unknownTransactionsAndOtherTenantsAccountsAreRefused() throws Exception {
        long tx = transfer(5_000);
        doubleCredit(tx, aman, 5_000);
        long someoneElsesAccount = jdbc.sql("""
                INSERT INTO accounts (tenant_id, kind, external_ref)
                VALUES ((SELECT id FROM tenants WHERE id <> :t LIMIT 1), 'WALLET', :ref) RETURNING id
                """).param("t", tenant).param("ref", UUID.randomUUID().toString()).query(Long.class).single();

        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON).content(correction(999_999_999, aman, -5_000)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRANSACTION_NOT_FOUND"));
        admin(post("/admin/corrections").contentType(MediaType.APPLICATION_JSON)
                        .content(correction(tx, someoneElsesAccount, -5_000)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_FOUND"));
    }

    @Test
    void violationsAndCorrectionsAreOperatorOnly() throws Exception {
        mvc.perform(get("/admin/violations").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
        mvc.perform(post("/admin/corrections").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON).content(correction(1, 1, -1)))
                .andExpect(status().isUnauthorized());
    }

    // ---------- helpers ----------

    // What the planted bug does: one more credit entry on the transaction, with the balance moved.
    private void doubleCredit(long tx, long account, long amount) {
        jdbc.sql("INSERT INTO entries (tenant_id, transaction_id, account_id, amount_paise) VALUES (:t, :tx, :a, :amt)")
                .param("t", tenant).param("tx", tx).param("a", account).param("amt", amount).update();
        jdbc.sql("UPDATE accounts SET balance_paise = balance_paise + :amt WHERE id = :a")
                .param("amt", amount).param("a", account).update();
    }

    private long transfer(long amount) throws Exception {
        String body = money("/v1/transfers",
                "{\"fromWalletId\":" + riya + ",\"toWalletId\":" + aman + ",\"amountPaise\":" + amount + "}",
                UUID.randomUUID().toString())
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private static String correction(long tx, long account, long amount) {
        return "{\"transactionId\":" + tx + ",\"accountId\":" + account + ",\"amountPaise\":" + amount
                + ",\"reason\":\"double credit by a bad release\"}";
    }

    private ResultActions money(String path, String json, String idempotencyKey) throws Exception {
        return mvc.perform(post(path).header("Authorization", "Bearer " + key).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private long createWallet(String externalRef) throws Exception {
        String body = mvc.perform(post("/v1/wallets").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"externalRef\":\"" + externalRef + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.id")).longValue();
    }

    private ResultActions admin(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("Authorization", "Bearer " + ADMIN_TOKEN));
    }

    private long openViolationsFor(long tx) {
        return jdbc.sql("SELECT count(*) FROM violations WHERE transaction_id = :tx AND resolved_at IS NULL")
                .param("tx", tx).query(Long.class).single();
    }

    private long settlementBalance() {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE tenant_id = :t AND kind = 'SETTLEMENT'")
                .param("t", tenant).query(Long.class).single();
    }

    private long balance(long account) {
        return jdbc.sql("SELECT balance_paise FROM accounts WHERE id = :id").param("id", account).query(Long.class).single();
    }
}

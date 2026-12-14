package com.paymentsledger.ledger.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.paymentsledger.ledger.TestcontainersConfiguration;

// Demo tenant set-up against a real Postgres (Testcontainers).
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DemoTenantSeederTest {

    private static final String QUICKMART_KEY = ApiKeys.generate();
    private static final String RIDENOW_KEY = ApiKeys.generate();

    @Autowired
    TenantService tenants;

    @Autowired
    JdbcClient jdbc;

    @Test
    void createsQuickMartAndRideNowWithTheirLimitsAndKeys() {
        DemoTenantSeeder seeder = new DemoTenantSeeder(tenants, QUICKMART_KEY, RIDENOW_KEY);

        seeder.run(null);
        seeder.run(null); // a second start-up (or a second replica) changes nothing

        Tenant quickmart = tenants.authenticate(QUICKMART_KEY).orElseThrow();
        Tenant ridenow = tenants.authenticate(RIDENOW_KEY).orElseThrow();
        assertThat(quickmart.slug()).isEqualTo("quickmart");
        assertThat(quickmart.feeBps()).isEqualTo(50);
        assertThat(ridenow.slug()).isEqualTo("ridenow");
        assertThat(ridenow.rateLimitRps()).isLessThan(quickmart.rateLimitRps());
        assertThat(tenants.keys(quickmart.id())).hasSize(1);
        assertThat(tenants.keys(ridenow.id())).hasSize(1);
    }

    @Test
    void doesNothingWhenNoKeysAreConfigured() {
        long before = tenantCount();

        new DemoTenantSeeder(tenants, "", null).run(null);

        assertThat(tenantCount()).isEqualTo(before);
    }

    private long tenantCount() {
        return jdbc.sql("SELECT count(*) FROM tenants").query(Long.class).single();
    }
}

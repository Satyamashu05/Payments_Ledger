package com.paymentsledger.ledger.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

// Sets up the two made-up demo businesses at start-up, if their API keys are configured:
//   QuickMart (grocery app): 0.50% fee, 50 requests/s, burst 100
//   RideNow   (ride app):    0.25% fee,  5 requests/s, burst 10  (low on purpose, so the
//                            rate-limit demo can push RideNow over its limit while QuickMart is fine)
// The keys come from the environment (a Kubernetes Secret, or docker-compose for local runs), so
// no real key is ever committed. Safe on every start-up and from every replica: an existing tenant
// is left as it is, and a key that is already registered is not added twice.
@Component
public class DemoTenantSeeder implements ApplicationRunner {

    record DemoTenant(String slug, String name, int feeBps, int rateLimitRps, int rateLimitBurst) {
    }

    static final DemoTenant QUICKMART = new DemoTenant("quickmart", "QuickMart", 50, 50, 100);
    static final DemoTenant RIDENOW = new DemoTenant("ridenow", "RideNow", 25, 5, 10);

    private static final Logger log = LoggerFactory.getLogger(DemoTenantSeeder.class);

    private final TenantService tenants;
    private final String quickmartKey;
    private final String ridenowKey;

    public DemoTenantSeeder(TenantService tenants,
                            @Value("${app.demo.quickmart-api-key:}") String quickmartKey,
                            @Value("${app.demo.ridenow-api-key:}") String ridenowKey) {
        this.tenants = tenants;
        this.quickmartKey = quickmartKey;
        this.ridenowKey = ridenowKey;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed(QUICKMART, quickmartKey);
        seed(RIDENOW, ridenowKey);
    }

    private void seed(DemoTenant demo, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        Tenant tenant = tenants.ensureTenantWithKey(demo.slug(), demo.name(), demo.feeBps(), demo.rateLimitRps(),
                demo.rateLimitBurst(), key.strip());
        log.info("Demo tenant {} (id {}) accepts API key {}...", tenant.slug(), tenant.id(), ApiKeys.prefix(key.strip()));
    }
}

// k6 traffic for the Payments Ledger, run inside the cluster as a Kubernetes Job (scripts/traffic.sh).
//
// SCENARIO=gate       60 s of normal mixed traffic from QuickMart and RideNow (transfers of up to
//                     ₹2,000, top-ups, ~10% client retries). Used by the Jenkins release gate: at
//                     the end it asks the reconciler how many open violations the version under test
//                     (EXPECTED_VERSION) has written, and prints GATE_OPEN_VIOLATIONS=<n>.
// SCENARIO=hpa        Ramps a dedicated "loadtest" tenant (high rate limit) up to ~250 requests/s so
//                     the API's CPU climbs and the HPA scales out.
// SCENARIO=ratelimit  RideNow at 4x its 5 requests/s limit next to QuickMart well under its own:
//                     RideNow gets 429s, QuickMart must not get a single one.
//
// Keys come from Vault (the Job's vault-agent init container), never from this file.

import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.BASE_URL || 'http://ledger-api.ledger.svc';
const SCENARIO = __ENV.SCENARIO || 'gate';
const DURATION = __ENV.DURATION || '60s';
const RUN = __ENV.RUN_ID || `${Date.now()}`;
const KEYS = {
  quickmart: __ENV.QUICKMART_API_KEY,
  ridenow: __ENV.RIDENOW_API_KEY,
};
const ADMIN = __ENV.ADMIN_TOKEN;

const transfersOk = new Counter('ledger_transfers_ok');
const replays = new Counter('ledger_replays');
const rateLimited = new Counter('ledger_rate_limited');

// Refusals the API is designed to give are not failures (insufficient funds, rate limited, ...).
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 299 }, 404, 409, 422, 429));

const scenarios = {
  gate: {
    quickmart: { executor: 'constant-arrival-rate', rate: 15, timeUnit: '1s', duration: DURATION,
                 preAllocatedVUs: 20, maxVUs: 60, exec: 'moveMoney', env: { TENANT: 'quickmart' } },
    ridenow:   { executor: 'constant-arrival-rate', rate: 3, timeUnit: '1s', duration: DURATION,
                 preAllocatedVUs: 5, maxVUs: 20, exec: 'moveMoney', env: { TENANT: 'ridenow' } },
  },
  hpa: {
    load: { executor: 'ramping-arrival-rate', startRate: 20, timeUnit: '1s', preAllocatedVUs: 100, maxVUs: 400,
            stages: [{ target: 250, duration: '90s' }, { target: 250, duration: DURATION }, { target: 0, duration: '20s' }],
            exec: 'moveMoney', env: { TENANT: 'loadtest' } },
  },
  ratelimit: {
    ridenow:   { executor: 'constant-arrival-rate', rate: 20, timeUnit: '1s', duration: DURATION,
                 preAllocatedVUs: 20, maxVUs: 60, exec: 'moveMoney', env: { TENANT: 'ridenow' } },
    quickmart: { executor: 'constant-arrival-rate', rate: 20, timeUnit: '1s', duration: DURATION,
                 preAllocatedVUs: 20, maxVUs: 60, exec: 'moveMoney', env: { TENANT: 'quickmart' } },
  },
};

export const options = {
  scenarios: scenarios[SCENARIO],
  setupTimeout: '120s',
  teardownTimeout: '60s',
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // Server errors or timeouts: the release is broken even if the books are fine.
    http_req_failed: ['rate<0.05'],
    ...(SCENARIO === 'ratelimit' ? {
      'checks{tenant:quickmart}': ['rate==1'],  // QuickMart is never limited by RideNow's traffic
      'ledger_rate_limited{tenant:ridenow}': ['count>0'],
    } : {}),
  },
};

function headers(key, idempotencyKey) {
  const h = { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' };
  if (idempotencyKey) h['Idempotency-Key'] = idempotencyKey;
  return { headers: h };
}

function adminHeaders() {
  return { headers: { Authorization: `Bearer ${ADMIN}`, 'Content-Type': 'application/json' } };
}

// A tenant with a limit high enough that the HPA test measures CPU, not the rate limiter.
function loadTestKey() {
  const slug = 'loadtest';
  let res = http.post(`${BASE}/admin/tenants`, JSON.stringify({
    slug, name: 'Load test', feeBps: 50, rateLimitRps: 10000, rateLimitBurst: 10000 }), adminHeaders());
  if (res.status === 201) return res.json('apiKey.key');
  const tenant = http.get(`${BASE}/admin/tenants`, adminHeaders()).json().find((t) => t.slug === slug);
  res = http.post(`${BASE}/admin/tenants/${tenant.id}/api-keys`, null, adminHeaders());
  return res.json('key');
}

// Wallets with plenty of money for each tenant taking part in this scenario.
export function setup() {
  const version = http.get(`${BASE}/version`).json();
  console.log(`Scenario ${SCENARIO} against version ${version.commit} (run ${RUN})`);
  if (__ENV.EXPECTED_VERSION && version.commit !== __ENV.EXPECTED_VERSION) {
    throw new Error(`Expected version ${__ENV.EXPECTED_VERSION} but the API runs ${version.commit}`);
  }

  const tenants = SCENARIO === 'hpa' ? { loadtest: loadTestKey() } : KEYS;
  const books = {};
  for (const [tenant, key] of Object.entries(tenants)) {
    const wallets = [];
    for (let i = 0; i < 6; i++) {
      const w = http.post(`${BASE}/v1/wallets`, JSON.stringify({ externalRef: `k6-${RUN}-${i}` }), headers(key));
      check(w, { 'wallet created': (r) => r.status === 201 || r.status === 200 });
      const id = w.json('id');
      http.post(`${BASE}/v1/topups`, JSON.stringify({ walletId: id, amountPaise: 50000000 }),
                headers(key, `k6-${RUN}-seed-${i}`));
      wallets.push(id);
      if (tenant === 'ridenow') sleep(0.5);  // stay inside RideNow's own limit while setting up
    }
    books[tenant] = { key, wallets };
  }
  sleep(2);  // let rate limit buckets refill before the measured part starts
  return books;
}

let lastRequest = null;

// One iteration: usually a new transfer; about 1 in 10 repeats the previous request with the same
// Idempotency-Key, like a client retrying after a timeout.
export function moveMoney(books) {
  const tenant = __ENV.TENANT;
  const { key, wallets } = books[tenant];

  let body;
  let idempotencyKey;
  if (lastRequest && Math.random() < 0.1) {
    ({ body, idempotencyKey } = lastRequest);
  } else {
    const from = wallets[Math.floor(Math.random() * wallets.length)];
    let to = wallets[Math.floor(Math.random() * wallets.length)];
    if (to === from) to = wallets[(wallets.indexOf(from) + 1) % wallets.length];
    const amount = 100 + Math.floor(Math.random() * 200000);   // ₹1 to ₹2,001
    body = JSON.stringify({ fromWalletId: from, toWalletId: to, amountPaise: amount });
    idempotencyKey = `k6-${RUN}-${exec.vu.idInTest}-${exec.vu.iterationInScenario}`;
    lastRequest = { body, idempotencyKey };
  }

  const res = http.post(`${BASE}/v1/transfers`, body, Object.assign(headers(key, idempotencyKey), { tags: { tenant } }));
  if (res.status === 201) {
    transfersOk.add(1, { tenant });
    if (res.headers['Idempotent-Replayed'] === 'true') replays.add(1, { tenant });
  }
  if (res.status === 429) rateLimited.add(1, { tenant });
  check(res, { 'not rate limited': (r) => r.status !== 429 }, { tenant });
}

// Gate: after the traffic, ask the reconciler about the version under test. Two reconciler passes
// (5 s each) are allowed for it to catch up with the last writes.
export function teardown() {
  if (SCENARIO !== 'gate' || !__ENV.EXPECTED_VERSION) return;
  sleep(12);
  const res = http.get(`${BASE}/admin/violations?version=${encodeURIComponent(__ENV.EXPECTED_VERSION)}`, adminHeaders());
  const open = res.status === 200 ? res.json('open') : -1;
  console.log(`GATE_OPEN_VIOLATIONS=${open}`);
  if (open > 0) {
    for (const v of res.json('violations').slice(0, 5)) console.log(`  ${v.kind}: ${v.detail}`);
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  const val = (name, stat) => (m[name] && m[name].values[stat] !== undefined ? m[name].values[stat] : 0);
  const lines = [
    `SUMMARY scenario=${SCENARIO} duration=${DURATION}`,
    `SUMMARY requests=${val('http_reqs', 'count')} rate=${val('http_reqs', 'rate').toFixed(1)}/s`
      + ` failed=${(100 * val('http_req_failed', 'rate')).toFixed(2)}%`,
    `SUMMARY latency_ms p50=${val('http_req_duration', 'med').toFixed(1)} p95=${val('http_req_duration', 'p(95)').toFixed(1)}`
      + ` p99=${val('http_req_duration', 'p(99)').toFixed(1)} max=${val('http_req_duration', 'max').toFixed(1)}`,
    `SUMMARY transfers_ok=${val('ledger_transfers_ok', 'count')} replays=${val('ledger_replays', 'count')}`
      + ` rate_limited=${val('ledger_rate_limited', 'count')}`,
  ];
  for (const tenant of ['quickmart', 'ridenow', 'loadtest']) {
    const limited = m[`ledger_rate_limited{tenant:${tenant}}`];
    if (limited) lines.push(`SUMMARY ${tenant}_rate_limited=${limited.values.count}`);
  }
  const thresholdsFailed = Object.values(m).some((metric) => metric.thresholds
    && Object.values(metric.thresholds).some((t) => !t.ok));
  lines.push(`SUMMARY thresholds=${thresholdsFailed ? 'FAILED' : 'passed'}`);
  return { stdout: lines.join('\n') + '\n' };
}

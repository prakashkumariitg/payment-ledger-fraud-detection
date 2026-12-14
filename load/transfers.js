// k6 load test for the ledger: transfers at a fixed ARRIVAL rate (open model), measured after a warm-up.
//
//   k6 run -e RATE=100 load/transfers.js           # or via scripts/loadtest.py, which also reconciles the books
//
// Env: LEDGER_URL (http://127.0.0.1:8080), RATE (transfers/s, 50), DURATION (60s), WARMUP (20s), ACCOUNTS (4000),
// HOT (0: uniform payees; N: half of all transfers go to one of N hot payees), REPLAY (0.05), SUMMARY (path).
//
// Why an open model: with "N users, each waits for its reply", a slow server makes the test send LESS, so stalls
// hide themselves (coordinated omission). Here requests arrive on schedule; if k6 can't keep up it reports
// dropped_iterations, and the run is invalid.

import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = __ENV.LEDGER_URL || 'http://127.0.0.1:8080';
const RATE = Number(__ENV.RATE || 50);
const DURATION = __ENV.DURATION || '60s';
const WARMUP = __ENV.WARMUP || '20s';
const ACCOUNTS = Number(__ENV.ACCOUNTS || 4000);
const HOT = Number(__ENV.HOT || 0);
const REPLAY = Number(__ENV.REPLAY || 0.05);
const FUNDING = 'acc_00000000000000000000000001';
const FUND_PAISE = 1_00_000_00;                       // ₹1,00,000 each: insufficient funds should be rare

// 201 and 422 (a correct "insufficient funds" answer) are expected outcomes, not failures.
const transferStatuses = http.expectedStatuses(201, 422);

export const options = {
  setupTimeout: '15m',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    warmup: {                                         // JIT, pools, caches: measured separately, then ignored
      executor: 'constant-arrival-rate', rate: Math.max(5, Math.round(RATE / 2)), timeUnit: '1s',
      duration: WARMUP, preAllocatedVUs: 20, maxVUs: 300, tags: { phase: 'warmup' },
    },
    load: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION, startTime: WARMUP,
      preAllocatedVUs: 50, maxVUs: 600, tags: { phase: 'load' },
    },
  },
  thresholds: {
    'http_req_duration{phase:load,name:transfer}': ['p(99)<500'],
    'http_req_failed{phase:load,name:transfer}': ['rate<0.01'],
    'dropped_iterations': ['count==0'],             // the target rate must really have been delivered
    'http_reqs{phase:load,name:transfer}': ['count>0'],   // (makes k6 keep this sub-metric: achieved rate)
  },
};

const created = new Counter('transfers_created');     // 201, a new transfer row
const replayed = new Counter('transfers_replayed');   // 201 with Idempotent-Replayed: true, no new row
const posted = new Counter('decision_posted');
const held = new Counter('decision_held');
const blocked = new Counter('decision_blocked');
const insufficient = new Counter('insufficient_funds');
const errors = new Counter('transfer_errors');
const funded = new Counter('accounts_funded');

function post(path, body, key, name, expected) {
  return http.post(`${BASE}${path}`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key },
    tags: { name }, responseCallback: expected,
  });
}

export function setup() {
  const ids = [];
  for (let i = 0; i < ACCOUNTS; i += 50) {           // accounts are independent: create 50 at a time
    const n = Math.min(50, ACCOUNTS - i);
    const reqs = [];
    for (let j = 0; j < n; j++) {
      reqs.push(['POST', `${BASE}/v1/accounts`, JSON.stringify({ owner_name: `Load ${i + j}`, currency: 'INR' }),
        { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() }, tags: { name: 'setup' } }]);
    }
    for (const r of http.batch(reqs)) {
      if (r.status !== 201) throw new Error(`account creation failed: ${r.status} ${r.body}`);
      ids.push(r.json('id'));
    }
  }
  for (let i = 0; i < ids.length; i += 25) {         // funding all comes from ONE account: its row lock serialises it
    const reqs = ids.slice(i, i + 25).map((id) => ['POST', `${BASE}/v1/transfers`,
      JSON.stringify({ source_account_id: FUNDING, destination_account_id: id, amount: FUND_PAISE, currency: 'INR',
        description: 'load funding' }),
      { headers: { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() }, tags: { name: 'setup' } }]);
    for (const r of http.batch(reqs)) {
      if (r.status !== 201) throw new Error(`funding failed: ${r.status} ${r.body}`);
      funded.add(1);
    }
  }
  return { ids, hot: ids.slice(0, HOT) };
}

let last = null;                                      // per VU: the previous request, to replay sometimes

export default function (data) {
  if (last && Math.random() < REPLAY) {               // a client retry: same key, same body
    const r = post('/v1/transfers', last.body, last.key, 'transfer', transferStatuses);
    if (r.status === 201 && r.headers['Idempotent-Replayed'] === 'true') replayed.add(1);
    else if (r.status !== 422) errors.add(1);
    check(r, { 'replay answered from the record': (x) => x.headers['Idempotent-Replayed'] === 'true' });
    return;
  }
  const ids = data.ids;
  const src = ids[Math.floor(Math.random() * ids.length)];
  let dst = HOT > 0 && Math.random() < 0.5
    ? data.hot[Math.floor(Math.random() * data.hot.length)]
    : ids[Math.floor(Math.random() * ids.length)];
  if (dst === src) dst = ids[(ids.indexOf(src) + 1) % ids.length];
  const body = { source_account_id: src, destination_account_id: dst, currency: 'INR',
    amount: 100 + Math.floor(Math.random() * 49_900), description: 'load' };   // ₹1 to ₹500
  const key = crypto.randomUUID();
  const r = post('/v1/transfers', body, key, 'transfer', transferStatuses);
  last = { key, body };
  if (r.status === 201) {
    created.add(1);
    const status = r.json('status');
    if (status === 'posted') posted.add(1);
    else if (status === 'held') held.add(1);
    else if (status === 'blocked') blocked.add(1);
  } else if (r.status === 422) {
    insufficient.add(1);
  } else {
    errors.add(1);
  }
  check(r, { 'transfer answered 201 or 422': (x) => x.status === 201 || x.status === 422 });
}

export function handleSummary(data) {
  const out = { stdout: textSummary(data) };
  if (__ENV.SUMMARY) out[__ENV.SUMMARY] = JSON.stringify(data, null, 1);
  return out;
}

function textSummary(data) {
  const m = data.metrics;
  const d = m['http_req_duration{phase:load,name:transfer}'];
  const v = (name) => (m[name] ? m[name].values.count : 0);
  const lines = [
    `load phase: ${RATE}/s for ${DURATION} (${ACCOUNTS} accounts, hot payees: ${HOT || 'none'})`,
    d ? `transfer latency ms: p50 ${d.values.med.toFixed(1)}  p95 ${d.values['p(95)'].toFixed(1)}  `
      + `p99 ${d.values['p(99)'].toFixed(1)}  max ${d.values.max.toFixed(1)}` : 'no load-phase data',
    `created ${v('transfers_created')} (posted ${v('decision_posted')}, held ${v('decision_held')}, blocked `
      + `${v('decision_blocked')}), replayed ${v('transfers_replayed')}, insufficient ${v('insufficient_funds')}, `
      + `errors ${v('transfer_errors')}, dropped iterations ${v('dropped_iterations')}`,
  ];
  return lines.join('\n') + '\n';
}

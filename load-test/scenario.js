// One step of the load test: a fixed number of new payments a second, whatever the server's speed.
// load-test/run.ps1 signs in once, writes /out/sessions.json and starts this script for each step.
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const sessions = JSON.parse(open('/out/sessions.json'));
const step = __ENV.STEP;
const base = 'http://edge:8080';

export const options = {
  scenarios: {
    payments: {
      executor: 'constant-arrival-rate',
      rate: Number(__ENV.RATE),
      timeUnit: '1s',
      duration: `${__ENV.SECONDS}s`,
      preAllocatedVUs: Number(__ENV.LIMIT), // also the maximum: an arrival that finds none free is dropped and counted
      gracefulStop: '90s',
    },
  },
  summaryTrendStats: ['count', 'min', 'med', 'p(95)', 'p(99)', 'max'],
};

const createTime = new Trend('create_ms', true);
const captureTime = new Trend('capture_ms', true);
const retries = new Counter('retries');
const unexpected = new Counter('unexpected');

export default function () {
  const n = exec.scenario.iterationInTest;
  if (n === 0) console.log(`started,${exec.scenario.startTime}`);
  // k6 only logs an exception and counts the iteration as done, so the runner would never hear of it.
  try { customer(sessions[n % sessions.length], `${step}-${n}`, n % 100); } catch (error) { problem(`the script failed: ${error}`); }
}

function customer(merchant, key, kind) {
  if (kind < 2) return payment(merchant, key, 888800, 'AUTHORIZED'); // the simulator times out twice, then approves
  if (kind < 7) return payment(merchant, key, 999900, 'DECLINED');
  if (kind < 8) return payment(merchant, key, 666600, 'FAILED');
  if (kind < 18) return repeatedKey(merchant, key);
  if (kind < 38) return competingRefunds(merchant, key);
  return payment(merchant, key, 2500, 'AUTHORIZED');
}

function payment(merchant, key, amount, expected) {
  const reply = send(merchant, '/v1/payments', key, body(merchant, amount), createTime);
  if (!accepted(reply, 'payment', merchant, key, amount)) return null;
  const id = reply.json('data.id');
  if (finalState(merchant, id) !== expected) return problem(`payment ${id} did not become ${expected}`);
  if (expected !== 'AUTHORIZED') return null;
  const capture = send(merchant, `/v1/payments/${id}/capture`, null, null, captureTime);
  if (capture.status !== 200 || capture.json('data.status') !== 'CAPTURED') return problem(`capture answered ${capture.status}`);
  record('capture', merchant, id, '', '', amount);
  return id;
}

// The same request three times at once and once more later, then the same key for another amount.
function repeatedKey(merchant, key) {
  const same = request(merchant, '/v1/payments', key, body(merchant, 3000));
  const replies = http.batch([same, same, same]).map((reply) => settle(reply, same));
  replies.push(send(merchant, '/v1/payments', key, body(merchant, 3000)));
  const created = replies.filter((reply) => reply.status === 201);
  if (created.length === 0 || replies.some((reply) => reply.status !== 201 && reply.status !== 409)) {
    return problem(`repeated key answered ${replies.map((reply) => reply.status)}`);
  }
  created.forEach((reply) => record('payment', merchant, reply.json('data.id'), '', key, 3000));
  const changed = send(merchant, '/v1/payments', key, body(merchant, 3001));
  if (changed.status !== 409) return problem(`a changed request answered ${changed.status}`);
  if (finalState(merchant, created[0].json('data.id')) !== 'AUTHORIZED') return problem('repeated payment was not authorized');
  return null;
}

// Five refunds of 400 compete for a captured 1,000, one of them sent twice. Exactly two fit.
function competingRefunds(merchant, key) {
  const id = payment(merchant, key, 1000, 'AUTHORIZED');
  if (!id) return null;
  const requests = [1, 2, 3, 4, 5, 1].map((n) => request(merchant, `/v1/payments/${id}/refunds`, `${key}-r${n}`,
    JSON.stringify({ amountCents: 400, reason: 'Load test' })));
  const refunds = {};
  http.batch(requests).map((reply, i) => settle(reply, requests[i])).forEach((reply, i) => {
    if (reply.status === 201) {
      refunds[reply.json('data.id')] = true;
      record('refund', merchant, id, reply.json('data.id'), `${key}-r${[1, 2, 3, 4, 5, 1][i]}`, 400);
    } else if (reply.status !== 400) problem(`a refund answered ${reply.status}`);
  });
  if (Object.keys(refunds).length !== 2) problem(`${Object.keys(refunds).length} refunds were accepted`);
  return null;
}

// Asks after 0.25 s, 0.5 s and then every second: a slow server must not get many more questions than a fast one.
function finalState(merchant, id) {
  const deadline = Date.now() + 90000;
  for (let wait = 0.25; Date.now() < deadline; wait = Math.min(1, wait * 2)) {
    sleep(wait);
    const reply = http.get(`${base}/v1/payments/${id}`, { headers: headers(merchant), tags: { name: 'status' } });
    if (reply.status === 200) {
      const status = reply.json('data.status');
      if (status !== 'CREATED' && status !== 'PROCESSING') return status;
    } else if (gone(reply)) retries.add(1);
    else { problem(`status answered ${reply.status}`); return null; }
  }
  return null;
}

function send(merchant, path, key, payload, time) {
  const call = request(merchant, path, key, payload);
  const reply = http.request(call.method, call.url, call.body, call.params);
  if (time && !gone(reply)) time.add(reply.timings.duration);
  return settle(reply, call);
}

// A lost connection or a missing backend says nothing about the payment. The same key makes the retry safe.
// Such a request has no response time, so a measured run fails if any request had to be repeated.
function settle(reply, call) {
  const deadline = Date.now() + 90000;
  while (gone(reply) && Date.now() < deadline) {
    retries.add(1);
    sleep(0.5);
    reply = http.request(call.method, call.url, call.body, call.params);
  }
  return reply;
}
function gone(reply) { return reply.status === 0 || (reply.status >= 502 && reply.status <= 504); }

function accepted(reply, kind, merchant, key, amount) {
  if (reply.status !== 201) { problem(`create answered ${reply.status}`); return false; }
  record(kind, merchant, reply.json('data.id'), '', key, amount);
  return true;
}
// What the server promised, kept apart from the server: verify.sql compares it with the database.
function record(kind, merchant, payment, refund, key, amount) {
  console.log(`accepted,${kind},${merchant.merchantId},${payment},${refund},${key},${amount}`);
}
function problem(text) { unexpected.add(1); console.log(`problem,${step},${text}`); return null; }

function body(merchant, amount) {
  return JSON.stringify({ amountCents: amount, currency: 'MYR', customerId: merchant.customerId });
}
function request(merchant, path, key, payload) {
  const extra = key ? { 'Idempotency-Key': key } : {};
  return { method: 'POST', url: base + path, body: payload,
    params: { headers: Object.assign(headers(merchant), extra), tags: { name: path.replace(/[0-9a-f-]{36}/, '{id}') } } };
}
function headers(merchant) {
  return { Cookie: merchant.cookie, 'X-CSRF-TOKEN': merchant.csrf, 'X-Merchant-Id': merchant.merchantId,
    'Content-Type': 'application/json' };
}

export function handleSummary(data) {
  const pick = (name) => (data.metrics[name] ? data.metrics[name].values : null);
  return { [`/out/${step}.json`]: JSON.stringify({
    step, rate: Number(__ENV.RATE), seconds: Number(__ENV.SECONDS), create: pick('create_ms'), capture: pick('capture_ms'),
    iterations: pick('iterations'), dropped: pick('dropped_iterations'), retries: pick('retries'), unexpected: pick('unexpected'),
  }, null, 2) };
}

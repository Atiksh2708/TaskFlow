// Submits SLEEP jobs through the HTTP API at a constant arrival rate.
//   k6 run -e RATE=250 -e WARMUP=15s -e DURATION=30s -e USER_ID=<uuid> benchmarks/api-load.js
// A constant arrival rate (not a fixed number of looping users) keeps the
// offered load steady even when responses slow down, so latency is not
// understated (avoids coordinated omission).
// The warm-up scenario runs first at the same rate (JIT, connection pools);
// only the `submit` scenario's requests are reported (tagged submetric).
import http from 'k6/http';
import { check } from 'k6';

const RATE = Number(__ENV.RATE || 250);
const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const USER_ID = __ENV.USER_ID;
const SLEEP_MS = Number(__ENV.SLEEP_MS || 0);
const WARMUP = __ENV.WARMUP || '15s';

const arrival = (startTime, duration) => ({
  executor: 'constant-arrival-rate',
  rate: RATE,
  timeUnit: '1s',
  startTime,
  duration,
  preAllocatedVUs: 100,
  maxVUs: 500,
});

export const options = {
  scenarios: {
    warmup: arrival('0s', WARMUP),
    submit: arrival(WARMUP, __ENV.DURATION || '30s'),
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
  // Thresholds that always pass, only so k6 reports the submit-only submetrics.
  thresholds: {
    'http_req_duration{scenario:submit}': ['max>=0'],
    'http_req_failed{scenario:submit}': ['rate>=0'],
    'http_reqs{scenario:submit}': ['count>=0'],
  },
};

export default function () {
  const body = JSON.stringify({
    userId: USER_ID,
    jobType: 'SLEEP',
    payload: { ms: SLEEP_MS },
    maxAttempts: 3,
    idempotencyKey: `k6-${__VU}-${__ITER}-${Date.now()}`,
  });
  const res = http.post(`${BASE_URL}/api/v1/jobs`, body, {
    headers: { 'Content-Type': 'application/json' },
  });
  check(res, { 'created (201)': (r) => r.status === 201 });
}

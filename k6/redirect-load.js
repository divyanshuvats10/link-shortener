// Load test for the redirect path (the hot path).
// Run:  k6 run k6/redirect-load.js
// Tune TARGET_RPS and watch p95/p99 in the summary.
import http from 'k6/http';
import { check } from 'k6';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const TARGET_RPS = Number(__ENV.TARGET_RPS || 2000);

export const options = {
  scenarios: {
    redirects: {
      executor: 'constant-arrival-rate',
      rate: TARGET_RPS,
      timeUnit: '1s',
      duration: __ENV.DURATION || '2m',
      preAllocatedVUs: 200,
      maxVUs: 1000,
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<50'],
  },
};

// Create a pool of links once, before the test starts.
// Uses separate API keys so creation isn't rate limited.
export function setup() {
  const codes = [];
  for (let i = 0; i < 200; i++) {
    const res = http.post(
      `${BASE}/api/links`,
      JSON.stringify({ url: `https://example.com/page/${i}` }),
      { headers: { 'Content-Type': 'application/json', 'X-API-Key': `setup-${i}` } },
    );
    codes.push(res.json('code'));
  }
  return { codes };
}

export default function (data) {
  const code = data.codes[Math.floor(Math.random() * data.codes.length)];
  const res = http.get(`${BASE}/${code}`, { redirects: 0 });
  check(res, { 'is 302': (r) => r.status === 302 });
}

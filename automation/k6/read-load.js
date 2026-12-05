// Smoke load against the read API and the agent health check.
// Run from the repository root so the summary lands in automation/k6/reports/.
// Thresholds are pass criteria for this local stack, not a production SLO.
// Expected 4xx cases belong in the functional suites: k6 counts them as failed requests.

import http from 'k6/http';
import { check, sleep } from 'k6';

const coreUrl = __ENV.SUPPORT_CORE_URL || 'http://127.0.0.1:8080';
const agentUrl = __ENV.AGENT_BASE_URL || 'http://127.0.0.1:8000';
const serviceKey = __ENV.SUPPORT_CORE_SERVICE_API_KEY || 'test-service-key';
const priya = '00000000-0000-4000-8000-000000000101';

const headers = {
  'X-Service-Key': serviceKey,
  'X-Customer-Id': priya,
};

export const options = {
  vus: 5,
  duration: '30s',
  thresholds: {
    http_req_failed: ['rate<0.01'],
    checks: ['rate==1'],
    http_req_duration: ['p(95)<500'],
    'http_req_duration{name:customer}': ['p(95)<500'],
  },
};

export function setup() {
  for (let i = 0; i < 15; i += 1) {
    http.get(`${coreUrl}/api/v1/me/customer`, { headers });
  }
}

export default function () {
  const health = http.get(`${coreUrl}/actuator/health`, { tags: { name: 'health' } });
  check(health, { 'support-core health is 200': (response) => response.status === 200 });

  const customer = http.get(`${coreUrl}/api/v1/me/customer`, {
    headers,
    tags: { name: 'customer' },
  });
  check(customer, {
    'customer is 200': (response) => response.status === 200,
    'customer is Priya': (response) => response.json('email') === 'priya.shah@example.com',
  });

  const orders = http.get(`${coreUrl}/api/v1/me/orders`, { headers, tags: { name: 'orders' } });
  check(orders, { 'orders is 200': (response) => response.status === 200 });

  const agent = http.get(`${agentUrl}/healthz`, { tags: { name: 'agent-health' } });
  check(agent, { 'agent health is 200': (response) => response.status === 200 });

  sleep(0.2);
}

export function handleSummary(data) {
  const duration = data.metrics.http_req_duration.values;
  const failed = data.metrics.http_req_failed.values;
  const customer = data.metrics['http_req_duration{name:customer}'];
  const lines = [
    `k6 http_reqs=${data.metrics.http_reqs.values.count}`,
    `k6 http_req_failed_rate=${failed.rate}`,
    `k6 http_req_duration_p95_ms=${duration['p(95)']}`,
    `k6 http_req_duration_avg_ms=${duration.avg}`,
  ];
  if (customer) {
    lines.push(`k6 customer_p95_ms=${customer.values['p(95)']}`);
  }
  return {
    'automation/k6/reports/summary.json': JSON.stringify(data, null, 2),
    stdout: `${lines.join('\n')}\n`,
  };
}

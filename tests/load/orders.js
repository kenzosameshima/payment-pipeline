// Places orders at a steady rate and measures how long the customer waits: for the answer, and for the confirmation.
// How to run it: README.md.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const ORDERS = __ENV.ORDERS_URL || 'http://order-service:8083';
const INVENTORY = __ENV.INVENTORY_URL || 'http://inventory-service:8082';
const RATE = Number(__ENV.RATE || 20);
const DURATION = __ENV.DURATION || '60s';
// Following an order costs requests of its own, so only some are followed.
const FOLLOW_ONE_IN = Number(__ENV.FOLLOW_ONE_IN || 10);
const GIVE_UP_AFTER_MS = 60000;
const SKUS = 20;

const toConfirmed = new Trend('order_time_to_confirmed', true);
const notConfirmed = new Counter('orders_not_confirmed');

export const options = {
  scenarios: {
    orders: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: Math.max(20, RATE * 4),
      maxVUs: Math.max(100, RATE * 20),
      gracefulStop: '70s',
    },
  },
  thresholds: {
    'http_req_failed': ['rate<0.01'],
    'http_req_duration{name:place}': ['p(95)<500'],
    'order_time_to_confirmed': ['p(95)<5000'],
    'orders_not_confirmed': ['count==0'],
    'dropped_iterations': ['count==0'],
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

const json = (token) => ({ Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' });

export function setup() {
  const put = (url, body) => {
    const answer = http.put(url, JSON.stringify(body), { headers: json(__ENV.OPERATOR_TOKEN), tags: { name: 'setup' } });
    if (answer.status !== 200) {
      exec.test.abort(`Could not prepare ${url}: ${answer.status} ${answer.body}`);
    }
  };
  for (let i = 0; i < SKUS; i++) {
    put(`${INVENTORY}/api/v1/stock/LOAD-${i}`, { available: 1000000 });
    put(`${ORDERS}/api/v1/prices/LOAD-${i}/USD`, { unitPrice: '10.25' });
  }
  return { run: Date.now() };
}

export default function (data) {
  const number = exec.scenario.iterationInTest;
  const placedAt = Date.now();
  const placed = http.post(`${ORDERS}/api/v1/orders`,
    JSON.stringify({ items: [{ sku: `LOAD-${number % SKUS}`, quantity: 1 }], amount: '10.25', currency: 'USD' }),
    {
      headers: Object.assign(json(__ENV.CUSTOMER_TOKEN), { 'Idempotency-Key': `load-${data.run}-${number}` }),
      tags: { name: 'place' },
    });
  if (!check(placed, { 'the order is accepted': (answer) => answer.status === 202 }) || number % FOLLOW_ONE_IN !== 0) {
    return;
  }

  const id = placed.json('id');
  while (Date.now() - placedAt < GIVE_UP_AFTER_MS) {
    const status = http.get(`${ORDERS}/api/v1/orders/${id}`, { headers: json(__ENV.CUSTOMER_TOKEN), tags: { name: 'follow' } }).json('status');
    if (status === 'CONFIRMED') {
      toConfirmed.add(Date.now() - placedAt);
      return;
    }
    if (['REJECTED', 'CANCELLED', 'NEEDS_ATTENTION'].includes(status)) {
      break;
    }
    sleep(0.2);
  }
  notConfirmed.add(1);
}

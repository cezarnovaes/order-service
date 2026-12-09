// 50 buyers, and 5 people just browsing, on the running demo: docker compose up, then
//   docker run --rm -i --network order-service_default -e HOT=true grafana/k6 run - < scripts/load-test.js
// HOT=true: every buyer wants the same product. HOT=false: they spread over 1,000 products.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Gauge } from 'k6/metrics';

const API = `${__ENV.API || 'http://app:8080'}/api/v1`;
const JSON_TYPE = { 'Content-Type': 'application/json' };
const STOCK = 1000000;

const placed = new Counter('orders_placed');
const sold = new Gauge('units_sold');

export const options = {
  scenarios: {
    buy: { executor: 'constant-vus', vus: 50, duration: '30s', exec: 'buy' },
    browse: { executor: 'constant-vus', vus: 5, duration: '30s', exec: 'browse' },
  },
  thresholds: {
    checks: ['rate==1'],
    'http_req_duration{scenario:buy}': ['p(95)<5000'], // k6 reports per scenario only where there is a threshold
    'http_req_duration{scenario:browse}': ['p(95)<5000'],
  },
};

function login(name) {
  const body = JSON.stringify({ email: `${name}@example.com`, password: 'demo1234' });
  return { ...JSON_TYPE, Authorization: `Bearer ${http.post(`${API}/auth/token`, body, { headers: JSON_TYPE }).json('accessToken')}` };
}

export function setup() {
  const admin = login('admin');
  const products = [];
  for (let i = 0; i < (__ENV.HOT === 'true' ? 1 : 1000); i++) {
    const body = JSON.stringify({ sku: `LOAD-${Date.now()}-${i}`, name: 'Load test', price: 10, stock: STOCK });
    products.push(http.post(`${API}/products`, body, { headers: admin }).json('id'));
  }
  return { products, customer: login('ana') };
}

export function buy({ products, customer }) {
  const productId = products[Math.floor(Math.random() * products.length)];
  const response = http.post(`${API}/orders`, JSON.stringify({ items: [{ productId, quantity: 1 }] }), {
    headers: { ...customer, 'Idempotency-Key': `${__VU}-${__ITER}-${Date.now()}` },
  });
  if (check(response, { 'order placed': r => r.status === 201 })) placed.add(1);
}

export function browse() {
  check(http.get(`${API}/products?q=lamp`), { 'catalog answered': r => r.status === 200 });
  sleep(0.5);
}

export function teardown({ products }) {
  sold.add(products.reduce((sum, id) => sum + STOCK - http.get(`${API}/products/${id}`).json('stock'), 0));
}

export function handleSummary({ metrics }) {
  const p95 = name => `${Math.round(metrics[`http_req_duration{scenario:${name}}`].values['p(95)'])} ms`;
  const orders = metrics.orders_placed.values.count;
  const units = metrics.units_sold.values.value;
  return {
    stdout: `Orders placed ${orders}, units sold ${units}: ${orders === units ? 'they match' : 'THEY DO NOT MATCH'}
Orders per second ${Math.round(orders / 30)}, p95 ${p95('buy')}
Browsing meanwhile, p95 ${p95('browse')}
Failed checks ${metrics.checks.values.fails}
`,
  };
}

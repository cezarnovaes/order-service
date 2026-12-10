// 50 customers, each with an account, buying and paying, and 5 people just browsing, on the running demo. docker compose up, then
//   docker run --rm -i --network order-service_default -e HOT=true grafana/k6 run - < scripts/load-test.js
// HOT=true: everybody wants the same product. HOT=false: they spread over 1,000 products.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { hmac } from 'k6/crypto';
import { Counter, Gauge } from 'k6/metrics';

const API = `${__ENV.API || 'http://app:8080'}/api/v1`;
const WEBHOOK_SECRET = 'demo-only-webhook-secret-do-not-use-in-production';
const JSON_TYPE = { 'Content-Type': 'application/json' };
const STOCK = 1000000;
const CUSTOMERS = 50;

const placed = new Counter('orders_placed');
const paid = new Counter('orders_paid');
const sold = new Gauge('units_sold');
const reported = new Gauge('units_reported');
const catchUp = new Gauge('report_catch_up_seconds');

export const options = {
  scenarios: {
    buy: { executor: 'constant-vus', vus: CUSTOMERS, duration: '30s', exec: 'buy' },
    browse: { executor: 'constant-vus', vus: 5, duration: '30s', exec: 'browse' },
  },
  teardownTimeout: '5m',
  thresholds: {
    checks: ['rate==1'],
    'http_req_duration{name:order}': ['p(95)<5000'], // k6 reports a name separately only if it has a threshold
    'http_req_duration{name:payment}': ['p(95)<5000'],
    'http_req_duration{name:browse}': ['p(95)<5000'],
  },
};

const credentials = name => JSON.stringify({ email: `${name}@example.com`, password: 'demo1234' });

function login(name) {
  const body = credentials(name);
  return { ...JSON_TYPE, Authorization: `Bearer ${http.post(`${API}/auth/token`, body, { headers: JSON_TYPE }).json('accessToken')}` };
}

const day = offset => new Date(Date.now() + offset * 86400000).toISOString().slice(0, 10);

function unitsInReport(admin, from) {
  const { days } = http.get(`${API}/reports/sales?from=${from}&to=${day(1)}`, { headers: admin }).json();
  return days.reduce((sum, d) => sum + d.units, 0);
}

export function setup() {
  const admin = login('admin');
  const products = http.batch(Array.from({ length: __ENV.HOT === 'true' ? 1 : 1000 }, (_, i) => ['POST', `${API}/products`,
    JSON.stringify({ sku: `LOAD-${Date.now()}-${i}`, name: 'Load test', price: 10, stock: STOCK }), { headers: admin },
  ])).map(response => response.json('id'));
  const run = Date.now();
  const customers = Array.from({ length: CUSTOMERS }, (_, i) => {
    http.post(`${API}/accounts`, credentials(`load-${run}-${i}`), { headers: JSON_TYPE });
    return login(`load-${run}-${i}`);
  });
  return { products, admin, customers, from: day(0), before: unitsInReport(admin, day(0)) };
}

export function buy({ products, customers }) {
  const customer = customers[__VU % CUSTOMERS];
  const productId = products[Math.floor(Math.random() * products.length)];
  const id = `${__VU}-${__ITER}-${Date.now()}`;
  const order = http.post(`${API}/orders`, JSON.stringify({ items: [{ productId, quantity: 1 }] }), {
    headers: { ...customer, 'Idempotency-Key': id }, tags: { name: 'order' },
  });
  if (!check(order, { 'order placed': r => r.status === 201 })) return;
  placed.add(1);

  const now = Math.floor(Date.now() / 1000);
  const charge = JSON.stringify({
    eventId: `evt-${id}`, gatewayReference: `ch-${id}`, orderId: order.json('id'), amount: 10, occurredAt: new Date().toISOString(),
  });
  const payment = http.post(`${API}/webhooks/payments`, charge, {
    headers: { ...JSON_TYPE, 'X-Signature': `t=${now},v1=${hmac('sha256', WEBHOOK_SECRET, `${now}.${charge}`, 'hex')}` },
    tags: { name: 'payment' },
  });
  if (check(payment, { 'payment applied': r => r.status === 200 && r.json('result') === 'APPLIED' })) paid.add(1);
}

export function browse() {
  check(http.get(`${API}/products?q=lamp`, { tags: { name: 'browse' } }), { 'catalog answered': r => r.status === 200 });
  sleep(0.5);
}

/** Every event has to travel through the outbox and Kafka into the report. How long after the last sale is that done? */
export function teardown({ products, admin, from, before }) {
  sold.add(products.reduce((sum, id) => sum + STOCK - http.get(`${API}/products/${id}`).json('stock'), 0));
  const start = Date.now();
  let units = unitsInReport(admin, from);
  let quiet = 0;
  let caughtUp = start;
  while (quiet < 10) { // done when nothing has changed for ten seconds
    sleep(1);
    const next = unitsInReport(admin, from);
    quiet = next === units ? quiet + 1 : 0;
    if (next !== units) caughtUp = Date.now();
    units = next;
  }
  reported.add(units - before);
  catchUp.add((caughtUp - start) / 1000);
}

export function handleSummary({ metrics }) {
  const value = (name, key = 'value') => metrics[name].values[key];
  const p95 = name => `${Math.round(value(`http_req_duration{name:${name}}`, 'p(95)'))} ms`;
  const orders = value('orders_placed', 'count');
  const payments = value('orders_paid', 'count');
  const agree = orders === value('units_sold') && payments === value('units_reported');
  return {
    stdout: `${agree ? 'Everything adds up' : 'IT DOES NOT ADD UP'}: ${orders} orders, ${value('units_sold')} units out of stock, ${payments} payments, ${value('units_reported')} units in the report
Per second: ${Math.round(orders / 30)} orders, each with its payment
p95: order ${p95('order')}, payment ${p95('payment')}, browsing ${p95('browse')}
The report caught up ${value('report_catch_up_seconds').toFixed(1)} s after the last sale
Failed checks: ${value('checks', 'fails')}
`,
  };
}

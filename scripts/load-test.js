// Load on the running demo: docker compose up, then
//   docker run --rm -i --network order-service_default -e HOT=true grafana/k6 run - < scripts/load-test.js
// HOT=true: every buyer wants the same product. HOT=false: they spread over 1,000 products.
import http from 'k6/http';
import { check } from 'k6';

const API = `${__ENV.API || 'http://app:8080'}/api/v1`;
const JSON_TYPE = { 'Content-Type': 'application/json' };

export const options = {
  vus: 50,
  duration: '30s',
  thresholds: { checks: ['rate==1'] },
};

function login(name) {
  const body = JSON.stringify({ email: `${name}@example.com`, password: 'demo1234' });
  return { ...JSON_TYPE, Authorization: `Bearer ${http.post(`${API}/auth/token`, body, { headers: JSON_TYPE }).json('accessToken')}` };
}

export function setup() {
  const admin = login('admin');
  const products = [];
  for (let i = 0; i < (__ENV.HOT === 'true' ? 1 : 1000); i++) {
    const body = JSON.stringify({ sku: `LOAD-${Date.now()}-${i}`, name: 'Load test', price: 10, stock: 1000000 });
    products.push(http.post(`${API}/products`, body, { headers: admin }).json('id'));
  }
  return { products, customer: login('ana') };
}

export default function ({ products, customer }) {
  const productId = products[Math.floor(Math.random() * products.length)];
  const response = http.post(`${API}/orders`, JSON.stringify({ items: [{ productId, quantity: 1 }] }), {
    headers: { ...customer, 'Idempotency-Key': `${__VU}-${__ITER}-${Date.now()}` },
    tags: { name: 'place order' },
  });
  check(response, { 'order placed': r => r.status === 201 });
}

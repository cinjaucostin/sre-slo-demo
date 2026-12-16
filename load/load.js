// Generator de trafic constant pentru orders.
// constant-arrival-rate trimite un număr fix de request-uri pe secundă,
// indiferent cât de lent răspunde serviciul (ca un trafic real).
import http from 'k6/http';

const BASE = __ENV.ORDERS_URL || 'http://localhost:18081';

const forever = {
  executor: 'constant-arrival-rate',
  timeUnit: '1s',
  duration: '720h',
  preAllocatedVUs: 20,
  maxVUs: 300,
};

export const options = {
  // k6 ține implicit adresa IP în cache 5 minute; după recrearea containerului
  // orders (make up) ar trimite trafic la adresa veche. 5s rezolvă asta.
  dns: { ttl: '5s' },
  scenarios: {
    // 15 citiri/s: GET /orders/{id}
    browse: { ...forever, rate: 15, exec: 'browse' },
    // 5 comenzi noi/s: POST /orders, care apelează payments
    checkout: { ...forever, rate: 5, exec: 'checkout' },
  },
};

export function browse() {
  const id = Math.floor(Math.random() * 1000) + 1;
  http.get(`${BASE}/orders/${id}`, { tags: { name: 'GET /orders/{id}' } });
}

export function checkout() {
  http.post(
    `${BASE}/orders`,
    JSON.stringify({ item: 'carte', amount: 42.5 }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'POST /orders' } },
  );
}

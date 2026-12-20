// Only for disposable, isolated fixtures. Every successful new order consumes one unit.
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { assess, checkFixture, classify } from './contract.mjs';

const BASE_URL = __ENV.BASE_URL;
const SKU_ID = Number(__ENV.SKU_ID);
const STOCK = Number(__ENV.STOCK);
const TENANT_ID = __ENV.TENANT_ID;

const PRICE = Number(__ENV.UNIT_PRICE);
const RUN_ID = __ENV.RUN_ID;
if (!BASE_URL || !/^https?:\/\/(?:[A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\])(?::[0-9]{1,5})?$/.test(BASE_URL) ||
    !TENANT_ID || TENANT_ID === 'global' || !/^[A-Za-z0-9_.-]{1,64}$/.test(TENANT_ID) ||
    !Number.isSafeInteger(STOCK) || STOCK < 2 || !Number.isSafeInteger(SKU_ID) || SKU_ID < 1 ||
    !Number.isFinite(PRICE) || PRICE < 0.01 || !Number.isSafeInteger(Math.round(PRICE * 100)) ||
    Number(PRICE.toFixed(2)) !== PRICE || !RUN_ID || !/^[A-Za-z0-9_-]{1,50}$/.test(RUN_ID)) {
  throw new Error('Provide isolated BASE_URL, TENANT_ID, fixture STOCK >= 2, SKU_ID, UNIT_PRICE and a fresh RUN_ID');
}
const latency = new Trend('checkout_latency_ms', true);
const created = new Counter('checkout_created');
const replayed = new Counter('checkout_replayed');
const soldOut = new Counter('checkout_soldout');
const invalid = new Counter('checkout_invalid');
const attempts = new Counter('checkout_attempts');
const fixture = new Counter('fixture_created');
const empty = new Counter('fixture_empty');

export const options = {
  maxRedirects: 0,
  scenarios: {
    idempotency: { executor: 'per-vu-iterations', vus: 20, iterations: 1, exec: 'idempotentCheckout' },
    oversell: { executor: 'shared-iterations', vus: 30, iterations: STOCK * 3, exec: 'racingCheckout' },
  },
  thresholds: {
    fixture_created: ['count==1'],
    fixture_empty: ['count==1'],
    checkout_replayed: ['count==20'],
    checkout_created: ['count==' + (STOCK - 1)],
    checkout_soldout: ['count==' + (2 * STOCK + 1)],
    checkout_invalid: ['count==0'],
    checkout_attempts: ['count==' + (STOCK * 3)],
    checks: ['rate==1'],
  },
};

function checkoutPayload() {
  return JSON.stringify({
    orderSource: 'H5_PRIVATE',
    remark: 'k6 loadtest',
    items: [{ skuId: SKU_ID, quantity: 1, expectedUnitPrice: PRICE }],
    receiverAddress: {
      recipientName: '压测用户',
      phone: '13800000000',
      detailedAddress: '河南省周口市鹿邑县试量镇于庄村（压测）',
    },
  });
}

function responseBody(response) {
  try { return response.json(); } catch (_) { return null; }
}

function matchesStock(stock) {
  const response = http.get(BASE_URL + '/api/v1/products/' + SKU_ID, {
    headers: { 'X-Tenant-Id': TENANT_ID }, tags: { endpoint: 'fixture' },
  });
  return response.status === 200 && checkFixture(responseBody(response), SKU_ID, PRICE, stock, TENANT_ID);
}

function checkout(key, originalOrder) {
  const response = http.post(BASE_URL + '/api/v1/orders/checkout', checkoutPayload(), {
    headers: { 'Content-Type': 'application/json', 'X-Tenant-Id': TENANT_ID, 'X-Idempotency-Key': key },
    tags: { endpoint: 'checkout' },
  });
  latency.add(response.timings.duration);
  const body = responseBody(response);
  return {
    kind: classify(response.status, body, PRICE, originalOrder),
    orderNo: body && body.data && body.data.orderNo,
  };
}

export function setup() {
  if (!matchesStock(STOCK)) throw new Error('Fixture inventory, tenant or price does not match');
  const key = 'k6-idem-' + RUN_ID;
  const first = checkout(key);
  if (first.kind !== 'created' || !matchesStock(STOCK - 1)) throw new Error('Fresh order not confirmed');
  fixture.add(1);
  return { key, orderNo: first.orderNo };
}

export function idempotentCheckout(data) {
  const result = checkout(data.key, data.orderNo);
  const valid = check(result, { '已提交订单重放必须命中原单': r => r.kind === 'replay' });
  replayed.add(valid ? 1 : 0);
  invalid.add(valid ? 0 : 1);
}

export function racingCheckout() {
  const result = checkout('k6-race-' + RUN_ID + '-' + __VU + '-' + __ITER);
  const valid = check(result, { '独立购买须创建新单或明确售罄': r => ['created','soldOut'].includes(r.kind) });
  attempts.add(1);
  created.add(result.kind === 'created' ? 1 : 0);
  soldOut.add(result.kind === 'soldOut' ? 1 : 0);
  invalid.add(valid ? 0 : 1);
}

export function teardown() {
  const verified = matchesStock(0);
  empty.add(verified ? 1 : 0);
  if (!verified) throw new Error('Final stock did not reconcile');
}

export function handleSummary(data) {
  const count = name => data.metrics[name] ? data.metrics[name].values.count : null;
  const trend = data.metrics.checkout_latency_ms;
  const report = assess({
    created: count('checkout_created'), soldOut: count('checkout_soldout'),
    replayed: count('checkout_replayed'), invalid: count('checkout_invalid'),
    fixture: count('fixture_created'), empty: count('fixture_empty'),
    attempts: count('checkout_attempts'), p95: trend ? trend.values['p(95)'] : null,
  }, STOCK);
  return { stdout: JSON.stringify(report, null, 2) + '\n' };
}

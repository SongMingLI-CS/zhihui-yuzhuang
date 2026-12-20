/**
 * Browser half of IsolatedCheckoutIT. Use the JUnit entry point only.
 * The child inherits no application environment or browser profile. Never dump
 * response bodies, selectors containing an order number, screenshots or traces.
 */
const fs = require('node:fs');
const path = require('node:path');

let phase = 'initialization';
function check(ok) {
  if (!ok) throw new Error('fixture assertion');
}

async function run() {
  const [dist, playwright, chrome] = process.argv.slice(2);
  const { origin, runId } = JSON.parse(fs.readFileSync(0, 'utf8'));
  check(/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(origin));
  check(/^[0-9a-f-]{36}$/.test(runId));
  const { chromium } = require(playwright);
  const browser = await chromium.launch({
    executablePath: chrome, headless: true,
    args: ['--disable-background-networking', '--no-proxy-server'],
  });
  const tenant = 'tenant_yuzhuang_001';
  const receiver = { name: '合成测试', phone: '13' + '0'.repeat(9), address: '隔离测试使用的合成地址' };
  const only = new Set(['/api/v1/products', '/api/v1/orders/checkout', '/api/v1/orders/guest/recover',
    '/api/v1/orders/guest/list', '/api/v1/orders/guest/lookup']);
  const entry = origin + '/h5/';
  const base = fs.realpathSync(dist);
  const calls = [];
  let interrupted = 0, dropped = 0, errors = 0;
  let intent, payload, first;
  try {
    const context = await browser.newContext({
      viewport: { width: 390, height: 844 }, locale: 'zh-CN', hasTouch: true, isMobile: true,
      serviceWorkers: 'block', extraHTTPHeaders: { 'X-Fixture-Run': runId },
    });
    context.setDefaultTimeout(10000);
    context.on('page', tab => tab.on('pageerror', () => { errors++; }));
    context.on('requestfailed', req => {
      if (req.url() === origin + '/api/v1/orders/checkout') interrupted++;
    });
    await context.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      try {
        check(url.origin === origin && url.search === '');
        if (url.pathname.startsWith('/h5/')) {
          const key = url.pathname.slice(4) || 'index.html';
          check(req.method() === 'GET');
          check(/^(?:index\.html|favicon\.svg|pwa-icon\.svg|manifest\.webmanifest|registerSW\.js|assets\/[a-zA-Z0-9_.-]+\.(?:js|css|svg|png|woff2))$/.test(key));
          const file = fs.realpathSync(path.join(base, key));
          check(path.relative(base, file) === key.split('/').join(path.sep));
          return await route.fulfill({ path: file });
        }
        check(only.has(url.pathname) && req.headers()['x-tenant-id'] === tenant);
        calls.push(url.pathname);
        if (url.pathname.endsWith('/checkout')) {
          check(req.method() === 'POST' && !intent);
          intent = req.headers()['x-idempotency-key'];
          payload = req.postDataJSON();
          check(/^h5r-[\w-]{32}$/.test(intent) && /^[\w-]{32}$/.test(payload.recoveryToken));
          check(!intent.includes(payload.recoveryToken));
          // This reaches the real loopback HTTP service. Lose only the downstream response.
          const upstream = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
          check(upstream.status() === 200);
          const reply = await upstream.json();
          first = reply.data;
          check(reply.code === '00000' && first.orderNo && first.replayed === false);
          check(first.status === 'STOCK_CONFIRMED' && first.queryToken === payload.recoveryToken);
          check(first.totalAmount === 8.50 && Number.isSafeInteger(first.expireTime));
          dropped++;
          return await route.abort('connectionreset');
        }
        return await route.continue();
      } catch {
        errors++;
        await route.abort().catch(() => {});
      }
    });

    phase = 'first-purchase';
    const page = await context.newPage();
    await page.goto(entry);
    const button = (p, name) => p.getByRole('button', { name }).filter({ visible: true }).first();
    await button(page, '立即下单').click();
    for (const [key, value] of Object.entries(receiver)) await page.locator('#receiver-' + key).fill(value);
    await button(page, /提交订单/).click();
    await page.getByText(/下单结果待确认/).first().waitFor();
    check(interrupted === 1 && dropped === 1 && errors === 0);
    const pending = 'yuzhuang.intent.v1.' + tenant + '.' + payload.items[0].skuId;
    const store = 'yuzhuang.guest_orders.tenant.' + tenant;
    const storage = async (tab, resolved) => tab.evaluate(({ pending, store, intent, token, no, receiver, resolved }) => {
      const raw = JSON.stringify(localStorage) + JSON.stringify(sessionStorage);
      if (Object.values(receiver).some(value => raw.includes(value))) return false;
      if (resolved) {
        const proofs = JSON.parse(localStorage.getItem(store) || '{}');
        return localStorage.getItem(pending) === null && Object.keys(proofs).length === 1 && proofs[no] === token;
      }
      const record = JSON.parse(localStorage.getItem(pending) || '{}');
      return Object.keys(record).length === 3 && record.idempotencyKey === intent && record.recoveryToken === token
        && !localStorage.getItem(store) && !raw.includes(no);
    }, { pending, store, intent, token: payload.recoveryToken, no: first.orderNo, receiver, resolved });
    check(await storage(page, false));
    await page.close();

    phase = 'new-page-recovery';
    const reopened = await context.newPage();
    await reopened.goto(entry);
    await button(reopened, '恢复原订单').waitFor();
    check(await storage(reopened, false));
    const recovery = reopened.waitForResponse(origin + '/api/v1/orders/guest/recover');
    await button(reopened, '恢复原订单').click();
    const response = await recovery;
    const { data: recovered } = await response.json();
    check(response.status() === 200 && recovered.orderNo === first.orderNo && recovered.totalAmount === first.totalAmount);
    check(!recovered.queryToken && !recovered.recoveryToken && !recovered.idempotencyKey);
    check(!Object.values(receiver).some(value => JSON.stringify(recovered).includes(value)));
    await button(reopened, '取消订单').waitFor();
    check(await storage(reopened, true));
    check(await reopened.getByPlaceholder(/如 ORD/).inputValue() === first.orderNo);
    check(await reopened.getByPlaceholder(/本机记录可自动/).getAttribute('type') === 'password');
    await reopened.getByPlaceholder(/如 ORD/).fill('ORD-OTHER');
    await reopened.getByRole('button', { name: '取消订单' }).waitFor({ state: 'detached' });
    await reopened.close();

    phase = 'persisted-order-list';
    const listing = await context.newPage();
    const queried = listing.waitForResponse(origin + '/api/v1/orders/guest/list');
    await listing.goto(entry);
    const { data: records } = await (await queried).json();
    check(records.length === 1 && records[0].valid && records[0].order.orderNo === first.orderNo);
    check(await storage(listing, true));
    check(calls.filter(p => p.endsWith('/checkout')).length === 1);
    check(calls.filter(p => p.endsWith('/recover')).length === 1);
    check(!errors && interrupted === 1 && dropped === 1);

    // Probe only the same synthetic request against the same isolated server.
    phase = 'proof-and-intent-rejections';
    async function api(suffix, data, status, code, shop = tenant) {
      const headers = { 'X-Tenant-Id': shop, 'X-Fixture-Run': runId };
      if (suffix === 'checkout') headers['X-Idempotency-Key'] = intent;
      const result = await context.request.post(origin + '/api/v1/orders/' + suffix,
        { data, headers, maxRedirects: 0, maxRetries: 0, timeout: 10000 });
      const envelope = await result.json();
      check(result.status() === status && envelope.code === code);
      if (status !== 200) {
        check(envelope.data == null);
        const raw = JSON.stringify(envelope);
        check(![...Object.values(receiver), first.orderNo, intent, payload.recoveryToken].some(v => raw.includes(v)));
      }
      return envelope.data;
    }
    const wrong = (payload.recoveryToken.startsWith('a') ? 'b' : 'a') + payload.recoveryToken.slice(1);
    const proof = { idempotencyKey: intent, recoveryToken: payload.recoveryToken };
    await api('guest/recover', { idempotencyKey: intent }, 400, 'A1001');
    await api('guest/recover', { ...proof, recoveryToken: wrong }, 404, 'A1004');
    await api('guest/recover', proof, 404, 'A1004', 'shop-b');
    await api('guest/lookup', { orderNo: first.orderNo, queryToken: wrong }, 404, 'A1004');
    const line = payload.items[0];
    for (const changes of [
      { recoveryToken: wrong },
      { items: [{ ...line, quantity: 2 }] },
      { items: [{ ...line, expectedUnitPrice: 8.51 }] },
      { receiverAddress: { ...payload.receiverAddress, detailedAddress: '合成地址已发生变更' } },
    ]) {
      await api('checkout', { ...payload, ...changes }, 409, 'B2006');
    }
    const same = await api('checkout', payload, 200, '00000');
    check(same.replayed && same.orderNo === first.orderNo && same.expireTime === first.expireTime
      && same.queryToken === payload.recoveryToken);
    check(!errors);
    await context.close();
    console.log('BROWSER_OK submitted=1 dropped=1 pages=3 recovered=1 rejected=8 replayed=1');
  } finally {
    await browser.close();
  }
}
run().catch(() => {
  console.error('BROWSER_STOP ' + phase);
  process.exitCode = 1;
});

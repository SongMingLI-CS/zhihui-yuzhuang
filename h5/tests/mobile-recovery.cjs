/**
 * Companion to IsolatedCheckoutIT. Run only with a fresh loopback service.
 * Do not emit request data, browser state, credentials, selectors or screenshots.
 */
const fs = require('node:fs');
const path = require('node:path');

let phase = 'setup';
const check = ok => { if (!ok) throw new Error('fixture assertion'); };
const button = (page, name) => page.getByRole('button', { name }).filter({ visible: true }).first();
const center = page => page.getByRole('region', { name: '订单中心' });
const fault = (page, value) => page.evaluate(v => { window.storageFault = v; }, value);

async function run() {
  const [dist, playwright, chrome] = process.argv.slice(2);
  const { origin, runId } = JSON.parse(fs.readFileSync(0, 'utf8'));
  check(/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(origin) && /^[0-9a-f-]{36}$/.test(runId));
  const base = fs.realpathSync(dist);
  const tenant = 'tenant_yuzhuang_001';
  const prefix = 'yuzhuang.intent.v1.' + tenant + '.';
  const legacy = 'yuzhuang.guest_orders';
  const store = legacy + '.tenant.' + tenant;
  const entry = origin + '/h5/';
  const products = '/api/v1/products';
  const checkout = '/api/v1/orders/checkout';
  const recover = '/api/v1/orders/guest/recover';
  const list = '/api/v1/orders/guest/list';
  const receiver = { name: '合成测试', phone: '13' + '0'.repeat(9), address: '隔离测试使用的合成地址' };
  const browser = await require(playwright).chromium.launch({
    executablePath: chrome, headless: true,
    args: ['--disable-background-networking', '--no-proxy-server'],
  });
  let requests = 0, errors = 0, recoveryCalls = 0, cancellations = 0;
  const accepted = [];
  const problems = [];
  function expectUi(ok, tag) { if (!ok) problems.push(tag); }
  async function session(quote) {
    const context = await browser.newContext({
      viewport: { width: 390, height: 844 }, locale: 'zh-CN', hasTouch: true, isMobile: true,
      serviceWorkers: 'block', extraHTTPHeaders: { 'X-Fixture-Run': runId },
    });
    context.setDefaultTimeout(10000);
    context.on('page', tab => tab.on('pageerror', () => { errors++; }));
    await context.addInitScript(({ prefix, store, origin }) => {
      if (location.origin !== origin) return;
      const { getItem, setItem, removeItem } = Storage.prototype;
      const local = window.localStorage;
      Object.defineProperty(window, 'localStorage', { configurable: true, get() {
        if (window.storageFault === 'denied') throw new DOMException('', 'SecurityError');
        return local;
      } });
      Storage.prototype.getItem = function (key) {
        if (window.storageFault === 'readback' && key.startsWith(prefix)) throw new DOMException('', 'SecurityError');
        return getItem.call(this, key);
      };
      Storage.prototype.setItem = function (key, value) {
        if (key.startsWith(prefix) && window.storageFault === 'silent') return;
        if ((key.startsWith(prefix) && window.storageFault === 'quota')
            || (key === store && window.storageFault === 'transfer')) throw new DOMException('', 'QuotaExceededError');
        return setItem.call(this, key, value);
      };
      Storage.prototype.removeItem = function (key) {
        if (key.startsWith(prefix) && window.storageFault === 'retain') return;
        return removeItem.call(this, key);
      };
    }, { prefix, store, origin });
    await context.route('**/*', async route => {
      try {
        const req = route.request();
        const url = new URL(req.url());
        const target = url.pathname;
        check(url.origin === origin && !url.search);
        if (target.startsWith('/h5/')) {
          const key = target.slice(4) || 'index.html';
          check(req.method() === 'GET');
          check(/^(?:index\.html|favicon\.svg|pwa-icon\.svg|manifest\.webmanifest|registerSW\.js|assets\/[a-zA-Z0-9_.-]+\.(?:js|css|svg|png|woff2))$/.test(key));
          const file = fs.realpathSync(path.join(base, key));
          check(path.relative(base, file) === key.split('/').join(path.sep));
          return await route.fulfill({ path: file });
        }
        if (target.endsWith('/cancel')) cancellations++;
        check([products, checkout, recover, list].includes(target));
        check(req.headers()['x-tenant-id'] === tenant && req.method() === (target === products ? 'GET' : 'POST'));
        if (target === products && quote !== undefined && !requests) {
          // Change only the displayed catalog quote. Checkout always reaches real SQL.
          const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
          const json = await response.json();
          check(response.ok() && json.data.length === 1 && json.data[0].price === 8.5);
          json.data[0].price = quote;
          return await route.fulfill({ response, json });
        }
        if (target === checkout) {
          requests++;
          const payload = req.postDataJSON();
          const key = req.headers()['x-idempotency-key'];
          check(/^[\w-]{32}$/.test(payload.recoveryToken) && /^h5r-[\w-]{32}$/.test(key));
          check(requests <= 3);
          const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
          const json = await response.json();
          if (requests === 1) {
            check(payload.items[0].expectedUnitPrice === 8.49 && response.status() === 409 && json.code === 'B2005');
          } else {
            check(payload.items[0].expectedUnitPrice === 8.5 && response.ok() && json.code === '00000'
              && json.data.orderNo && !json.data.replayed && json.data.queryToken === payload.recoveryToken);
            accepted.push({ key, no: json.data.orderNo, token: payload.recoveryToken, sku: payload.items[0].skuId });
            if (requests === 3) await fault(req.frame().page(), 'readback');
          }
          return await route.fulfill({ response });
        }
        if (target === recover) {
          recoveryCalls++;
          const body = req.postDataJSON();
          check(body.recoveryToken === accepted[0].token && body.idempotencyKey === accepted[0].key);
          if (recoveryCalls === 1) return await route.abort('connectionreset');
          const response = await route.fetch({ maxRedirects: 0, maxRetries: 0 });
          const json = await response.json();
          check(response.ok() && json.data.orderNo === accepted[0].no && !json.data.queryToken);
          return await route.fulfill({ response });
        }
        if (target === list) {
          const items = req.postDataJSON().items;
          check(items.length === 1 && items[0].orderNo === accepted[0].no && items[0].queryToken === accepted[0].token);
        }
        return await route.continue();
      } catch {
        errors++;
        await route.abort().catch(() => {});
      }
    });
    return context;
  }
  async function visit(ctx) {
    const page = await ctx.newPage();
    await page.goto(entry);
    await button(page, '立即下单').waitFor();
    return page;
  }
  async function drawer(page) {
    await button(page, '立即下单').click();
    for (const [key, value] of Object.entries(receiver)) await page.locator('#receiver-' + key).fill(value);
    return page.getByRole('dialog').locator('button[type=submit]');
  }
  async function retained(page, order) {
    return page.evaluate(({ order, prefix, receiver, store }) => {
      const raw = JSON.stringify(localStorage) + JSON.stringify(sessionStorage);
      const row = JSON.parse(localStorage.getItem(prefix + order.sku) || '{}');
      return Object.keys(row).length === 3 && row.idempotencyKey === order.key && row.recoveryToken === order.token
        && !localStorage.getItem(store) && !Object.values(receiver).some(value => raw.includes(value));
    }, { order, prefix, receiver, store });
  }
  try {
    phase = 'before-submit';
    const first = await session();
    const blocked = await visit(first);
    const submit = await drawer(blocked);
    for (const mode of ['denied', 'quota', 'silent', 'offline']) {
      phase = mode;
      if (mode === 'offline') {
        await first.setOffline(true);
        await blocked.waitForFunction(() => !navigator.onLine);
      }
      await fault(blocked, mode);
      phase = mode + '-click';
      await submit.click();
      phase = mode + '-toast';
      const notice = blocked.getByText(mode === 'offline' ? /当前离线，联网/ : /未提交订单/).first();
      await notice.waitFor();
      phase = mode + (errors ? '-errors' : '-unexpected');
      check(!requests && !errors);
      phase = mode + '-dismiss';
      await notice.waitFor({ state: 'detached' });
    }
    phase = 'offline-reset';
    await first.setOffline(false);
    await blocked.waitForFunction(() => navigator.onLine);
    check(await blocked.evaluate(prefix => !Object.keys(localStorage).some(k => k.startsWith(prefix)), prefix));
    await first.close();

    phase = 'missing-quote';
    const invalid = await session(null);
    const missing = await invalid.newPage();
    await missing.goto(entry);
    await missing.getByText(/暂时无法核对商品资料和库存/).waitFor();
    check(await missing.locator('article').count() === 0 && await button(missing, '立即下单').count() === 0);
    await invalid.close();
    check(!requests && !errors);

    phase = 'changed-quote';
    const ctx = await session(8.49);
    const page = await visit(ctx);
    const stale = await drawer(page);
    check((await stale.innerText()).includes('8.49'));
    await stale.click();
    await page.getByText(/价格已更新/).waitFor();
    await page.getByRole('dialog').waitFor({ state: 'detached' });
    await page.locator('article').filter({ hasText: /8\.50/ }).first().waitFor();
    const fresh = await drawer(page);
    check(requests === 1 && !errors && (await fresh.innerText()).includes('8.50'));

    phase = 'transfer';
    await fault(page, 'transfer');
    await fresh.click();
    await page.locator('#order-success-title').waitFor();
    const receipt = page.getByRole('dialog');
    expectUi(!(await receipt.innerText()).includes('本机保留查单') && /转存|未保存/.test(await receipt.innerText()), 'receipt');
    check(requests === 2 && !errors && await retained(page, accepted[0]));
    await button(receipt, '前往订单中心').click();
    await page.waitForFunction(() => document.activeElement?.id === 'order-center');
    await button(center(page), '恢复原订单').waitFor();
    phase = 'page-hide';
    // Exercise a real browser navigation. Headless Chromium cannot prove OS process eviction.
    await page.evaluate(() => {
      window.addEventListener('pagehide', () => sessionStorage.setItem('fixture.pagehide', 'yes'), { once: true });
    });
    await page.goto('about:blank');
    await page.goBack();
    await button(center(page), '恢复原订单').waitFor();
    check(await page.evaluate(() => sessionStorage.getItem('fixture.pagehide') === 'yes'));
    check(requests === 2 && await retained(page, accepted[0]));
    await page.evaluate(({ prefix, store, legacy }) => {
      localStorage.setItem(prefix + '999999', 'damaged');
      localStorage.setItem(prefix + 'other.1', 'foreign');
      localStorage.setItem(store + '.other', 'foreign');
      localStorage.setItem(legacy, 'legacy');
    }, { prefix, store, legacy });
    await page.close();

    phase = 'mixed-records';
    const tab = await visit(ctx);
    const restore = center(tab).getByRole('button', { name: '恢复原订单' });
    expectUi(await restore.count() === 1 && /损坏|异常|无法读取/.test(await center(tab).innerText()), 'mixed');
    await tab.evaluate(prefix => localStorage.removeItem(prefix + '999999'), prefix);
    await tab.reload();
    await restore.waitFor();
    check(await retained(tab, accepted[0]));
    phase = 'lost-recovery';
    await restore.click();
    await center(tab).getByText(/暂时无法恢复订单/).waitFor();
    await tab.waitForFunction(() => [...document.querySelectorAll('button')].some(b => b.innerText.includes('恢复原订单') && !b.disabled));
    check(recoveryCalls === 1 && await retained(tab, accepted[0]));
    check(!/Network Error|已售罄/.test(await center(tab).innerText()));

    phase = 'retained-intent';
    await fault(tab, 'retain');
    await restore.click();
    await button(center(tab), '取消订单').waitFor();
    check(recoveryCalls === 2 && await restore.isVisible());
    expectUi(/尚未完成转存|未清除|清除失败/.test(await center(tab).innerText()), 'cleanup');
    phase = 'retry';
    await fault(tab, '');
    await restore.click();
    await restore.waitFor({ state: 'detached' });
    const cancel = button(center(tab), '取消订单');
    await cancel.waitFor();
    check(recoveryCalls === 3 && requests === 2 && !errors);
    const proof = tab.getByPlaceholder(/本机记录可自动/);
    check(await proof.getAttribute('type') === 'password' && await proof.inputValue() === accepted[0].token);
    await button(center(tab), '查看凭证').click();
    check(await proof.getAttribute('type') === 'text');
    await tab.evaluate(() => window.dispatchEvent(new Event('blur')));
    await tab.waitForFunction(() => document.querySelector('input[placeholder*="本机记录可自动"]').type === 'password');
    await proof.fill('changed');
    await cancel.waitFor({ state: 'detached' });
    check(await tab.evaluate(({ prefix, store, order }) => !localStorage.getItem(prefix + order.sku)
      && JSON.parse(localStorage.getItem(store))[order.no] === order.token, { prefix, store, order: accepted[0] }));

    phase = 'shared-device';
    const second = await visit(ctx);
    await button(center(second), /待支付/).click();
    const oldCancel = button(center(second), '取消订单');
    await oldCancel.waitFor();
    tab.once('dialog', d => d.accept());
    await button(center(tab), '清除此店全部本机记录').click();
    await oldCancel.waitFor({ state: 'detached' });
    check(await second.getByPlaceholder(/本机记录可自动/).inputValue() === '');
    check(await tab.evaluate(({ prefix, store, legacy }) => !localStorage.getItem(store)
      && localStorage.getItem(legacy) === 'legacy' && localStorage.getItem(store + '.other') === 'foreign'
      && localStorage.getItem(prefix + 'other.1') === 'foreign', { prefix, store, legacy }));
    await ctx.close();

    phase = 'readback';
    const last = await session();
    const finalPage = await visit(last);
    await (await drawer(finalPage)).click();
    await finalPage.locator('#order-success-title').or(finalPage.getByText(/下单结果待确认/)).first().waitFor();
    expectUi(await finalPage.locator('#order-success-title').isVisible()
      && /转存|未保存/.test(await finalPage.getByRole('dialog').innerText()), 'readback');
    await button(finalPage, '前往订单中心').click();
    await button(finalPage, '重新读取本机记录').waitFor();
    await fault(finalPage, '');
    await button(finalPage, '重新读取本机记录').click();
    await button(center(finalPage), '恢复原订单').waitFor();
    check(accepted.length === 2 && accepted[0].no !== accepted[1].no && await retained(finalPage, accepted[1]));
    await last.close();
    phase = 'counts';
    check(requests === 3 && recoveryCalls === 3 && cancellations === 0 && !errors);
    if (problems.length) { phase = problems.join('-'); check(false); }
    console.log('MOBILE_OK pagehide=1 blocked=4 repriced=1 created=2 recoveries=3 cancellations=0');
  } finally {
    await browser.close();
  }
}

run().catch(() => {
  console.error('MOBILE_STOP ' + phase);
  process.exitCode = 1;
});

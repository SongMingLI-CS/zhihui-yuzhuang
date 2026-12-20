// Two isolated H5 builds, one real loopback origin, no backend, existing profile or public network.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const http = require('node:http');
const assert = require('node:assert/strict');
const { setTimeout: delay } = require('node:timers/promises');

const [playwright, executablePath, shopA, shopB, output] = process.argv.slice(2);
const { chromium } = require(playwright);
assert([shopA, shopB, output].every(file => path.isAbsolute(file) && fs.statSync(file).isDirectory()));
const host = '127.0.0.1';
const run = crypto.randomUUID();
const shops = ['tenant_yuzhuang_001', 'fixture-shop-b'];
const reports = { scope: 'Synthetic shops, actual React and Chromium network transitions. No checkout requests permitted.', runs: [] };
const base = { id: 1, skuCode: 'SAME', spuName: '传统石磨小磨香油', stock: 6, price: 8.50,
  version: 0, status: 'ON_SALE', category: '食用油', unit: '瓶', tenantId: shops[0], origin: '合成甲园' };
const other = { ...base, origin: '合成乙园', tenantId: shops[1], price: 12.35 };
const shared = { ...base, id: 2, price: 5.27, skuCode: 'SHARED', spuName: '共享面粉', origin: '合成共享园', unit: '袋', tenantId: 'global' };
let state;
let origin;
const bypass = new Set(['GET /h5/', 'GET /h5/favicon.svg']);
const assets = [
  ['index.html', 'text/html; charset=utf-8'], ['assets/app.js', 'application/javascript; charset=utf-8'],
  ['assets/app.css', 'text/css; charset=utf-8'], ['favicon.svg', 'image/svg+xml'],
];
const save = () => fs.writeFileSync(path.join(output, 'checks.json'), JSON.stringify(reports, null, 2));
const server = http.createServer((req, res) => {
  res.setHeader('Cache-Control', 'no-store');
  if (req.method !== 'GET') {
    state.row.writes++;
    res.writeHead(405).end();
    return;
  }
  if (req.headers.host !== origin.slice(7) || req.headers['x-offline-test'] !== run) {
    res.writeHead(403).end();
    return;
  }
  if (req.url === '/api/v1/products') {
    const tenant = req.headers['x-tenant-id'];
    state.row.reads.push(tenant === shops[0] ? 'A' : tenant === shops[1] ? 'B' : '?');
    if (tenant !== shops[state.shop]) {
      state.row.errors.push('wrong-shop-header');
      res.writeHead(403).end();
      return;
    }
    if (state.outage) return res.writeHead(503, { 'Content-Type': 'application/json' })
      .end(JSON.stringify({ code: 'C5002', message: '暂不可用' }));
    const data = JSON.stringify({ code: '00000', data: state.rows, message: 'ok', timestamp: Date.now() });
    res.writeHead(200, { 'Content-Type': 'application/json' });
    // Let Chromium see no-store and release the URL cache lock before holding the body.
    if (state.delay) {
      res.flushHeaders();
      state.release = () => { delete state.release; res.end(data); };
    } else res.end(data);
    return;
  }
  if (req.url.startsWith('/h5/')) {
    const name = req.url.slice(4) || 'index.html';
    const asset = assets.find(([file]) => file === name);
    if (asset) {
      const root = fs.realpathSync(state.shop ? shopB : shopA);
      const file = fs.realpathSync(path.join(root, name));
      assert.equal(path.relative(root, file).replaceAll('\\', '/'), name);
      return res.writeHead(200, { 'Content-Type': asset[1] }).end(fs.readFileSync(file));
    }
  }
  if (!bypass.has(req.method + ' ' + req.url)) state.row.errors.push('unexpected-route');
  res.writeHead(404).end();
});

async function wait(fn, timeout = 5800) {
  const until = Date.now() + timeout;
  while (Date.now() < until) {
    if (await fn()) return;
    await delay(55);
  }
  throw new Error('timeout');
}
async function test(browser, name, runCase, rows = [base], width = 390) {
  const row = { name, width, reads: [], writes: 0, errors: [], checks: [], status: 'running' };
  reports.runs.push(row);
  state = { row, shop: 0, rows };
  const ctx = await browser.newContext({ viewport: { width, height: 900 }, isMobile: width < 700,
    hasTouch: width < 700, locale: 'zh-CN', timezoneId: 'Asia/Shanghai', serviceWorkers: 'block',
    extraHTTPHeaders: { 'X-Offline-Test': run } });
  const page = await ctx.newPage();
  page.setDefaultTimeout(4800);
  page.on('pageerror', () => row.errors.push('page-error'));
  page.on('request', request => { if (!request.url().startsWith(origin + '/')) row.errors.push('external'); });
  let phase = 'initial';
  const step = title => { phase = title; };
  const check = (title, ok) => {
    step(title);
    if (!ok) throw new Error('assertion');
    row.checks.push(title);
  };
  const text = () => page.locator('body').innerText();
  const card = page.locator('article');
  const price = async value => (await card.allTextContents()).some(body => body.includes('¥' + value));
  const buy = page.getByRole('button', { name: '立即下单' }).first();
  const go = () => page.goto(origin + '/h5/', { waitUntil: 'domcontentloaded' });
  const snap = async label => {
    assert(!await page.locator('#receiver-name').count());
    await page.screenshot({ path: path.join(output, label + '.png'), fullPage: true, animations: 'disabled' });
  };
  try {
    await go();
    await wait(() => row.reads.length > 0);
    await runCase({ page, ctx, check, step, text, card, price, buy, go, snap, row });
    check('no writes', row.writes === 0);
    check('no success claim', !/下单成功|订单已提交|库存已锁定/.test(await text()));
    check('only expected requests', !row.errors.length);
    check('fits viewport', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
    row.status = 'passed';
  } catch {
    row.status = 'failed';
    row.failure = phase;
    process.exitCode = 1;
  } finally {
    state.release?.();
    await ctx.close();
    console.log('V24', name, row.status, row.failure || '', row.reads.join(','));
    save();
  }
}

async function main() {
  await new Promise(resolve => server.listen(0, host, resolve));
  origin = 'http://' + host + ':' + server.address().port;
  const browser = await chromium.launch({ executablePath, headless: true, args: [
    '--no-proxy-server', '--disable-background-networking', '--disable-sync', '--no-first-run',
    '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
  ] });
  try {
    reports.chromium = browser.version();
    await test(browser, 'same-name', async ({ ctx, check, buy, go, text, price, row, snap, step }) => {
      await buy.waitFor();
      check('shop A only', (await text()).includes('合成甲园') && await price('8.50'));
      const terms = /有机认证|绿色食品认证|官方认证|承诺送达|农残检测合格|限时秒杀|全场包邮|倒计时/;
      check('no claim fields', !terms.test(await text()));
      state.shop = 1;
      state.rows = [{ ...other, revoked: true, certification: '已撤回的有机认证' }, shared];
      await go();
      await wait(async () => (await text()).includes('合成乙园'));
      check('shop B excludes A', await price('12.35') && !(await text()).includes('合成甲园') && !await price('8.50'));
      check('shared available', (await text()).includes('合成共享园'));
      check('unit displayed per item', (await text()).includes('/ 瓶') && (await text()).includes('/ 袋'));
      check('withdrawn evidence absent', !terms.test(await text()));
      check('no promotional metadata', !/直供|专场|秒杀/.test(await buy.page().locator('meta[name="description"]').getAttribute('content')));
      check('each shop requested own data', row.reads.includes('A') && row.reads.includes('B'));
      await snap('shop-b');
      await ctx.setOffline(true);
      await wait(async () => (await text()).includes('离线'));
      check('B offline excludes A', !(await text()).includes('合成甲园') && !await price('8.50'));
      const before = row.reads.length;
      state.rows = [{ ...other, price: 12.50 }];
      await ctx.setOffline(false);
      step('B reconnect requests only shop B');
      await wait(async () => row.reads.length > before && await price('12.50'));
      check('B new result replaces both lists', !await price('12.35') && !await price('8.50')
        && !await price('5.27') && row.reads.slice(before).every(id => id === 'B'));
    }, [{ ...base, certificate: '绿色食品认证', promotion: '限时秒杀', activityEnd: '2099-01-01' }]);
    await test(browser, 'offline', async ({ ctx, page, buy, check, text, snap }) => {
      await buy.waitFor();
      await ctx.setOffline(true);
      await wait(async () => (await text()).includes('离线'));
      await delay(120);
      check('no purchase while offline', !await buy.isVisible() || !await buy.isEnabled());
      check('offline explanation', /联网|恢复网络/.test(await text()));
      check('offline notice clears the header', await page.evaluate(() =>
        document.querySelector('[role="status"]').getBoundingClientRect().top >= document.querySelector('header').getBoundingClientRect().bottom));
      check('no stale price or attributed copy', !await page.locator('article').count()
        || (await text()).includes(shops[0]) && /最近核对|上次核对/.test(await text()));
      await snap('offline');
    }, [base], 320);
    await test(browser, 'reconnect', async ({ ctx, text, buy, step, row, price, check, snap }) => {
      await buy.waitFor();
      await ctx.setOffline(true);
      await wait(async () => (await text()).includes('离线'));
      const before = row.reads.length;
      state.rows = [{ ...base, price: 8.51 }];
      state.delay = true;
      await ctx.setOffline(false);
      step('reconnect requests a fresh catalog');
      await wait(() => state.release && row.reads.length > before);
      check('blocked until reply', !await buy.isVisible() || !await buy.isEnabled());
      state.delay = false;
      state.release();
      step('updated quote on reconnect');
      await wait(async () => await price('8.51') && await buy.isEnabled());
      check('old amount gone', !await price('8.50'));
      await snap('reconnected');
    });
    await test(browser, 'late-response', async ({ page, check, buy, row, text, price, step }) => {
      await buy.waitFor();
      state.delay = true;
      const previous = row.reads.length;
      await buy.click();
      step('pre-check request');
      await wait(() => state.release && row.reads.length > previous);
      check('blocked during pre-check', !await buy.isVisible() || !await buy.isEnabled());
      const late = state.release;
      delete state.release;
      state.delay = false;
      state.rows = [{ ...base, price: 8.52 }];
      // Keep the loopback transport open to deliver a pre-disconnect response *after* reconnection.
      await page.evaluate(() => window.dispatchEvent(new Event('offline')));
      await wait(async () => (await text()).includes('离线'));
      await page.evaluate(() => window.dispatchEvent(new Event('online')));
      step('receive newer result first');
      await wait(() => price('8.52'));
      late();
      await delay(240);
      check('late reply cannot open a stale drawer', !await page.locator('#receiver-name').count());
      check('newer result retained', await price('8.52') && !await price('8.50'));
    });
    await test(browser, 'stock-change', async ({ page, check, buy, text, step }) => {
      await buy.waitFor();
      state.rows = [{ ...base, stock: 0, version: 1 }];
      await buy.click();
      step('newly sold out');
      await wait(async () => (await text()).includes('已售罄'));
      check('sold out cannot open', !await page.locator('#receiver-name').count() && !await buy.isVisible());
      const sold = page.getByRole('button', { name: '已售罄' }).first();
      check('sold out disabled', await sold.isDisabled());
    });
    await test(browser, 'network-error', async ({ page, text, buy, check, step, price, snap }) => {
      await buy.waitFor();
      state.outage = true;
      await buy.click();
      step('online service error');
      await wait(async () => /加载失败|未能核对|暂时无法|重新加载/.test(await text()));
      check('unknown stock is not sold out', !/已售罄|已抢光/.test(await text()));
      check('unverified quote blocked', !await page.locator('#receiver-name').count());
      await snap('outage');
      state.outage = false;
      state.rows = [{ ...base, price: 7.99 }];
      await page.getByRole('button', { name: /重新加载|刷新库存/ }).first().click();
      step('manual refresh');
      await wait(() => price('7.99'));
      check('updated after manual retry', await buy.isEnabled());
    });
    await test(browser, 'quote-change', async ({ page, buy, check, step, price, text, snap }) => {
      await buy.waitFor();
      state.rows = [{ ...base, price: 8.51 }];
      await buy.click();
      step('changed quote requires confirmation');
      await wait(() => price('8.51'));
      check('no drawer on prior price', !await page.locator('#receiver-name').count());
      check('explicit price notice', /价格|报价/.test(await text()) && /重新确认|再次确认|重新核对/.test(await text()));
      await snap('changed');
      await buy.click();
      step('approved refreshed price');
      await page.locator('#receiver-name').waitFor();
      check('drawer reflects latest', /提交订单\s*¥8\.51/.test(await text()));
    });
    for (const [name, rows] of [
      ['foreign-tenant', [base, { ...other, id: 2 }]],
      ['missing-price', [{ ...base, price: null }]],
      ['string-price', [{ ...base, price: '8.50' }]],
      ['fraction-cent-price', [{ ...base, price: 8.505 }]],
      ['zero-price', [{ ...base, price: 0 }]],
      ['off-sale', [{ ...base, status: 'OFF_SALE' }]],
      ['duplicated-sku', [base, { ...base, price: 9.99 }]],
    ]) {
      await test(browser, name, async ({ card, text, check, buy, step }) => {
        step('invalid catalog must be blocked');
        await wait(async () => await card.count() > 0 || /加载失败|未能核对|暂时无法|重新加载/.test(await text()));
        check('no invalid cards', await card.count() === 0);
        check('no zero-price placeholder', !(await text()).includes('¥0.00'));
        check('cannot open invalid quote', !await buy.isVisible());
      }, rows);
    }
    await test(browser, 'one-cent', async ({ page, check, buy, price, text }) => {
      await buy.waitFor();
      check('one cent displayed', await price('0.01'));
      await buy.click();
      await page.locator('#receiver-name').waitFor();
      check('one cent verified at drawer', /提交订单\s*¥0\.01/.test(await text()));
    }, [{ ...base, price: 0.01 }]);
    await test(browser, 'empty', async ({ text, check, step }) => {
      step('empty response');
      await wait(async () => (await text()).includes('暂无'));
      check('no announced activity', !/特惠|专场|秒杀|下一场/.test(await text()));
    }, []);
    await test(browser, 'device-clock', async ({ page, check, text, buy, snap }) => {
      await buy.waitFor();
      for (const date of ['2026-12-31T23:59:59+08:00', '2027-01-01T00:00:01+08:00', '2020-01-01T00:00:01+08:00']) {
        await page.clock.setFixedTime(new Date(date));
        await page.getByRole('button', { name: '刷新库存' }).click();
        await wait(async () => await buy.isEnabled());
        check('no promotion at ' + date, !/倒计时|秒杀|限时抢|官方认证|已过期/.test(await text()));
      }
      await snap('clock');
    }, [base], 1440);
  } finally {
    await browser.close();
  }
}
main().catch(error => {
  console.error('V24 unexpected', error.name);
  process.exitCode = 1;
}).finally(() => { server.closeAllConnections(); server.close(); });

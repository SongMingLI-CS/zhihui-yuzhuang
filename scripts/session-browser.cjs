/**
 * Browser half of IsolatedSessionIT. Never dump requests, responses, exceptions, storage, screenshots or traces.
 * The harness serves test assets and sends only the QA paths to the isolated Python process.
 */
const fs = require('node:fs');
const http = require('node:http');

// A tiny same-origin test gateway. Forward only the credentials sent by the
// browser. In particular, a credentials:omit request must stay cookie-free.
async function forwardAI(route, origin, path, runId) {
  const req = route.request();
  const inbound = await req.allHeaders();
  const headers = { 'x-fixture-run': runId, 'content-type': 'application/json' };
  for (const key of ['authorization', 'cookie', 'x-csrf-token', 'x-tenant-id']) {
    if (inbound[key]) headers[key] = inbound[key];
  }
  const response = await new Promise((resolve, reject) => {
    const upstream = http.request(origin + path, { method: 'POST', headers, agent: false }, reply => {
      const chunks = [];
      let size = 0;
      reply.on('data', data => {
        size += data.length;
        if (size > 65536) return reply.destroy(new Error('oversized fixture response'));
        chunks.push(data);
      });
      reply.on('error', reject);
      reply.on('end', () => resolve({ status: reply.statusCode, body: Buffer.concat(chunks) }));
    });
    upstream.setTimeout(18000, () => upstream.destroy(new Error('fixture timeout')));
    upstream.on('error', reject);
    upstream.end(req.postDataBuffer() || undefined);
  });
  return route.fulfill({ ...response, contentType: 'application/json', headers: { 'cache-control': 'no-store' } });
}

let phase = 'setup';
let timer;
function stage(name) {
  phase = name;
  clearTimeout(timer);
  timer = setTimeout(() => {
    // Keep this process alive for the parent to stop the browser descendants.
    console.log('BROWSER_STOP timeout-' + phase);
  }, 32000);
}
stage('setup');
function check(condition) {
  if (!condition) throw new Error('fixture assertion');
}

async function run() {
  const [bundle, playwright, chrome] = process.argv.slice(2);
  const { origin, aiOrigin, runId, initial, replacement } = JSON.parse(fs.readFileSync(0, 'utf8'));
  for (const host of [origin, aiOrigin]) check(/^http:\/\/127\.0\.0\.1:[1-9]\d{0,4}$/.test(host));
  check(/^[a-f0-9-]{36}$/.test(runId));
  const { chromium } = require(playwright);
  const browser = await chromium.launch({
    executablePath: chrome, headless: true, args: ['--disable-background-networking', '--no-proxy-server'],
  });
  const times = [];
  let errors = 0;
  const java = new Set([
    '/api/v1/products', '/api/v1/auth/login', '/api/v1/auth/password/change', '/api/v1/auth/csrf',
    '/api/v1/auth/me', '/api/v1/auth/logout', '/api/v1/events/stream', '/api/v1/events/recent',
  ]);
  const controls = new Set(['outage', 'restore', 'disable', 'enable', 'remove-grant',
    'after-exit', 'after-disable', 'after-grant', 'after-expiry']);
  const headers = { 'X-Fixture-Run': runId };
  const context = await browser.newContext({ serviceWorkers: 'block', extraHTTPHeaders: headers });
  try {
    context.setDefaultTimeout(15000);
    context.on('page', tab => tab.on('pageerror', () => { errors++; }));
    await context.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      const path = url.pathname;
      try {
        check(url.origin === origin && (url.search === '' || path === '/api/v1/events/recent'));
        if (['/h5/', '/b/session', '/b/dashboard', '/b/login', '/b/change-password'].includes(path)) {
          return await route.fulfill({ contentType: 'text/html', body:
            '<!doctype html><meta charset="utf-8"><div id="root"></div><script src="/fixture.js"></script>' });
        }
        if (path === '/fixture.js') return await route.fulfill({ path: bundle, contentType: 'text/javascript' });
        if (['/healthz', '/api/v1/healthz', '/ai/v1/healthz', '/favicon.ico'].includes(path)) {
          return await route.fulfill({ status: 404 });
        }
        if (['/ai/v1/qa/ask', '/fixture/legacy/normal', '/fixture/legacy/short'].includes(path)) {
          check(req.method() === 'POST');
          return await forwardAI(route, aiOrigin, path, runId);
        }
        check(java.has(path) || (path.startsWith('/fixture/') && controls.has(path.slice(9))));
        return await route.continue();
      } catch (error) {
        if (path === '/ai/v1/qa/ask') {
          phase += '-bridge-' + (['ECONNRESET', 'ECONNREFUSED', 'ETIMEDOUT'].includes(error?.code)
            ? error.code.toLowerCase() : 'failed');
        }
        errors++;
        await route.abort().catch(() => {});
      }
    });

    const open = async path => {
      const tab = await context.newPage();
      await tab.goto(origin + path);
      await tab.waitForFunction(() => !!window.fixture);
      return tab;
    };
    const client = await open('/b/session');
    const h5 = await open('/h5/');
    const probe = await open('/b/session');
    const qa = '/ai/v1/qa/ask';
    const me = '/api/v1/auth/me';
    const recent = '/api/v1/events/recent';
    const ask = { question: 'fixture' };
    const raw = async (path, expected, options = {}) => {
      const result = await client.evaluate(async ({ path, options }) => {
        const headers = {};
        if (path.endsWith('/stream')) headers.Accept = 'text/event-stream';
        if (options.bearer) headers.Authorization = 'Bearer ' + options.bearer;
        if (options.data) headers['Content-Type'] = 'application/json';
        const response = await fetch(path, {
          headers, method: options.data ? 'POST' : 'GET', body: JSON.stringify(options.data),
          credentials: options.bearer ? 'omit' : 'same-origin',
        });
        const body = response.status === 204 ? {} : await response.json();
        return { status: response.status, code: body.code, data: body.data, value: body.value };
      }, { path, options });
      if (result.status !== expected) {
        phase += '-http-' + path.split('/').at(-1) + '-' + result.status;
      }
      check(result.status === expected);
      if (expected >= 400) {
        check(result.code === ({ 401: 'A1002', 403: 'A1003', 503: 'C5002' })[expected]);
        check(result.data == null);
      }
      if (expected === 200 && !path.startsWith('/fixture/')) check(result.code === '00000');
      return result;
    };
    const control = name => raw('/fixture/' + name, 204, { data: {} });
    const requestQA = async (expected, tenant) => {
      const result = await h5.evaluate(async payload => {
        const api = window.fixture.h5;
        try {
          const reply = await api.askAgri(payload);
          return { status: 200, tenant: reply.answer };
        } catch (e) {
          const error = api.toApiError(e);
          return { status: error.httpStatus, code: error.code };
        }
      }, ask);
      if (result.status !== expected) phase += '-qa-' + result.status;
      check(result.status === expected && result.tenant === tenant);
      if (expected !== 200) check(result.code === ({ 401: 'A1002', 403: 'A1003', 503: 'C5002' })[expected]);
    };
    const login = async (username, password, change = false) => {
      const result = await client.evaluate(async params => {
        const api = window.fixture.admin;
        api.setAccessToken(null);
        const result = await api.login(params);
        const session = await api.fetchMe();
        return { token: result.token, change: result.mustChangePassword,
          name: session.username, readable: document.cookie.includes('yz_session='),
          csrf: !!api.readCsrfCookie(), stored: !!localStorage.getItem('yuzhuang.access_token') };
      }, { username, password });
      check(!result.readable && result.csrf && !result.stored && result.change === change && result.name === username);
      return result.token;
    };
    const noCookies = async () => check(!(await context.cookies()).some(c => ['yz_session', 'yz_csrf'].includes(c.name)));
    const stale = async token => {
      await raw(me, 401, { bearer: token });
      await raw(recent, 401, { bearer: token });
      await raw(qa, 401, { bearer: token, data: ask });
    };
    const startStream = async () => {
      check(await probe.evaluate(() => {
        window.framesSeen = [];
        window.endedAt = null;
        const source = new EventSource(window.fixture.admin.EVENT_STREAM_URL, { withCredentials: true });
        source.addEventListener('event', frame => window.framesSeen.push(JSON.parse(frame.data).aggregateId));
        source.onerror = () => {
          window.endedAt = performance.now();
          source.close();
        };
        return true;
      }));
      await probe.waitForFunction(() => window.framesSeen.includes('ORDBefore') || window.endedAt != null);
      if (!(await probe.evaluate(() => !window.endedAt && !window.framesSeen.includes('ORDOther')))) {
        phase += '-lost-or-foreign';
        check(false);
      }
    };
    const stopped = async tag => {
      const before = await probe.evaluate(() => performance.now());
      await control('after-' + tag);
      await probe.waitForFunction(() => window.endedAt != null, null, { timeout: 7200 });
      const outcome = await probe.evaluate(({ tag, before }) => ({
        after: window.framesSeen.includes('ORDafter-' + tag),
        foreign: window.framesSeen.includes('ORDOther'), ms: Math.max(0, Math.round(window.endedAt - before)),
      }), { tag, before });
      if (outcome.after || outcome.foreign) phase += '-unexpected-frame';
      check(!outcome.after && !outcome.foreign && outcome.ms < 7200);
      times.push(outcome.ms);
    };
    const dashboard = async () => {
      const view = await open('/b/dashboard');
      await view.getByText('SSE 已连接', { exact: false }).waitFor();
      await view.getByText('ORDBefore', { exact: false }).waitFor();
      check(await view.getByText('ORDOther', { exact: false }).count() === 0);
      return view;
    };

    stage('guest-open');
    await requestQA(200, 'global');
    stage('guest-qa-passed');
    await raw(me, 401);
    await raw(recent, 401);
    await raw('/api/v1/events/stream', 401);
    check(await h5.evaluate(async () => Array.isArray(await window.fixture.h5.fetchProducts())));

    stage('first-change');
    const first = await login('village', initial, true);
    const redirect = await open('/b/dashboard');
    await redirect.waitForURL(origin + '/b/change-password');
    await redirect.close();
    await raw(recent, 403);
    await requestQA(403);
    await raw('/api/v1/auth/password/change', 403, { data: { currentPassword: initial, newPassword: replacement } });
    await client.evaluate(async ({ initial, replacement }) =>
      window.fixture.admin.changePassword(initial, replacement), { initial, replacement });
    await noCookies();
    await stale(first);

    stage('concurrent-logins');
    const other = await login('village', replacement);
    const current = await login('village', replacement);
    check(other !== current);
    await requestQA(200, 'fixture-a');
    await raw(qa, 403, { data: ask });
    await raw('/api/v1/auth/logout', 403, { data: {} });
    await raw(me, 200);
    stage('dashboard');
    const view = await dashboard();
    const mirror = await dashboard();
    stage('ambiguous');
    check(await client.evaluate(async token => {
      const api = window.fixture.admin;
      api.setAccessToken(token);
      try { await api.logout(); return false; }
      catch (error) { return api.toApiError(error).httpStatus === 401 && api.getAccessToken() === token; }
      finally { api.setAccessToken(null); }
    }, other));
    check(client.url() === origin + '/b/session');
    await raw(me, 200);
    stage('service-outage');
    await control('outage');
    await requestQA(503);
    const button = view.getByRole('button', { name: '退出登录' });
    const failure = view.waitForResponse(r => r.url() === origin + '/api/v1/auth/logout');
    await button.click();
    check((await failure).status() === 503);
    await view.getByText('退出未确认，请重试').waitFor();
    await raw(me, 200);
    await control('restore');
    await requestQA(200, 'fixture-a');

    stage('logout-stream');
    await startStream();
    const exitResponse = view.waitForResponse(r => r.url() === origin + '/api/v1/auth/logout');
    await button.click();
    check((await exitResponse).status() === 200);
    await stopped('exit');
    await view.waitForURL(origin + '/b/login');
    await mirror.waitForURL(origin + '/b/login');
    await view.close();
    await mirror.close();
    await noCookies();
    await requestQA(200, 'global');
    await stale(current);
    await raw(me, 200, { bearer: other });
    check((await raw(qa, 200, { bearer: other, data: ask })).data.answer === 'fixture-a');

    stage('disable');
    const disabled = await login('village', replacement);
    await startStream();
    stage('disable-status');
    await control('disable');
    stage('disable-close');
    await stopped('disable');
    stage('disable-reject');
    await raw(me, 401);
    await requestQA(401);
    stage('disable-reenable');
    await control('enable');
    await stale(disabled);
    await requestQA(401);
    stage('disable-others');
    await stale(other);

    stage('grant');
    const oldGrant = await login('government', initial);
    await requestQA(200, 'fixture-a');
    await startStream();
    await control('remove-grant');
    await stopped('grant');
    await stale(oldGrant);
    await requestQA(401);
    await login('government', initial);
    check((await raw(recent, 200)).data.length === 0);

    const issueLegacy = async kind => {
      stage('legacy-' + kind + '-issue');
      const result = await raw('/fixture/legacy/' + kind, 200, { data: {} });
      const payload = JSON.parse(Buffer.from(result.value.split('.')[1], 'base64url').toString());
      check(!payload.jti && payload.sub === 'legacy');
      stage('legacy-' + kind + '-cookie');
      await context.addCookies([{ name: 'yz_session', value: result.value, url: origin, httpOnly: true }]);
      await raw('/api/v1/auth/csrf', 200);
      await raw(me, 200);
      await requestQA(200, 'fixture-a');
      return { token: result.value, exp: payload.exp };
    };
    stage('legacy-exit');
    const legacy = await issueLegacy('normal');
    await client.evaluate(() => window.fixture.admin.logout());
    await stale(legacy.token);
    await noCookies();

    stage('expiry');
    const short = await issueLegacy('short');
    stage('expiry-stream');
    await startStream();
    stage('expiry-wait');
    await new Promise(resolve => setTimeout(resolve, Math.max(0, short.exp * 1000 - Date.now() + 40)));
    stage('expiry-closed');
    await stopped('expiry');
    stage('expiry-stale');
    await stale(short.token);
    await requestQA(401);
    stage('expiry-cookie-cleanup');
    await client.evaluate(() => window.fixture.admin.logout());
    await noCookies();
    await requestQA(200, 'global');
    stage('unhandled');
    if (errors) phase += '-errors-' + errors;
    check(errors === 0 && times.length === 4);
  } finally {
    await context.close({ reason: 'fixture-complete' });
    await browser.close();
  }
  clearTimeout(timer);
  console.log('SESSION_OK closedMs=' + times.join(','));
}
run().catch(() => {
  clearTimeout(timer);
  console.log('BROWSER_STOP ' + phase);
  process.exitCode = 1;
});

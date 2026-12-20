// Called only from IsolatedEventStreamIT. All services, cookies and state are ephemeral.
const fs = require('node:fs');
const http = require('node:http');
const assert = require('node:assert/strict');
const { setTimeout: delay } = require('node:timers/promises');
const [bundle, playwright, executable] = process.argv.slice(2);
const { chromium } = require(playwright);
const { ports, runId, cookie } = JSON.parse(fs.readFileSync(0, 'utf8'));
const host = '127.0.0.1';
assert.equal(ports.length, 2);
assert.ok(ports.every(port => Number.isInteger(port) && port > 0 && port <= 65535));
const script = fs.readFileSync(bundle);
const streams = [];
const faults = [];
let selected = 0;
let phase = 'setup';
let polls = 0;
let forbidden = false;
let gate;
let holdPoll = false;
const note = line => process.stdout.write('STREAM_' + line + '\n');
const labels = { PENDING: '待投递', PUBLISHED: '已投递', PROCESSED: '已消费', FAILED: '投递失败' };

async function wait(check, timeout = 10500) {
  const end = Date.now() + timeout;
  do {
    if (await check()) return;
    await delay(60);
  } while (Date.now() < end);
  throw new Error('timeout');
}

async function fixture(action) {
  const response = await fetch('http://' + host + ':' + ports[0] + '/fixture/' + action,
    { method: 'POST', headers: { 'X-Fixture-Run': runId }, signal: AbortSignal.timeout(6000) });
  assert.equal(response.status, 200);
  const rows = await response.json();
  assert.equal(rows.length, 20);
  return rows;
}

// A streaming, non-buffering reverse proxy. No browser input may select an upstream host or port.
const proxy = http.createServer((req, res) => {
  const local = 'http://' + host + ':' + proxy.address().port;
  if (req.method !== 'GET' || req.headers.host !== local.slice(7) || req.headers['x-app-fixture'] !== runId) {
    res.writeHead(403).end();
    return;
  }
  if (req.url === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end('<!doctype html><html lang="zh-CN"><meta charset="utf-8"><div id="root"></div><script src="/app.js"></script></html>');
    return;
  }
  if (req.url === '/app.js') {
    res.writeHead(200, { 'Content-Type': 'application/javascript' }).end(script);
    return;
  }
  const sse = req.url === '/api/v1/events/stream';
  if (!sse && req.url !== '/api/v1/events/recent?limit=60') {
    res.writeHead(404).end();
    return;
  }
  const headers = { 'X-Fixture-Run': runId, cookie: req.headers.cookie || '', accept: req.headers.accept || '*/*' };
  const cursor = req.headers['last-event-id'] || '';
  if (cursor) headers['Last-Event-ID'] = cursor;
  if (req.headers['x-tenant-id']) headers['X-Tenant-Id'] = req.headers['x-tenant-id'];
  const active = { upstream: selected, cursor, res, frames: [], resets: [] };
  if (sse) streams.push(active);
  else polls++;
  const server = http.request({ host, port: ports[selected], path: req.url, headers, agent: false }, source => {
    active.source = source;
    if (source.statusCode !== 200 || !source.headers['cache-control']?.includes('no-store')) {
      faults.push('unexpected-status-or-cache');
    }
    res.writeHead(source.statusCode, {
      'Content-Type': source.headers['content-type'] || 'application/json',
      'Cache-Control': 'no-store',
    });
    let pending = '';
    let duplicated = false;
    source.setEncoding('utf8');
    source.on('data', chunk => {
      pending += chunk;
      if (pending.includes('fixture-redaction-marker') || pending.includes('ORDPrivate') || pending.includes('ORDHidden')) {
        forbidden = true;
      }
      if (!sse) return;
      pending = pending.replaceAll('\r\n', '\n');
      while (pending.includes('\n\n')) {
        const end = pending.indexOf('\n\n') + 2;
        const block = pending.slice(0, end);
        pending = pending.slice(end);
        if (block.includes('event:event\n')) {
          const id = Number(block.match(/^id:(\d+)$/m)?.[1]);
          active.frames.push(id);
          if (id === 109 && !duplicated) {
            res.write(block);
            duplicated = true;
            active.duplicate = true;
          }
        }
        if (block.includes('event:reset\n')) {
          active.resets.push(block.match(/^data:([a-z]+)$/m)?.[1]);
          if (!/^id:$/m.test(block)) faults.push('missing-id-clear');
        }
        res.write(block);
      }
    });
    source.on('end', () => {
      if (!sse && holdPoll) {
        gate = () => res.end(pending);
        holdPoll = false;
      } else res.end(pending);
    });
    source.on('error', () => res.destroy());
  });
  server.on('error', () => res.destroy());
  res.on('close', () => {
    active.source?.destroy();
    server.destroy();
  });
  server.end();
});

async function matches(page, expected) {
  const rows = await page.locator('[aria-label="业务事件流"] li').allInnerTexts();
  return expected.length === rows.length && rows.every((text, i) =>
    text.includes('#' + expected[i].id + ' · ' + expected[i].tenant + ' · ')
      && text.includes(labels[expected[i].status]));
}

async function cursorProbe(value) {
  const response = await fetch('http://' + host + ':' + ports[1] + '/api/v1/events/stream', {
    headers: { Accept: 'text/event-stream', 'Last-Event-ID': value, 'X-Fixture-Run': runId, Cookie: 'yz_session=' + cookie },
    signal: AbortSignal.timeout(6000),
  });
  if (response.status !== 200) {
    assert(response.headers.get('content-type')?.startsWith('application/json'));
    assert.equal((await response.json()).code, 'A1001');
    return response.status;
  }
  const reader = response.body.getReader();
  try {
    const decoder = new TextDecoder();
    let data = '';
    while (!data.includes('\n\n')) {
      const { done, value: part } = await reader.read();
      if (done) break;
      data += decoder.decode(part, { stream: true });
    }
    return data.includes('event:reset\n') && data.includes('id:\n') && data.includes('data:window\n');
  } finally {
    await reader.cancel();
  }
}

async function main() {
  await new Promise(resolve => proxy.listen(0, host, resolve));
  const origin = 'http://' + host + ':' + proxy.address().port;
  const browser = await chromium.launch({ headless: true, executablePath: executable,
    args: ['--disable-background-networking', '--disable-sync', '--no-first-run', '--no-proxy-server',
      '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1'] });
  try {
    const ctx = await browser.newContext({ locale: 'zh-CN', serviceWorkers: 'block', permissions: [],
      extraHTTPHeaders: { 'X-App-Fixture': runId } });
    await ctx.addCookies([{ name: 'yz_session', value: cookie, url: origin, httpOnly: true, sameSite: 'Lax' }]);
    await ctx.route('**/*', route => new URL(route.request().url()).origin === origin
      ? route.continue() : route.abort());
    const page = await ctx.newPage();
    page.on('pageerror', () => faults.push('runtime'));
    page.setDefaultTimeout(5000);
    phase = 'first-snapshot';
    const initial = await fixture('oracle');
    await page.goto(origin, { waitUntil: 'domcontentloaded' });
    await wait(async () => streams[0]?.frames.at(-1) === 107 && await matches(page, initial));
    assert.equal(streams[0].frames.length, 50);
    assert.equal(streams[0].upstream, 0);
    assert.equal(streams[0].cursor, '');
    note('FIRST server=A last=107 frames=50 rows=20');
    phase = 'late-commit';
    const late = await fixture('late');
    const prior = polls;
    await wait(async () => polls > prior && await matches(page, late), 23500);
    assert(!streams[0].frames.includes(106));
    note('LATE low=106 high=107 corrected=1 statusChanged=1');
    phase = 'instance-switch';
    selected = 1;
    streams[0].res.destroy();
    const next = await fixture('new');
    await wait(async () => streams[1]?.duplicate && await matches(page, next));
    assert.equal(streams[1].upstream, 1);
    assert.equal(streams[1].cursor, '107');
    assert.deepEqual(streams[1].frames, [109]);
    note('RESUME server=B cursor=107 received=109 injectedDuplicate=1 rows=20');
    phase = 'window-reset';
    streams[1].res.destroy();
    const gap = await fixture('gap');
    await wait(async () => streams[2]?.resets.includes('window') && await matches(page, gap));
    assert.equal(streams[2].cursor, '109');
    assert.match(await page.locator('body').innerText(), /已重置列表/);
    await wait(() => streams[3]?.frames.at(-1) === 189);
    assert.equal(streams[3].cursor, '');
    note('GAP events=80 reset=window cursorCleared=1 last=189');
    phase = 'shrink';
    holdPoll = true;
    await page.getByRole('button', { name: '刷新业务事件' }).click();
    await wait(() => Boolean(gate));
    const restricted = await fixture('shrink');
    await wait(async () => streams[3]?.resets.includes('scope') && await matches(page, restricted));
    assert.equal(restricted.every(row => row.tenant === 'stream-a'), true);
    gate();
    await wait(async () => streams[4]?.frames.at(-1) === 191 && await matches(page, restricted));
    assert.equal(streams[4].cursor, '');
    assert(await matches(page, restricted));
    assert.equal(forbidden, false);
    assert.deepEqual(faults, []);
    note('SCOPE reset=scope staleSnapshotIgnored=1 forbidden=0 last=191');
    phase = 'bad-cursor';
    assert.equal(await cursorProbe('-1'), 400);
    assert.equal(await cursorProbe('9223372036854775808'), 400);
    phase = 'future-cursor';
    assert.equal(await cursorProbe('900000'), true);
    assert.equal(await cursorProbe('190'), true);
    note('CURSOR invalid=2 futureReset=1 outsideReset=1');
    phase = 'checked-time';
    assert(await matches(page, restricted));
    const text = await page.locator('body').innerText();
    assert.match(text, /最近核对.{0,15}\d\d:\d\d:\d\d/);
    assert.match(text, /授权范围已变化/);
    assert(!text.includes('stream-b'));
    await ctx.close();
    note('DONE checks=passed');
  } finally {
    await browser.close();
  }
}
main().catch(() => {
  note('STOP phase=' + phase + ' streams=' + streams.length + ' polls=' + polls + ' faults=' + faults.length);
  process.exitCode = 1;
}).finally(() => {
  proxy.closeAllConnections();
  proxy.close();
});

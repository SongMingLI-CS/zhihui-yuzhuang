// Run offline with node --test tests/pwa-cache-upgrade.cjs.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

test('generated worker imports the cleanup and activation awaits only the retired catalog', async () => {
  const root = path.join(__dirname, '..');
  const config = fs.readFileSync(path.join(root, 'vite.config.ts'), 'utf8');
  assert.match(config, /importScripts:\s*\[\s*'retire-product-cache\.js'\s*\]/);
  assert.match(config, /runtimeCaching:\s*\[\s*\]/);

  const keep = ['yuzhuang-products-backup', 'other-shop', 'workbox-precache-v2'];
  const stores = new Set([...keep, 'yuzhuang-products']);
  const calls = [];
  let activate;
  const self = {
    caches: { delete: async name => { calls.push(name); return stores.delete(name); } },
    addEventListener(type, listener) {
      assert.equal(type, 'activate');
      activate = listener;
    },
  };
  const script = fs.readFileSync(path.join(root, 'public/retire-product-cache.js'), 'utf8');
  vm.runInNewContext(script, { self });
  assert.equal(calls.length, 0);
  for (let attempt = 0; attempt < 2; attempt++) {
    let completion;
    activate({ waitUntil(promise) { completion = promise; } });
    assert.equal(typeof completion?.then, 'function');
    await completion;
    assert.deepEqual([...stores], keep);
    assert.equal(calls.length, attempt + 1);
    assert.equal(calls[attempt], 'yuzhuang-products');
  }
});

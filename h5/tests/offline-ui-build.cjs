// Test-only H5 fixture builder. No .env, production configuration, or service worker.
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '..');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const shops = { a: 'tenant_yuzhuang_001', b: 'fixture-shop-b' };

async function buildFixture(shop, dest, { esbuild, postcss, tailwind, theme, plugins = [] }) {
  assert(Object.hasOwn(shops, shop) && path.isAbsolute(dest) && fs.readdirSync(dest).length === 0);
  const config = [
    'export const TENANT_ID=' + JSON.stringify(shops[shop]) + ',API_BASE="/api/v1",AI_BASE="/ai/v1",',
    'AI_STREAMING_ENABLED=false,DEMO_MODE=false,ORDER_SOURCE="H5_PRIVATE",',
    'DEMO_RECEIVER={recipientName:"",phone:"",detailedAddress:""},',
    'ORDER_CREDENTIALS_KEY="offline-ui-fixture",AGRI_QUICK_QUESTIONS=[];',
  ].join('');
  const bundle = await esbuild.build({
    entryPoints: [path.join(root, 'src/main.tsx')], absWorkingDir: root, bundle: true,
    write: false, format: 'esm', platform: 'browser', target: 'es2020', jsx: 'automatic',
    minify: true, logLevel: 'silent', define: { 'import.meta.env': '{}', 'process.env.NODE_ENV': '"production"' },
    plugins: [{
      name: 'offline-shop',
      setup(b) {
        b.onLoad({ filter: /[/\\]src[/\\]config\.ts$/ }, () => ({ contents: config, loader: 'ts' }));
        b.onLoad({ filter: /\.css$/ }, () => ({ contents: '', loader: 'js' }));
      },
    }, ...plugins],
  });
  const css = (await postcss([tailwind({
    ...theme, content: [path.join(root, 'src/**/*.tsx').replaceAll('\\', '/')],
  })]).process(read('src/index.css'), { from: undefined })).css;
  const html = read('index.html').replace('%BASE_URL%', '/h5/').replace('/src/main.tsx', '/h5/assets/app.js')
    .replace('</head>', '<link href="/h5/assets/app.css" rel="stylesheet"></head>');
  fs.mkdirSync(path.join(dest, 'assets'));
  const assets = { 'index.html': html, 'assets/app.js': bundle.outputFiles[0].contents,
    'assets/app.css': css, 'favicon.svg': read('public/favicon.svg') };
  for (const [file, data] of Object.entries(assets)) fs.writeFileSync(path.join(dest, file), data, { flag: 'wx' });
  return { config, assets };
}

async function main() {
  const out = process.argv[2];
  assert(out && path.isAbsolute(out) && !fs.existsSync(out), 'Use a new absolute output path');
  const relative = path.relative(path.dirname(root), out);
  assert(path.isAbsolute(relative) || relative.startsWith('..' + path.sep), 'Output must be outside the repository');
  const tools = {
    esbuild: require('esbuild'), postcss: require('postcss'), tailwind: require('tailwindcss'),
    theme: (await import(pathToFileURL(path.join(root, 'tailwind.config.js')).href)).default,
  };
  fs.mkdirSync(out);
  for (const name of ['a', 'b', 'checks']) fs.mkdirSync(path.join(out, name));
  for (const shop of Object.keys(shops)) await buildFixture(shop, path.join(out, shop), tools);
}

module.exports = { buildFixture };
if (require.main === module) main().catch(error => { console.error('V24 build failed', error.name); process.exitCode = 1; });

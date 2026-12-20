// Offline component fixture. Uses already available web dependencies, never package installation.
const fs = require('node:fs');
const path = require('node:path');
const { createRequire } = require('node:module');

const web = path.resolve(__dirname, '../web');
const load = createRequire(path.join(web, 'package.json'));
const output = process.argv[2];
if (!output || !path.isAbsolute(output)) throw new Error('Provide an unused absolute output path');
const build = load('esbuild');
const source = [
  'import {createRoot} from "react-dom/client";',
  'import {LiveEventFeed} from "@/components/dashboard/LiveEventFeed";',
  'createRoot(document.getElementById("root")).render(<LiveEventFeed />);',
].join('\n');

// Only the isolated fixture origin is permitted. The header must not widen the actor's grants.
const standins = {
  config: 'export const API_BASE="/api/v1",AI_BASE="/ai/v1",GATEWAY_BASE="",BASE_PATH="/b",AI_QA_TIMEOUT=4000,AI_MARKETING_TIMEOUT=4000;',
  tenant: 'export const getTenant=()=>({id:"stream-c"});',
};
build.build({
  stdin: { contents: source, resolveDir: web, loader: 'tsx' },
  bundle: true, platform: 'browser', write: false, jsx: 'automatic', target: 'es2020',
  define: { 'process.env.NODE_ENV': '"production"' },
  nodePaths: (process.env.NODE_PATH || '').split(path.delimiter).filter(Boolean),
  alias: { '@': path.join(web, 'src') },
  plugins: [{ name: 'fixture', setup(api) {
    api.onResolve({ filter: /^\.\/(config|tenant)$/ }, args => ({
      path: args.path.slice(2), namespace: 'standin',
    }));
    api.onLoad({ namespace: 'standin', filter: /.*/ }, args => ({ contents: standins[args.path] }));
  } }],
}).then(result => {
  const data = result.outputFiles[0].contents;
  fs.writeFileSync(output, data, { flag: 'wx' });
  console.log('STREAM_BUNDLE bytes=' + data.length);
}).catch(() => { process.exitCode = 1; });

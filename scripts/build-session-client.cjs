/** Offline component bundle for IsolatedSessionIT. Requires already provisioned web and H5 dependencies. */
const fs = require('node:fs');
const path = require('node:path');
const adapters = {
  'next/link': 'export default "a";',
  'next/navigation': 'const router={replace(path){location.replace("/b"+path)}};' +
    'export const useRouter=()=>router;export const usePathname=()=>location.pathname.slice(2);',
};
const options = {
  bundle: true, write: false, format: 'esm', platform: 'browser', target: 'es2020', jsx: 'automatic',
  minify: true, define: { 'process.env': '{}', 'import.meta.env': '{}', 'process.env.NODE_ENV': '"production"' },
};
module.exports = { adapters, options };

async function build() {
  const [esbuildPath, output] = process.argv.slice(2);
  if (!esbuildPath || !output || !path.isAbsolute(esbuildPath) || !path.isAbsolute(output)) {
    throw new Error('Supply absolute esbuild package and new output file paths.');
  }
  const root = path.resolve(__dirname, '..');
  const dir = fs.realpathSync(path.dirname(output));
  const relative = path.relative(root, dir);
  if (!path.isAbsolute(relative) && !relative.startsWith('..' + path.sep) && relative !== '..') {
    throw new Error('Use an output directory outside the project.');
  }
  const result = await require(esbuildPath).build({
    ...options, entryPoints: [path.join(__dirname, 'session-client.jsx')],
    alias: { '@': path.join(root, 'web', 'src') },
    nodePaths: [path.join(root, 'web', 'node_modules'), path.join(root, 'h5', 'node_modules')],
    plugins: [{ name: 'test-navigation', setup(builder) {
      builder.onResolve({ filter: /^next\/(link|navigation)$/ }, ({ path }) => ({ path, namespace: 'adapter' }));
      builder.onLoad({ filter: /.*/, namespace: 'adapter' }, ({ path }) => ({ contents: adapters[path] }));
    } }],
  });
  if (result.outputFiles.length !== 1) throw new Error('Unexpected browser output.');
  fs.writeFileSync(path.join(dir, path.basename(output)), result.outputFiles[0].contents, { flag: 'wx' });
}

if (require.main === module) build().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});

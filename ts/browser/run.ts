// The library's tests in headless Chromium, Firefox and WebKit, each test file as Node runs it (npm test).
//
//   nix develop .#browser --command bash -c 'cd ts && npm ci && npm run test:browser'
//
// The dev shell .#browser has the browsers playwright-core drives (nixpkgs' playwright-driver.browsers, which is
// why playwright-core is held to nixpkgs' version). A server on a free port serves ts/ and the vector files; the
// page maps the Node modules the tests import to browser/node.ts, fetches the vector files, imports each
// dist/test/*.test.js and runs the tests that file declared.

import { readFileSync, readdirSync, statSync } from "node:fs";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { dirname, extname, join, normalize } from "node:path";
import { fileURLToPath } from "node:url";
import { chromium, firefox, webkit, type BrowserType } from "playwright-core";

// dist/browser/run.js is two folders below ts/
const ts = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const vectors = join(ts, "..", "vectors");
const testFiles = readdirSync(join(ts, "dist", "test")).filter((f) => f.endsWith(".test.js")).sort();
// The vector files, and those of vectors/resolve/ and vectors/limits/, as paths under vectors/.
const vectorFiles = [
  ...readdirSync(vectors).filter((f) => f.endsWith(".json")),
  ...["resolve", "limits"].flatMap((dir) => readdirSync(join(vectors, dir)).filter((f) => f.endsWith(".json")).map((f) => `${dir}/${f}`)),
].sort();

const shims: Record<string, string> = {
  "/node/test.js": 'export { test } from "/dist/browser/node.js";',
  "/node/assert.js": 'export { assert as default } from "/dist/browser/node.js";',
  "/node/fs.js": 'export { readFileSync, readdirSync } from "/dist/browser/node.js";',
  "/node/path.js": 'export { dirname, join } from "/dist/browser/node.js";',
  "/node/url.js": 'export { fileURLToPath } from "/dist/browser/node.js";',
};

const imports = {
  "node:test": "/node/test.js",
  "node:assert/strict": "/node/assert.js",
  "node:fs": "/node/fs.js",
  "node:path": "/node/path.js",
  "node:url": "/node/url.js",
  "@bufbuild/protobuf": "/node_modules/@bufbuild/protobuf/dist/esm/index.js",
  "@bufbuild/protobuf/codegenv2": "/node_modules/@bufbuild/protobuf/dist/esm/codegenv2/index.js",
};

const page = `<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>encode tests</title>
<script type="importmap">${JSON.stringify({ imports })}</script>
<script type="module">
import { files, tests } from "/dist/browser/node.js";
const results = [];
try {
  for (const f of ${JSON.stringify(vectorFiles)}) files.set("/vectors/" + f, new Uint8Array(await (await fetch("/vectors/" + f)).arrayBuffer()));
  for (const f of ${JSON.stringify(testFiles)}) {
    const from = tests.length;
    await import("/dist/test/" + f);
    for (const t of tests.slice(from)) {
      try {
        await t.body();
        results.push({ file: f, name: t.name, error: null });
      } catch (e) {
        results.push({ file: f, name: t.name, error: e && e.stack ? (e.stack.includes(String(e)) ? e.stack : String(e) + "\\n" + e.stack) : String(e) });
      }
    }
  }
  window.results = results;
} catch (e) {
  window.results = [...results, { file: "", name: "the page", error: String(e && e.stack || e) }];
}
</script></head><body></body></html>`;

const types: Record<string, string> = { ".js": "text/javascript", ".json": "application/json", ".html": "text/html" };

const server = createServer((req, res) => {
  const path = decodeURIComponent(new URL(req.url ?? "/", "http://localhost").pathname);
  const send = (body: string | Uint8Array, type: string): void => {
    res.writeHead(200, { "content-type": type });
    res.end(body);
  };
  if (path === "/") return send(page, types[".html"]!);
  if (shims[path] !== undefined) return send(shims[path]!, types[".js"]!);
  const file = path.startsWith("/vectors/") ? join(vectors, normalize(path.slice("/vectors/".length))) : join(ts, normalize(path));
  if (!file.startsWith(path.startsWith("/vectors/") ? vectors : ts)) {
    res.writeHead(403).end();
    return;
  }
  try {
    if (statSync(file).isFile()) return send(readFileSync(file), types[extname(file)] ?? "application/octet-stream");
  } catch {
    // not a file: answered below
  }
  res.writeHead(404).end();
});

await new Promise<void>((done) => server.listen(0, "127.0.0.1", done));
const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}/`;

interface Result {
  file: string;
  name: string;
  error: string | null;
}

let failed = 0;
for (const [name, type] of [["chromium", chromium], ["firefox", firefox], ["webkit", webkit]] as [string, BrowserType][]) {
  const browser = await type.launch();
  try {
    const p = await browser.newPage();
    const errors: string[] = [];
    p.on("pageerror", (e) => errors.push(String(e)));
    await p.goto(url);
    await p.waitForFunction(() => (window as unknown as { results?: unknown }).results !== undefined, undefined, { timeout: 120000 });
    const results = (await p.evaluate(() => (window as unknown as { results: Result[] }).results)) as Result[];
    const bad = results.filter((r) => r.error !== null);
    console.log(`${name} ${browser.version()}: ${results.length - bad.length} of ${results.length} tests pass`);
    for (const r of bad) console.log(`  FAIL ${r.file}: ${r.name}\n    ${r.error!.replace(/\n/g, "\n    ")}`);
    for (const e of errors) console.log(`  page error: ${e}`);
    if (results.length === 0) console.log("  no tests ran");
    failed += bad.length + errors.length + (results.length === 0 ? 1 : 0);
  } finally {
    await browser.close();
  }
}
server.close();
if (failed > 0) {
  console.log(`${failed} failures`);
  process.exit(1);
}

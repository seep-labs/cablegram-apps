// The legacy bundle as a 2018 LG TV sees it (webOS 4 ~ Chromium 53): every built file has to parse at that engine's language
// level, and the app and its Telegram part have to start without the browser features that came later. No old browser is used:
// today's Chrome runs the legacy files with those features taken away first, so layout and video are not covered.
// Usage: node scripts/e2e-old-engine.mjs [--live]
//   --live  also agrees a new key with Telegram's server (no account, an invalid app id), as a TV's first sign-in does
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { parse } from "acorn";
import { chromium } from "playwright-core";

const app = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const root = path.join(app, "build/e2e-old-engine");
const chrome = process.env.CHROME_PATH || chromium.executablePath();
if (!fs.existsSync(chrome)) { console.error("Chrome for Testing not found; set CHROME_PATH"); process.exit(2); }
let failed = false;
const check = (ok, what) => { console.log(`${ok ? "ok  " : "FAIL"} ${what}`); if (!ok) failed = true; };

const built = spawnSync("npx", ["vite", "build", "--outDir", root, "--emptyOutDir"], { cwd: app, encoding: "utf8", env: { ...process.env, VITE_API_BASE: "http://127.0.0.1:9", VITE_TG_DIRECT: "1" } });
if (built.status !== 0) { console.error(built.stdout, built.stderr); process.exit(1); }

const files = fs.readdirSync(path.join(root, "assets")).filter((f) => f.endsWith(".js"));
for (const f of files.filter((f) => f.includes("-legacy"))) {
  let error = "";
  try { parse(fs.readFileSync(path.join(root, "assets", f), "utf8"), { ecmaVersion: 2016, sourceType: "script" }); } catch (e) { error = `: ${e.message}`; }
  check(!error, `${f.replace(/-legacy.*/, "")} parses as ES2016${error}`);
}

/** Runs before anything else in the page: what Chromium 53 did not have yet. */
function forget() {
  const drop = (o, ...names) => names.forEach((n) => { if (o) delete o[n]; });
  const P = (n) => window[n] && window[n].prototype;
  drop(Object, "entries", "values", "getOwnPropertyDescriptors", "fromEntries", "hasOwn", "groupBy");
  drop(String.prototype, "padStart", "padEnd", "trimStart", "trimEnd", "matchAll", "replaceAll", "at", "isWellFormed", "toWellFormed");
  drop(Array.prototype, "flat", "flatMap", "at", "findLast", "findLastIndex", "toSorted", "toReversed", "toSpliced", "with");
  drop(Object.getPrototypeOf(Uint8Array.prototype), "at", "findLast", "findLastIndex", "toSorted", "toReversed", "with");
  drop(Promise, "allSettled", "any", "withResolvers", "try"); drop(Promise.prototype, "finally");
  drop(Symbol, "asyncIterator", "matchAll"); drop(P("Symbol"), "description");
  drop(P("Blob"), "arrayBuffer", "text", "stream");
  drop(P("Element"), "append", "prepend", "before", "after", "replaceWith", "replaceChildren", "toggleAttribute", "getAttributeNames");
  drop(P("CharacterData"), "before", "after", "replaceWith"); drop(P("Document"), "append", "prepend", "replaceChildren");
  drop(P("DocumentFragment"), "append", "prepend", "replaceChildren"); drop(P("Node"), "getRootNode");
  drop(P("DOMTokenList"), "replace"); drop(P("SourceBuffer"), "changeType"); drop(P("Response"), "body"); drop(P("Crypto"), "randomUUID");
  drop(window, "BigInt", "BigInt64Array", "BigUint64Array", "AbortController", "AbortSignal", "queueMicrotask", "structuredClone",
    "SharedArrayBuffer", "Atomics", "WebAssembly", "ResizeObserver", "BroadcastChannel", "ReadableStream", "WritableStream", "TransformStream",
    "WeakRef", "FinalizationRegistry", "customElements", "visualViewport", "requestIdleCallback", "CompressionStream", "DecompressionStream", "globalThis");
}

const server = http.createServer((req, res) => {
  const p = path.join(root, new URL(req.url, "http://x").pathname.replace(/\/$/, "/index.html"));
  if (!fs.existsSync(p)) { res.writeHead(404).end(); return; }
  if (!p.endsWith("index.html")) { res.writeHead(200, { "content-type": p.endsWith(".js") ? "text/javascript" : p.endsWith(".css") ? "text/css" : "application/octet-stream" }); fs.createReadStream(p).pipe(res); return; }
  // An engine without modules skips type="module" and runs the nomodule scripts.
  const html = fs.readFileSync(p, "utf8").replace(/<script type="module"[\s\S]*?<\/script>/g, "").replace(/<script nomodule/g, "<script")
    .replace("<head>", `<head><script>(${forget})()</script>`);
  res.writeHead(200, { "content-type": "text/html" }).end(html);
});
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const browser = await chromium.launch({ executablePath: chrome });
try {
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 } });
  const errors = [], logs = [];
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("console", (m) => logs.push(m.text()));
  // Straight over the debugging protocol: Playwright's own evaluate() needs features this page no longer has.
  const cdp = await page.context().newCDPSession(page);
  const run = async (fn, arg) => {
    const { result, exceptionDetails } = await cdp.send("Runtime.evaluate", { expression: `(${fn})(${JSON.stringify(arg) ?? ""}).then(JSON.stringify)`, awaitPromise: true, returnByValue: true });
    if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
    return JSON.parse(result.value);
  };
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.waitForTimeout(2500);
  const seen = await run(async () => ({ text: document.body.innerText.replace(/\s+/g, " "), bigint: typeof window.BigInt, abort: String(window.AbortController).slice(0, 40) }));
  check(seen.bigint === "undefined" && !/native code/.test(seen.abort), "the newer features are gone");
  check(/Pair this TV|Can't|Couldn|Try again/i.test(seen.text), `the app starts (${seen.text.slice(0, 80)})`);
  const chunk = files.find((f) => /^telegram-legacy/.test(f));
  const loaded = await run(async (f) => {
    try { const all = await window.System.import(`./assets/${f}`); window.__tg = [all].concat(Object.keys(all).map((k) => all[k])).find((m) => m && m.prepareSignIn); return Object.keys(window.__tg || {}); } catch (e) { return String(e && e.stack || e); }
  }, chunk);
  check(Array.isArray(loaded) && loaded.includes("prepareSignIn"), `the Telegram part loads (${Array.isArray(loaded) ? `${loaded.length} exports` : loaded})`);
  if (process.argv.includes("--live") && Array.isArray(loaded)) {
    const t = Date.now();
    const result = await run(() => window.__tg.prepareSignIn({ apiId: 1, apiHash: "0" }).then(() => "connected", (e) => `${e.name}: ${e.message} ${e.errorMessage || ""} ${e.stack}`));
    console.log(logs.join("\n"));
    check(result === "connected", `a new key is agreed with Telegram in ${Date.now() - t} ms (${result})`);
  }
  check(errors.length === 0, `no script error ${errors.join(" | ")}`);
} finally {
  await browser.close();
  server.close();
}
process.exit(failed ? 1 : 0);

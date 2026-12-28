// Stages the "Cablegram Test" LG app into build/webos-probe: a page that tests, step by step, where the normal app stops on a
// TV with a black screen (platforms/webos-probe). It installs beside the normal app. Test 1 is this checkout's app as one
// plain script: the code a webOS 5+ TV gets (modernTargets in vite.config.ts), without module loading, which file:// refuses.
// Usage: node scripts/package-webos-probe.mjs, then: npx -p @webos-tools/cli ares-package build/webos-probe -o build
import { cpSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { parse } from "acorn";
import { build, loadConfigFromFile } from "vite";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const out = join(root, "build/webos-probe");
process.chdir(root);
process.env.VITE_TG_DIRECT = "1";
rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });
const { config } = await loadConfigFromFile({ command: "build", mode: "production" }, join(root, "vite.config.ts"));
const skipped = /^(vite:legacy|cablegram-security-headers)/;
await build({
  ...config, configFile: false, root, logLevel: "warn",
  plugins: config.plugins.flat(Infinity).filter((p) => p && !skipped.test(p.name)),
  build: {
    ...config.build, outDir: join(out, "app"), target: "chrome64", cssTarget: "chrome64", modulePreload: false, chunkSizeWarningLimit: 4000,
    rollupOptions: { output: { format: "iife", inlineDynamicImports: true, entryFileNames: "assets/app.js" } },
  },
});

const page = join(out, "app/index.html");
const html = readFileSync(page, "utf8")
  .replace(/\s*<script type="module"[^>]*><\/script>/, "")
  .replace(/ crossorigin/g, "")
  .replace("<body>", '<body>\n  <script src="../app-log.js"></script>')
  .replace("</body>", '  <script src="./assets/app.js"></script>\n</body>');
if (/type="module"/.test(html) || !html.includes("app-log.js") || !html.includes("assets/app.js")) throw new Error("index.html no longer looks as expected");
writeFileSync(page, html);
parse(readFileSync(join(out, "app/assets/app.js"), "utf8"), { ecmaVersion: 2019, sourceType: "script" }); // webOS 6 is Chromium 79

for (const f of ["appinfo.json", "index.html", "probe.js", "app-log.js"]) {
  if (f.endsWith(".js")) parse(readFileSync(join(root, "platforms/webos-probe", f), "utf8"), { ecmaVersion: 5 });
  cpSync(join(root, "platforms/webos-probe", f), join(out, f));
}
for (const f of ["icon.png", "largeIcon.png"]) cpSync(join(root, "platforms/webos-hosted", f), join(out, f));
mkdirSync(join(out, "legal"));
for (const f of ["LICENSE", "NOTICE"]) cpSync(join(root, "../..", f), join(out, "legal", f));
console.log(`Staged ${out}`);

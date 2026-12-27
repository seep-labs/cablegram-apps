import legacy from "@vitejs/plugin-legacy";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { securityHeaders } from "./csp";
import { oldEngineRegex } from "./old-engines";
import { defineConfig, loadEnv, type Plugin } from "vite";

// Old TV browsers (Tizen 5 ~ Chromium 69, webOS 4 ~ Chromium 53) lack <script type="module">, so the build ships a
// legacy (nomodule, polyfilled) bundle and relative asset paths.
/** Ships the repository's LICENSE and NOTICE as legal/ in the build, so the app and every package carry them (the Android apps pack the same two files). */
const legalFiles = (): Plugin => ({
  name: "cablegram-legal-files",
  generateBundle() {
    for (const name of ["LICENSE", "NOTICE"]) {
      this.emitFile({ type: "asset", fileName: `legal/${name}`, source: readFileSync(fileURLToPath(new URL(`../../${name}`, import.meta.url))) });
    }
  },
});

export default defineConfig(({ mode }) => ({
  base: "./",
  // plugin-legacy's inline module detector checks up to Chrome 64 features (import.meta.url, dynamic import, async
  // generator), so modernTargets must be chrome >= 64 (otherwise webOS 5 / Chromium 68 and webOS 6 / Chromium 79 pass
  // the detector and then fail with SyntaxError on Chrome 80's `??` / `?.`).
  plugins: [oldEngineRegex(), legacy({ targets: ["chrome >= 53"], modernTargets: ["chrome >= 64"] }), legalFiles(), securityHeaders()],
  // GramJS (loaded only in VITE_TG_DIRECT builds) refers to Node's `global`.
  // An explicit constant, so builds without VITE_TG_DIRECT=1 drop the Telegram chunk instead of shipping it unused.
  define: {
    global: "window",
    "import.meta.env.VITE_TG_DIRECT": JSON.stringify(loadEnv(mode, process.cwd(), "VITE_").VITE_TG_DIRECT ?? ""),
    "import.meta.env.VITE_SENTRY_DSN": JSON.stringify(loadEnv(mode, process.cwd(), "VITE_").VITE_SENTRY_DSN ?? ""),
  },
  resolve: {
    alias: [
      // Only for scripts/e2e-engine.mjs: a signed-in Telegram without a Telegram account.
      ...(process.env.E2E_FAKE_TELEGRAM === "1" ? [{ find: /^\.\/telegram$/, replacement: fileURLToPath(new URL("./scripts/fake-telegram.ts", import.meta.url)) }] : []),
      ...["util", "events"].map((name) => ({ find: new RegExp(`^${name}$`), replacement: fileURLToPath(new URL(`./src/shims/${name}.ts`, import.meta.url)) })),
      // GramJS ships its own pure-JS crypto (AES, plus WebCrypto for SHA and PBKDF2) for browsers; Node's `crypto` is not there.
      { find: /^crypto$/, replacement: fileURLToPath(new URL("./node_modules/telegram/crypto/crypto.js", import.meta.url)) },
    ],
  },
  build: { outDir: "dist", assetsInlineLimit: 0 },
  test: { environment: "node" },
}));

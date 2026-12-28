// Headless check of the whole TV app against the mock control plane: pairs, opens a title whose relay copy is an MKV
// with two audio tracks and an embedded SRT, and checks that the tv-media engine plays it, switches audio and shows the
// embedded subtitle. Needs Chrome for Testing (CHROME_PATH or the Playwright cache) and the tv-media fixtures
// (npm run fixtures in libs/tv-media). Usage: node scripts/e2e-engine.mjs
import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright-core";

const here = path.dirname(fileURLToPath(import.meta.url));
const app = path.resolve(here, "..");
const fixture = path.resolve(app, "../../libs/tv-media/fixtures/mkv-demo.mkv");
function findChrome() {
  if (process.env.CHROME_PATH) return process.env.CHROME_PATH;
  const cache = path.join(os.homedir(), "Library/Caches/ms-playwright");
  const dirs = fs.existsSync(cache) ? fs.readdirSync(cache).filter((d) => /^chromium-\d+$/.test(d)).sort((a, b) => Number(b.slice(9)) - Number(a.slice(9))) : [];
  for (const d of dirs) {
    const p = path.join(cache, d, "chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing");
    if (fs.existsSync(p)) return p;
  }
  return "";
}
const chrome = findChrome();
if (!fs.existsSync(fixture)) { console.error(`missing ${fixture}; run npm run fixtures in libs/tv-media`); process.exit(2); }
if (!chrome) { console.error("Chrome for Testing not found; set CHROME_PATH"); process.exit(2); }

const MOCK_PORT = 8788;
const failures = [];
const check = (ok, what) => { console.log(`${ok ? "ok  " : "FAIL"} ${what}`); if (!ok) failures.push(what); };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn, ms = 15000, what = "condition") {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* page navigating */ } await sleep(100); }
  throw new Error(`timed out waiting for ${what}`);
}

const build = (extra = {}) => {
  const r = spawnSync("npx", ["vite", "build", "--outDir", "dist-mock"], { cwd: app, env: { ...process.env, VITE_API_BASE: `http://localhost:${MOCK_PORT}`, ...extra }, encoding: "utf8" });
  if (r.status !== 0) { console.error(r.stdout, r.stderr); process.exit(1); }
};
build();

let mock = null;
const startMock = async (file) => {
  mock?.kill();
  mock = spawn("node", ["scripts/mock-api.mjs", String(MOCK_PORT)], { cwd: app, env: { ...process.env, MOCK_VIDEO: file }, stdio: "ignore" });
  await until(() => fetch(`http://localhost:${MOCK_PORT}/api/me`).then((r) => r.ok), 5000, "mock API");
};
const root = path.join(app, "dist-mock");
const types = { ".js": "text/javascript", ".css": "text/css", ".html": "text/html", ".png": "image/png", ".svg": "image/svg+xml" };
// The page gets the policy tv.cablegram.app sends (dist/_headers), so a change that would break under it fails here.
const policy = () => /Content-Security-Policy: (.*)/.exec(fs.readFileSync(path.join(root, "_headers"), "utf8"))[1];
const server = http.createServer((req, res) => {
  let p = path.join(root, (req.url ?? "/").split("?")[0]);
  if (p.endsWith("/")) p += "index.html";
  if (!fs.existsSync(p)) { res.writeHead(404).end(); return; }
  res.writeHead(200, { "content-type": types[path.extname(p)] ?? "application/octet-stream", "content-security-policy": policy() });
  fs.createReadStream(p).pipe(res);
});
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const browser = await chromium.launch({ executablePath: chrome, args: ["--autoplay-policy=no-user-gesture-required"] });
try {
  await startMock(fixture);
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 } });
  page.on("pageerror", (e) => console.log("[pageerror]", e.message));
  page.on("console", (m) => { if (/Content Security Policy/.test(m.text())) check(false, `no CSP violation (${m.text().slice(0, 200)})`); });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);

  await until(() => page.evaluate(() => /Who's watching/.test(document.body.innerText)), 10000, "profile screen");
  await page.keyboard.press("Enter"); // Mason
  await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
  // Same as OK on that card (a scripted focus() does not leave the library's key handling in a pressable state).
  await page.evaluate(() => [...document.querySelectorAll(".card")].find((e) => /Big Buck Bunny/.test(e.textContent)).onSelect());

  const video = () => page.evaluate(() => { const v = document.querySelector("video"); return v && { t: v.currentTime, paused: v.paused, src: v.currentSrc.slice(0, 5), error: v.error && v.error.message, dur: v.duration }; });
  await until(async () => (await video())?.t > 1, 15000, "playback to start");
  const v0 = await video();
  check(v0.src === "blob:", "plays through the engine (MediaSource blob URL)");
  check(!v0.error, "no media element error");

  // route the element through an analyser so the playing audio can be told apart: 440 Hz vs 880 Hz
  await page.evaluate(() => {
    const v = document.querySelector("video"), ctx = new AudioContext(), src = ctx.createMediaElementSource(v), an = ctx.createAnalyser();
    an.fftSize = 4096; src.connect(an); an.connect(ctx.destination); window.__an = an; void ctx.resume();
  });
  const hz = () => page.evaluate(() => {
    const an = window.__an, bins = new Float32Array(an.frequencyBinCount); an.getFloatFrequencyData(bins);
    let best = 0; for (let i = 1; i < bins.length; i++) if (bins[i] > bins[best]) best = i;
    return bins[best] < -90 ? 0 : (best * an.context.sampleRate) / an.fftSize;
  });
  const near = (a, b) => Math.abs(a - b) < 40;
  await until(async () => near(await hz(), 440), 8000, "440 Hz first audio track");
  check(true, "first audio track plays (440 Hz)");

  // Audio / Subtitles menu: Down shows controls, Down timeline, Down the Audio/Subtitles button, OK opens it.
  for (let i = 0; i < 3; i++) { await page.keyboard.press("ArrowDown"); await sleep(150); }
  await page.keyboard.press("Enter");
  await sleep(300);
  const menuText = await page.evaluate(() => document.querySelector(".player-menu")?.innerText.replace(/\s+/g, " "));
  check(/English/.test(menuText ?? "") && /German/.test(menuText ?? ""), `audio menu lists both tracks by language (${menuText})`);
  check(/English · in file/.test(menuText ?? ""), "subtitle menu lists the embedded track");

  const before = (await video()).t;
  await page.keyboard.press("ArrowDown"); await sleep(150);
  await page.keyboard.press("Enter");
  await until(async () => near(await hz(), 880), 10000, "880 Hz after switching audio");
  const after = await video();
  check(true, "switching audio plays the second track (880 Hz)");
  check(after.t >= before && after.t < before + 8 && !after.paused, `playback continued at ${after.t.toFixed(1)} s, not from 0`);

  // embedded subtitle: Right = subtitles section, Down = first track after Off, OK = select
  await page.keyboard.press("ArrowRight"); await sleep(150);
  await page.keyboard.press("ArrowDown"); await sleep(150);
  await page.keyboard.press("Enter"); await sleep(200);
  await page.keyboard.press("Escape"); // back out of the menu
  await page.evaluate(() => { document.querySelector("video").currentTime = 1.5; });
  const line = () => page.evaluate(() => document.querySelector(".subtitle-line")?.innerText);
  await until(async () => /Hello world/.test((await line()) ?? ""), 8000, "embedded subtitle text");
  check(true, "embedded SRT subtitle is drawn at 1.5 s");
  await page.evaluate(() => { document.querySelector("video").currentTime = 5; });
  await until(async () => /Second line\s*with a break/.test(((await line()) ?? "").replace(/\n/g, " ")), 8000, "second cue");
  check(true, "seek to 5 s shows the next cue");

  // A format the engine cannot mux (VP9 here) falls back to the TV's own player instead of failing.
  const vp9 = path.resolve(app, "../../libs/tv-media/fixtures/webm-vp9-opus.webm");
  if (fs.existsSync(vp9)) {
    await startMock(vp9);
    await page.goto(`http://127.0.0.1:${server.address().port}/`);
    // the paired profile opens by itself on a return visit
    await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
    await page.evaluate(() => [...document.querySelectorAll(".card")].find((e) => /Big Buck Bunny/.test(e.textContent)).onSelect());
    await until(async () => (await video())?.t > 1, 15000, "fallback playback to start");
    const f = await video();
    check(f.src === "http:", `unsupported codec falls back to the plain player (src ${f.src})`);
    check(!f.error, "fallback plays without error");
  }

  const screenText = () => page.evaluate(() => document.body.innerText.replace(/\s+/g, " "));

  // Private titles: asks for approval on phone, shows waiting card, then plays once approved.
  await startMock(fixture);
  const openPrivate = async () => {
    await page.goto(`http://127.0.0.1:${server.address().port}/`);
    await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
    await page.evaluate(() => [...document.querySelectorAll(".card")].find((e) => /VID-20261018-WA0012/.test(e.textContent)).onSelect());
  };
  await openPrivate();
  await until(async () => /Waiting for approval/.test(await screenText()) && /Allow once/.test(await screenText()), 10000, "waiting for approval card");
  check(true, "private title shows waiting for approval card");
  await until(async () => (await video())?.t > 1, 20000, "private playback to start");
  const vp = await video();
  check(vp.src === "blob:", "private title plays through the engine after approval");

  // Direct Telegram playback (VITE_TG_DIRECT=1 build): without a session the TV says so instead of failing obscurely.
  build({ VITE_TG_DIRECT: "1" });
  await startMock(fixture);

  // Screens on a 1080p TV, driven with the remote: everything that can have focus has to be visible.
  await page.setViewportSize({ width: 1920, height: 1080 });
  const press = async (...keys) => { for (const k of keys) { await page.keyboard.press(k); await sleep(120); } };
  const openLibrary = async () => {
    await page.goto(`http://127.0.0.1:${server.address().port}/`);
    await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
  };
  // Inside every ancestor that clips, and inside the screen.
  const visible = (selector) => page.evaluate((sel) => {
    const el = sel ? document.querySelector(sel) : document.activeElement;
    if (!el) return "missing";
    const r = el.getBoundingClientRect();
    const inside = (b) => r.left >= b.left - 1 && r.right <= b.right + 1 && r.top >= b.top - 1 && r.bottom <= b.bottom + 1;
    if (!r.height || !inside({ left: 0, top: 0, right: innerWidth, bottom: innerHeight })) return "off screen";
    for (let p = el.parentElement; p; p = p.parentElement) if (getComputedStyle(p).overflow !== "visible" && !inside(p.getBoundingClientRect())) return `clipped by .${p.className}`;
    return "ok";
  }, selector);

  // The pairing screen with every button the real server can switch on, on a TV that isn't paired yet, then with Cancel too.
  const pairingButtons = async (paired, expected) => {
    const tv = await browser.newPage({ viewport: { width: 1920, height: 1080 } }); // its own storage
    const json = (body) => (route) => route.fulfill({ json: body, headers: { "access-control-allow-origin": "*" } });
    const buttons = () => tv.evaluate(() => [...document.querySelectorAll(".pairing .btn")].map((e) => e.textContent));
    await tv.route("**/api/auth/methods", json({ tv_reviewer_email: "reviewer@example.com", telegram_bot: { username: "example_bot" } }));
    if (!paired) await tv.route("**/api/auth/device/m1", json({ status: "pending" }));
    await tv.goto(`http://127.0.0.1:${server.address().port}/`);
    if (paired) {
      await until(() => tv.evaluate(() => /Who's watching/.test(document.body.innerText)), 10000, "profile screen");
      await tv.route("**/api/auth/device/m1", json({ status: "pending" }));
      await tv.evaluate(() => document.querySelector(".add-tile").onSelect());
    }
    await until(async () => (await buttons()).length > 0, 10000, "pairing screen");
    const seen = {};
    const look = async () => {
      await sleep(300); // the focused button grows
      const [label, problem] = await tv.evaluate(() => {
        const el = document.activeElement;
        const a = el.getBoundingClientRect();
        const hit = [...document.querySelectorAll(".pairing .btn, .qr-card, .pairing-note, .pin-boxes")].find((o) => {
          const b = o.getBoundingClientRect();
          return o !== el && a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top;
        });
        return [el.textContent, hit ? `touches ${hit.textContent.slice(0, 20)}` : a.bottom > innerHeight || a.right > innerWidth ? "off screen" : "ok"];
      });
      seen[label] = problem;
    };
    await look();
    // Along every row to both ends, however the buttons are laid out.
    const along = (key) => Array(expected.length).fill(key);
    for (const key of [...along("ArrowRight"), "ArrowDown", ...along("ArrowLeft"), ...along("ArrowRight"), "ArrowUp"]) { await tv.keyboard.press(key); await look(); }
    check((await buttons()).join() === expected.join() && expected.every((l) => seen[l] === "ok"),
      `every pairing button${paired ? ", with Cancel," : ""} can be reached and is clear of the QR card and the others (${JSON.stringify(seen)})`);
    if (process.env.E2E_SHOTS) await tv.screenshot({ path: path.join(process.env.E2E_SHOTS, `pairing-${expected.length}.png`) });
    await tv.close();
  };
  await pairingButtons(false, ["New PIN", "Sign in with Telegram", "Sign in with a code", "Check this TV"]);
  await pairingButtons(true, ["New PIN", "Sign in with Telegram", "Sign in with a code", "Cancel", "Check this TV"]);

  await openLibrary();
  const icons = await page.evaluate(() => [...document.querySelectorAll(".rail-item")].map((e) => `${e.id}:${e.querySelectorAll("svg > *").length > 0 && !/undefined/.test(e.textContent)}`));
  check(icons.length === 5 && icons.every((i) => i.endsWith(":true")), `every menu item has an icon (${icons.join(" ")})`);

  await page.evaluate(() => document.querySelector("#rail-settings").onSelect());
  await press("ArrowRight");
  const settingsSeen = [];
  for (let i = 0; i < 8; i++) {
    const label = await page.evaluate(() => document.activeElement?.textContent ?? "");
    if (settingsSeen.some((s) => s.startsWith(`${label}: `))) break;
    settingsSeen.push(`${label}: ${await visible()}`);
    await press("ArrowDown");
  }
  check(["Ask in Telegram", "Delete account", "Diagnostics", "Licence"].every((l) => settingsSeen.some((s) => s.startsWith(l))) && settingsSeen.every((s) => s.endsWith(": ok")),
    `every Settings button is visible when focused (${settingsSeen.join("; ")})`);
  await press("ArrowLeft");
  check(await page.evaluate(() => document.querySelector(".settings-scroll")?.scrollTop) === 0, "Settings is back at its top from the menu");

  await openLibrary();
  await page.evaluate(() => document.querySelector("#rail-telegram").onSelect());
  await until(async () => /Scan a QR code in Telegram/.test(await screenText()), 15000, "Telegram tab");
  check(await page.evaluate(() => !document.querySelector(".hero, .shelves, .card")), "the Telegram tab doesn't show the library under it");
  check(await visible() === "ok", "the Telegram tab's focused button is visible");
  await press("Escape");
  check(await page.evaluate(() => !!document.querySelector(".card") && document.activeElement?.id === "rail-home"), "Back from the Telegram tab opens Home");

  await page.evaluate(() => [...document.querySelectorAll(".card")].find((e) => /Big Buck Bunny/.test(e.textContent)).onSelect());
  await until(async () => (await video())?.t > 0.5, 15000, "playback for Player Settings");
  await press("ArrowDown", "ArrowDown", "ArrowDown", "ArrowRight", "Enter");
  await until(() => page.evaluate(() => !!document.querySelector(".setting-row")), 5000, "Player Settings");
  const rowsSeen = [];
  for (let i = 0; i < 7; i++) {
    rowsSeen.push(`${await page.evaluate(() => document.querySelector(".setting-row.focused")?.firstChild?.textContent)}: ${await visible(".setting-row.focused")}`);
    await press("ArrowDown");
  }
  check(new Set(rowsSeen).size === 7 && rowsSeen.every((r) => r.endsWith(": ok")), `every Player Settings row is visible (${rowsSeen.join("; ")})`);
  // A pointer resting on a row (LG's Magic Remote) must not pull the selection back while the arrow keys move it.
  const settingAt = () => page.evaluate(() => document.querySelector(".setting-row.focused")?.firstChild?.textContent);
  const restOn = async (selector, n) => {
    const [x, y] = await page.evaluate(([sel, i]) => { const r = document.querySelectorAll(sel)[i].getBoundingClientRect(); return [r.left + r.width / 2, r.top + r.height / 2]; }, [selector, n]);
    await page.mouse.move(x - 3, y); await page.mouse.move(x, y); await sleep(200);
  };
  await restOn(".setting-row", 3);
  const pointed = await settingAt();
  await press("ArrowDown"); await sleep(300);
  check(pointed === rowsSeen[3].split(":")[0] && await settingAt() === rowsSeen[4].split(":")[0], `the pointer selects a setting, and Down moves on from it (${pointed}, then ${await settingAt()})`);
  await page.mouse.move(0, 0);
  const stacked = await page.evaluate(() => { const r = [...document.querySelectorAll(".setting-row")].map((e) => e.getBoundingClientRect()); return r.every((b, i) => !i || b.top >= r[i - 1].bottom); });
  check(stacked, "Player Settings rows are stacked, one per line");

  const openCosmos = async () => {
    await page.goto(`http://127.0.0.1:${server.address().port}/`);
    await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
    await page.evaluate(() => [...document.querySelectorAll(".card")].find((e) => /Cosmos Laundromat/.test(e.textContent)).onSelect());
  };
  await openCosmos();
  await until(async () => /Connect Telegram to this TV\?/.test(await screenText()) && /Connect with my phone/.test(await screenText()), 15000, "connect question");
  check(true, "Telegram title without a session asks whether to connect Telegram");
  await page.evaluate(() => [...document.querySelectorAll(".focusable")].find((e) => /Connect with my phone/.test(e.textContent)).onSelect());
  await until(async () => /Approve on your phone|Couldn't connect Telegram/.test(await screenText()), 45000, "sign-in to start");
  check(true, `sign-in starts (${(await screenText()).slice(0, 90)})`);
  await page.evaluate(() => localStorage.setItem("cablegram.tv.tgSession", "not-a-session"));
  await openCosmos();
  await until(async () => /Telegram couldn't deliver this video/.test(await screenText()), 15000, "bad-session message");
  check(true, "Telegram title with an unusable session fails with a Telegram message, not a crash");

  // Diagnostics screen (also what a friend's TV runs): every check reports, the clip plays, a QR code appears.
  await page.goto(`http://127.0.0.1:${server.address().port}/#diag`);
  await page.reload();
  await until(() => page.evaluate(() => /Done\./.test(document.querySelector(".diag-sub")?.textContent ?? "")), 60000, "diagnostics to finish");
  const rows = await page.evaluate(() => [...document.querySelectorAll(".diag-row")].map((r) => ({ mark: r.querySelector(".diag-mark").textContent, label: r.querySelector(".diag-label").textContent, detail: r.querySelector(".diag-detail").textContent })));
  const bad = rows.filter((r) => r.mark === "✗");
  check(bad.length === 0, `diagnostics: no failed row (${bad.map((r) => `${r.label}: ${r.detail}`).join("; ") || "none"})`);
  for (const label of ["Time to first picture", "1080p decoding", "Subtitles from the file", "Switching audio track", "Seeking"]) {
    check(rows.some((r) => r.label === label && r.mark === "✓"), `diagnostics: ${label}`);
  }
  check(await page.evaluate(() => !!document.querySelector(".diag-qr canvas")), "diagnostics: results QR code shown");
  await page.evaluate(() => [...document.querySelectorAll(".focusable")].find((e) => /Measure buffer size/.test(e.textContent)).onSelect());
  await until(() => page.evaluate(() => [...document.querySelectorAll(".diag-row")].some((r) => /MSE buffer size/.test(r.textContent) && !/measuring/.test(r.textContent)) && /Done\./.test(document.querySelector(".diag-sub").textContent)), 150000, "buffer measurement");
  const buf = await page.evaluate(() => [...document.querySelectorAll(".diag-row")].find((r) => /MSE buffer size/.test(r.textContent)).textContent);
  check(/MB of 1080p video/.test(buf), `diagnostics: buffer probe reports a size (${buf.replace(/\s+/g, " ")})`);

  // The signed-in Telegram section, with a fake Telegram behind it (scripts/fake-telegram.ts) and only the remote's keys.
  build({ VITE_TG_DIRECT: "1", E2E_FAKE_TELEGRAM: "1" });
  await startMock(fixture);
  const sent = []; // everything the app sends to the control plane
  page.on("request", (r) => { if (r.url().includes(`:${MOCK_PORT}/`)) sent.push(`${r.method()} ${decodeURIComponent(r.url())} ${r.postData() ?? ""}`); });
  await page.goto("about:blank");
  await openLibrary();
  await page.evaluate(() => { localStorage.setItem("cablegram.tv.tgSession", "fake-session"); });
  await openLibrary();
  const focused = () => page.evaluate(() => document.activeElement?.textContent ?? "");
  const holdOk = async () => { await page.keyboard.down("Enter"); await sleep(800); await page.keyboard.up("Enter"); await sleep(120); };
  const shows = (re, what) => until(async () => re.test(await screenText()), 8000, what);
  const focusedIs = (re, what) => until(async () => re.test(await focused()), 8000, what);
  const steps = async (key, times) => { // the labels passed on the way, with anything not fully on screen
    const seen = [];
    for (let i = 0; i < times; i++) { await press(key); seen.push(`${await focused()}: ${await visible()}`); }
    return seen;
  };
  await press("ArrowLeft", "ArrowDown", "ArrowDown", "ArrowDown");
  while ((await page.evaluate(() => document.activeElement?.id)) !== "rail-telegram") await press("ArrowDown");
  await press("Enter");
  await focusedIs(/Look for videos/, "the section's first screen");
  await press("Enter");
  await shows(/Channel 1 /, "the scan's results after OK");
  check(true, "OK on Look for videos scans the chats");
  check(!/Cablegram Library/.test(await screenText()), "the library channel is not offered as a chat");
  await press("Enter", "ArrowDown", "Enter");
  check(/Channel 2 /.test(await focused()) && await page.evaluate(() => JSON.parse(localStorage.getItem(Object.keys(localStorage).find((k) => k.startsWith("cablegram.tv.tgDiscovery")))).chosenChats.length) === 2,
    "OK chooses a chat and the focus stays on it");
  const chatRows = await steps("ArrowDown", 23);
  check(/^Done: ok/.test(chatRows[22]) && chatRows.every((s) => s.endsWith(": ok")), `every chat in a long list is visible when focused (${chatRows.filter((s) => !s.endsWith(": ok")).join("; ") || "all"})`);
  await press("Enter");
  await focusedIs(/^Channel 1$/, "My Telegram chats");
  await press("Enter");
  await focusedIs(/Secret film 1/, "the chat's videos after OK");
  check(true, "OK opens a chat's videos");
  const pictures = () => page.evaluate(() => Array.from(document.querySelectorAll(".tg-video-picture img")).filter((i) => i.naturalWidth === 320).length);
  await until(async () => (await pictures()) >= 5, 8000, "the videos' pictures");
  const early = await pictures();
  check(early < 20, `only the pictures near the screen are fetched (${early} of 30)`);
  check(/قسمت 5 · .*کیفیت 720p/.test(await screenText()), "a card says which episode it is");
  if (process.env.E2E_SHOTS) await page.screenshot({ path: path.join(process.env.E2E_SHOTS, "videos.png") });

  await restOn(".tg-video", 2);
  const hovered = await focused();
  await press("Escape");
  await focusedIs(/^Channel 1$/, "My Telegram chats");
  await press("Enter");
  await focusedIs(/Secret film/, "the chat's videos with a resting pointer");
  await sleep(300);
  check(/Secret film 3/.test(hovered) && /Secret film 1/.test(await focused()), `a resting pointer doesn't take the selection when a chat opens (${hovered}, then ${await focused()})`);
  await page.mouse.move(0, 0);

  await holdOk();
  await shows(/Sent to your library channel\. .*open Cablegram on your phone/, "the added message");
  check(await visible(".notice") === "ok", "the message says what is needed for the video to appear, and fits the screen");
  check(await page.evaluate(() => JSON.stringify(window.__fakeTelegram.forwards)) === '[["-1009999999999","-1001000",[1]]]', "hold OK adds the video to the library channel, once");
  check(!(await video()), "hold OK doesn't also play the video");

  if (process.env.E2E_SHOTS) {
    await press("ArrowDown", "ArrowRight");
    await sleep(500);
    await page.screenshot({ path: path.join(process.env.E2E_SHOTS, "episodes.png") });
    await press("ArrowLeft", "ArrowUp");
  }
  const videoRows = await steps("ArrowDown", 9);
  check(videoRows.every((s) => s.endsWith(": ok")) && new Set(videoRows).size === 9, `every video row is visible when focused (${videoRows.join("; ")})`);
  const chosen = await focused();
  await press("Enter");
  await until(async () => (await video())?.t > 0.5, 15000, "a Telegram video to play after OK");
  check((await video()).src === "blob:", "OK plays the video in the normal player");
  await press("Escape");
  if (await video()) await press("Escape"); // the first Back can only hide the controls
  await focusedIs(/Secret film/, "the section after Back");
  check(await focused() === chosen && await visible() === "ok" && !(await video()), "Back from the player returns to the same video in the section");
  await until(async () => (await pictures()) > 0, 8000, "the pictures after the player");
  check(true, "the pictures are there again after the player");

  await press("ArrowDown");
  check(await focused() === "Load more" && await visible() === "ok", `Load more follows the last row (${await focused()})`);
  await press("Enter");
  await focusedIs(/Older\.film\.mkv/, "the older videos");
  check(await visible() === "ok" && /700 MB/.test(await focused()), "Load more moves on to the first older video, a film sent as a file");
  await until(() => page.evaluate(() => { const i = document.activeElement.querySelector(".tg-video-picture img"); return !!i && i.naturalWidth === 320; }), 8000, "the older video's picture");
  check(true, "the older videos get their pictures too");
  if (process.env.E2E_SHOTS) await page.screenshot({ path: path.join(process.env.E2E_SHOTS, "older.png") });

  await steps("ArrowDown", 2);
  check(/^Back to My Telegram chats/.test(await focused()) && await visible() === "ok", `Back stays at the end, in full view (${await focused()}: ${await visible()})`);
  for (let i = 0; i < 12; i++) await press("ArrowUp");
  await press("ArrowRight");
  check(/Gone <b>video<\/b>/.test(await focused()), "a title from Telegram is shown as text, never as markup");
  await press("Enter");
  await shows(/This video is no longer available in Telegram/, "the Telegram error message");
  await press("Escape");
  await focusedIs(/Gone/, "the section after an error");
  check(true, "a video that can't play shows the Telegram message, and Back returns to the section");
  await press("ArrowRight");
  await holdOk();
  await shows(/doesn't allow saving/, "the protected chat message");
  check(await page.evaluate(() => window.__fakeTelegram.forwards.length) === 1, "a protected video is not added");
  await press("Escape");
  await focusedIs(/^Channel 1$/, "My Telegram chats after Back");
  check(true, "Back from a chat's videos returns to My Telegram chats");
  if (process.env.E2E_SHOTS) await page.screenshot({ path: path.join(process.env.E2E_SHOTS, "home.png") });
  await press("ArrowLeft");
  check(await page.evaluate(() => document.activeElement?.id) === "rail-telegram", "Left from the section reaches the menu");
  await press("Escape");
  check(await page.evaluate(() => document.activeElement?.id) === "rail-home", "Back from the menu opens Home");
  const leaked = sent.filter((s) => /Secret film|Gone|-1001000|tg:/.test(s));
  check(leaked.length === 0 && sent.length > 0, `nothing about the chats or videos goes to Cablegram's server (${leaked.join("; ") || "none"})`);

  // Signing in on a TV without the phone app, for a Telegram account with a two-step password.
  const answer = (body) => (route) => route.fulfill({ json: body, headers: { "access-control-allow-origin": "*", "access-control-allow-headers": "authorization, content-type" } });
  const tvs = await browser.newContext({ viewport: { width: 1920, height: 1080 } });
  const tv = await tvs.newPage();
  const tvShows = (re, what) => until(() => tv.evaluate((s) => new RegExp(s).test(document.body.innerText), re.source), 10000, what);
  const choose = (label) => tv.evaluate((l) => { [...document.querySelectorAll(".btn")].find((e) => e.textContent.startsWith(l)).onSelect(); }, label); // not awaited: signing in goes on
  await tv.route("**/api/auth/methods", answer({ telegram_bot: { username: "example_bot" } }));
  await tv.route("**/api/auth/device/m1", answer({ status: "pending" }));
  await tv.route("**/api/legal", answer({ terms: { version: "1", url: "" }, privacy: { version: "1", url: "" } }));
  await tv.route("**/api/auth/device/telegram-start", answer({ id: "t1", api_id: 1, api_hash: "0", bot_username: "example_bot", start_param: "x", expires_at: "" }));
  await tv.route("**/api/auth/device/telegram-start/t1", answer({ state: "confirmed" }));
  const openSignIn = async () => {
    await tv.goto(`http://127.0.0.1:${server.address().port}/`);
    await tvShows(/Pair this TV/, "the pairing screen");
    await choose("Sign in with Telegram");
    await tvShows(/I am old enough/, "the terms");
    await choose("I am old enough");
    await choose("Continue");
    await until(() => tv.evaluate(() => !!document.querySelector(".qr-white canvas")), 10000, "the Telegram QR code");
  };
  await openSignIn();
  await choose("Use phone number instead");
  await tvShows(/Phone number/, "the phone number screen");
  const number = () => tv.evaluate(() => `${document.querySelector(".number-typed").textContent} on ${document.activeElement.textContent}`);
  await tv.keyboard.press("Enter"); await tv.keyboard.press("ArrowRight"); await tv.keyboard.press("Enter"); await tv.keyboard.press("Enter");
  check(await number() === "+122 on 2", `the number pad keeps the focus on the key just pressed (${await number()})`);
  await tv.keyboard.press("5"); await tv.keyboard.press("Backspace"); await tv.keyboard.press("6");
  check(await number() === "+1226 on 2", `the remote's number keys type too (${await number()})`);
  for (const k of ["ArrowDown", "ArrowDown", "ArrowDown", "ArrowRight", "Enter"]) await tv.keyboard.press(k);
  await tvShows(/That phone number isn't valid/, "the invalid number message");
  check(await number() === "+1226 on Next", `a wrong number stays, to be corrected (${await number()})`);
  if (process.env.E2E_SHOTS) await tv.screenshot({ path: path.join(process.env.E2E_SHOTS, "telegram-number.png") });
  await tv.keyboard.type("55555");
  await tv.keyboard.press("Enter");
  await tvShows(/Telegram code/, "the code screen");
  check(await number() === "  on 1", `the code has the same pad (${await number()})`);
  await openSignIn();
  await tvShows(/Code scanned/, "the answer to the scan");
  check(true, "the screen says at once that the code was scanned");
  if (process.env.E2E_SHOTS) await tv.screenshot({ path: path.join(process.env.E2E_SHOTS, "telegram-scanned.png") });
  await tvShows(/Telegram password/, "the password screen after the scan");
  check(true, "a QR scan for an account with a two-step password asks for the password");
  const typed = () => tv.evaluate(() => document.querySelector("input")?.value);
  await tv.keyboard.type("pass24689");
  await tv.keyboard.press("Backspace");
  check(await typed() === "pass2468", `digits and Backspace type in the password field (${await typed()})`);
  if (process.env.E2E_SHOTS) await tv.screenshot({ path: path.join(process.env.E2E_SHOTS, "telegram-password.png") });
  await tv.route("**/api/auth/device/m1", answer({ status: "paired", access_token: "mock-token" }));
  await tv.route("**/api/me", answer({ user: { telegram_user_id: "42" }, devices: [] }));
  await tv.keyboard.press("ArrowDown");
  await tv.keyboard.press("Enter");
  await tvShows(/Who's watching/, "the profiles after the password");
  check(true, "the right password signs the TV in");
  await tvs.close();

  // Delete account on a TV whose browser has no replaceChildren (before Chromium 86).
  await page.addInitScript(() => { delete Element.prototype.replaceChildren; });
  await page.route("**/api/account/delete/telegram-start", answer({ id: "d1", bot_username: "example_bot", start_param: "x", poll_token: "p", expires_at: "" }));
  await page.route("**/api/account/delete/telegram-status/d1", answer({ status: "pending" }));
  await openLibrary();
  await page.evaluate(() => document.querySelector("#rail-settings").onSelect());
  await page.evaluate(() => { [...document.querySelectorAll(".btn")].find((e) => /Delete account/.test(e.textContent)).onSelect(); });
  await shows(/Delete this account\?/, "the Delete account screen");
  await shows(/No message from the bot\?/, "the QR code's caption");
  check(true, "Delete account explains its QR code on an older browser");
} catch (e) {
  console.error(e.message);
  failures.push(e.message);
} finally {
  await browser.close();
  server.close();
  mock?.kill();
}
process.exit(failures.length ? 1 : 0);

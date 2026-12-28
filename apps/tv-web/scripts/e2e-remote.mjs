// The library and the player at 1920x1080 with only the remote's keys (arrows, OK, Back), against the mock control plane and
// a fake Telegram: moving between filters and rows, Continue Watching after an episode, an open show that gains an episode,
// skipping on the timeline, the About screen's credits, and a Telegram film that loses its connection.
// Needs what e2e-engine.mjs needs, and can run beside it (its own port and build folder).
// Usage: node scripts/e2e-remote.mjs   (E2E_SHOTS=<folder> saves screenshots)
import { spawn, spawnSync } from "node:child_process";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright-core";

const app = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const fixture = path.resolve(app, "../../libs/tv-media/fixtures/mp4-long.mp4"); // 120 s
const PORT = 8789;
const API = `http://localhost:${PORT}`;
const root = path.join(app, "build/e2e-remote");
function findChrome() {
  if (process.env.CHROME_PATH) return process.env.CHROME_PATH;
  const cache = path.join(os.homedir(), "Library/Caches/ms-playwright");
  const dirs = fs.existsSync(cache) ? fs.readdirSync(cache).filter((d) => /^chromium-\d+$/.test(d)).sort((a, b) => Number(b.slice(9)) - Number(a.slice(9))) : [];
  return dirs.map((d) => path.join(cache, d, "chrome-mac-arm64/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing")).find((p) => fs.existsSync(p)) ?? "";
}
const chrome = findChrome();
if (!fs.existsSync(fixture)) { console.error(`missing ${fixture}; run npm run fixtures in libs/tv-media`); process.exit(2); }
if (!chrome) { console.error("Chrome for Testing not found; set CHROME_PATH"); process.exit(2); }

const failures = [];
const check = (ok, what) => { console.log(`${ok ? "ok  " : "FAIL"} ${what}`); if (!ok) failures.push(what); };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn, ms, what) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* page navigating */ } await sleep(80); }
  throw new Error(`timed out waiting for ${what}`);
}

const built = spawnSync("npx", ["vite", "build", "--outDir", root, "--emptyOutDir"], { cwd: app, encoding: "utf8", env: { ...process.env, VITE_API_BASE: API, VITE_TG_DIRECT: "1", E2E_FAKE_TELEGRAM: "1" } });
if (built.status !== 0) { console.error(built.stdout, built.stderr); process.exit(1); }
const mock = spawn("node", ["scripts/mock-api.mjs", String(PORT)], { cwd: app, env: { ...process.env, MOCK_VIDEO: fixture }, stdio: "ignore" });
const types = { ".js": "text/javascript", ".css": "text/css", ".html": "text/html", ".png": "image/png", ".svg": "image/svg+xml" };
const server = http.createServer((req, res) => {
  let p = path.join(root, (req.url ?? "/").split("?")[0]);
  if (p.endsWith("/")) p += "index.html";
  if (!fs.existsSync(p)) { res.writeHead(404).end(); return; }
  res.writeHead(200, { "content-type": types[path.extname(p)] ?? "application/octet-stream" });
  fs.createReadStream(p).pipe(res);
});
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const browser = await chromium.launch({ executablePath: chrome, args: ["--autoplay-policy=no-user-gesture-required"] });
try {
  await until(() => fetch(`${API}/api/me`).then((r) => r.ok), 5000, "mock API");
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 } });
  const logs = [];
  page.on("console", (m) => logs.push(m.text()));
  page.on("pageerror", (e) => check(false, `no script error (${e.message})`));
  const shot = (name) => (process.env.E2E_SHOTS ? page.screenshot({ path: path.join(process.env.E2E_SHOTS, `${name}.png`) }) : null);
  const press = async (...keys) => { for (const k of keys) { await page.keyboard.press(k); await sleep(90); } };
  const at = () => page.evaluate(() => { const e = document.activeElement; return e.id || e.textContent; });
  const focused = () => page.evaluate(() => { const e = document.activeElement; return { id: e.id, text: e.textContent, item: e.getAttribute("data-id"), shelf: e.getAttribute("data-shelf") }; });
  const text = () => page.evaluate(() => document.body.innerText.replace(/\s+/g, " "));
  const video = () => page.evaluate(() => { const v = document.querySelector("video"); return v && { t: v.currentTime, paused: v.paused, ready: v.readyState }; });
  const shelf = (id) => page.evaluate((s) => [...document.querySelectorAll(`.card[data-shelf="${s}"]`)].map((c) => c.textContent), id);
  const saved = async (id) => (await (await fetch(`${API}/api/catalog/items`)).json()).items.find((i) => i.id === id).progress;
  const home = async () => { for (let i = 0; i < 4 && (await at()) !== "rail-home"; i++) await press("Escape"); };
  const rail = async (id) => { await home(); while ((await at()) !== id) await press("ArrowDown"); await press("Enter"); };

  // The clip is 120 s long, whatever the catalog says: resume inside it.
  await fetch(`${API}/api/profiles/p1/progress/s1e2`, { method: "PUT", body: JSON.stringify({ position_seconds: 40, duration_seconds: 2700, state: "paused", client_updated_at: "2026-10-20T00:00:00.000Z" }) });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await until(async () => /Who's watching/.test(await text()), 10000, "profile screen");
  await page.evaluate(() => localStorage.setItem("cablegram.tv.tgSession", "fake-session"));
  await press("Enter");
  await until(() => page.evaluate(() => !!document.querySelector(".card")), 10000, "library");
  if (/Start watching/.test((await focused()).text)) await press("Enter"); // the welcome after pairing

  // ---- Filters and rows
  await press("ArrowRight");
  if (!(await focused()).item) await press("ArrowDown");
  await press("ArrowRight", "ArrowRight");
  const poster = await focused();
  await shot("home");
  await press("ArrowUp");
  const up = await at();
  await press("ArrowDown");
  check(up === "filter-all" && (await focused()).id === poster.id, `Up from the first row reaches the selected filter, Down returns to the poster (${poster.id}, ${up}, ${await at()})`);
  await press("ArrowUp", "ArrowRight", "ArrowRight", "Enter");
  check(await at() === "filter-tv", `OK on a filter keeps the focus on it (${await at()})`);
  await press("ArrowDown");
  const tv = await focused();
  await press("ArrowUp");
  check(tv.id === "first-row-0" && await at() === "filter-tv", `the same with TV Shows chosen (${tv.id}, ${await at()})`);
  await press("ArrowRight", "ArrowRight", "ArrowDown");
  check((await focused()).id === "first-row-0", `Down from Genre reaches the row, not the menu (${await at()})`);
  await home();

  // ---- About
  await rail("rail-settings");
  await sleep(200);
  const credits = await page.evaluate(() => [...document.querySelectorAll(".settings-col.wide .settings-text")].filter((e) => /TheTVDB|TMDB/.test(e.textContent)).map((e) => {
    const r = e.getBoundingClientRect(), box = e.parentElement.getBoundingClientRect();
    return r.height > 0 && r.top >= box.top && r.bottom <= box.bottom && r.right <= box.right && box.bottom <= innerHeight && box.right <= innerWidth;
  }));
  check(credits.length === 2 && credits.every(Boolean), "About shows the TheTVDB and TMDB credits, whole and on screen");
  await shot("about");

  // ---- Continue Watching
  await home();
  await press("ArrowRight");
  while ((await focused()).shelf !== "continue") await press("ArrowDown");
  for (let i = 0; i < 5 && !/Charge/.test((await focused()).text); i++) await press("ArrowRight");
  check(/S1 · E2/.test((await focused()).text), `Continue Watching holds the show at the episode in progress (${(await focused()).text})`);
  await press("Enter");
  check((await focused()).item === "s1e2", "the show opens on that episode");
  await fetch(`${API}/mock/items`, { method: "POST", body: JSON.stringify({ id: "s1e5", title: "Charge", media_type: "tv", tmdb_id: 9001, season_number: 1, episode_number: 5,
    episode_title: "New one", duration_seconds: 2700, genres: ["Drama"], created_at: new Date().toISOString(), collections: [], sources: [{ kind: "phone_local", origin_identity: "c5", serving_device_id: "ph1" }] }) });
  await page.evaluate(() => document.dispatchEvent(new Event("webOSRelaunch"))); // the TV app coming back to the front
  await until(async () => (await shelf("episodes")).some((e) => /New one/.test(e)), 5000, "the new episode on the open page");
  check((await focused()).item === "s1e2", "an episode added meanwhile appears on the open show page, and the focus stays");
  await shot("show");
  await press("Enter");
  await until(async () => (await video())?.t > 40.5, 15000, "the episode to play from its resume point");

  // ---- Timeline
  await press("ArrowDown", "ArrowDown", "ArrowRight", "ArrowRight", "ArrowRight");
  await press("ArrowUp");
  const skipped = (await video()).t;
  check(skipped > 68 && skipped < 80, `Up keeps the position skimmed on the timeline (${skipped.toFixed(1)} s)`);
  await press("ArrowDown", "ArrowRight", "ArrowRight", "Escape");
  await sleep(1500);
  check((await video()).t < skipped + 8, `Back drops it (${(await video()).t.toFixed(1)} s)`);

  // ---- To the end of the episode
  await press("ArrowDown", "ArrowDown");
  for (let i = 0; i < 11; i++) await press("ArrowRight");
  await press("Enter");
  await until(async () => !(await video()), 30000, "the episode to end");
  await until(async () => (await saved("s1e2"))?.state === "completed", 3000, "the finished episode to be saved as completed").catch(() => undefined);
  await sleep(500);
  check((await saved("s1e2")).state === "completed", `an episode played to its end is saved as completed (${JSON.stringify(await saved("s1e2"))})`);
  await until(() => page.evaluate(() => !!document.querySelector(".card")), 5000, "the show page");
  await home();
  const row = await shelf("continue");
  check(/Charge/.test(row[0]) && /S1 · E3/.test(row[0]), `the show moves to its next episode, first in the row (${row.join(" | ")})`);
  await shot("continue");

  // ---- A Telegram film that loses its connection
  await press("ArrowRight");
  const cosmos = async () => {
    await home();
    await press("ArrowRight");
    while ((await focused()).shelf !== "recent") await press("ArrowDown");
    for (let i = 0; i < 12 && !/Cosmos/.test((await focused()).text); i++) await press("ArrowRight");
    await press("Enter");
    await until(async () => (await video())?.t > 0.5, 15000, "the Telegram film to play");
  };
  const lose = (n) => page.evaluate((k) => { window.__fakeTelegram.lost = k; }, n);
  // After a jump the timeline lets go after 4 s, and the controls hide 4 s later.
  const hidden = () => until(() => page.evaluate(() => document.querySelector(".hud").style.opacity === "0"), 12000, "the controls to hide");
  const forward = async (steps) => { await hidden(); await press("ArrowDown", "ArrowDown"); for (let i = 0; i < steps; i++) await press("ArrowRight"); await press("Enter"); };
  await cosmos();
  const opened = () => page.evaluate(() => window.__fakeTelegram.opened.length);
  const before = await opened();
  await lose(1);
  await forward(8); // past what is buffered
  await until(async () => (await opened()) > before, 15000, "the stream to be opened again");
  await until(async () => { const v = await video(); return v && v.t > 70 && !v.paused && v.ready >= 3; }, 15000, "the film to go on");
  check((await opened()) === before + 1, `a lost Telegram stream is opened again once and goes on (${(await video()).t.toFixed(0)} s)`);
  await hidden();
  await lose(99);
  await press("ArrowDown", "ArrowDown", "ArrowLeft", "ArrowLeft", "ArrowLeft", "ArrowLeft", "ArrowLeft", "ArrowLeft", "Enter");
  await until(async () => /Couldn't play this video/.test(await text()), 20000, "the error screen");
  check(/Telegram isn't answering/.test(await text()) && !/phone|Cablegram on/i.test(await text()), "a second loss right after says that Telegram isn't answering, without blaming the phone");
  await shot("telegram-lost");
  await sleep(300);
  const kept = await saved("5");
  check(kept?.position_seconds > 5 && kept.state === "stopped", `the resume point survives the failure (${JSON.stringify(kept)})`);
  await lose(0);
  await press("Escape");
  await until(() => page.evaluate(() => !!document.querySelector(".card")), 5000, "the library after the error");
  check(/Cosmos/.test((await shelf("continue"))[0]), "and the film is first in Continue Watching");
  check(!logs.some((l) => /Cosmos|Charge/.test(l)), "no title in the log");

  // ---- Straight back out before the picture
  await home();
  const untouched = await saved("1");
  await press("ArrowRight");
  while ((await focused()).shelf !== "continue") await press("ArrowDown");
  for (let i = 0; i < 6 && !/Sintel/.test((await focused()).text); i++) await press("ArrowRight");
  await page.keyboard.press("Enter");
  await page.keyboard.press("Escape");
  await sleep(800);
  check((await saved("1")).position_seconds === untouched.position_seconds, "opening a film and going straight back leaves its resume point alone");

  // ---- Licence and notices
  await rail("rail-settings");
  await press("ArrowRight");
  while (!/Licence/.test((await focused()).text)) await press("ArrowDown");
  await press("Enter");
  await sleep(300);
  await press("ArrowDown");
  check(await page.evaluate(() => document.querySelector(".legal-text").scrollTop) > 0, "Down scrolls the notices");
} catch (e) {
  console.error(e.message);
  failures.push(e.message);
} finally {
  await browser.close();
  server.close();
  mock.kill();
}
process.exit(failures.length ? 1 : 0);

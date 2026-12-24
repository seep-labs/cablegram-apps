// Mock control plane that also serves the web remote from this repo, same origin, for the flows in test/e2e/.
// Sign-in (spec 007): the code is always 123456. new@b.co is a new person (Create your account); any other email signs in.
// Telegram sign-in: each start answers pending, then waiting_confirm, then signup_required (an account without an email).
// Run: node test/e2e/mock-control-plane.mjs   (then open http://localhost:8099)
// The command picks the scenario: pause completes after a delay, stop is rejected by the TV, mute completes quickly,
// anything else (play) is never confirmed and expires after 3 s.
import { createServer } from "node:http";
import { readFileSync, existsSync } from "node:fs";
import { extname, join } from "node:path";
const site = new URL("../../", import.meta.url).pathname;
const TV = "11111111-1111-4111-8111-111111111111";
const types = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".png": "image/png", ".webmanifest": "application/json", ".svg": "image/svg+xml" };
const cmds = new Map();
const telegramPolls = new Map();
let accountEmail = "a@b.co";
const json = (res, code, body) => { res.writeHead(code, { "content-type": "application/json" }); res.end(JSON.stringify(body)); };
createServer((req, res) => {
  const url = new URL(req.url, "http://x");
  let raw = ""; req.on("data", (c) => raw += c); req.on("end", () => {
    const p = url.pathname;
    const body = raw ? JSON.parse(raw) : {};
    const tokens = { access_token: "a", refresh_token: "r", display_name: "Home" };
    if (p === "/api/auth/methods") return json(res, 200, { google: null, email_code: true, telegram_bot: { username: "CablegramBot" } });
    if (p === "/api/legal") return json(res, 200, { terms: { version: "2026-10-15", url: "https://cablegram.app/terms.html" }, privacy: { version: "2026-10-15", url: "https://cablegram.app/privacy.html" } });
    if (p === "/api/auth/email-code/request") return json(res, 202, { sent: true });
    if (p === "/api/auth/email-code/verify") {
      if (body.code !== "123456") return json(res, 400, { error: "invalid_code" });
      if (body.email === "new@b.co") return json(res, 200, { status: "signup_required", signup_ticket: "ticket", email: body.email });
      return json(res, 200, tokens);
    }
    if (p === "/api/auth/telegram/start") {
      if (JSON.stringify(Object.keys(body)) !== '["platform"]' || body.platform !== "web") return json(res, 400, { error: "invalid_request" });
      const id = `tg-${telegramPolls.size + 1}`;
      telegramPolls.set(id, 0);
      return json(res, 201, { id, deep_link: `https://t.me/CablegramBot?start=ph_${id}`, poll_token: "pt", expires_at: new Date(Date.now() + 600000).toISOString() });
    }
    const tg = /^\/api\/auth\/telegram\/status\/([^/]+)$/.exec(p);
    if (tg) {
      if (req.headers.authorization !== "Bearer pt" || !telegramPolls.has(tg[1])) return json(res, 401, { error: "unauthorized" });
      const polls = telegramPolls.get(tg[1]) + 1;
      telegramPolls.set(tg[1], polls);
      if (polls === 1) return json(res, 200, { status: "pending" });
      if (polls === 2) return json(res, 200, { status: "waiting_confirm" });
      if (polls === 3) return json(res, 200, { status: "signup_required", signup_ticket: "tg-ticket", name: "Tele Sam" });
      return json(res, 410, { error: "used" });
    }
    if (p === "/api/auth/signup") {
      if (body.age_confirmed !== true || body.accepted?.terms_version !== "2026-10-15") return json(res, 400, { error: "terms_not_accepted" });
      accountEmail = body.signup_ticket === "tg-ticket" ? null : "new@b.co";
      return json(res, 201, { ...tokens, display_name: body.name, household_id: body.signup_ticket });
    }
    if (p === "/api/me/email/start") return json(res, 202, { sent: true });
    if (p === "/api/me/email/verify") {
      if (body.code !== "123456") return json(res, 400, { error: "invalid_code" });
      accountEmail = body.email;
      return json(res, 200, { email: body.email, verified: true });
    }
    if (p === "/api/me") return json(res, 200, { legal: { acceptance_required: false }, user: { email: accountEmail }, devices: [{ id: TV, kind: "tv", display_name: "Living room TV" }] });
    if (p === "/api/profiles/switch-requests/pending") return json(res, 200, { items: [] });
    if (p === "/api/catalog/items") return json(res, 200, { items: [] });
    if (p === "/api/telegram/link") return json(res, 200, { linked: false });
    if (p === "/api/telegram/tv-logins/pending") return json(res, 200, { requests: [] });
    if (p === "/api/control/commands" && req.method === "POST") {
      const b = body; cmds.set(b.id, { ...b, polls: 0 }); console.log("POST", b.command, b.id); return json(res, 201, { id: b.id });
    }
    const m = /^\/api\/control\/commands\/([^/]+)$/.exec(p);
    if (m) {
      const c = cmds.get(m[1]); if (!c) return json(res, 404, { error: "not_found" });
      c.polls++; console.log("POLL", c.command, c.polls);
      let status = c.polls < 2 ? "pending" : "delivered", reason = null;
      if (c.command === "pause" && c.polls >= 4) status = "completed";   // delayed completion
      if (c.command === "stop" && c.polls >= 2) { status = "rejected"; reason = "no_profile_selected"; }
      if (c.command === "mute" && c.polls >= 2) status = "completed";
      return json(res, 200, { id: c.id, command: c.command, target_device_id: TV, status, reason, expires_in_ms: 3000 });  // play never completes
    }
    if (p === "/config.js") { res.writeHead(200, { "content-type": "text/javascript" }); return res.end('export const API_BASE = "";\nexport const APP_STORE_URL = "https://apps.apple.com/app/id6825378545";\nexport const PLAY_STORE_URL = "https://play.google.com/store/apps/details?id=app.cablegram.phone";'); }
    const file = join(site, p === "/" ? "index.html" : p);
    if (existsSync(file)) { res.writeHead(200, { "content-type": types[extname(file)] || "text/plain" }); return res.end(readFileSync(file)); }
    res.writeHead(404); res.end();
  });
}).listen(8099, () => console.log("up"));

import { test } from "node:test";
import assert from "node:assert/strict";
import { createApi, REMOTE, ApiError, validateServerUrl, TIMING_STEPS, formatShift, nextTimingMs, timingTarget } from "../src/api.js";

function memoryStorage() {
  const data = new Map();
  return { getItem: (k) => data.get(k) ?? null, setItem: (k, v) => data.set(k, v), removeItem: (k) => data.delete(k) };
}

/** A fetch that answers from a queue and records what was asked. */
function fakeFetch(...replies) {
  const calls = [];
  const fn = async (url, init = {}) => {
    calls.push({ url, ...init, body: init.body ? JSON.parse(init.body) : undefined });
    const [status, body] = replies.shift() ?? [500, {}];
    return new Response(status === 204 ? null : JSON.stringify(body), { status });
  };
  fn.calls = calls;
  return fn;
}

const BASE = "https://api.example";

const LEGAL = { terms: { version: "2026-10-15", url: "t" }, privacy: { version: "2026-10-16", url: "p" } };

test("a code for a known email signs in as the web client and keeps the tokens", async () => {
  const fetch = fakeFetch([202, { sent: true }], [200, { access_token: "a1", refresh_token: "r1", display_name: "Home" }]);
  const storage = memoryStorage();
  const api = createApi({ base: BASE + "/", storage, fetch });
  await api.requestCode("a@b.co");
  assert.equal(fetch.calls[0].url, `${BASE}/api/auth/email-code/request`);
  assert.deepEqual(fetch.calls[0].body, { email: "a@b.co" });
  await api.verifyCode("a@b.co", "123456");
  assert.deepEqual(fetch.calls[1].body, { email: "a@b.co", code: "123456", client: "web" });
  assert.equal(fetch.calls[1].headers.authorization, undefined);
  assert.equal(api.signedIn, true);
  assert.equal(api.householdName, "Home");
  assert.equal(JSON.parse(storage.getItem("cablegram.session")).refresh_token, "r1");
});

test("a new person is not signed in until Create your account sends the Terms and age", async () => {
  const fetch = fakeFetch(
    [200, { status: "signup_required", signup_ticket: "t-1", email: "new@b.co" }],
    [201, { access_token: "a1", refresh_token: "r1", display_name: "Sam" }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  const result = await api.verifyCode("new@b.co", "123456");
  assert.equal(result.status, "signup_required");
  assert.equal(api.signedIn, false);
  await api.signUp("t-1", "Sam", LEGAL);
  assert.equal(fetch.calls[1].url, `${BASE}/api/auth/signup`);
  assert.deepEqual(fetch.calls[1].body, {
    signup_ticket: "t-1", name: "Sam", accepted: { terms_version: "2026-10-15", privacy_version: "2026-10-16" }, age_confirmed: true, client: "web",
  });
  assert.equal(api.signedIn, true);
});

test("Google sends the ID token with its nonce; methods and legal need no sign-in", async () => {
  const fetch = fakeFetch(
    [200, { google: { client_id: "c" }, email_code: true }],
    [200, LEGAL],
    [200, { access_token: "a1", refresh_token: "r1" }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  assert.equal((await api.methods()).google.client_id, "c");
  assert.equal((await api.legal()).terms.version, "2026-10-15");
  await api.google("id-token", "nonce-1");
  assert.deepEqual(fetch.calls[2].body, { id_token: "id-token", nonce: "nonce-1", client: "web" });
  assert.equal(api.signedIn, true);
});

test("accepting new Terms sends the current versions with the session", async () => {
  const fetch = fakeFetch([200, { access_token: "a1", refresh_token: "r1" }], [204, null]);
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  await api.acceptTerms(LEGAL);
  assert.equal(fetch.calls[1].url, `${BASE}/api/auth/legal/accept`);
  assert.equal(fetch.calls[1].headers.authorization, "Bearer a1");
  assert.deepEqual(fetch.calls[1].body, { terms_version: "2026-10-15", privacy_version: "2026-10-16" });
});

test("an expired access token is refreshed once and the request is retried", async () => {
  const fetch = fakeFetch(
    [200, { access_token: "a1", refresh_token: "r1" }],
    [401, { error: "unauthorized" }],
    [200, { access_token: "a2", refresh_token: "r2" }],
    [200, { items: [{ id: "i1" }] }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  assert.deepEqual(await api.library(), [{ id: "i1" }]);
  assert.equal(fetch.calls[2].url, `${BASE}/api/auth/refresh`);
  assert.deepEqual(fetch.calls[2].body, { refresh_token: "r1" });
  assert.equal(fetch.calls[3].headers.authorization, "Bearer a2");
});

test("a refused refresh signs the user out instead of looping", async () => {
  const fetch = fakeFetch([200, { access_token: "a1", refresh_token: "r1" }], [401, {}], [401, {}]);
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  await assert.rejects(api.library(), (e) => e instanceof ApiError && e.status === 401);
  assert.equal(api.signedIn, false);
  assert.equal(fetch.calls.length, 3);
});

test("TV login answers are only approved or denied", async () => {
  const fetch = fakeFetch([200, { access_token: "a", refresh_token: "r" }], [200, {}], [200, {}]);
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  await api.answerTvLogin("id-1", true);
  await api.answerTvLogin("id-2", false);
  assert.deepEqual(fetch.calls[1].body, { outcome: "approved" });
  assert.deepEqual(fetch.calls[2].body, { outcome: "denied" });
  assert.equal(fetch.calls[1].url, `${BASE}/api/telegram/tv-logins/id-1/result`);
});

test("account() drops revoked TVs and phones, and says when new Terms must be accepted", async () => {
  const fetch = fakeFetch(
    [200, { access_token: "a", refresh_token: "r" }],
    [200, { legal: { acceptance_required: true }, household: { profile_lock: true }, devices: [
      { id: "1", kind: "tv", display_name: "Den", revoked_at: null },
      { id: "2", kind: "tv", display_name: "Old", revoked_at: "2026-01-01" },
      { id: "3", kind: "phone", display_name: "Phone", revoked_at: null },
    ] }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  const account = await api.account();
  assert.deepEqual(account.tvs.map((d) => d.id), ["1"]);
  assert.equal(account.termsRequired, true);
  assert.equal(account.profileLock, true);
  assert.equal(account.sharedTvIdleMinutes, 240);
});

test("remote commands have the shape the control plane and the TV accept", () => {
  const tv = "11111111-1111-4111-8111-111111111111";
  assert.deepEqual(REMOTE.play(tv, "item-1"), { command: "play", target_device_id: tv, payload: { videoId: "item-1" } });
  assert.deepEqual(REMOTE.play(tv), { command: "play", target_device_id: tv, payload: {} });
  assert.deepEqual(REMOTE.seek(tv, -10).payload, { seconds: -10 });
  assert.deepEqual(REMOTE.seek(tv, 9e9).payload, { seconds: 86400 });
  assert.deepEqual(REMOTE.volume(tv, 140).payload, { level: 100 });
  assert.deepEqual(REMOTE.mute(tv, 1).payload, { muted: true });
  assert.deepEqual(REMOTE.move(tv, "left").payload, { direction: "left" });
  assert.throws(() => REMOTE.move(tv, "diagonal"));
  assert.throws(() => REMOTE.pause(null));
});

test("commandStatus reads one command by id", async () => {
  const fetch = fakeFetch([200, { access_token: "a1", refresh_token: "r1" }], [200, { id: "c1", status: "delivered", target_device_id: "tv-1", expires_in_ms: 20000 }]);
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  const status = await api.commandStatus("c1");
  assert.equal(status.status, "delivered");
  assert.equal(fetch.calls[1].url, `${BASE}/api/control/commands/c1`);
  assert.equal(fetch.calls[1].method, "GET");
});

test("profile lock: list and answer TV profile requests, read and change the lock", async () => {
  const fetch = fakeFetch(
    [200, { access_token: "a1", refresh_token: "r1" }],
    [200, { items: [{ request_id: "r-1", profile_name: "Kids", tv_name: "Den" }] }],
    [200, { ok: true, status: "approved" }],
    [200, { household: { profile_lock: true } }],
    [200, { household: { profile_lock: false } }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  assert.deepEqual(await api.pendingProfileRequests(), [{ request_id: "r-1", profile_name: "Kids", tv_name: "Den" }]);
  assert.equal(fetch.calls[1].url, `${BASE}/api/profiles/switch-requests/pending`);
  await api.answerProfileRequest("r-1", true);
  assert.equal(fetch.calls[2].url, `${BASE}/api/profiles/switch-requests/r-1/approve`);
  assert.equal(fetch.calls[2].method, "POST");
  assert.equal(await api.profileLock(), true);
  assert.equal(await api.setProfileLock(false), false);
  assert.equal(fetch.calls[4].method, "PATCH");
  assert.deepEqual(fetch.calls[4].body, { profile_lock: false });
});

test("renaming a TV patches its display name, trimmed and capped", async () => {
  const fetch = fakeFetch([200, { access_token: "a", refresh_token: "r" }], [200, { ok: true }]);
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  await api.renameTv("tv-1", `  ${"x".repeat(100)}  `);
  assert.equal(fetch.calls[1].url, `${BASE}/api/devices/tv-1`);
  assert.equal(fetch.calls[1].method, "PATCH");
  assert.equal(fetch.calls[1].body.display_name.length, 80);
});

test("validateServerUrl accepts HTTPS and private LAN HTTP, rejects public HTTP", () => {
  assert.deepEqual(validateServerUrl("https://tv.example.com/"), { ok: true, url: "https://tv.example.com", insecureLan: false });
  assert.deepEqual(validateServerUrl("http://192.168.1.50:3000/"), { ok: true, url: "http://192.168.1.50:3000", insecureLan: true });
  assert.deepEqual(validateServerUrl("http://cablegram.local:3000"), { ok: true, url: "http://cablegram.local:3000", insecureLan: true });
  assert.equal(validateServerUrl("http://tv.example.com").ok, false);
  assert.equal(validateServerUrl("ftp://tv.example.com").ok, false);
});

test("device sign-in: server capabilities, setup code claim, join requests and server switching", async () => {
  const fetch = fakeFetch(
    [200, { api_version: 1, edition: "community", auth: { mode: "device" }, features: { artwork: false } }],
    [200, { access_token: "a-setup", refresh_token: "r-setup", display_name: "Home" }],
    [201, { id: "jr-1", poll_secret: "sec-1", short_code: "123-456" }],
    [200, { status: "approved", access_token: "a-join", refresh_token: "r-join", display_name: "Home" }],
    [200, { requests: [{ id: "jr-2", device_name: "Phone 2", short_code: "654-321" }] }],
    [200, { status: "approved" }],
  );
  const storage = memoryStorage();
  const api = createApi({ base: BASE, storage, fetch });
  const caps = await api.server();
  assert.equal(caps.edition, "community");
  assert.equal(caps.auth.mode, "device");

  await api.claimSetup("ABCD-EFGH", "My iPhone");
  assert.equal(fetch.calls[1].url, `${BASE}/api/auth/setup/claim`);
  assert.deepEqual(fetch.calls[1].body, { code: "ABCD-EFGH", device_name: "My iPhone", client: "web" });
  assert.equal(api.signedIn, true);

  // Switching server clears session tokens and updates target URL
  api.setBaseUrl("https://self.example.com/");
  assert.equal(api.baseUrl, "https://self.example.com");
  assert.equal(api.signedIn, false);
  assert.equal(storage.getItem("cablegram.server"), "https://self.example.com");

  const jr = await api.createJoinRequest("iPad");
  assert.equal(fetch.calls[2].url, "https://self.example.com/api/auth/join-requests");
  assert.equal(jr.short_code, "123-456");

  await api.pollJoinRequest("jr-1", "sec-1");
  assert.equal(fetch.calls[3].url, "https://self.example.com/api/auth/join-requests/jr-1");
  assert.equal(fetch.calls[3].headers.authorization, "Join sec-1");
  assert.equal(api.signedIn, true);

  const pending = await api.pendingJoinRequests();
  assert.equal(pending.length, 1);
  await api.answerJoinRequest("jr-2", true, pending[0].short_code);
  assert.equal(fetch.calls[5].url, "https://self.example.com/api/auth/join-requests/jr-2/approve");
  assert.deepEqual(fetch.calls[5].body, { short_code: "654-321" });
});

test("a profile's subtitle look is read with the profiles and patched, or reset with null", async () => {
  const style = { size: "large", color: "yellow", background: "solid", edge: "shadow", bold: true };
  const fetch = fakeFetch(
    [200, { access_token: "a", refresh_token: "r" }],
    [200, { profiles: [{ id: "p 1", name: "Me", subtitle_style: style }] }],
    [200, { subtitle_style: style }],
    [200, { subtitle_style: null }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  assert.deepEqual((await api.profiles())[0].subtitle_style, style);
  await api.setSubtitleStyle("p 1", style);
  assert.equal(fetch.calls[2].url, `${BASE}/api/profiles/p%201/subtitle-style`);
  assert.equal(fetch.calls[2].method, "PATCH");
  assert.deepEqual(fetch.calls[2].body, { subtitle_style: style });
  await api.setSubtitleStyle("p 1", null);
  assert.deepEqual(fetch.calls[3].body, { subtitle_style: null });
});

test("subtitle commands: a live shift within ten minutes, and a track choice where no id means off", () => {
  assert.deepEqual(REMOTE.subtitleDelay("tv", 1250.4), { command: "subtitle_delay", target_device_id: "tv", payload: { delay_ms: 1250 } });
  assert.equal(REMOTE.subtitleDelay("tv", 9_999_999).payload.delay_ms, 600000);
  assert.deepEqual(REMOTE.subtitleTrack("tv", 3).payload, { id: "3" });
  assert.deepEqual(REMOTE.subtitleTrack("tv", null).payload, {});
});

test("the quick timing follows the track the TV shows, else the saved subtitle", () => {
  const saved = { id: "s1", scale: 1.001, offset: 1.5 };
  assert.deepEqual(timingTarget({ kind: "embedded", id: "3", key: "en:1" }, saved), { kind: "embedded", key: "en:1" });
  assert.deepEqual(timingTarget({ kind: "cablegram", id: "1000" }, saved), { kind: "saved", id: "s1", scale: 1.001 });
  assert.deepEqual(timingTarget(null, saved), { kind: "saved", id: "s1", scale: 1.001 });
  assert.equal(timingTarget({ kind: "off" }, saved), null);
  assert.equal(timingTarget({ kind: "embedded" }, saved), null);
  assert.deepEqual(TIMING_STEPS, [-1000, -250, 250, 1000]);
  assert.equal(nextTimingMs(599900, 1000), 600000);
  assert.equal(formatShift(-500), "−0.50 sec");
  assert.equal(formatShift(1250), "+1.25 sec");
});

test("a timing is saved for a track inside the file, or for the saved subtitle with its drift fix", async () => {
  const fetch = fakeFetch(
    [200, { access_token: "a", refresh_token: "r" }],
    [200, { subtitle: { kind: "embedded", key: "en:1" }, subtitle_tracks: [] }],
    [200, { track: "en:1", offsetMs: 500 }],
    [200, { id: "s1", offset: 1.5, scale: 1.001 }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  await api.verifyCode("a@b.co", "123456");
  assert.equal((await api.tvPlayback("tv 1")).subtitle.key, "en:1");
  assert.equal(fetch.calls[1].url, `${BASE}/api/control/playback/tv%201`);
  await api.saveSubtitleTiming({ kind: "embedded", key: "en:1" }, "item 1", 500);
  assert.equal(fetch.calls[2].url, `${BASE}/api/subtitles/embedded-timing/item/item%201`);
  assert.equal(fetch.calls[2].method, "PUT");
  assert.deepEqual(fetch.calls[2].body, { track: "en:1", offset_ms: 500 });
  await api.saveSubtitleTiming({ kind: "saved", id: "s1", scale: 1.001 }, "item 1", 1500);
  assert.equal(fetch.calls[3].url, `${BASE}/api/subtitles/s1/sync`);
  assert.equal(fetch.calls[3].method, "PATCH");
  assert.deepEqual(fetch.calls[3].body, { offset: 1.5, scale: 1.001 });
});

test("Telegram sign-in starts as the web platform and polls with the poll token, keeping tokens once signed in", async () => {
  const fetch = fakeFetch(
    [201, { id: "s-1", deep_link: "https://t.me/CablegramBot?start=ph_x", poll_token: "pt", expires_at: "later" }],
    [200, { status: "pending" }],
    [200, { status: "waiting_confirm" }],
    [200, { status: "signed_in", access_token: "a1", refresh_token: "r1", display_name: "Home", household_id: "h-1" }],
  );
  const storage = memoryStorage();
  const api = createApi({ base: BASE, storage, fetch });
  const started = await api.telegramStart();
  assert.equal(fetch.calls[0].url, `${BASE}/api/auth/telegram/start`);
  assert.deepEqual(fetch.calls[0].body, { platform: "web" });
  assert.equal(started.poll_token, "pt");
  assert.equal((await api.telegramStatus("s-1", "pt")).status, "pending");
  assert.equal(fetch.calls[1].url, `${BASE}/api/auth/telegram/status/s-1`);
  assert.equal(fetch.calls[1].headers.authorization, "Bearer pt");
  assert.equal((await api.telegramStatus("s-1", "pt")).status, "waiting_confirm");
  assert.equal(api.signedIn, false);
  assert.equal((await api.telegramStatus("s-1", "pt")).status, "signed_in");
  assert.equal(api.signedIn, true);
  assert.equal(api.householdName, "Home");
  assert.equal(api.householdId, "h-1");
});

test("Telegram sign-in: a new person gets a ticket without an email; a result already handed out reads as expired", async () => {
  const fetch = fakeFetch(
    [200, { status: "signup_required", signup_ticket: "t-1", name: "Sam" }],
    [410, { error: "used" }],
    [503, { error: "telegram_bot_unavailable" }],
  );
  const api = createApi({ base: BASE, storage: memoryStorage(), fetch });
  const result = await api.telegramStatus("s-1", "pt");
  assert.equal(result.status, "signup_required");
  assert.equal(result.email, undefined);
  assert.equal(api.signedIn, false);
  assert.deepEqual(await api.telegramStatus("s-1", "pt"), { status: "expired" });
  await assert.rejects(api.telegramStart(), (e) => e instanceof ApiError && e.code === "telegram_bot_unavailable");
});

test("adding an email to an account without one: read it, send a code, verify", async () => {
  const fetch = fakeFetch([200, { email: null, verified: false }], [202, { sent: true }], [200, { email: "a@b.co", verified: true }]);
  const storage = memoryStorage();
  storage.setItem("cablegram.session", JSON.stringify({ access_token: "a1", refresh_token: "r1" }));
  const api = createApi({ base: BASE, storage, fetch });
  assert.equal(await api.accountEmail(), null);
  assert.equal(fetch.calls[0].headers.authorization, "Bearer a1");
  await api.startAddEmail("a@b.co");
  assert.equal(fetch.calls[1].url, `${BASE}/api/me/email/start`);
  assert.deepEqual(fetch.calls[1].body, { email: "a@b.co" });
  await api.verifyAddEmail("a@b.co", "123456");
  assert.deepEqual(fetch.calls[2].body, { email: "a@b.co", code: "123456" });
});

test("account() says whether the account has an email, and nothing when the server doesn't tell", async () => {
  const storage = memoryStorage();
  storage.setItem("cablegram.session", JSON.stringify({ access_token: "a1", refresh_token: "r1" }));
  const fetch = fakeFetch(
    [200, { devices: [], user: { email: null, telegram_user_id: "42" } }],
    [200, { devices: [], user: { email: "a@b.co" } }],
    [200, { devices: [] }],
  );
  const api = createApi({ base: BASE, storage, fetch });
  assert.equal((await api.account()).hasEmail, false);
  assert.equal((await api.account()).hasEmail, true);
  assert.equal((await api.account()).hasEmail, null);
});

test("a title credits the service its poster came from", async () => {
  const { metadataCredit } = await import("../src/api.js");
  assert.equal(metadataCredit("https://artworks.thetvdb.com/banners/a.jpg").url, "https://thetvdb.com");
  assert.equal(metadataCredit("https://image.tmdb.org/t/p/w500/a.jpg").url, "https://www.themoviedb.org");
  assert.equal(metadataCredit("https://api.cablegram.app/api/artwork/tvdb/abc/banners/a.jpg").url, "https://thetvdb.com");
  assert.equal(metadataCredit("https://api.cablegram.app/api/artwork/tmdb/abc/t/p/w500/a.jpg").url, "https://www.themoviedb.org");
  for (const own of [null, undefined, "", "https://api.cablegram.app/api/catalog/items/1/poster", "https://example.com/artworks.thetvdb.com/a.jpg"]) {
    assert.equal(metadataCredit(own), null);
  }
});

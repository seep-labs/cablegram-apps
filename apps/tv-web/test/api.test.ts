import { describe, expect, it } from "vitest";
import { DENIED_LABEL, createApi, parseServerCapabilities, parseTitle, relayUrl, servingPhone, withChannelPosters } from "../src/api";
import { pickNext } from "../src/nav";
import { normalizeServerUrl, setServerUrl, serverUrl } from "../src/session";

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });

describe("parseTitle", () => {
  it("hides resume for completed titles and reads sources", () => {
    const t = parseTitle({ id: "1", title: "A", progress: { state: "completed", position_seconds: 50 },
      sources: [{ kind: "phone_local", origin_identity: "x", serving_device_id: "p1" }] });
    expect(t.resumeSeconds).toBeUndefined();
    expect(t.sources[0].originIdentity).toBe("x");
  });
  it("reads when a title was last played, and whether it was finished", () => {
    const at = "2026-12-26T16:24:34.000Z";
    expect(parseTitle({ id: "1", progress: { state: "completed", position_seconds: 50, updated_at: at } })).toMatchObject({ finished: true, watchedAt: Date.parse(at) });
    const older = parseTitle({ id: "1", progress: { state: "paused", position_seconds: 50 } });
    expect(older.finished).toBe(false);
    expect(older.watchedAt).toBeUndefined();
  });
});

describe("saveProgress", () => {
  it("reports a title as completed from 95 % on, whatever ended it, as on Android TV", async () => {
    const sent: string[] = [];
    const api = createApi({ token: () => "t", fetch: async (_url: string, init?: RequestInit) => { sent.push(JSON.parse(String(init?.body)).state); return json(200, {}); } } as never);
    await api.saveProgress("p", "i", 949, 1000, "stopped");
    await api.saveProgress("p", "i", 950, 1000, "stopped");
    await api.saveProgress("p", "i", 950, undefined, "paused");
    expect(sent).toEqual(["stopped", "completed", "paused"]);
  });
});

describe("relayUrl", () => {
  it("carries the capability and ticket as query parameters", () => {
    const u = new URL(relayUrl("https://api.example/", "ph 1", "media/abc", "cap", "tick"));
    expect(u.pathname).toBe("/relay/v1/p/ph%201/media/abc");
    expect(u.searchParams.get("token")).toBe("cap");
    expect(u.searchParams.get("rt")).toBe("tick");
  });
});

describe("servingPhone", () => {
  it("prefers the serving device and skips revoked phones", () => {
    const d = [{ id: "a", kind: "phone", revokedAt: "x" }, { id: "b", kind: "phone" }, { id: "c", kind: "phone" }];
    expect(servingPhone(d, "c")?.id).toBe("c");
    expect(servingPhone(d, "a")?.id).toBe("b");
  });
});

describe("telegramLink", () => {
  it("gives the household's own library channel, or none", async () => {
    const link = (body: unknown) => createApi({ base: "https://api.example", token: () => "t", fetch: async () => json(200, body) }).telegramLink();
    expect((await link({ linked: true, library_chat_id: -1001234567890 })).libraryChatId).toBe("-1001234567890");
    expect((await link({ linked: true })).libraryChatId).toBeNull();
  });
});

describe("reviewer sign-in", () => {
  it("reads the reviewer address only when the server offers it, and survives a failure", async () => {
    const offered = createApi({ base: "https://api.example", fetch: async () => json(200, { email_code: true, tv_reviewer_email: "r@example.com" }) });
    expect(await offered.tvReviewerEmail()).toBe("r@example.com");
    const usual = createApi({ base: "https://api.example", fetch: async () => json(200, { email_code: true }) });
    expect(await usual.tvReviewerEmail()).toBeUndefined();
    const down = createApi({ base: "https://api.example", fetch: async () => json(503, {}) });
    expect(await down.tvReviewerEmail()).toBeUndefined();
  });
  it("sends the TV's own session, the address and the code", async () => {
    let sent: { url: string; body: unknown } | undefined;
    const api = createApi({ base: "https://api.example", fetch: async (url, init) => {
      sent = { url, body: JSON.parse(String(init?.body)) };
      return json(202, { status: "paired" });
    } });
    await api.reviewerSignIn({ sessionId: "s1", pin: "123456", pairingToken: "pt", expiresAt: "" }, "r@example.com", "482913");
    expect(sent?.url).toContain("api/auth/device/reviewer-sign-in");
    expect(sent?.body).toEqual({ session_id: "s1", pairing_token: "pt", email: "r@example.com", code: "482913" });
  });
});

describe("resolvePlayback", () => {
  const phoneTitle = parseTitle({ id: "1", title: "A", sources: [{ kind: "phone_local", origin_identity: "x", serving_device_id: "p1" }] });
  it("plays a phone copy through the relay", async () => {
    const api = createApi({ base: "https://api.example", token: () => "t", fetch: async (url) =>
      url.endsWith("api/me") ? json(200, { devices: [{ id: "p1", kind: "phone" }] }) : json(200, { ticket: "rt1" }) });
    const p = await api.resolvePlayback(phoneTitle, "cap");
    expect(p.status).toBe("ready");
    expect(p.url).toContain("/relay/v1/p/p1/media/x");
  });
  it("plays a web title from its link, not through a phone", async () => {
    const asked: string[] = [];
    const api = createApi({ base: "https://api.example", token: () => "t", fetch: async (url) => {
      asked.push(url);
      if (url.endsWith("api/playback/resolve")) return json(200, { status: "ready", url: "https://samples.example/film.mp4", headers: {} });
      return url.endsWith("api/me") ? json(200, { devices: [{ id: "p1", kind: "phone" }] }) : json(200, { ticket: "rt1" });
    } });
    const web = parseTitle({ id: "w1", title: "Film", sources: [{ kind: "web", origin_identity: "web:key" }] });
    const p = await api.resolvePlayback(web, "cap");
    expect(p.status).toBe("ready");
    expect(p.url).toBe("https://samples.example/film.mp4");
    expect(p.engine).toBeUndefined();
    expect(asked.some((u) => u.includes("relay"))).toBe(false);
  });
  it("refuses Telegram-only titles with an explanation", async () => {
    const api = createApi({ fetch: async () => json(200, {}) });
    const tg = parseTitle({ id: "3", sources: [{ kind: "telegram", origin_identity: "tg:1:2" }] });
    const res = await api.resolvePlayback(tg, undefined);
    expect(res.status).toBe("unsupported");
    expect(res.failure_reason).toBeUndefined();
    expect(res.message).toMatch(/Telegram/);
  });
  it("reports phone_replaced when serving phone record is revoked", async () => {
    const api = createApi({
      base: "https://api.example",
      token: () => "t",
      fetch: async (url) => url.endsWith("api/me") ? json(200, { devices: [{ id: "p1", kind: "phone", revoked_at: "2026-10-01T00:00:00Z" }, { id: "p2", kind: "phone" }] }) : json(404, {}),
    });
    const oldPhoneTitle = parseTitle({ id: "1", title: "A", sources: [{ kind: "phone_local", origin_identity: "x", serving_device_id: "p1" }] });
    const p = await api.resolvePlayback(oldPhoneTitle, "cap");
    expect(p.status).toBe("denied");
    expect(p.failure_reason).toBe("phone_replaced");
    expect(p.message).toContain("previous phone install");
  });
  it("reports cloud failure reasons with typed reason", async () => {
    const api = createApi({
      base: "https://api.example",
      token: () => "t",
      fetch: async (url) => {
        if (url.endsWith("api/playback/resolve")) return json(429, { error: "cloud_limited" });
        return json(404, {});
      },
    });
    const cloudTitle = parseTitle({ id: "c1", title: "Cloud", sources: [{ kind: "own_cloud", origin_identity: "c1" }] });
    const p = await api.resolvePlayback(cloudTitle, undefined);
    expect(p.status).toBe("denied");
    expect(p.failure_reason).toBe("cloud_limited");
  });
  it("plays a private title after phone approval and carries the lan pass", async () => {
    let awaitingApprovalCalled = false;
    let statusMessage = "";
    const priv = parseTitle({
      id: "priv1",
      title: "Secret",
      sources: [{ kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph1" }],
    });
    const calls: string[] = [];
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        calls.push(`${init?.method ?? "GET"} ${url}`);
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-1", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-1")) {
          return json(200, { attempt_id: "att-1", status: "approved" });
        }
        if (url.endsWith("api/playback/private-approvals/att-1/start") && init?.method === "POST") {
          return json(200, { lan_pass: "pass-123", expires_at: "2026-10-26T19:00:00Z" });
        }
        if (url.endsWith("api/me")) {
          return json(200, { devices: [{ id: "ph1", kind: "phone" }] });
        }
        if (url.endsWith("api/relay/ticket")) {
          return json(200, { ticket: "rt1" });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", {
      pollIntervalMs: 5,
      onAwaitingApproval: () => { awaitingApprovalCalled = true; },
      onStatus: (s) => { statusMessage = s; },
    });

    expect(awaitingApprovalCalled).toBe(true);
    expect(statusMessage).toContain("Waiting for your phone to approve");
    expect(p.status).toBe("ready");
    expect(p.url).toBe("https://api.example/relay/v1/p/ph1/media/file-p?token=cap&pass=pass-123&rt=rt1");
    expect(calls).toContain("POST https://api.example/api/playback/private-approvals");
    expect(calls).toContain("GET https://api.example/api/playback/private-approvals/att-1");
    expect(calls).toContain("POST https://api.example/api/playback/private-approvals/att-1/start");
  });
  it("returns denied status when the phone denies approval", async () => {
    const priv = parseTitle({
      id: "priv2",
      sources: [{ kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph1" }],
    });
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-2", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-2")) {
          return json(200, { attempt_id: "att-2", status: "denied" });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", { pollIntervalMs: 5 });
    expect(p.status).toBe("denied");
    expect(p.message).toBe(DENIED_LABEL);
  });
  it("cancels approval request and stops polling when signal aborts", async () => {
    const priv = parseTitle({
      id: "priv3",
      sources: [{ kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph1" }],
    });
    const controller = new AbortController();
    const calls: string[] = [];
    let polls = 0;
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        calls.push(`${init?.method ?? "GET"} ${url}`);
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-3", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-3")) {
          polls++;
          controller.abort();
          return json(200, { attempt_id: "att-3", status: "pending" });
        }
        if (url.endsWith("api/playback/private-approvals/att-3/cancel") && init?.method === "POST") {
          return json(200, { ok: true });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", {
      signal: controller.signal,
      pollIntervalMs: 5,
    });

    expect(p.status).toBe("denied");
    expect(calls).toContain("POST https://api.example/api/playback/private-approvals/att-3/cancel");
    expect(polls).toBe(1);
  });
  it("returns timeout error and cancels when approval times out", async () => {
    const priv = parseTitle({
      id: "priv4",
      sources: [{ kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph1" }],
    });
    const calls: string[] = [];
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        calls.push(`${init?.method ?? "GET"} ${url}`);
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-4", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-4")) {
          return json(200, { attempt_id: "att-4", status: "pending" });
        }
        if (url.endsWith("api/playback/private-approvals/att-4/cancel") && init?.method === "POST") {
          return json(200, { ok: true });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", {
      pollIntervalMs: 5,
      maxWaitSeconds: 0.02,
    });

    expect(p.status).toBe("denied");
    expect(p.message).toBe("No approval came in time. Start playback again when your phone is nearby.");
    expect(calls).toContain("POST https://api.example/api/playback/private-approvals/att-4/cancel");
  });
  it("resolves private cloud titles with attemptId upon approval", async () => {
    const privCloud = parseTitle({
      id: "priv-cloud",
      sources: [{ kind: "own_cloud", origin_identity: "c1", private: true }],
    });
    let resolveBody: Record<string, unknown> | null = null;
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-cloud", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-cloud")) {
          return json(200, { attempt_id: "att-cloud", status: "approved" });
        }
        if (url.endsWith("api/playback/resolve") && init?.method === "POST") {
          resolveBody = JSON.parse(init.body as string);
          return json(200, { status: "ready", url: "https://cloud.example/video.mp4", headers: { "X-Custom": "1" } });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(privCloud, undefined, { pollIntervalMs: 5 });
    expect(p.status).toBe("ready");
    expect(p.url).toBe("https://cloud.example/video.mp4");
    expect(p.headers).toEqual({ "X-Custom": "1" });
    expect(resolveBody).toEqual({ media_item_id: "priv-cloud", attempt_id: "att-cloud" });
  });
  it("plays from cloud without calling /start when relay ticket fails and cloud copy exists", async () => {
    const privBoth = parseTitle({
      id: "priv-both",
      sources: [
        { kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph1" },
        { kind: "own_cloud", origin_identity: "c1", private: true },
      ],
    });
    const calls: string[] = [];
    let resolveBody: Record<string, unknown> | null = null;
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        calls.push(`${init?.method ?? "GET"} ${url}`);
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-fallback", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-fallback")) {
          return json(200, { attempt_id: "att-fallback", status: "approved" });
        }
        if (url.endsWith("api/me")) {
          return json(200, { devices: [{ id: "ph1", kind: "phone" }] });
        }
        if (url.endsWith("api/relay/ticket")) {
          return json(503, { error: "relay_unavailable" });
        }
        if (url.endsWith("api/playback/resolve") && init?.method === "POST") {
          resolveBody = JSON.parse(init.body as string);
          return json(200, { status: "ready", url: "https://cloud.example/fallback.mp4", headers: {} });
        }
        if (url.includes("/start")) {
          return json(200, { lan_pass: "pass-consumed" });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(privBoth, "cap", { pollIntervalMs: 5 });
    expect(p.status).toBe("ready");
    expect(p.url).toBe("https://cloud.example/fallback.mp4");
    expect(resolveBody).toEqual({ media_item_id: "priv-both", attempt_id: "att-fallback" });
    expect(calls.some((c) => c.includes("/start"))).toBe(false);
  });
  it("falls through to cloud when serving phone is not found", async () => {
    const priv = parseTitle({
      id: "priv-nophone",
      sources: [
        { kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph-missing" },
        { kind: "own_cloud", origin_identity: "c1", private: true },
      ],
    });
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-np", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-np")) {
          return json(200, { attempt_id: "att-np", status: "approved" });
        }
        if (url.endsWith("api/me")) {
          return json(200, { devices: [] }); // no phones
        }
        if (url.endsWith("api/playback/resolve") && init?.method === "POST") {
          return json(200, { status: "ready", url: "https://cloud.example/nophone.mp4", headers: {} });
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", { pollIntervalMs: 5 });
    expect(p.status).toBe("ready");
    expect(p.url).toBe("https://cloud.example/nophone.mp4");
  });
  it("reports phone not available when serving phone is not found and no cloud copy exists", async () => {
    const priv = parseTitle({
      id: "priv-nocloud",
      sources: [
        { kind: "phone_local", origin_identity: "file-p", private: true, serving_device_id: "ph-missing" },
      ],
    });
    const api = createApi({
      base: "https://api.example",
      token: () => "tv-token",
      fetch: async (url, init) => {
        if (url.endsWith("api/playback/private-approvals") && init?.method === "POST") {
          return json(201, { attempt_id: "att-nc", expires_at: "2026-10-26T18:00:00Z" });
        }
        if (url.endsWith("api/playback/private-approvals/att-nc")) {
          return json(200, { attempt_id: "att-nc", status: "approved" });
        }
        if (url.endsWith("api/me")) {
          return json(200, { devices: [] }); // no phones
        }
        return json(404, {});
      },
    });

    const p = await api.resolvePlayback(priv, "cap", { pollIntervalMs: 5 });
    expect(p.status).toBe("denied");
    expect(p.message).toBe("Your phone isn't available.");
  });
  it("maps a PIN failure to its status", async () => {
    const api = createApi({ fetch: async () => json(403, { error: "wrong_pin" }) });
    expect(await api.unlockProfile("p", "0000")).toBe(403);
  });
});

describe("pickNext", () => {
  const r = (l: number, t: number) => ({ left: l, top: t, right: l + 100, bottom: t + 100 });
  it("moves in the pressed direction and prefers the aligned neighbour", () => {
    const from = r(0, 0);
    expect(pickNext(from, [r(200, 0), r(200, 300)], "right")).toBe(0);
    expect(pickNext(from, [r(0, 200), r(300, 200)], "down")).toBe(0);
    expect(pickNext(from, [r(200, 0)], "left")).toBe(-1);
  });
});

import { pairLink } from "../src/pairlink";
describe("pairLink", () => {
  it("matches the Android TV link shape", () => {
    expect(pairLink("https://app.example/", "123456", "LG TV")).toBe("https://app.example/?pair=123456&tv=LG%20TV");
    expect(pairLink("https://app.example", "123456", "LG TV", true)).toBe("https://app.example/?pair=123456&tv=LG%20TV&own=1");
  });
});

describe("preflight", () => {
  it("passes video through and reads the relay's error code", async () => {
    const { preflight, relayMessage } = await import("../src/api");
    expect(await preflight("u", async () => new Response("x", { status: 206 }))).toBeNull();
    const refused = await preflight("u", async () => json(429, { error: "relay_streams_exceeded" }));
    expect(refused).toEqual({ status: 429, error: "relay_streams_exceeded" });
    expect(relayMessage(429, "relay_streams_exceeded")).toMatch(/Too many relay streams/);
    expect(await preflight("u", async () => { throw new Error("offline"); })).toEqual({ status: null });
  });

  it("never gives a Telegram title through the phone the local-file advice (#252)", async () => {
    const { isPhoneTelegramUrl, relayMessage } = await import("../src/api");
    expect(isPhoneTelegramUrl("https://api.cablegram.app/relay/v1/p/abc/telegram/AgADabcdEFGH?token=t&rt=r")).toBe(true);
    expect(isPhoneTelegramUrl("https://192.168.1.4:8765/telegram/AgADabcdEFGH?link=l")).toBe(true);
    expect(isPhoneTelegramUrl("https://api.cablegram.app/relay/v1/p/abc/media/x?rt=r")).toBe(false);
    expect(relayMessage(404, "telegram_not_found", true)).toMatch(/Telegram library channel/);
    expect(relayMessage(503, "telegram_unavailable", true)).toMatch(/couldn't reach Telegram/);
    expect(relayMessage(404, "not_found", true)).toMatch(/Telegram video/);
    expect(relayMessage(404, "not_found", true)).not.toMatch(/Add the video again/);
    expect(relayMessage(404, "not_found")).toMatch(/Add the video again/);
  });
});

describe("server capabilities and runtime server URL", () => {
  it("parses Community capabilities and skips subtitle and relay requests when disabled", async () => {
    const calls: string[] = [];
    const api = createApi({
      base: "https://community.example",
      fetch: async (url) => {
        calls.push(url);
        if (url.endsWith("api/server")) {
          return json(200, {
            api_version: 1,
            edition: "community",
            auth: { mode: "device" },
            features: { subtitles: false, relay: false, artwork: false },
          });
        }
        return json(500, {});
      },
    });
    const caps = await api.server();
    expect(caps.edition).toBe("community");
    expect(caps.authMode).toBe("device");
    expect(caps.features.subtitles).toBe(false);
    expect(caps.features.relay).toBe(false);
    expect(caps.features.telegram).toBe(true);

    // Subtitles should not make an HTTP request when subtitles=false
    const subs = await api.subtitles("item-1");
    expect(subs).toEqual([]);
    expect(calls).toEqual(["https://community.example/api/server"]);

    // Phone-only title should report relay unsupported without calling /api/me or /api/relay/ticket
    const phoneTitle = parseTitle({ id: "1", title: "A", sources: [{ kind: "phone_local", origin_identity: "x", serving_device_id: "p1" }] });
    const pb = await api.resolvePlayback(phoneTitle, "cap");
    expect(pb.status).toBe("unsupported");
    expect(pb.message).toMatch(/Relay playback is not enabled/);
  });

  it("normalizes HTTPS and LAN HTTP server URLs and rejects public HTTP", () => {
    expect(normalizeServerUrl("https://tv.example.com/")).toBe("https://tv.example.com");
    expect(normalizeServerUrl("http://192.168.1.20:3000/")).toBe("http://192.168.1.20:3000");
    expect(normalizeServerUrl("http://tv.example.com")).toBeUndefined();
    expect(setServerUrl("https://self.example.com/")).toBe("https://self.example.com");
    expect(serverUrl()).toBe("https://self.example.com");
    setServerUrl(null);
    expect(serverUrl()).toBeUndefined();
  });

  it("parses default capabilities when fields are omitted", () => {
    const caps = parseServerCapabilities({});
    expect(caps.features.telegram).toBe(true);
    expect(caps.features.lanPlayback).toBe(true);
    expect(caps.features.artwork).toBe(false);
  });
});

describe("#245 channel posters", () => {
  const title = (raw: Record<string, unknown>) => parseTitle({ id: "t1", poster_url: "https://img/tmdb.jpg", sources: [{ kind: "telegram" }], ...raw });

  it("reads the post's message id, never for a private title", () => {
    expect(title({ channel_poster: { message_id: 77 } }).channelPosterMessageId).toBe(77);
    expect(title({}).channelPosterMessageId).toBeUndefined();
    expect(title({ channel_poster: { message_id: 77 }, sources: [{ kind: "telegram", private: true }] }).channelPosterMessageId).toBeUndefined();
  });

  it("shows the phone's copy first and keeps the catalog poster as the fallback", () => {
    const [withPhoto, plain] = withChannelPosters([title({ channel_poster: { message_id: 77 } }), title({ id: "t2" })], (id) => `relay/${id}`);
    expect(withPhoto.posterUrl).toBe("relay/t1");
    expect(withPhoto.posterFallbackUrl).toBe("https://img/tmdb.jpg");
    expect(plain.posterUrl).toBe("https://img/tmdb.jpg");
    expect(plain.posterFallbackUrl).toBeUndefined();
  });
});

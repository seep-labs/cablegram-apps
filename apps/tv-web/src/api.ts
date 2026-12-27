import { API_BASE, TG_DIRECT } from "./config";
import { parseTelegramIdentity } from "./telegram-identity";
import { parseSubtitleStyle, type SubtitleStyle } from "./subtitles";
import type { Device, DeviceSession, MeInfo, PairingStatus, Playback, Profile, ServerCapabilities, Source, SwitchRequest, Title } from "./types";

export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string) { super(code); }
}

type Fetch = (input: string, init?: RequestInit) => Promise<Response>;
// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Json = Record<string, any>;

const str = (v: unknown): string | undefined => (typeof v === "string" && v ? v : undefined);
const num = (v: unknown): number | undefined => (typeof v === "number" ? v : undefined);
const time = (v: unknown): number | undefined => { const at = Date.parse(str(v) ?? ""); return isNaN(at) ? undefined : at; };

/** A title played this far counts as finished, as on Android TV: the credits are rarely watched to the last second. */
export const isFinished = (positionSeconds: number, durationSeconds: number | undefined): boolean =>
  !!durationSeconds && durationSeconds > 0 && positionSeconds >= durationSeconds * 0.95;

/** Phone-served sources (LAN/relay) carry an origin identity and are neither Telegram, the household cloud nor a web link. */
export const isPhoneSource = (s: Source) =>
  s.kind !== "telegram" && s.kind !== "own_cloud" && s.kind !== "web" && !!s.originIdentity;
const usable = (s: Source) => s.archiveState !== "archived" && s.availability !== "unavailable";

export function parseTitle(raw: Json): Title {
  const progress = raw.progress as Json | undefined;
  const resume = progress && progress.state !== "completed" ? num(progress.position_seconds) : undefined;
  const sources: Source[] = ((raw.sources as Json[] | undefined) ?? []).map((s) => ({
    kind: str(s.kind), originIdentity: str(s.origin_identity), isPrivate: s.private === true,
    servingDeviceId: str(s.serving_device_id), availability: str(s.availability), archiveState: str(s.archive_state),
  }));
  const isPrivate = sources.some((s) => s.isPrivate);
  const kinds: string[] = [];
  sources.filter(usable).forEach((s) => { if (s.kind && kinds.indexOf(s.kind) < 0) kinds.push(s.kind); });
  return {
    id: String(raw.id),
    title: str(raw.title),
    // A private title's artwork is never shown on the TV; it gets a branded stand-in instead.
    posterUrl: isPrivate ? undefined : str(raw.poster_url),
    backdropUrl: isPrivate ? undefined : str(raw.backdrop_url),
    overview: str(raw.overview),
    year: num(raw.year) ?? num(raw.release_year),
    durationSeconds: num(raw.duration_seconds) ?? num(progress?.duration_seconds),
    resumeSeconds: resume,
    finished: progress?.state === "completed",
    watchedAt: time(progress?.updated_at),
    mediaType: str(raw.media_type) ?? "movie",
    season: num(raw.season_number), episode: num(raw.episode_number), episodeTitle: str(raw.episode_title),
    inMyList: raw.in_my_list === true,
    genres: ((raw.genres as unknown[] | undefined) ?? []).filter((g): g is string => typeof g === "string"),
    addedAt: str(raw.created_at) ?? "",
    tmdbId: num(raw.tmdb_id),
    isPrivate,
    sourceKinds: kinds,
    unavailable: sources.length > 0 && !sources.some(usable),
    sources,
    collections: ((raw.collections as Json[] | undefined) ?? [])
      .filter((c) => typeof c?.id === "string" && typeof c?.name === "string")
      .map((c) => ({ id: c.id as string, name: c.name as string })),
    channelPosterMessageId: isPrivate ? undefined : num((raw.channel_poster as Json | undefined)?.message_id),
  };
}

/**
 * #245: a title whose library channel post holds a photo shows the phone's copy of it (`phonePoster` builds that URL), with the
 * catalog poster as the fallback. This TV has no Telegram of its own for photos, so the phone is the only way to the photo.
 */
export function withChannelPosters(titles: Title[], phonePoster: (id: string) => string): Title[] {
  return titles.map((t) => (t.channelPosterMessageId == null || t.isPrivate
    ? t
    : { ...t, posterUrl: phonePoster(t.id), posterFallbackUrl: t.posterUrl }));
}

/** The relay URL for a phone path; `rt` authorizes this TV at the relay because `<video>` cannot send headers. */
export function relayUrl(base: string, phoneId: string, path: string, capability: string | undefined, ticket: string, pass?: string) {
  const url = new URL(`${base.replace(/\/+$/, "")}/relay/v1/p/${encodeURIComponent(phoneId)}/${path}`);
  if (capability) url.searchParams.set("token", capability);
  if (pass) url.searchParams.set("pass", pass);
  url.searchParams.set("rt", ticket);
  return url.toString();
}

export const GRANT_WAIT_SECONDS = 60;
export const DENIED_LABEL = "Playback wasn't approved on the phone";
export const RELAY_DISABLED_MESSAGE = "Relay playback is not enabled on this server. Play phone-stored videos on the Android TV app over your local network.";

export interface ResolveOptions {
  onAwaitingApproval?: () => void;
  onStatus?: (status: string) => void;
  signal?: AbortSignal;
  pollIntervalMs?: number;
  maxWaitSeconds?: number;
}

function sleep(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (signal?.aborted) return resolve();
    let timer: ReturnType<typeof setTimeout> | null = null;
    const onAbort = () => {
      if (timer) clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
      resolve();
    };
    timer = setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    signal?.addEventListener("abort", onAbort);
  });
}

/** A Telegram title the phone streams from its own session, over the LAN or the relay (PlayerScreen.kt isPhoneTelegramUrl). */
export function isPhoneTelegramUrl(url: string | null | undefined): boolean {
  if (!url) return false;
  try {
    return /^(\/relay\/v1\/p\/[^/]+|\/lan\/[0-9a-f]+)?\/telegram\/[A-Za-z0-9_-]+$/.test(new URL(url, "http://x").pathname);
  } catch {
    return false;
  }
}

/**
 * Why a playback URL failed, in the Android TV app's words (PlayerScreen.kt relayMessage). [telegram]: a Telegram title
 * through the phone, which is never a file on the phone (#252).
 */
export function relayMessage(status: number | null, error: string | undefined, telegram = false): string {
  if (status == null) return "Can't reach Cablegram from this TV. Check the TV's internet connection.";
  if (!error && status >= 500) return "Cablegram's relay isn't reachable right now. Try again in a few minutes.";
  switch (error) {
    case "phone_offline": return "Your phone isn't reachable. Open Cablegram on the phone and check that it has internet.";
    case "mobile_data_not_allowed": return "Your phone is on mobile data, and streaming over mobile data is turned off in Cablegram's settings on the phone.";
    case "relay_email_unverified": return "Free relay needs a confirmed email. Open Cablegram on your phone and confirm your email in Settings.";
    case "relay_free_device_limit": return "Free relay isn't available: your phone already gives free relay to other Cablegram accounts. Upgrade your plan to use it here.";
    case "relay_quota_exceeded": return "This month's relay traffic is used up. Upgrade your plan to keep watching here.";
    case "relay_streams_exceeded": return "Too many relay streams are running on your account. Stop one and try again.";
    case "approval_required": return "Playback wasn't approved on the phone.";
    case "not_in_library": return "This video isn't on your phone. Add the video again on your phone.";
    case "telegram_not_signed_in": return "Telegram isn't connected on this TV or your phone.";
    case "telegram_unavailable": return "Your phone couldn't reach Telegram just now. Check that the phone is online, then try again.";
    case "telegram_not_found": return "This video is no longer in your Telegram library channel. Remove it from the library, or post it to the channel again.";
  }
  if (error === "phone_timeout" || error === "phone_disconnected" || status === 502 || status === 504) {
    return "Your phone didn't respond. Check that Cablegram is open on the phone.";
  }
  if (status === 401 || status === 403) return "This TV isn't allowed to play this video any more. Pair it again from your phone.";
  // A phone from before #252 also answered 404 when it could not check.
  if (status === 404 && telegram) return "Your phone couldn't find this Telegram video. Check that it's still in your library channel, then try again.";
  if (status === 404) return "This video isn't on your phone. Add the video again on your phone.";
  if (status === 503 && error === "telegram_not_signed_in") return "Telegram isn't connected on this TV or your phone.";
  return "This video can't play right now.";
}

/** Asks for the first byte of [url]: null when it answers with video, else the HTTP status and the server's error code. */
export async function preflight(url: string, doFetch: Fetch = (i, init) => fetch(i, init)): Promise<{ status: number | null; error?: string } | null> {
  try {
    const res = await doFetch(url, { headers: { range: "bytes=0-0" } });
    if (res.ok) { await res.text().catch(() => ""); return null; }
    let error: string | undefined;
    try { error = str(JSON.parse(await res.text()).error); } catch { /* not JSON */ }
    return { status: res.status, error };
  } catch {
    return { status: null };
  }
}

export function servingPhone(devices: Device[], servingDeviceId?: string): Device | undefined {
  const phones = devices.filter((d) => d.kind === "phone" && !d.revokedAt);
  return phones.find((d) => d.id === servingDeviceId) ?? phones[0];
}

export function parseServerCapabilities(raw: Json | null | undefined): ServerCapabilities {
  const f = (raw?.features as Json | undefined) ?? {};
  const auth = (raw?.auth as Json | undefined) ?? {};
  return {
    apiVersion: num(raw?.api_version) ?? 1,
    edition: str(raw?.edition) ?? "hosted",
    serverVersion: str(raw?.server_version) ?? "0.1.0",
    authMode: auth.mode === "device" ? "device" : "account",
    features: {
      artwork: f.artwork === true,
      aiTitleResolution: f.ai_title_resolution === true,
      subtitles: f.subtitles === true,
      relay: f.relay === true,
      webImport: f.web_import === true,
      cloudStorage: f.cloud_storage === true,
      telegram: f.telegram !== false,
      lanPlayback: f.lan_playback !== false,
      profileLock: f.profile_lock !== false,
    },
  };
}

export function createApi(opts: { base?: string | (() => string); fetch?: Fetch; token?: () => string | undefined } = {}) {
  const resolveBase = () => (typeof opts.base === "function" ? opts.base() : (opts.base ?? API_BASE)).replace(/\/+$/, "");
  const doFetch: Fetch = opts.fetch ?? ((i, init) => fetch(i, init));
  const capsCache = new Map<string, ServerCapabilities>();

  async function call(path: string, init: RequestInit = {}, auth?: string): Promise<Json | null> {
    const base = resolveBase();
    const headers: Record<string, string> = { "content-type": "application/json", ...(init.headers as Json | undefined) };
    const token = opts.token?.();
    const bearer = auth ?? (token ? `Bearer ${token}` : undefined);
    if (bearer) headers.authorization = bearer;
    const res = await doFetch(`${base}/${path}`, { ...init, headers });
    if (res.status === 204) return null;
    const text = await res.text();
    let body: Json = {};
    try { body = text ? JSON.parse(text) : {}; } catch { /* non-JSON error page */ }
    if (!res.ok) throw new ApiError(res.status, str(body.error) ?? `http_${res.status}`);
    return body;
  }

  const bearer = (token?: string) => (token ? `Bearer ${token}` : undefined);
  const avatarUrl = (url?: string) => (!url ? undefined : /^(https?:|data:)/.test(url) ? url : `${resolveBase()}/${url.replace(/^\/+/, "")}`);

  const api = {
    baseUrl: () => resolveBase(),
    async server(force = false): Promise<ServerCapabilities> {
      const base = resolveBase();
      if (!force && capsCache.has(base)) return capsCache.get(base)!;
      try {
        const b = await call("api/server");
        const caps = parseServerCapabilities(b);
        capsCache.set(base, caps);
        return caps;
      } catch (e) {
        if (e instanceof ApiError && e.status === 404) {
          const legacy = parseServerCapabilities({
            api_version: 1,
            edition: "hosted",
            auth: { mode: "account" },
            features: { artwork: true, subtitles: true, relay: true, telegram: true, lan_playback: true, profile_lock: true },
          });
          capsCache.set(base, legacy);
          return legacy;
        }
        throw e;
      }
    },
    async createDeviceSession(deviceName: string, hardwareId?: string): Promise<DeviceSession> {
      const b = (await call("api/auth/device", { method: "POST", body: JSON.stringify({ deviceName, hardwareId }) }))!;
      return { sessionId: b.session_id, pin: String(b.pin), pairingToken: b.pairing_token, expiresAt: b.expires_at };
    },
    /** The address a TV signs in as during a store review, or undefined when this server isn't offering that (the usual case). */
    async tvReviewerEmail(): Promise<string | undefined> {
      try {
        return str((await call("api/auth/methods"))?.tv_reviewer_email);
      } catch {
        return undefined;
      }
    },
    async telegramBotMethod(): Promise<{ username: string } | undefined> {
      try {
        const b = await call("api/auth/methods");
        const username = str(b?.telegram_bot?.username);
        return username ? { username } : undefined;
      } catch {
        return undefined;
      }
    },
    async legalDocuments(): Promise<{ terms: { version: string; url: string }; privacy: { version: string; url: string } }> {
      const b = (await call("api/legal"))!;
      return {
        terms: { version: String(b.terms.version), url: String(b.terms.url) },
        privacy: { version: String(b.privacy.version), url: String(b.privacy.url) },
      };
    },
    async telegramStart(
      session: DeviceSession,
      accepted: { terms_version: string; privacy_version: string },
    ): Promise<{ id: string; apiId: number; apiHash: string; botUsername: string; startParam: string; expiresAt: string }> {
      const b = (await call("api/auth/device/telegram-start", {
        method: "POST",
        body: JSON.stringify({
          session_id: session.sessionId,
          pairing_token: session.pairingToken,
          accepted,
          age_confirmed: true,
        }),
      }))!;
      return {
        id: String(b.id),
        apiId: Number(b.api_id),
        apiHash: String(b.api_hash),
        botUsername: String(b.bot_username),
        startParam: String(b.start_param),
        expiresAt: String(b.expires_at),
      };
    },
    async telegramStartState(session: DeviceSession, id: string): Promise<{ state: string }> {
      const b = (await call(`api/auth/device/telegram-start/${encodeURIComponent(id)}`, {}, `Pairing ${session.pairingToken}`))!;
      return { state: String(b.state) };
    },
    /** Claims the session on screen with a store reviewer's code; pairingStatus then finds it paired. */
    async reviewerSignIn(session: DeviceSession, email: string, code: string): Promise<void> {
      await call("api/auth/device/reviewer-sign-in", { method: "POST", body: JSON.stringify({
        session_id: session.sessionId, pairing_token: session.pairingToken, email, code,
      }) });
    },
    async pairingStatus(session: DeviceSession): Promise<PairingStatus> {
      const b = (await call(`api/auth/device/${session.sessionId}`, {}, `Pairing ${session.pairingToken}`))!;
      return { status: b.status, accessToken: str(b.access_token), lanCapability: str(b.lan_capability) };
    },
    /** [token] picks the account; a TV can hold several. */
    async profiles(token?: string): Promise<Profile[]> {
      const b = (await call("api/profiles", {}, bearer(token)))!;
      return ((b.profiles as Json[]) ?? []).map((p) => ({
        id: p.id, name: p.name, pinSet: p.pin_set === true, avatarUrl: avatarUrl(str(p.avatarUrl) ?? str(p.avatar_url)),
        subtitleStyle: parseSubtitleStyle(p.subtitle_style),
      }));
    },
    /** The profile's subtitle look, for the phone and every TV; the server tells the other TVs to read it again. */
    async saveSubtitleStyle(profileId: string, style: SubtitleStyle): Promise<void> {
      await call(`api/profiles/${profileId}/subtitle-style`, { method: "PATCH", body: JSON.stringify({ subtitle_style: style }) });
    },
    /** Returns the HTTP status: 2xx unlocked, 403 wrong PIN, 429 locked out, 0 no answer. */
    async unlockProfile(profileId: string, pin: string, token?: string): Promise<number> {
      try { await call(`api/profiles/${profileId}/unlock`, { method: "POST", body: JSON.stringify({ pin }) }, bearer(token)); return 200; }
      catch (e) { return e instanceof ApiError ? e.status : 0; }
    },
    /** Profile lock: "approved" opens at once, otherwise a phone in the household has to allow it. */
    async requestProfileSwitch(profileId: string, deviceName: string, token?: string): Promise<SwitchRequest> {
      const b = (await call("api/profiles/switch-requests", { method: "POST", body: JSON.stringify({ profileId, deviceName }) }, bearer(token)))!;
      return { requestId: b.requestId, status: b.status, botBlocked: b.bot_blocked === true };
    },
    async profileSwitch(requestId: string, token?: string): Promise<SwitchRequest> {
      const b = (await call(`api/profiles/switch-requests/${requestId}`, {}, bearer(token)))!;
      return { requestId: b.requestId ?? requestId, status: b.status };
    },
    async cancelProfileSwitch(requestId: string, token?: string) {
      await call(`api/profiles/switch-requests/${requestId}/cancel`, { method: "POST", body: "{}" }, bearer(token));
    },
    /** The Cablegram subtitle saved for this title, already synchronized; empty when there is none or the server has no subtitle service. */
    async subtitles(itemId: string): Promise<{ id: string; label: string; content: string }[]> {
      return (await api.subtitlePlayback(itemId)).tracks;
    },
    /** The saved subtitles and the timing fixes (milliseconds, by track key) for the tracks inside the file. */
    async subtitlePlayback(itemId: string): Promise<{ tracks: { id: string; label: string; content: string }[]; embeddedTimings: Record<string, number> }> {
      if (capsCache.get(resolveBase())?.features.subtitles === false) return { tracks: [], embeddedTimings: {} };
      try {
        const b = await call(`api/subtitles/playback/item/${encodeURIComponent(itemId)}`);
        const tracks = ((b?.subtitles as Json[] | undefined) ?? []).filter((t) => str(t.content)).map((t) => ({
          id: String(t.trackId), content: t.content as string,
          label: `${str(t.label) ?? str(t.language) ?? "Subtitles"} · Cablegram`,
        }));
        const embeddedTimings: Record<string, number> = {};
        for (const t of (b?.embeddedTimings as Json[] | undefined) ?? []) {
          if (typeof t.track === "string" && typeof t.offsetMs === "number" && isFinite(t.offsetMs)) embeddedTimings[t.track] = t.offsetMs;
        }
        return { tracks, embeddedTimings };
      } catch (e) {
        if (e instanceof ApiError && (e.status === 404 || e.status === 410)) return { tracks: [], embeddedTimings: {} };
        throw e;
      }
    },
    async setMyList(profileId: string, itemIds: string[], present: boolean) {
      await call(`api/profiles/${profileId}/my-list`, { method: "PUT", body: JSON.stringify({ item_ids: itemIds, present }) });
    },
    /** Unpairing revokes this TV on the server too; clearing only the local token left the device active. */
    async revokeSelf(token: string) {
      await call("api/devices/self", { method: "DELETE" }, bearer(token));
    },
    /** A single-use ticket for the live socket (browsers cannot send an Authorization header on a WebSocket). */
    async socketTicket(token?: string): Promise<string> {
      const b = (await call("api/control/commands/socket-ticket", { method: "POST", body: "{}" }, bearer(token)))!;
      const ticket = str(b.ticket);
      if (!ticket) throw new ApiError(502, "no_ticket");
      return ticket;
    },
    socketUrl(ticket: string): string {
      return `${resolveBase().replace(/^http/, "ws")}/api/control/commands/socket?ticket=${encodeURIComponent(ticket)}`;
    },
    async catalog(profileId: string): Promise<Title[]> {
      const b = (await call(`api/catalog/items?profile_id=${encodeURIComponent(profileId)}`))!;
      return ((b.items as Json[]) ?? []).map(parseTitle);
    },
    async devices(): Promise<Device[]> {
      const b = (await call("api/me"))!;
      return ((b.devices as Json[]) ?? []).map((d) => ({
        id: d.id,
        kind: d.kind,
        revokedAt: str(d.revoked_at),
        telegramSection: d.telegram_section === true,
        profileLockDisabled: d.profile_lock_disabled === true,
      }));
    },
    async me(token?: string): Promise<MeInfo> {
      const b = (await call("api/me", {}, bearer(token)))!;
      return {
        user: b.user ? { email: str(b.user.email) ?? null, telegramUserId: str(b.user.telegram_user_id) ?? null } : undefined,
        household: {
          id: String(b.household?.id ?? ""),
          name: String(b.household?.name ?? ""),
          profileLock: b.household?.profile_lock === true,
          telegramBotLinked: b.household?.telegram_bot_linked === true,
          telegramBotBlocked: b.household?.telegram_bot_blocked === true,
        },
        devices: ((b.devices as Json[]) ?? []).map((d) => ({
          id: d.id,
          kind: d.kind,
          revokedAt: str(d.revoked_at),
          telegramSection: d.telegram_section === true,
          profileLockDisabled: d.profile_lock_disabled === true,
        })),
      };
    },
    async telegramBotLinkStart(): Promise<{ id: string; botUsername: string; startParam: string; expiresAt: string }> {
      const b = (await call("api/telegram/bot/link-start", { method: "POST", body: "{}" }))!;
      return { id: String(b.id), botUsername: String(b.bot_username), startParam: String(b.start_param), expiresAt: String(b.expires_at) };
    },
    async setTelegramSection(on: boolean): Promise<void> {
      await call("api/devices/me/telegram-section", { method: "PUT", body: JSON.stringify({ on }) });
    },
    async setDeviceProfileLock(on: boolean, switchRequestId?: string): Promise<void> {
      await call("api/devices/me/profile-lock", {
        method: "PUT",
        body: JSON.stringify({ on, ...(switchRequestId ? { switch_request_id: switchRequestId } : {}) }),
      });
    },
    async deleteAccountTelegramStart(): Promise<{ id: string; botUsername: string; startParam: string; pollToken: string; expiresAt: string }> {
      const b = (await call("api/account/delete/telegram-start", { method: "POST", body: "{}" }))!;
      return {
        id: String(b.id),
        botUsername: String(b.bot_username),
        startParam: String(b.start_param),
        pollToken: String(b.poll_token),
        expiresAt: String(b.expires_at),
      };
    },
    async deleteAccountTelegramStatus(id: string, pollToken: string): Promise<{ status: string }> {
      const b = (await call(`api/account/delete/telegram-status/${encodeURIComponent(id)}`, {}, `Bearer ${pollToken}`))!;
      return { status: String(b.status) };
    },
    /** The application's Telegram identity for this TV (allowed per TV by the control plane). */
    async telegramClientConfig(): Promise<{ apiId: number; apiHash: string }> {
      const b = (await call("api/telegram/client-config"))!;
      return { apiId: Number(b.api_id), apiHash: String(b.api_hash) };
    },
    /** Whether the household's phone has linked Telegram, and whether this TV must sign out (the phone ended its session). */
    async telegramLink(): Promise<{ linked: boolean; direct: boolean; logoutRequired: boolean; userId: string | null; libraryChatId: string | null }> {
      const b = (await call("api/telegram/link"))!;
      const userId = b.telegram_user_id == null ? null : String(b.telegram_user_id);
      return { linked: b.linked === true, direct: b.telegram_direct !== false, logoutRequired: b.telegram_logout_required === true, userId,
        libraryChatId: b.library_chat_id == null ? null : String(b.library_chat_id) };
    },
    /** Hands the phone the link it can approve (Telegram "login by QR"). A new link replaces the TV's earlier one. */
    async postTelegramLogin(loginLink: string): Promise<string> {
      const b = (await call("api/telegram/tv-logins", { method: "POST", body: JSON.stringify({ login_link: loginLink }) }))!;
      return String(b.request_id);
    },
    async telegramLoginState(requestId: string): Promise<{ state: string; error?: string }> {
      const b = (await call(`api/telegram/tv-logins/${encodeURIComponent(requestId)}`))!;
      return { state: String(b.state), error: str(b.error) };
    },
    /** Asks the phone to type the Telegram two-step password; [publicKey] is this request's one-time TV key. */
    async postTelegramPasswordRequest(publicKey: string, hint?: string): Promise<string> {
      const body: Json = { public_key: publicKey };
      if (hint) body.hint = hint.slice(0, 200);
      const b = (await call("api/telegram/tv-password-requests", { method: "POST", body: JSON.stringify(body) }))!;
      return String(b.request_id);
    },
    /** The sealed password arrives exactly once, as state "delivered". */
    async telegramPasswordState(requestId: string): Promise<{ state: string; sealed?: string }> {
      const b = (await call(`api/telegram/tv-password-requests/${encodeURIComponent(requestId)}`))!;
      return { state: String(b.state), sealed: str(b.sealed) };
    },
    async cancelTelegramPasswordRequest(requestId: string): Promise<void> {
      await call(`api/telegram/tv-password-requests/${encodeURIComponent(requestId)}`, { method: "DELETE" }).catch(() => undefined);
    },
    async telegramLogoutAck(): Promise<void> {
      await call("api/telegram/logout-ack", { method: "POST", body: "{}" });
    },
    async relayTicket(phoneId: string): Promise<string> {
      const b = (await call("api/relay/ticket", { method: "POST", body: JSON.stringify({ phone_device_id: phoneId }) }))!;
      return b.ticket;
    },
    async resolveCloud(itemId: string, attemptId?: string): Promise<Json> {
      const body: Json = { media_item_id: itemId };
      if (attemptId) body.attempt_id = attemptId;
      return (await call("api/playback/resolve", { method: "POST", body: JSON.stringify(body) }))!;
    },
    async reportPlayback(report: { state: string; video_id?: string | null; origin_id?: string | null; position_ms?: number; volume?: number; subtitle?: object; seq: number }): Promise<void> {
      await call("api/control/playback", { method: "PUT", body: JSON.stringify(report) });
    },
    async requestPrivateApproval(mediaItemId: string): Promise<{ attemptId: string; expiresAt: string }> {
      const b = (await call("api/playback/private-approvals", { method: "POST", body: JSON.stringify({ media_item_id: mediaItemId }) }))!;
      return { attemptId: String(b.attempt_id), expiresAt: String(b.expires_at) };
    },
    async privateApprovalStatus(attemptId: string): Promise<{ status: string; expiresAt?: string }> {
      const b = (await call(`api/playback/private-approvals/${encodeURIComponent(attemptId)}`))!;
      return { status: String(b.status), expiresAt: str(b.expires_at) };
    },
    async startPrivatePlayback(attemptId: string): Promise<{ lanPass: string; expiresAt: string }> {
      const b = (await call(`api/playback/private-approvals/${encodeURIComponent(attemptId)}/start`, { method: "POST", body: "{}" }))!;
      return { lanPass: String(b.lan_pass), expiresAt: String(b.expires_at) };
    },
    async cancelPrivateApproval(attemptId: string): Promise<void> {
      await call(`api/playback/private-approvals/${encodeURIComponent(attemptId)}/cancel`, { method: "POST", body: "{}" }).catch(() => undefined);
    },
    async privatePlaybackFlow(title: Title, capability: string | undefined, opts: ResolveOptions = {}): Promise<Playback> {
      const none = { headers: {} as Record<string, string> };
      let request: { attemptId: string; expiresAt: string } | null = null;
      try {
        request = await api.requestPrivateApproval(title.id);
      } catch {
        return {
          ...none,
          status: "denied",
          message: "The control service is unreachable right now — try again in a moment",
        };
      }
      const attemptId = request.attemptId;
      opts.onStatus?.("Waiting for your phone to approve. Tap Allow once in the Cablegram phone notification.");
      opts.onAwaitingApproval?.();

      let settled = false;
      try {
        const res = await awaitApproval(attemptId, title, capability, opts);
        settled = res.status === "ready" || res.message === DENIED_LABEL;
        return res;
      } finally {
        if (!settled) {
          await api.cancelPrivateApproval(attemptId);
        }
      }
    },
    async saveProgress(profileId: string, itemId: string, positionSeconds: number, durationSeconds: number | undefined,
      state: "playing" | "paused" | "stopped" | "completed") {
      await call(`api/profiles/${profileId}/progress/${itemId}`, {
        method: "PUT",
        body: JSON.stringify({ position_seconds: Math.floor(positionSeconds), duration_seconds: durationSeconds === undefined ? undefined : Math.round(durationSeconds),
          state: isFinished(positionSeconds, durationSeconds) ? "completed" : state,
          client_updated_at: new Date().toISOString() }),
      });
    },

    /**
     * Where a title plays from. A browser cannot pin the phone's self-signed LAN certificate, so the TV web app uses the
     * relay for phone copies and the signed URL for cloud copies. Telegram needs an MTProto client (not built yet).
     */
    async resolvePlayback(title: Title, capability: string | undefined, opts: ResolveOptions = {}): Promise<Playback> {
      const none = { headers: {} as Record<string, string> };
      if (title.sources.some((s) => s.isPrivate)) {
        return api.privatePlaybackFlow(title, capability, opts);
      }
      const live = title.sources.filter(usable);
      const cloud = live.some((s) => s.kind === "own_cloud" || s.kind === "web");
      const phone = live.find(isPhoneSource);
      const tg = live.find((s) => s.kind === "telegram");
      if (phone) {
        const cachedCaps = capsCache.get(resolveBase());
        if (!cachedCaps || cachedCaps.features.relay) {
          const devices = await api.devices();
          const replaced = phone.servingDeviceId && devices.some((d) => d.kind === "phone" && d.id === phone.servingDeviceId && !!d.revokedAt);
          if (replaced) {
            if (!cloud && !tg) {
              return {
                ...none,
                status: "denied",
                failure_reason: "phone_replaced",
                reason: "phone_replaced",
                message: "This video was on your previous phone install. Add the video again on your phone.",
              };
            }
          }
          const phoneDevice = servingPhone(devices, phone.servingDeviceId);
          if (phoneDevice) {
            try {
              const ticket = await api.relayTicket(phoneDevice.id);
              return { ...none, status: "ready", engine: true, url: relayUrl(resolveBase(), phoneDevice.id, `media/${phone.originIdentity}`, capability, ticket) };
            } catch (e) {
              if (e instanceof ApiError && (e.status === 404 || e.status === 410) && !cloud && !tg) {
                return { ...none, status: "unsupported", message: RELAY_DISABLED_MESSAGE };
              }
              if (!cloud && !tg) throw e;
            }
          }
        } else if (!cloud && !tg) {
          return { ...none, status: "unsupported", message: RELAY_DISABLED_MESSAGE };
        }
      }
      let cloudFailureReason: string | undefined;
      if (cloud) {
        try {
          const ready = await readyCloudPlayback(title.id);
          if (ready) return ready;
        } catch (e) {
          if (e instanceof ApiError) {
            if (e.status >= 500 && e.status < 600) {
              cloudFailureReason = "unknown";
            } else if (e.code === "credentials_rejected") {
              cloudFailureReason = "cloud_credentials_rejected";
            } else if (e.code === "source_unavailable") {
              cloudFailureReason = "cloud_disconnected";
            } else if (e.code === "429" || e.code === "provider_rate_limited" || e.status === 429) {
              cloudFailureReason = "cloud_limited";
            } else {
              cloudFailureReason = "unknown";
            }
          } else {
            cloudFailureReason = "unknown";
          }
        }
      }
      const ref = TG_DIRECT ? parseTelegramIdentity(tg?.originIdentity) : null;
      if (ref) return { ...none, status: "ready", engine: true, telegram: ref };
      // Without the direct Telegram build this TV can't play Telegram at all: connecting wouldn't help.
      if (tg) return { ...none, status: "unsupported", message: "This video is stored in Telegram. Telegram playback isn't available on this TV yet." };
      if (cloudFailureReason) {
        const msg = cloudFailureReason === "cloud_limited"
          ? "Your cloud storage is limiting downloads of this video. Try again in a little while."
          : (cloudFailureReason === "cloud_credentials_rejected"
            ? "Your cloud storage credentials were rejected. Reconnect your storage on your phone."
            : (cloudFailureReason === "cloud_disconnected"
              ? "Your cloud storage is disconnected. Reconnect your storage on your phone."
              : "This video can't play right now."));
        return {
          ...none,
          status: "denied",
          failure_reason: cloudFailureReason,
          reason: cloudFailureReason,
          message: msg,
        };
      }
      return { ...none, status: "preparing", message: "Waiting for your phone to come online." };
    },
  };

  async function readyCloudPlayback(itemId: string, attemptId?: string): Promise<Playback | null> {
    const r = await api.resolveCloud(itemId, attemptId);
    if (r?.status === "ready" && str(r.url)) {
      return { status: "ready", url: r.url, headers: (r.headers as Record<string, string>) ?? {} };
    }
    return null;
  }

  async function awaitApproval(
    attemptId: string,
    title: Title,
    capability: string | undefined,
    opts: ResolveOptions = {},
  ): Promise<Playback> {
    const none = { headers: {} as Record<string, string> };
    const interval = opts.pollIntervalMs ?? 2000;
    const maxWaitMs = (opts.maxWaitSeconds ?? GRANT_WAIT_SECONDS) * 1000;
    let waited = 0;

    while (waited < maxWaitMs) {
      if (opts.signal?.aborted) break;
      await sleep(interval, opts.signal);
      waited += interval;
      if (opts.signal?.aborted) break;

      let status: string | undefined;
      try {
        status = (await api.privateApprovalStatus(attemptId)).status;
      } catch {
        continue;
      }

      if (status === "approved") {
        const live = title.sources.filter(usable);
        const cloud = live.some((s) => s.kind === "own_cloud" || s.kind === "web");
        const phone = live.find(isPhoneSource);

        if (phone) {
          const cachedCaps = capsCache.get(resolveBase());
          if (!cachedCaps || cachedCaps.features.relay) {
            const phoneDevice = servingPhone(await api.devices(), phone.servingDeviceId);
            if (phoneDevice && phone.originIdentity) {
              let ticket: string;
              try {
                ticket = await api.relayTicket(phoneDevice.id);
              } catch (e) {
                if (cloud) {
                  const ready = await readyCloudPlayback(title.id, attemptId);
                  if (ready) return ready;
                }
                if (e instanceof ApiError && (e.status === 404 || e.status === 410) && !cloud) {
                  return { ...none, status: "unsupported", message: RELAY_DISABLED_MESSAGE };
                }
                throw e;
              }
              let pass: { lanPass: string; expiresAt: string };
              try {
                pass = await api.startPrivatePlayback(attemptId);
              } catch {
                return {
                  ...none,
                  status: "denied",
                  message: "This approval was already used or expired. Start playback again on the TV.",
                };
              }
              return {
                ...none,
                status: "ready",
                engine: true,
                url: relayUrl(resolveBase(), phoneDevice.id, `media/${phone.originIdentity}`, capability, ticket, pass.lanPass),
              };
            }
          } else if (!cloud) {
            return { ...none, status: "unsupported", message: RELAY_DISABLED_MESSAGE };
          }
        }

        if (cloud) {
          const ready = await readyCloudPlayback(title.id, attemptId);
          if (ready) return ready;
        }

        return { ...none, status: "denied", message: phone ? "Your phone isn't available." : DENIED_LABEL };
      }

      if (status === "denied" || status === "consumed" || status === "expired") {
        return {
          ...none,
          status: "denied",
          message: status === "denied" ? DENIED_LABEL : "This request expired. Start playback again on the TV.",
        };
      }
    }

    if (opts.signal?.aborted) {
      return { ...none, status: "denied", message: "Playback was cancelled" };
    }

    return {
      ...none,
      status: "denied",
      message: "No approval came in time. Start playback again when your phone is nearby.",
    };
  }

  return api;
}
export type Api = ReturnType<typeof createApi>;

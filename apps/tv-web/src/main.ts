import "./abort-polyfill"; // first, before anything creates an AbortController
import "./style.css";
import { keepFitted } from "./fit-window";
import { ApiError, createApi, isPhoneTelegramUrl, preflight, relayMessage, relayUrl, servingPhone, withChannelPosters } from "./api";
import { API_BASE, LOADING_CLIP_URL, WEB_APP_BASE } from "./config";
import {
  ASPECTS, AUTO_HIDE_MS, formatSpeed, formatTime, hideControls, initialHud, menuOpen, menuOptions, reduceHud, SCRUB_COMMIT_MS,
  SEEK_FLASH_MS, SEEK_STEP_MS, SPEEDS, SUBTITLE_STYLE_ROWS, timelineActive,
} from "./hud";
import type { Aspect, DpadKey, HudContext, HudEffect, HudState, HudTrack, SettingsRow } from "./hud";
import {
  allGenres, allTitles, buildShelves, displayTitle, entryBackdrop, entryHint, entryIds, entryInMyList, entryMetadata, entryOverview,
  entryProgress, entryRemaining, entrySourceBadge, entryUnavailable, episodeBadge, episodeCaption, metadataParts, monogram, currentShow, heroEpisode, showsByKey,
  placeholderColors, privateThumbnail, progressFraction, remainingLabel, seasonSummary, showTitle, sourceBadge, TITLES_SORT_LABEL, TITLES_SORTS, toEntries,
  settled,
} from "./library";
import type { Entry, LibraryType, Show, TitlesSort } from "./library";
import { focusEl, followFocus, focusFirst, ignoreRestingPointer, keyFromEvent, moveFocus, registerPlatformKeys } from "./nav";
import type { Focusable } from "./nav";
import type { Key } from "./nav";
import { pairLink, qrCanvas } from "./pairlink";
import * as diag from "./diagnostics";
import { loadNotice, nextScrollTop, readText } from "./legal";
import { engineFailureMessage, EMBEDDED, lazySource, openEngine, silentVideoNotice, worthReopening } from "./engine-adapter";
import { SourceError } from "tv-media";
import type { ByteSource } from "tv-media";
import type { TelegramRef } from "./telegram-identity";
import { secrets } from "./secret-store";
import { checkCode, clearSession, moveSession, newTvKeys, openSealed, saveSession, savedSession, takeAllSessions, takeSession } from "./telegram-link";
import { DiscoveryController, DiscoveryStore, discoveredTitle } from "./telegram-discovery";
import { NO_PROXY_NOTE, formatFloodWaitMinutes, mapTelegramError, runQrSignInLoop, signInFailure, verifyTelegramUserIdMatch } from "./telegram-standalone";
import { failurePanel, renderTelegramSection } from "./telegram-section";
import type { TelegramPlace, TelegramSection } from "./telegram-section";
import type { EngineHandle } from "./engine-adapter";
import {
  applySubtitleStyle, cueText, cycleSubtitleStyle, parseVtt, saveChoice, savedChoice, startWithSmart, subtitleStyleValue,
  subtitleLanguage, subtitleTrackKeys, textTrackCues,
} from "./subtitles";
import type { SubtitleStyle } from "./subtitles";
import type { Cue, SmartSubtitle } from "./subtitles";
import * as store from "./session";
import { startLive } from "./live";
import type { Live, LiveChange } from "./live";
import { createPlaybackReporter, PLAYBACK_REFRESH_MS } from "./playback-reporter";
import type { ReportedSubtitle } from "./playback-reporter";
import type { Account } from "./session";
import type { DeviceSession, Playback, Profile, SwitchRequest, Title } from "./types";

// The screens follow the Android TV app (apps/android-tv, ui/CablegramApp.kt and ui/LibraryScreen.kt) one to one:
// same layout, copy, colours and remote behaviour. Sizes are the Android dp values doubled (a 1080p TV is 960 dp wide).

const root = document.getElementById("app")!;
keepFitted(root);
interface ProfileEntry { profile: Profile; account: Account }
let current: ProfileEntry | null = null;
const api = createApi({
  base: () => store.serverUrl() ?? API_BASE,
  token: () => current?.account.token ?? store.activeAccount()?.token,
});

let backHandler: (() => void) | null = null;
/** Screen-level keys (PIN digits, the player); true when handled. */
let screenKeys: ((key: Key, e: KeyboardEvent, repeat: number) => boolean) | null = null;
/** Timers and polls that belong to the screen on show; cleared when another screen replaces it. */
let screenCleanup: Array<() => void> = [];

const EXIT_CONFIRM_MS = 2_500;
const LONG_PRESS_MS = 650;

// ---- DOM helpers -------------------------------------------------------------------------------------------------

/** Builds an element; text goes through textContent so titles from the catalog can never inject markup. */
function h(tag: string, cls?: string, text?: string, children: Node[] = []): HTMLElement {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  if (text !== undefined) el.textContent = text;
  children.forEach((c) => el.appendChild(c));
  return el;
}

let lastKeySelectAt = 0;

function focusable(tag: string, cls: string, onSelect: () => void, children: Node[] = [], text?: string): Focusable {
  const el = h(tag, `focusable ${cls}`, text, children) as Focusable;
  el.tabIndex = -1;
  el.onSelect = onSelect;
  el.addEventListener("mouseenter", () => {
    if (modal && !modal.el.contains(el)) return;
    // Poster cards inside .shelves translate the shelf container vertically on focus, so only focus non-shelf controls on hover.
    if (!el.closest(".shelves")) focusEl(el);
  });
  el.addEventListener("click", (e) => {
    e.stopPropagation();
    if (modal && !modal.el.contains(el)) return;
    if (Date.now() - lastKeySelectAt < 250) return;
    focusEl(el);
    el.onSelect?.();
  });
  return el;
}

type ButtonStyle = "primary" | "raised" | "panel" | "ghost" | "coral";
/** tv-material's Button: a pill that turns white and grows a little when focused. */
function button(label: string, onSelect: () => void, style: ButtonStyle = "primary", autofocus = false): Focusable {
  const el = focusable("div", `btn btn-${style}`, onSelect, [], label);
  if (autofocus) el.setAttribute("data-autofocus", "");
  return el;
}

function brandMark(): HTMLElement {
  const img = document.createElement("img");
  img.src = "img/cablegram_brand_mark.png";
  img.alt = "Cablegram";
  return h("div", "brand", undefined, [img, h("span", undefined, "Cablegram")]);
}

function every(ms: number, fn: () => void) {
  const id = window.setInterval(fn, ms);
  screenCleanup.push(() => clearInterval(id));
}

function after(ms: number, fn: () => void): () => void {
  const id = window.setTimeout(fn, ms);
  const cancel = () => clearTimeout(id);
  screenCleanup.push(cancel);
  return cancel;
}

function show(nodes: Node[], back: (() => void) | null = null) {
  screenCleanup.forEach((f) => f());
  screenCleanup = [];
  closeModal();
  root.textContent = "";
  nodes.forEach((n) => root.appendChild(n));
  backHandler = back;
  screenKeys = null;
  focusFirst(root);
}

let modal: { el: HTMLElement; back: () => void; restore: Element | null } | null = null;

/** A dialog over the screen; focus stays inside it until it closes. */
function openModal(content: HTMLElement, onBack: () => void) {
  closeModal();
  const el = h("div", "modal", undefined, [content]);
  el.addEventListener("click", (e) => { if (e.target === el) modal?.back(); });
  modal = { el, back: onBack, restore: document.activeElement };
  root.appendChild(el);
  focusFirst(el);
}

function closeModal() {
  if (!modal) return;
  const { el, restore } = modal;
  modal = null;
  if (el.parentNode) el.parentNode.removeChild(el);
  if (restore && document.body.contains(restore)) focusEl(restore as HTMLElement);
}

function notice(text: string, ms = 1_600) {
  const old = root.querySelector(".notice");
  if (old) old.parentNode!.removeChild(old);
  const el = h("div", "notice", text);
  root.appendChild(el);
  window.setTimeout(() => { if (el.parentNode) el.parentNode.removeChild(el); }, ms);
}

function deviceName(): string {
  const ua = navigator.userAgent;
  if (/Tizen/i.test(ua)) return "Samsung TV";
  if (/Web0S|webOS/i.test(ua)) return "LG TV";
  return "TV";
}

function exitApp() {
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const w = window as any;
  try { w.tizen.application.getCurrentApplication().exit(); return; } catch { /* not Tizen */ }
  try { w.webOS?.platformBack?.(); } catch { /* not webOS */ }
  window.close();
}

let exitArmedAt = 0;
/** "Press Back again to exit"; true when this Back should close the app. */
function backExits(): boolean {
  if (Date.now() - exitArmedAt < EXIT_CONFIRM_MS) return true;
  exitArmedAt = Date.now();
  notice("Press Back again to exit", EXIT_CONFIRM_MS);
  return false;
}

function avatar(name: string, url: string | undefined, cls: string, letterOnly = true): HTMLElement {
  const disc = h("div", cls);
  disc.style.backgroundColor = placeholderColors(name)[0];
  const letter = () => { disc.textContent = (letterOnly ? name.trim().charAt(0) : name.charAt(0)).toUpperCase() || "C"; };
  if (url) {
    const img = document.createElement("img");
    img.src = url;
    img.onerror = () => { disc.removeChild(img); letter(); };
    disc.appendChild(img);
  } else letter();
  return disc;
}

// ---- Loading, errors ---------------------------------------------------------------------------------------------

function loading(label = "Opening your library…") {
  show([h("div", "center-screen", undefined, [h("div", "center-col", undefined, [brandMark(), h("p", "muted loading-label", label)])])]);
}

const ERROR_ANIMATIONS = ["img/error_frame.gif", "img/error_rain.gif", "img/error_signal.gif"];

/** The Android TV error screen: an animation on the left, what happened and what to do on the right. */
function errorScreen(title: string, message: string, actions: Focusable[], back: (() => void) | null) {
  const art = document.createElement("img");
  art.src = ERROR_ANIMATIONS[Math.floor(Math.random() * ERROR_ANIMATIONS.length)];
  if (actions[0]) actions[0].setAttribute("data-autofocus", "");
  show([h("div", "unhappy", undefined, [
    h("div", "unhappy-art", undefined, [art]),
    h("div", "unhappy-text", undefined, [
      h("div", "eyebrow coral", "CABLEGRAM"),
      h("div", "unhappy-title", title),
      h("div", "unhappy-message", message),
      h("div", "stack", undefined, actions),
    ]),
  ])], back);
}

// ---- Pairing -----------------------------------------------------------------------------------------------------

let pairingRun = 0;

/** "Pair this TV": the PIN in boxes, the QR code in a card. [canCancel] returns to the profiles of the accounts here. */
/** `notice` says why the TV is back here, for example after its account was deleted. */
async function pair(canCancel = profileEntries.length > 0, notice = "") {
  const run = ++pairingRun;
  if (!root.querySelector(".pairing")) loading("Getting a pairing code…");
  void api.server().catch(() => undefined);
  let session: DeviceSession;
  try {
    session = await api.createDeviceSession(deviceName());
  } catch {
    if (run !== pairingRun) return;
    const actions = [button("Try again", () => pair(canCancel, notice))];
    if (store.serverUrl()) {
      actions.push(button("Return to Cablegram", () => { store.setServerUrl(null); void pair(false); }, "panel"));
    }
    errorScreen("Can't reach Cablegram", `Check the TV's internet connection (${api.baseUrl()}).`, actions,
      canCancel ? () => picker() : null);
    return;
  }
  if (run !== pairingRun) return;
  const reviewerEmail = store.serverUrl() ? undefined : await api.tvReviewerEmail();
  const telegramBot = import.meta.env.VITE_TG_DIRECT === "1" && !store.serverUrl()
    ? await api.telegramBotMethod()
    : undefined;
  if (run !== pairingRun) return;
  // app.cablegram.app opens on Cablegram's own server and can't reach a plain http:// one at home, so don't send people there.
  const ownServer = Boolean(store.serverUrl());
  const link = pairLink(WEB_APP_BASE, session.pin, deviceName(), ownServer);
  const qr = qrCanvas(link, 576, 1);
  const buttons = [button("New PIN", () => pair(canCancel), "raised", true)];
  if (telegramBot) {
    buttons.push(button("Sign in with Telegram", () => {
      pairingRun++;
      void telegramConsentScreen(session, canCancel);
    }, "raised"));
  }
  if (reviewerEmail) buttons.push(button("Sign in with a code", () => { pairingRun++; reviewerCodeScreen(session, reviewerEmail, canCancel); }, "raised"));
  if (canCancel) buttons.push(button("Cancel", () => { pairingRun++; picker(); }, "raised"));
  if (store.serverUrl()) buttons.push(button("Return to Cablegram", () => { pairingRun++; store.setServerUrl(null); void pair(false); }, "raised"));
  buttons.push(button("Check this TV", () => { pairingRun++; diagnosticsScreen(() => void pair(canCancel)); }, "raised"));
  show([h("div", "pairing", undefined, [
    h("div", "pairing-text", undefined, [
      brandMark(),
      ...(notice ? [h("div", "pairing-notice", notice)] : []),
      h("div", "screen-title", "Pair this TV"),
      h("div", "pairing-sub", ownServer
        ? "Scan the code with your phone’s camera, or type this PIN in the Cablegram app. The phone must use the same server."
        : "Scan the code with your phone’s camera, or type this PIN in the Cablegram app or at app.cablegram.app."),
      h("div", "pin-boxes ltr", undefined, session.pin.split("").map((d) => h("div", "pin-box", d))),
      h("div", "row-buttons", undefined, buttons),
      h("div", "pairing-note", "Your videos stay on your phone."),
    ]),
    h("div", "qr-card", undefined, [
      h("div", "qr-white", undefined, [qr]),
      h("div", "qr-caption", "Scan with your phone’s camera"),
      ...(ownServer ? [] : [h("div", "qr-caption-small", "Or open app.cablegram.app and enter the PIN")]),
    ]),
  ])], canCancel ? () => { pairingRun++; picker(); } : () => { if (backExits()) exitApp(); });

  const deadline = Date.parse(session.expiresAt) || Date.now() + 10 * 60_000;
  every(2_000, async () => {
    if (run !== pairingRun) return;
    if (Date.now() > deadline) { pair(canCancel); return; }
    try {
      const status = await api.pairingStatus(session);
      if (run !== pairingRun) return;
      if (status.status === "paired" && status.accessToken) {
        pairingRun++;
        addPairedAccount({ sessionId: session.sessionId, token: status.accessToken, lanCapability: status.lanCapability });
        connectedWelcome = true;
        void loadProfiles();
      } else if (status.status === "expired") pair(canCancel);
    } catch (e) {
      if (e instanceof ApiError && (e.status === 404 || e.status === 410)) pair(canCancel);
    }
  });
}

async function telegramConsentScreen(session: DeviceSession, canCancel: boolean) {
  loading("Loading terms…");
  let legal: { terms: { version: string; url: string }; privacy: { version: string; url: string } };
  try {
    legal = await api.legalDocuments();
  } catch {
    errorScreen("Can't reach Cablegram", "Check your internet connection and try again.", [
      button("Back", () => pair(canCancel), "raised", true),
    ], () => pair(canCancel));
    return;
  }
  let ageConfirmed = false;
  const ageBtn = button("I am old enough to use Cablegram: No", () => {
    ageConfirmed = !ageConfirmed;
    ageBtn.textContent = `I am old enough to use Cablegram: ${ageConfirmed ? "Yes" : "No"}`;
    continueBtn.style.opacity = ageConfirmed ? "1" : "0.5";
  }, "panel");
  const continueBtn = button("Continue", async () => {
    if (!ageConfirmed) return;
    loading("Starting Telegram sign-in…");
    try {
      const startInfo = await api.telegramStart(session, {
        terms_version: legal.terms.version,
        privacy_version: legal.privacy.version,
      });
      await telegramQrSignInScreen(session, startInfo, canCancel);
    } catch (e) {
      errorScreen("Telegram sign-in unavailable", `Try pairing with your phone instead. (${mapTelegramError(e).code.slice(0, 120)})`, [
        button("Pair with your phone", () => pair(canCancel), "raised", true),
      ], () => pair(canCancel));
    }
  }, "raised", true);
  continueBtn.style.opacity = "0.5";

  show([h("div", "center-screen pad", undefined, [h("div", "session-panel", undefined, [
    brandMark(),
    h("div", "screen-title", "Sign in with Telegram"),
    h("div", "settings-text", `By continuing you accept Cablegram's Terms (${legal.terms.version}) and Privacy Policy (${legal.privacy.version}).`),
    h("div", "settings-text small", "Already use Cablegram on your phone? Pair with your phone instead."),
    ageBtn,
    h("div", "row-buttons", undefined, [
      continueBtn,
      button("Pair with your phone", () => pair(canCancel), "panel"),
    ]),
  ])])], () => pair(canCancel));
}

const QR_HELP = "Open Telegram on your phone → Settings → Devices → Link Desktop Device and scan this.";

async function telegramQrSignInScreen(
  session: DeviceSession,
  startInfo: { id: string; apiId: number; apiHash: string; botUsername: string; startParam: string; expiresAt: string },
  canCancel: boolean,
) {
  const tg = await telegramModule();
  if (!tg) {
    errorScreen("Telegram unavailable", "This build does not include direct Telegram sign-in.", [
      button("Back", () => pair(canCancel), "raised", true),
    ], () => pair(canCancel));
    return;
  }
  const backend = await tg.createStandaloneBackend({ apiId: startInfo.apiId, apiHash: startInfo.apiHash });
  let cancelled = false;
  const cancel = () => {
    cancelled = true;
    void backend.disconnect();
    void pair(canCancel);
  };

  const qrHost = h("div", "qr-white");
  const statusEl = h("div", "qr-caption", QR_HELP);
  show([h("div", "pairing", undefined, [
    h("div", "pairing-text", undefined, [
      brandMark(),
      h("div", "screen-title", "Sign in with Telegram"),
      statusEl,
      h("div", "settings-text small", NO_PROXY_NOTE),
      h("div", "row-buttons", undefined, [
        button("Use phone number instead", () => {
          cancelled = true;
          void telegramPhoneSignInScreen(session, backend, startInfo, canCancel);
        }, "raised", true),
        button("Cancel", cancel, "panel"),
      ]),
    ]),
    h("div", "qr-card", undefined, [qrHost]),
  ])], cancel);

  try {
    const auth = await runQrSignInLoop(backend, (link) => {
      statusEl.textContent = QR_HELP;
      qrHost.style.opacity = "";
      qrHost.innerHTML = "";
      qrHost.appendChild(qrCanvas(link, 576, 1));
    }, () => cancelled, undefined, undefined, undefined, () => {
      qrHost.style.opacity = "0.15";
      statusEl.textContent = "Code scanned. Signing in to Telegram…";
    });
    if (cancelled) return;
    if ("passwordRequired" in auth) { await telegramPhoneSignInScreen(session, backend, startInfo, canCancel, "password"); return; }
    await finishStandaloneTelegramSignIn(session, backend, startInfo, auth, canCancel);
  } catch (e) {
    if (cancelled) return;
    void backend.disconnect();
    errorScreen("Sign in with Telegram", signInFailure(e, " Try again, or sign in with your phone number."), [
      button("Try again", () => pair(canCancel), "raised", true),
    ], () => pair(canCancel));
  }
}

async function telegramPhoneSignInScreen(
  session: DeviceSession,
  backend: Awaited<ReturnType<NonNullable<Awaited<ReturnType<typeof telegramModule>>>["createStandaloneBackend"]>>,
  startInfo: { id: string; apiId: number; apiHash: string; botUsername: string; startParam: string; expiresAt: string },
  canCancel: boolean,
  step: "phone" | "code" | "password" = "phone",
) {
  let left = false;
  let phone = "+";
  let code = "";
  let phoneCodeHash = "";
  let passwordTries = 0;
  let errText = "";

  const draw = () => {
    const cancel = () => { left = true; void backend.disconnect(); void pair(canCancel); };
    if (step === "password") {
      const pwInput = document.createElement("input");
      pwInput.type = "password";
      pwInput.placeholder = "Two-step verification password";
      pwInput.className = "focusable";
      pwInput.setAttribute("data-autofocus", "1");
      const submit = button("Submit password", async () => {
        try {
          const auth = await backend.signInWithPassword(pwInput.value);
          await finishStandaloneTelegramSignIn(session, backend, startInfo, auth, canCancel);
        } catch (e) {
          const mapped = mapTelegramError(e);
          passwordTries++;
          if (mapped.code === "FLOOD_WAIT" && mapped.floodSeconds) {
            errText = formatFloodWaitMinutes(mapped.floodSeconds);
          } else if (passwordTries >= 3) {
            void backend.disconnect();
            errorScreen("Too many wrong passwords", "Please start Telegram sign-in again.", [
              button("Back", () => pair(canCancel), "raised", true),
            ], () => pair(canCancel));
            return;
          } else {
            errText = `Wrong password (${3 - passwordTries} tries left).`;
          }
          draw();
        }
      }, "raised");
      show([h("div", "center-screen pad", undefined, [h("div", "session-panel", undefined, [
        brandMark(),
        h("div", "screen-title", "Telegram password"),
        errText ? h("div", "pin-error", errText) : h("div", "settings-text small", "Enter your Telegram two-step verification password."),
        pwInput,
        h("div", "row-buttons", undefined, [submit, button("Cancel", cancel, "panel")]),
      ])])], cancel);
      return;
    }

    // The keys stay where they are while typing, so the focus does too; only the number and the line under it change.
    const typed = h("div", "number-typed ltr");
    const status = h("div", "pin-status");
    const refresh = () => {
      typed.textContent = (step === "phone" ? phone : code) || " ";
      status.className = `pin-status${errText ? " warning" : ""}`;
      status.textContent = errText || (step === "phone" ? "With the country code, for example +49…" : "Telegram sent it to your phone.");
    };
    let pending = false;
    const add = (d: string) => { if (pending) return; if (step === "phone") phone += d; else code += d; errText = ""; refresh(); };
    const del = () => { if (pending) return; if (step === "phone") phone = phone.slice(0, -1) || "+"; else code = code.slice(0, -1); refresh(); };
    const next = async () => {
      if (pending) return;
      pending = true;
      errText = "";
      refresh();
      try {
        if (step === "phone") {
          phoneCodeHash = (await backend.sendPhoneCode(phone)).phoneCodeHash;
          if (left) return;
          step = "code";
          draw();
          return;
        }
        const res = await backend.signInWithCode(phone, phoneCodeHash, code);
        if (left) return;
        if (res.kind === "password_required") {
          step = "password";
          draw();
          return;
        }
        await finishStandaloneTelegramSignIn(session, backend, startInfo, res, canCancel);
      } catch (e) {
        if (left) return;
        pending = false;
        const mapped = mapTelegramError(e);
        errText = mapped.code === "PHONE_NUMBER_INVALID" ? "That phone number isn't valid."
          : mapped.code === "PHONE_CODE_INVALID" ? "Wrong or expired code."
          : signInFailure(e);
        refresh();
      }
    };
    refresh();
    show([h("div", "center-screen pad", undefined, [h("div", "pin-panel", undefined, [
      h("div", "pin-info", undefined, [
        brandMark(),
        h("div", "pin-name", step === "phone" ? "Phone number" : "Telegram code"),
        typed, status,
        button("Cancel", cancel, "raised"),
      ]),
      numberPad(add, del, "Next", () => void next()),
    ])])], cancel);
    screenKeys = numberKeys(add, del);
  };

  draw();
}

async function finishStandaloneTelegramSignIn(
  session: DeviceSession,
  backend: Awaited<ReturnType<NonNullable<Awaited<ReturnType<typeof telegramModule>>>["createStandaloneBackend"]>>,
  startInfo: { id: string; apiId: number; apiHash: string; botUsername: string; startParam: string; expiresAt: string },
  auth: { sessionString: string; userId: string },
  canCancel: boolean,
) {
  loading("Signing in to Cablegram…");
  try {
    await backend.startBot(startInfo.botUsername, startInfo.startParam);
  } catch (e) {
    void backend.disconnect();
    errorScreen("Bot unreachable", `Could not reach the Cablegram bot in Telegram. (${mapTelegramError(e).code.slice(0, 120)})`, [
      button("Try again", () => pair(canCancel), "raised", true),
    ], () => pair(canCancel));
    return;
  }
  void backend.disconnect();

  let deadline = Date.now() + 30_000;
  let choosing = false;
  let cancelled = false;
  while (Date.now() < deadline && !cancelled) {
    try {
      const st = await api.telegramStartState(session, startInfo.id);
      if (cancelled) return;
      if (st.state === "choosing" && !choosing) {
        // Several Cablegram accounts use this Telegram: the person picks one in the bot, so wait longer.
        choosing = true;
        deadline = Date.now() + 5 * 60_000;
        const cancel = () => { cancelled = true; void pair(canCancel); };
        const cancelButton = button("Cancel", cancel, "raised", true);
        cancelButton.setAttribute("data-autofocus", "");
        show([h("div", "unhappy", undefined, [
          h("div", "unhappy-text", undefined, [
            h("div", "eyebrow coral", "CABLEGRAM"),
            h("div", "unhappy-title", "Choose the account in Telegram"),
            h("div", "unhappy-message", "This Telegram account is used by more than one Cablegram account. The Cablegram bot sent you a message: choose the account for this TV there."),
            h("div", "stack", undefined, [cancelButton]),
          ]),
        ])], cancel);
      }
      if (st.state === "expired") break;
      if (st.state === "ambiguous") {
        errorScreen(
          "Multiple Cablegram accounts",
          "This Telegram account is used by more than one Cablegram account. Pair the TV with your phone instead.",
          [button("Pair with your phone", () => pair(canCancel), "raised", true)],
          () => pair(canCancel),
        );
        return;
      }
      const p = await api.pairingStatus(session);
      if (cancelled) return;
      if (p.status === "paired" && p.accessToken) {
        const me = await api.me(p.accessToken);
        if (!verifyTelegramUserIdMatch(me.user?.telegramUserId, auth.userId)) {
          await api.revokeSelf(p.accessToken).catch(() => {});
          errorScreen(
            "Signed in to a different Telegram account",
            "The Cablegram account didn't match this TV's Telegram session.",
            [button("Back", () => pair(canCancel), "raised", true)],
            () => pair(canCancel),
          );
          return;
        }
        saveSession(session.sessionId, auth.sessionString);
        addPairedAccount({ sessionId: session.sessionId, token: p.accessToken, lanCapability: p.lanCapability });
        connectedWelcome = true;
        void loadProfiles();
        return;
      }
    } catch { /* keep polling */ }
    await new Promise((r) => setTimeout(r, 1500));
  }
  if (cancelled) return;
  errorScreen("Sign-in timed out", "Telegram bot did not confirm in time.", [
    button("Try again", () => pair(canCancel), "raised", true),
  ], () => pair(canCancel));
}

/** 1 to 9, then delete, 0 and [doneLabel]; the focus starts on 1. */
function numberPad(add: (digit: string) => void, del: () => void, doneLabel: string, done: () => void): HTMLElement {
  const key = (label: string, onSelect: () => void) => {
    const k = focusable("div", "pin-key", onSelect, [], label);
    if (label === "1") k.setAttribute("data-autofocus", "");
    return k;
  };
  const rows = ["123", "456", "789"].map((r) => h("div", "pin-key-row", undefined, r.split("").map((d) => key(d, () => add(d)))));
  rows.push(h("div", "pin-key-row", undefined, [key("⌫", del), key("0", () => add("0")), key(doneLabel, done)]));
  return h("div", "keypad ltr", undefined, rows);
}

/** The remote's own number keys do the same as the pad's. */
const numberKeys = (add: (digit: string) => void, del: () => void) => (k: Key, e: KeyboardEvent): boolean => {
  if (k === "digit") { add(String.fromCharCode(e.keyCode)); return true; }
  if (k === "delete" || e.keyCode === 8) { del(); return true; }
  return false;
};

/**
 * Store review: a reviewer signs this TV in with the code from the review notes, with no phone or website. The pairing
 * screen offers it only while the server says so.
 */
function reviewerCodeScreen(session: DeviceSession, email: string, canCancel: boolean, error?: string) {
  let digits = "";
  let pending = false;
  const back = () => void pair(canCancel);
  const dots = h("div", "pin-dots ltr");
  const status = h("div", `pin-status${error ? " warning" : ""}`, error ?? "Enter the 6-digit code from the review notes.");
  const draw = () => {
    dots.textContent = "";
    for (let i = 0; i < 6; i++) dots.appendChild(h("i", i < digits.length ? "on" : undefined));
  };
  const add = (d: string) => { if (!pending && digits.length < 6) { digits += d; draw(); } };
  const del = () => { if (!pending) { digits = digits.slice(0, -1); draw(); } };
  const submit = async () => {
    if (pending || digits.length !== 6) return;
    pending = true;
    status.className = "pin-status";
    status.textContent = "Signing in…";
    try {
      await api.reviewerSignIn(session, email, digits);
      const paired = await api.pairingStatus(session);
      if (paired.status !== "paired" || !paired.accessToken) throw new Error(paired.status);
      addPairedAccount({ sessionId: session.sessionId, token: paired.accessToken, lanCapability: paired.lanCapability });
      connectedWelcome = true;
      void loadProfiles();
    } catch (e) {
      if (e instanceof ApiError && e.code === "pin_expired") { back(); return; }
      reviewerCodeScreen(session, email, canCancel, e instanceof ApiError && e.code === "invalid_code"
        ? "That code isn't right. Check it and try again."
        : "Couldn't sign in. Check the TV's connection and try again.");
    }
  };
  draw();
  show([h("div", "center-screen pad", undefined, [h("div", "pin-panel", undefined, [
    h("div", "pin-info", undefined, [
      brandMark(),
      h("div", "pin-eyebrow", "Store review"),
      h("div", "pin-name", "Sign in with a code"),
      dots, status,
      button("Cancel", back, "raised"),
    ]),
    numberPad(add, del, "OK", () => void submit()),
  ])])], back);
  screenKeys = numberKeys(add, del);
}

// ---- Profiles ----------------------------------------------------------------------------------------------------

let profileEntries: ProfileEntry[] = [];
const unlocked: Record<string, boolean> = {};
let connectedWelcome = false;
const sharedTv = () => store.accounts().length > 1;

/** Profiles of every account on this TV; an account the server no longer knows is dropped. */
async function fetchProfileEntries(): Promise<{ entries: ProfileEntry[]; failed: boolean }> {
  const entries: ProfileEntry[] = [];
  let failed = false;
  for (const account of store.accounts()) {
    try {
      (await api.profiles(account.token)).forEach((profile) => entries.push({ profile, account }));
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) forgetAccount(account.sessionId);
      else failed = true;
    }
  }
  return { entries, failed };
}

async function loadProfiles() {
  if (!store.accounts().length) { profileEntries = []; current = null; stopLive(); void pair(false); return; }
  if (!root.querySelector(".picker")) loading();
  void api.server().catch(() => undefined);
  const { entries, failed } = await fetchProfileEntries();
  profileEntries = entries;
  if (!store.accounts().length) { void pair(false); return; }
  if (!entries.length && failed) {
    errorScreen("Can't load profiles", "Check the TV's internet connection and try again.", [button("Try again", () => loadProfiles())], null);
    return;
  }
  picker();
}

/** "Who's watching?" */
function picker(message?: string, pending = false) {
  const tiles = profileEntries.map((entry, i) => {
    const p = entry.profile;
    const art = avatar(p.name, p.avatarUrl, "tile-disc");
    if (p.pinSet) art.appendChild(h("div", "pin-badge", "PIN"));
    const tile = focusable("div", `profile-tile${pending ? " disabled" : ""}`, () => { if (!pending) chooseProfile(entry); },
      [art, h("div", "tile-label", p.name)]);
    if (i === 0) tile.setAttribute("data-autofocus", "");
    return tile;
  });
  const add = focusable("div", `profile-tile add-tile${pending ? " disabled" : ""}`, () => { if (!pending) void pair(true); },
    [h("div", "tile-disc dashed", "+"), h("div", "tile-label", "Add profile")]);
  if (!tiles.length) add.setAttribute("data-autofocus", "");
  const footer = sharedTv()
    ? h("div", "picker-footnote", "Several accounts use this TV. To remove one, open one of its profiles, then choose Remove this account from this TV.")
    : button("Unpair this TV", () => confirmUnpair(unpairEverything), "ghost");
  const canReturn = !!current && !!videos.length;
  show([h("div", "picker", undefined, [
    h("div", "picker-brand", undefined, [brandMark()]),
    h("div", "picker-center", undefined, [
      h("div", "picker-title", "Who's watching?"),
      h("div", `picker-message${message && !pending ? " warning" : ""}`, message ?? "Choose your profile"),
      h("div", "profile-row", undefined, tiles.concat(add)),
      footer,
    ]),
  ])], () => {
    // Back returns to the library after "switch profile"; at app start it asks before exiting.
    if (canReturn) { libraryScreen(); return; }
    if (backExits()) exitApp();
  });
}

function chooseProfile(entry: ProfileEntry) {
  if (entry.profile.pinSet && !unlocked[entry.profile.id]) { pinPrompt(entry); return; }
  void proceedWithProfile(entry);
}

/** The PIN overlay: two columns so the keypad (with 0 and OK) fits; remote number keys type too. */
function pinPrompt(entry: ProfileEntry, error?: string) {
  let digits = "";
  let pending = false;
  const dots = h("div", "pin-dots ltr");
  const status = h("div", `pin-status${error ? " warning" : ""}`, error ?? "Choose the digits, then OK.");
  const draw = () => {
    dots.textContent = "";
    for (let i = 0; i < Math.max(4, digits.length); i++) dots.appendChild(h("i", i < digits.length ? "on" : undefined));
  };
  const add = (d: string) => { if (!pending && digits.length < 8) { digits += d; draw(); } };
  const del = () => { digits = digits.slice(0, -1); draw(); };
  const submit = async () => {
    if (pending || !digits) return;
    pending = true;
    status.className = "pin-status";
    status.textContent = "Checking…";
    const code = await api.unlockProfile(entry.profile.id, digits, entry.account.token);
    if (code >= 200 && code < 300) { unlocked[entry.profile.id] = true; void proceedWithProfile(entry); return; }
    // A lockout or network failure used to read "Wrong PIN", so people kept retrying the right PIN.
    pinPrompt(entry, code === 403 ? "Wrong PIN. Try again." : code === 429 ? "Too many tries. This profile is locked for 15 minutes."
      : "Couldn't check the PIN. Check the connection and try again.");
  };
  draw();
  const key = (label: string, onSelect: () => void, first = false) => {
    const k = focusable("div", "pin-key", onSelect, [], label);
    if (first) k.setAttribute("data-autofocus", "");
    return k;
  };
  const rows = [["1", "2", "3"], ["4", "5", "6"], ["7", "8", "9"]].map((r) =>
    h("div", "pin-key-row", undefined, r.map((d) => key(d, () => add(d), d === "1"))));
  rows.push(h("div", "pin-key-row", undefined, [key("⌫", del), key("0", () => add("0")), key("OK", () => void submit())]));
  show([h("div", "center-screen pad", undefined, [h("div", "pin-panel", undefined, [
    h("div", "pin-info", undefined, [
      brandMark(),
      h("div", "pin-eyebrow", "Enter PIN"),
      h("div", "pin-name", entry.profile.name),
      dots, status,
      button("Cancel", () => picker(), "raised"),
    ]),
    h("div", "keypad ltr", undefined, rows),
  ])])], () => picker());
  screenKeys = (k, e) => {
    if (k === "digit") { add(String.fromCharCode(e.keyCode)); return true; }
    if (k === "delete" || e.keyCode === 8) { del(); return true; }
    return false;
  };
}

/** Profile lock: a phone in the household has to allow the profile before the TV opens it. */
async function proceedWithProfile(entry: ProfileEntry) {
  picker("Opening profile…", true);
  const token = entry.account.token;
  let request: SwitchRequest;
  try {
    request = await api.requestProfileSwitch(entry.profile.id, deviceName(), token);
  } catch (e) {
    // A control plane without profile lock answers 404: nothing to wait for.
    if (e instanceof ApiError && e.status === 404) { void openProfile(entry); return; }
    picker(e instanceof ApiError ? "Couldn't open the profile. Try again." : "Couldn't reach Cablegram. Check the connection.");
    return;
  }
  if (request.status === "approved") { void openProfile(entry); return; }
  const requestId = request.requestId;
  let waiting = true;
  const cancel = () => {
    waiting = false;
    backToCurrentAccount();
    void api.cancelProfileSwitch(requestId, token).catch(() => {});
    picker();
  };
  // The answer arrives on the requesting account's socket.
  ensureLive(entry.account);
  let meInfo: Awaited<ReturnType<typeof api.me>> | undefined;
  try { meInfo = await api.me(token); } catch { /* ignore */ }
  const isTelegramOnly = meInfo?.user?.email === null;
  const botLinked = meInfo?.household.telegramBotLinked === true;
  const approvalButtons: Node[] = [];
  if (request.botBlocked && import.meta.env.VITE_TG_DIRECT === "1") {
    const session = savedSession(entry.account.sessionId);
    if (session) {
      approvalButtons.push(button("Ask Telegram again", async () => {
        try {
          const cfg = await api.telegramClientConfig();
          const linkStart = await api.telegramBotLinkStart();
          const tg = await telegramModule();
          if (tg) await tg.sendBotStartWithSession(cfg, session, linkStart.botUsername, linkStart.startParam, true);
          waiting = false;
          void proceedWithProfile(entry);
        } catch { /* ignore */ }
      }, "raised"));
    }
  }
  approvalButtons.push(button("Cancel", cancel, "raised", !request.botBlocked));
  const approvalText = request.botBlocked
    ? "Cablegram's bot is blocked in Telegram. Tap Ask Telegram again to unblock and retry."
    : botLinked
      ? (isTelegramOnly
        ? "Check Telegram: the Cablegram bot asked you to allow this TV."
        : "Check Telegram: the Cablegram bot asked you to allow this TV. Or tap Allow in the Cablegram app on your phone.")
      : sharedTv()
        ? "Other accounts use this TV too, so this account's phone has to allow it. Open Cablegram on that phone and tap Allow."
        : "This account is locked. Open Cablegram on a phone signed in to it and tap Allow.";
  show([h("div", "center-screen pad", undefined, [h("div", "approval-panel", undefined, [
    brandMark(),
    h("div", "pin-eyebrow", botLinked ? "Allow in Telegram" : "Allow on your phone"),
    h("div", "pin-name", entry.profile.name),
    h("div", "approval-text", approvalText),
    ...approvalButtons,
  ])])], cancel);
  const check = async () => {
    if (!waiting) return;
    let status: string | undefined;
    // A missed poll (Wi-Fi blip) keeps waiting; the server expires the request.
    try { status = (await api.profileSwitch(requestId, token)).status; } catch { return; }
    if (!waiting) return;
    if (status === "approved") { waiting = false; void openProfile(entry); }
    else if (status === "denied") { waiting = false; backToCurrentAccount(); picker(`Your phone didn't allow ${entry.profile.name}.`); }
    else if (status === "expired") { waiting = false; backToCurrentAccount(); picker(`Nobody allowed ${entry.profile.name} on a phone in time. Try again.`); }
  };
  // The server pushes the answer; this slower poll covers a missed push or a socket that is down.
  switchNudge = check;
  screenCleanup.push(() => { if (switchNudge === check) switchNudge = null; });
  every(10_000, check);
}

async function openProfile(entry: ProfileEntry) {
  current = entry;
  store.setActive(entry.account.sessionId, entry.profile.id);
  ensureLive(entry.account);
  libraryState = { rail: "home", type: "all", genre: null, show: null, focusId: null };
  await loadLibrary();
}

// ---- Session actions, unpairing ----------------------------------------------------------------------------------

/** The avatar at the top of the menu: switch profile, sign out, or unpair. */
function sessionActions() {
  const shared = sharedTv();
  show([h("div", "center-screen pad", undefined, [h("div", "session-panel", undefined, [
    brandMark(),
    h("div", "session-title", "TV session"),
    h("div", "muted session-sub", "Choose an action"),
    button("Switch profile", () => picker(), "primary", true),
    button("Sign out", () => { current = null; videos = []; stopLive(); void loadProfiles(); }),
    // On a shared TV this removes only the open account; with one account it unpairs the TV.
    button(shared ? "Remove this account from this TV" : "Unpair this TV",
      () => (shared ? confirmUnpair(removeCurrentAccount, "Remove this account from this TV?",
        "This account and its profiles leave this TV. The other accounts stay.", "Remove") : confirmUnpair(unpairEverything)), "panel"),
    button("Back", () => libraryScreen(), "panel"),
  ])])], () => libraryScreen());
}

/** Unpairing revokes the TV on the server at once, so it is asked about first. Cancel has focus; Back cancels. */
function confirmUnpair(onUnpair: () => void, title = "Unpair this TV?",
  text = "This TV will be signed out of Cablegram. To use it again you will need to pair it with your phone again.", confirm = "Unpair") {
  openModal(h("div", "dialog", undefined, [
    h("div", "dialog-title", title),
    h("div", "dialog-text", text),
    h("div", "row-buttons center", undefined, [button("Cancel", closeModal, "primary", true), button(confirm, () => { closeModal(); onUnpair(); }, "coral")]),
  ]), closeModal);
}

async function unpairEverything() {
  loading("Unpairing…");
  // Every account's Telegram on this TV signs out too; the application's Telegram identity is fetched while a sign-in still works.
  const config = telegramConfigForSignOut();
  await Promise.all(store.accounts().map((a) => api.revokeSelf(a.token).catch(() => {})));
  signOutTelegram(takeAllSessions(), config);
  store.clearAccounts();
  stopLive();
  current = null; videos = []; profileEntries = [];
  void pair(false);
}

async function removeCurrentAccount() {
  const account = current?.account;
  if (!account) return;
  loading("Removing this account…");
  const config = telegramConfigForSignOut();
  await api.revokeSelf(account.token).catch(() => {});
  forgetAccount(account.sessionId, config);
  stopLive();
  current = null; videos = [];
  void loadProfiles();
}

/**
 * A pairing finished. The same account paired again replaces its old sign-ins here (the server already did), and their
 * Telegram session moves to the new one, so the TV keeps streaming (issue #219).
 */
function addPairedAccount(account: store.Account) {
  for (const old of store.sameAccount(account)) {
    const dropped = moveSession(old.sessionId, account.sessionId);
    if (dropped) signOutTelegram([dropped]);
    store.removeAccount(old.sessionId);
  }
  store.addAccount(account);
}

/** An account left this TV: its sign-in and its own Telegram session go; the other accounts keep theirs. */
function forgetAccount(sessionId: string, config?: Promise<TelegramConfig | null>) {
  const session = takeSession(sessionId);
  if (session) signOutTelegram([session], config);
  store.removeAccount(sessionId);
}

type TelegramConfig = { apiId: number; apiHash: string };

function telegramConfigForSignOut(): Promise<TelegramConfig | null> {
  if (import.meta.env.VITE_TG_DIRECT !== "1") return Promise.resolve(null);
  return api.telegramClientConfig().catch(() => null);
}

/** Ends Telegram sessions this TV no longer keeps, so they leave the person's Telegram devices. Best effort, in the background. */
function signOutTelegram(sessions: string[], config: Promise<TelegramConfig | null> = telegramConfigForSignOut()) {
  if (!sessions.length || import.meta.env.VITE_TG_DIRECT !== "1") return;
  void (async () => {
    const cfg = await config;
    if (!cfg) return;
    const mod = await telegramModule();
    for (const session of sessions) await mod.signOut(cfg, session).catch(() => {});
  })().catch(() => {});
}

/** Shown once over the library right after pairing. "Start watching" has focus, so OK or Back closes it. */
function showConnectedWelcome() {
  const points = [
    "Browse your library with the remote and press OK to play.",
    "Hold OK on a title to add it to My List.",
  ];
  openModal(h("div", "dialog welcome", undefined, [
    brandMark(),
    h("div", "welcome-title", "This TV is connected"),
    h("div", "welcome-text", "Your phone is the remote and the library. Add videos in the phone app's Import tab and they appear here within a few seconds."),
    h("div", "welcome-points", undefined, points.map((p) => h("div", "welcome-point", undefined, [h("i"), h("span", undefined, p)]))),
    button("Start watching", closeModal, "primary", true),
  ]), closeModal);
}

// ---- Live sync ---------------------------------------------------------------------------------------------------
// The server pushes "something changed" hints over a socket. A hint only makes the TV refetch over REST; the screen
// is redrawn in place (same rail, filter, open show and focused card) and never while a video is playing.

let live: Live | null = null;
let liveSession: string | null = null;
let liveWasDown = false;
/** The profile-switch wait screen's "check now". */
let switchNudge: (() => void) | null = null;
/** Active player's live subtitle reloader, cleared when leaving the player. */
let reloadSubtitles: (() => void) | null = null;
/** Active player's hook for a subtitle look changed elsewhere (the phone or another TV), cleared when leaving it. */
let restyleSubtitles: ((style: SubtitleStyle) => void) | null = null;
const playbackReporter = createPlaybackReporter((report) => api.reportPlayback(report));
let refreshing = false;
let refreshAgain = false;

const libraryOnShow = () => !!root.querySelector(".library");
const playerOnShow = () => !!root.querySelector("video");

function ensureLive(account: Account) {
  if (live && liveSession === account.sessionId) return;
  stopLive();
  liveSession = account.sessionId;
  const token = account.token;
  // Nothing plays when the TV starts taking commands: replace whatever "paused" the server kept from before.
  if (!playerOnShow()) playbackReporter.stopped();
  live = startLive({
    ticket: () => api.socketTicket(token),
    socketUrl: (ticket) => api.socketUrl(ticket),
    onChanged: onLiveChange,
    // Whatever happened while the socket was down is picked up when it returns.
    onState: (up) => { if (up && liveWasDown) { void refreshQuietly(); void refreshProfilesQuietly(); } liveWasDown = !up; },
  });
}

function stopLive() {
  live?.stop();
  live = null; liveSession = null; liveWasDown = false;
}

/** After a refused or cancelled switch the socket goes back to the account whose library is still on screen. */
function backToCurrentAccount() {
  if (current) ensureLive(current.account);
}

function onLiveChange(change: LiveChange) {
  if (change.scope === "catalog") {
    // Saving, syncing or removing a subtitle on the phone sends a catalog hint too: a playing title rechecks its
    // subtitles (nothing is redrawn when they are unchanged). tv-web takes no remote commands, so this is its only cue.
    reloadSubtitles?.();
    // A My List change belongs to one profile; other profiles' TVs have nothing to refresh.
    if (change.profileId && current && change.profileId !== current.profile.id) return;
    void refreshQuietly();
  } else if (change.scope === "profiles") void refreshProfilesQuietly();
  else if (switchNudge) switchNudge();
}

/** Refetches the catalog without a loading screen and redraws only if something differs. */
async function refreshQuietly() {
  const entry = current;
  // The player's exit reloads the library, so a change during playback needs nothing now.
  if (!entry || playerOnShow()) return;
  if (refreshing) { refreshAgain = true; return; }
  refreshing = true;
  try {
    // The same ticket gives the same poster URLs, so an unchanged catalog still compares equal.
    const next = await channelPosters(await api.catalog(entry.profile.id), entry.account);
    if (current !== entry || playerOnShow()) return;
    if (JSON.stringify(next) !== JSON.stringify(videos)) {
      videos = next;
      redrawLibraryInPlace();
    }
  } catch { /* the slow poll or the next hint tries again */ }
  finally {
    refreshing = false;
    if (refreshAgain) { refreshAgain = false; void refreshQuietly(); }
  }
}

/** The ids of the cards in a shelf, in order, so focus can land on a neighbour when its card is gone. */
function shelfIds(shelf: string | null): string[] {
  if (shelf === null) return [];
  return Array.prototype.slice.call(root.querySelectorAll(`.card[data-shelf="${cssEscape(shelf)}"]`))
    .map((c: Element) => c.getAttribute("data-id") ?? "");
}

function redrawLibraryInPlace(attempt = 0) {
  if (libraryState.rail === "telegram") return; // shows nothing from the catalog, and a redraw would lose the viewer's place
  if (!libraryOnShow()) return; // another screen is up; Back redraws from the fresh `videos`
  if (modal) {
    // A dialog is open; the redraw would close it. Try again shortly.
    if (attempt < 20) window.setTimeout(() => { if (current && libraryOnShow()) redrawLibraryInPlace(attempt + 1); }, 1_500);
    return;
  }
  const active = document.activeElement as HTMLElement | null;
  const onCard = !!active && active.classList.contains("card") && !!active.getAttribute("data-id");
  const shelf = onCard ? active!.getAttribute("data-shelf") : null;
  const cardId = onCard ? active!.getAttribute("data-id") : null;
  const siblings = shelfIds(shelf);
  const elId = !onCard && active && active.id ? active.id : null;
  const pills = Array.prototype.slice.call(root.querySelectorAll(".topbar .pill")) as HTMLElement[];
  const pillIndex = !onCard && active ? pills.indexOf(active) : -1;
  const open = libraryState.show;
  if (open && !currentShow(showsByKey(videos), open.id, open.episodes.map((x) => x.id))) {
    libraryState = { ...libraryState, show: null, focusId: null }; // the open show was removed
  }
  libraryScreen();
  if (cardId) {
    const find = (id: string) => root.querySelector(`.card[data-shelf="${cssEscape(shelf ?? "")}"][data-id="${cssEscape(id)}"]`) as HTMLElement | null
      ?? root.querySelector(`.card[data-id="${cssEscape(id)}"]`) as HTMLElement | null;
    let target = find(cardId);
    if (!target) {
      // Its title is gone: the next card in the row, else the one before it.
      const at = siblings.indexOf(cardId);
      const order = siblings.slice(at + 1).concat(siblings.slice(0, at).reverse());
      for (let i = 0; i < order.length && !target; i++) target = find(order[i]);
    }
    if (target) { libraryState = { ...libraryState, focusId: target.getAttribute("data-id") }; focusCard(target); }
  } else if (elId) {
    const el = document.getElementById(elId);
    if (el) focusEl(el);
  } else if (pillIndex >= 0) {
    const again = root.querySelectorAll(".topbar .pill")[pillIndex] as HTMLElement | undefined;
    if (again) focusEl(again);
  }
}

/** The profile list for the picker (and a deleted profile), without touching the screen unless the picker is up. */
async function refreshProfilesQuietly() {
  if (!store.accounts().length) return;
  const { entries, failed } = await fetchProfileEntries();
  if (failed && !entries.length) return;
  profileEntries = entries;
  const entry = current;
  if (entry) {
    const same = entries.filter((x) => x.profile.id === entry.profile.id && x.account.sessionId === entry.account.sessionId)[0];
    if (same) {
      entry.profile = same.profile;
      restyleSubtitles?.(same.profile.subtitleStyle);
    }
    else if (!playerOnShow()) { current = null; videos = []; picker(); return; } // that profile was deleted
  }
  if (root.querySelector(".picker")) {
    const tiles = Array.prototype.slice.call(root.querySelectorAll(".picker .profile-tile")) as Element[];
    const at = tiles.indexOf(document.activeElement as Element);
    const message = (root.querySelector(".picker-message") as HTMLElement | null)?.textContent ?? undefined;
    const pending = !!root.querySelector(".profile-tile.disabled");
    picker(message && message !== "Choose your profile" ? message : undefined, pending);
    const after = root.querySelectorAll(".picker .profile-tile")[Math.min(at, tiles.length - 1)] as HTMLElement | undefined;
    if (at >= 0 && after) focusEl(after);
  }
}

function foreground() {
  live?.nudge(true);
  void refreshQuietly();
  void refreshProfilesQuietly();
}
document.addEventListener("visibilitychange", () => { if (document.visibilityState === "visible") foreground(); });
document.addEventListener("webOSRelaunch", foreground);
window.addEventListener("online", () => live?.nudge());
// Fallback: while the socket is down the library is refetched every 30 s (only on the library screen, never over a video).
window.setInterval(() => { if (current && !(live && live.isUp()) && libraryOnShow()) void refreshQuietly(); }, 30_000);

// ---- Library -----------------------------------------------------------------------------------------------------

type Rail = "home" | "player" | "library" | "telegram" | "settings";
interface LibraryState {
  rail: Rail; type: LibraryType; genre: string | null; show: Show | null; focusId: string | null;
  /** The "All titles" grid's type chip and sort order (default: all, recently added). */
  titlesType?: "all" | "movie" | "tv"; titlesSort?: TitlesSort;
}
let libraryState: LibraryState = { rail: "home", type: "all", genre: null, show: null, focusId: null };
let videos: Title[] = [];
/** The chat and video the viewer left the Telegram section from, until the section is back on screen. */
let telegramPlace: { accountId: string; place: TelegramPlace } | null = null;

/** #245: one relay ticket for channel posters, per account and phone (the server's last 6 hours). */
let posterTicket: { sessionId: string; phoneId: string; ticket: string; at: number } | undefined;
const POSTER_TICKET_MS = 5 * 3600_000;

/** Library channel photos come from the phone through the relay; anything going wrong leaves the catalog posters. */
async function channelPosters(list: Title[], account: Account): Promise<Title[]> {
  if (!list.some((t) => t.channelPosterMessageId != null)) return list;
  try {
    if (!(await api.server()).features.relay) return list;
    const telegram = list.flatMap((t) => t.sources).find((s) => s.kind === "telegram" && !!s.servingDeviceId);
    const phone = servingPhone(await api.devices(), telegram?.servingDeviceId);
    if (!phone) return list;
    if (!posterTicket || posterTicket.sessionId !== account.sessionId || posterTicket.phoneId !== phone.id || Date.now() - posterTicket.at > POSTER_TICKET_MS) {
      posterTicket = { sessionId: account.sessionId, phoneId: phone.id, ticket: await api.relayTicket(phone.id), at: Date.now() };
    }
    const { phoneId, ticket } = posterTicket;
    return withChannelPosters(list, (id) => relayUrl(api.baseUrl(), phoneId, `poster/${encodeURIComponent(id)}`, account.lanCapability, ticket));
  } catch {
    return list;
  }
}

async function loadLibrary() {
  const entry = current;
  if (!entry) { picker(); return; }
  if (!videos.length) loading();
  try {
    videos = await channelPosters(await api.catalog(entry.profile.id), entry.account);
  } catch (e) {
    if (e instanceof ApiError && e.status === 401) { forgetAccount(entry.account.sessionId); stopLive(); current = null; void loadProfiles(); return; }
    errorScreen("Can't load your library", "Check the TV's internet connection and try again.",
      [button("Try again", () => loadLibrary())], () => picker());
    return;
  }
  void telegramHousekeeping();
  libraryScreen();
  if (connectedWelcome) { connectedWelcome = false; showConnectedWelcome(); }
}

function libraryScreen() {
  const entry = current;
  if (!entry) { picker(); return; }
  const st = libraryState;
  const onMainView = () => st.rail === "home" && st.type === "all" && !st.genre;
  const genres = allGenres(videos);
  const shelves = buildShelves(videos, st.type, st.genre);
  const catalogEntries: Entry[] = [];
  shelves.forEach((s) => s.entries.forEach((e) => { if (!catalogEntries.some((c) => c.id === e.id)) catalogEntries.push(e); }));
  // Shelves hold filtered episode subsets; opening a show always lists every episode.
  const fullShows = showsByKey(videos);
  // The page follows the library: an episode added meanwhile appears, also when a correction gave the show another key.
  if (st.show) st.show = currentShow(fullShows, st.show.id, st.show.episodes.map((x) => x.id)) ?? st.show;

  const backdrop = h("div", "ambient-image");
  const tint = h("div", "ambient-tint");
  const ambient = h("div", "ambient", undefined, [tint, backdrop, h("div", "ambient-fade-x"), h("div", "ambient-fade-y")]);
  let backdropTimer = 0;
  // Debounced so scrolling along a row does not decode a full-screen image for every poster the focus passes over.
  const setBackdrop = (url: string | undefined, seed: string | undefined) => {
    clearTimeout(backdropTimer);
    backdropTimer = window.setTimeout(() => {
      backdrop.style.backgroundImage = url ? `url("${url.replace(/"/g, "%22")}")` : "";
      backdrop.style.opacity = url ? "0.62" : "0";
      tint.style.backgroundImage = !url && seed
        ? `linear-gradient(to bottom left, ${hexAlpha(placeholderColors(seed)[0], 0.55)}, rgba(0,0,0,0))` : "";
    }, 220);
  };
  screenCleanup.push(() => clearTimeout(backdropTimer));

  // ---- Rail
  const railItem = (id: string, icon: IconName, label: string, rail: Rail, onSelect: () => void) => {
    const el = focusable("div", `rail-item${st.rail === rail ? " selected" : ""}`, onSelect,
      [h("div", "rail-icon", undefined, [lineIcon(icon)]), h("div", "rail-label", label)]);
    el.id = id;
    return el;
  };
  const go = (rail: Rail, type: LibraryType) => {
    libraryState = { rail, type: rail === "settings" ? st.type : type, genre: rail === "home" ? st.genre : null, show: null, focusId: null };
    libraryScreen();
    const target = document.getElementById(`rail-${rail}`);
    if (target) focusEl(target);
  };
  const avatarLabel = h("div", "avatar-label", entry.profile.name);
  const avatarBtn = focusable("div", "rail-avatar", () => sessionActions(), [avatar(entry.profile.name, entry.profile.avatarUrl, "avatar-disc"), avatarLabel]);
  avatarBtn.id = "rail-avatar";
  avatarBtn.addEventListener("focus", () => { avatarLabel.textContent = "Switch"; });
  avatarBtn.addEventListener("blur", () => { avatarLabel.textContent = entry.profile.name; });
  // The tab is there before this TV signs in to Telegram too: it then offers the sign-in, with a QR code.
  const hasTgSession = import.meta.env.VITE_TG_DIRECT === "1";
  const rail = h("div", "rail", undefined, [
    avatarBtn,
    h("div", "rail-gap"),
    railItem("rail-home", "home", "Home", "home", () => go("home", "all")),
    railItem("rail-player", "player", "Continue", "player", () => go("player", "watchlist")),
    railItem("rail-library", "library", "My List", "library", () => go("library", "mylist")),
    ...(hasTgSession ? [railItem("rail-telegram", "telegram", "Telegram", "telegram", () => go("telegram", st.type))] : []),
    h("div", "rail-spacer"),
    railItem("rail-settings", "settings", "Settings", "settings", () => go("settings", st.type)),
  ]);
  rail.setAttribute("data-nav-group", "");

  // ---- Top bar
  const top = h("div", "topbar", undefined, [brandMark()]);
  if (st.rail === "home" && !st.show) {
    const pill = (id: string, label: string, selected: boolean, onSelect: () => void, outlined = false) => {
      const el = focusable("div", `pill${selected ? " selected" : ""}${outlined ? " outlined" : ""}`, onSelect, [], label);
      el.id = `filter-${id}`;
      el.setAttribute("data-left", "rail-home");
      return el;
    };
    const setType = (type: LibraryType) => () => { libraryState = { ...st, type, show: null, focusId: null }; libraryScreen(); focusPill(type); };
    top.appendChild(h("div", "pills", undefined, [
      pill("all", "All", st.type === "all", setType("all")),
      pill("movie", "Movies", st.type === "movie", setType("movie")),
      pill("tv", "TV Shows", st.type === "tv", setType("tv")),
      pill("titles", "All titles", st.type === "titles", setType("titles")),
      pill("genre", `Genre: ${st.genre ?? "All"}`, !!st.genre, () => {
        if (!genres.length) return;
        const i = st.genre ? genres.indexOf(st.genre) : -1;
        libraryState = { ...st, genre: i === genres.length - 1 ? null : genres[(i + 1) % genres.length], focusId: null };
        libraryScreen();
        focusPill("genre");
      }, true),
    ]));
  } else {
    top.appendChild(h("div", "topbar-title", ({ home: "Home", player: "Continue watching", library: "My List", telegram: "Telegram", settings: "Settings" } as const)[st.rail]));
  }
  top.appendChild(h("div", "flex"));
  top.appendChild(clock());

  const main = h("div", "lib-main", undefined, [top]);
  let lastContent: HTMLElement | null = null;

  // ---- Hero
  const heroTitle = h("div", "hero-title");
  const heroChips = h("div", "hero-chips");
  const heroOverview = h("div", "hero-overview");
  const heroBarFill = h("i");
  const heroBar = h("div", "hero-bar", undefined, [heroBarFill]);
  const heroRemaining = h("div", "hero-remaining");
  const heroHint = h("div", "hero-hint");
  const hero = h("div", "hero", undefined, [heroTitle, heroChips, heroOverview, h("div", "hero-progress", undefined, [heroBar, heroRemaining, heroHint])]);
  const describe = (title: string, meta: string[], overview?: string, hint?: string, progress = 0, remaining?: string) => {
    heroTitle.textContent = title;
    heroChips.textContent = "";
    meta.forEach((m, i) => heroChips.appendChild(h("span", i === 0 ? "chip accent" : "chip", m)));
    heroChips.style.display = meta.length ? "" : "none";
    heroOverview.textContent = overview ?? "";
    heroOverview.style.display = overview && overview.trim() ? "" : "none";
    heroBar.style.display = heroRemaining.style.display = remaining ? "" : "none";
    heroBarFill.style.width = `${Math.max(4, Math.min(100, progress * 100))}%`;
    heroRemaining.textContent = remaining ?? "";
    heroHint.textContent = hint ?? "";
    heroHint.style.display = hint ? "" : "none";
  };
  const describeEntry = (e: Entry) => {
    describe(e.title, entryMetadata(e), entryOverview(e), entryHint(e), entryProgress(e), entryRemaining(e));
    setBackdrop(entryBackdrop(e), e.title);
  };

  const toggleMyList = (e: Entry) => {
    const next = !entryInMyList(e);
    const ids = entryIds(e);
    const apply = (value: boolean) => { videos = videos.map((v) => (ids.indexOf(v.id) >= 0 ? { ...v, inMyList: value } : v)); };
    apply(next);
    notice(next ? "Added to My List" : "Removed from My List");
    api.setMyList(entry.profile.id, ids, next).catch(() => { apply(!next); });
    libraryState = { ...st, focusId: e.id };
    const kept = document.activeElement as HTMLElement | null;
    const shelfId = kept?.getAttribute("data-shelf");
    libraryScreen();
    const again = root.querySelector(`.card[data-shelf="${shelfId}"][data-id="${cssEscape(e.id)}"]`) as HTMLElement | null;
    if (again) focusCard(again);
  };

  const play = (v: Title) => {
    libraryState = { ...st, focusId: v.id };
    void startPlayback(v);
  };

  if (st.rail === "telegram") {
    const tgHost = h("div", "tg-section-host");
    main.appendChild(tgHost);
    followFocus(tgHost);
    let section: TelegramSection | null = null;
    show([h("div", "library", undefined, [ambient, h("div", "lib-row", undefined, [rail, main])])],
      () => { if (!(section && tgHost.contains(document.activeElement) && section.back())) libraryBack(); });
    const railTelegram = document.getElementById("rail-telegram")!;
    focusEl(railTelegram);
    installLibraryKeys(rail, () => lastContent, (el) => { lastContent = el; });
    const accountId = entry.account.sessionId;
    const tgSession = savedSession(accountId);
    if (tgSession && import.meta.env.VITE_TG_DIRECT === "1") {
      const place = telegramPlace && telegramPlace.accountId === accountId ? telegramPlace.place : null;
      telegramPlace = null;
      const reopen = () => go("telegram", st.type);
      const reconnect = () => { clearSession(accountId); reopen(); };
      // Into the section, unless the viewer has moved on in the menu meanwhile.
      const enter = () => { if (document.activeElement === railTelegram || !rail.contains(document.activeElement)) focusFirst(tgHost); };
      tgHost.appendChild(h("div", "tg-prompt", undefined, [h("p", undefined, "Opening Telegram…")]));
      void (async () => {
        try {
          const [tg, cfg, link] = await Promise.all([telegramModule(), api.telegramClientConfig(), api.telegramLink().catch(() => null)]);
          if (!tgHost.isConnected) return;
          const libraryChatId = link?.libraryChatId ?? null;
          const discStore = new DiscoveryStore(accountId, localStorage);
          const controller = new DiscoveryController(tg.createGramJsDiscoveryTransport(cfg, tgSession), discStore, () => libraryChatId);
          // A scan left running would save its results over what is chosen when the tab is opened again.
          screenCleanup.push(() => controller.stopScan());
          section = renderTelegramSection(tgHost, {
            ui: { h, focusable },
            controller,
            hasLibraryChannel: () => !!libraryChatId,
            isFirstTime: () => discStore.load().scanResults.length === 0 && discStore.load().chosenChats.length === 0,
            onFirstConsentAgreed: async () => {
              await api.setTelegramSection(true).catch(() => {});
              try {
                const me = await api.me();
                if (!me.household.telegramBotLinked) {
                  const ls = await api.telegramBotLinkStart();
                  await tg.sendBotStartWithSession(cfg, tgSession, ls.botUsername, ls.startParam);
                }
              } catch { /* ignore */ }
            },
            onPlayVideo: (v, from) => {
              telegramPlace = { accountId, place: from };
              void startPlayback(discoveredTitle(v));
            },
            onAddedToLibrary: () => void refreshQuietly(),
            onBackToMenu: () => go("home", "all"),
            onReconnect: reconnect,
            notify: (text) => notice(text, 4_000),
          }, place);
          screenCleanup.push(() => section?.close());
        } catch (e) {
          if (!tgHost.isConnected) return;
          tgHost.textContent = "";
          tgHost.appendChild(failurePanel({ h, focusable }, e, reopen, reconnect, button("Back to library", () => go("home", "all"), "panel")));
        }
        enter();
      })();
    } else if (import.meta.env.VITE_TG_DIRECT === "1") {
      telegramConnectTab(tgHost, entry.account.sessionId, () => go("home", "all"), () => go("telegram", st.type));
    }
    return;
  }
  if (st.rail === "settings") {
    main.appendChild(settingsPanel());
    show([h("div", "library", undefined, [ambient, h("div", "lib-row", undefined, [rail, main])])], libraryBack);
    // The menu shows the page from its top again, so the connection details above the first button can be read.
    rail.addEventListener("focusin", () => { const col = main.querySelector(".settings-scroll"); if (col) col.scrollTop = 0; });
    focusEl(document.getElementById("rail-settings")!);
    return;
  }

  if (st.show) {
    // ---- An open show: its episodes in one landscape row.
    const showEntry = st.show;
    const target = (st.focusId && showEntry.episodes.some((x) => x.id === st.focusId) ? st.focusId : heroEpisode(showEntry).id);
    const describeEpisode = (ep?: Title) => {
      const sEntry: Entry = { kind: "show", id: showEntry.id, title: showEntry.title, show: showEntry };
      describe(showEntry.title, ep ? metadataParts(ep) : entryMetadata(sEntry),
        ep ? [ep.episodeTitle, ep.overview].filter(Boolean).join(" — ") || undefined : entryOverview(sEntry),
        "OK to play · Back for all titles", ep ? progressFraction(ep) : entryProgress(sEntry), ep ? remainingLabel(ep) : entryRemaining(sEntry));
      setBackdrop(ep?.backdropUrl ?? entryBackdrop(sEntry), showEntry.title);
    };
    const all = h("div", "pill outlined focusable", "‹  All titles") as Focusable;
    all.tabIndex = -1;
    all.id = "all-titles"; // found again by redrawLibraryInPlace
    all.setAttribute("data-left", "rail-home");
    const closeShow = () => { libraryState = { ...st, show: null, focusId: showEntry.id }; libraryScreen(); };
    all.onSelect = closeShow;
    const strip = h("div", "strip episodes");
    showEntry.episodes.forEach((ep, i) => {
      const c = posterCard({
        id: ep.id, shelf: "episodes", title: showTitle(ep), caption: episodeCaption(ep),
        poster: ep.isPrivate ? privateThumbnail(ep.id) : ep.backdropUrl ?? ep.posterUrl ?? showEntry.poster,
        fallbackPoster: ep.isPrivate || ep.backdropUrl ? undefined : ep.posterFallbackUrl ?? showEntry.posterFallback,
        progress: progressFraction(ep), landscape: true, badge: episodeBadge(ep), sourceBadge: sourceBadge(ep.sourceKinds), unavailable: ep.unavailable,
        first: i === 0, onFocus: () => { describeEpisode(ep); libraryState = { ...st, focusId: ep.id }; }, onSelect: () => play(ep),
      });
      strip.appendChild(c);
    });
    main.appendChild(hero);
    main.appendChild(h("div", "episode-bar", undefined, [all, h("div", "season-summary", seasonSummary(showEntry))]));
    main.appendChild(h("div", "strip-wrap", undefined, [strip]));
    describeEpisode(showEntry.episodes.filter((x) => x.id === target)[0]);
    show([h("div", "library", undefined, [ambient, h("div", "lib-row", undefined, [rail, main])])], closeShow);
    const focusTarget = strip.querySelector(`[data-id="${cssEscape(target)}"]`) as HTMLElement | null;
    if (focusTarget) focusCard(focusTarget);
    installLibraryKeys(rail, () => lastContent, (el) => { lastContent = el; });
    return;
  }

  if (st.type === "titles" && st.rail === "home" && videos.length) {
    // ---- All titles: every title once in a grid, with type chips and a sort pill.
    const tType = st.titlesType ?? "all";
    const tSort = st.titlesSort ?? "recent";
    const entries = allTitles(videos, tType, tSort);
    const chip = (label: string, selected: boolean, onSelect: () => void, outlined = false) => {
      const el = focusable("div", `pill${selected ? " selected" : ""}${outlined ? " outlined" : ""}`, onSelect, [], label);
      el.setAttribute("data-left", "rail-home");
      return el;
    };
    const retitle = (patch: Partial<LibraryState>, index: number) => () => {
      libraryState = { ...st, ...patch, show: null, focusId: null };
      libraryScreen();
      const el = root.querySelectorAll(".titles-bar .pill")[index] as HTMLElement | undefined;
      if (el) focusEl(el);
    };
    // OK steps through the orders: Recently added, Title A–Z, Year.
    const nextSort = TITLES_SORTS[(TITLES_SORTS.indexOf(tSort) + 1) % TITLES_SORTS.length];
    const chips = [
      chip("All", tType === "all", retitle({ titlesType: "all" }, 0)),
      chip("Movies", tType === "movie", retitle({ titlesType: "movie" }, 1)),
      chip("TV Shows", tType === "tv", retitle({ titlesType: "tv" }, 2)),
      chip(`Sort: ${TITLES_SORT_LABEL[tSort]}`, false, retitle({ titlesSort: nextSort }, 3), true),
    ];
    chips.forEach((c, i) => { c.id = `titles-chip-${i}`; });
    main.appendChild(h("div", "titles-bar", undefined, chips.concat([h("div", "titles-count", String(entries.length))])));
    // Down from a top pill lands on the chip below it (All, Movies, TV Shows, then the sort pill for the rest), not past the chips.
    const topPills = top.querySelectorAll(".pill");
    for (let i = 0; i < topPills.length; i++) topPills[i].setAttribute("data-down", `titles-chip-${Math.min(i, 3)}`);
    const grid = h("div", "titles-grid");
    entries.forEach((e) => {
      const isShow = e.kind === "show";
      grid.appendChild(posterCard({
        id: e.id, shelf: "titles", title: e.title, caption: e.title,
        poster: e.kind === "movie" ? (e.video.isPrivate ? privateThumbnail(e.video.id) : e.video.posterUrl) : e.show.poster,
        fallbackPoster: e.kind === "movie" ? e.video.posterFallbackUrl : e.show.posterFallback,
        progress: entryProgress(e), inMyList: entryInMyList(e),
        badge: isShow ? (e.show.episodes.length === 1 ? episodeBadge(e.show.episodes[0]) : undefined) ?? `${e.show.episodes.length} EP` : undefined,
        sourceBadge: entrySourceBadge(e), unavailable: entryUnavailable(e), first: false,
        onFocus: () => { libraryState = { ...st, focusId: e.id }; },
        onSelect: () => {
          if (e.kind === "movie") play(e.video);
          else { libraryState = { ...st, show: fullShows[e.id] ?? e.show, focusId: null }; libraryScreen(); }
        },
        onLong: () => toggleMyList(e),
      }));
    });
    main.appendChild(entries.length
      ? h("div", "titles-wrap", undefined, [grid])
      : h("div", "empty-wrap", undefined, [h("div", "empty-search", "No titles match these filters.")]));
    show([h("div", "library", undefined, [ambient, h("div", "lib-row", undefined, [rail, main])])], libraryBack);
    // The first column goes Left to the menu, as the first poster of a row does.
    const cards = Array.prototype.slice.call(grid.children) as HTMLElement[];
    if (cards.length) {
      const firstColumn = cards[0].offsetLeft;
      const lastRow = cards[cards.length - 1].offsetTop;
      cards.forEach((c, i) => {
        c.id = `title-card-${i}`;
        if (c.offsetLeft === firstColumn) c.setAttribute("data-left", "rail-home");
        // Down on the last row stays put; it must not jump to the menu's Settings.
        if (c.offsetTop === lastRow) c.setAttribute("data-down", c.id);
      });
    }
    const back = st.focusId ? grid.querySelector(`.card[data-id="${cssEscape(st.focusId)}"]`) as HTMLElement | null : null;
    if (back) focusCard(back); else focusPill("titles");
    installLibraryKeys(rail, () => lastContent, (el) => { lastContent = el; });
    return;
  }

  main.appendChild(hero);
  const hero0 = (st.focusId ? catalogEntries.filter((e) => e.id === st.focusId)[0] : undefined) ?? catalogEntries[0];
  if (hero0) describeEntry(hero0);
  else {
    describe(st.rail === "player" ? "Nothing in progress" : st.rail === "library" ? "Your list is empty" : "Your library",
      [], st.rail === "library" ? "Hold OK on any title to save it here." : "Movies and shows from your phone appear here.");
    setBackdrop(undefined, undefined);
  }

  if (!videos.length) {
    main.appendChild(h("div", "empty-wrap", undefined, [h("div", "empty-panel", undefined, [
      h("div", "empty-title", "Nothing here yet"),
      h("div", "empty-text", "On your phone, open Cablegram and tap Import to add videos. They appear on this TV within a few seconds."),
      h("div", "empty-tip", "Tip: connect Telegram in the phone app (Import › Connected storage) and this TV can play even when your phone is off."),
      button("Check again", () => loadLibrary(), "primary"),
    ])]));
  } else if (!shelves.length) {
    main.appendChild(h("div", "empty-wrap", undefined, [h("div", "empty-search",
      st.rail === "player" ? "Titles you start watching show up here."
        : st.rail === "library" ? "Nothing saved yet. Hold OK on a title to add it." : "No titles match these filters.")]));
  } else {
    const list = h("div", "shelves");
    // Up from the first row goes to the selected filter, and Down goes back to the poster it came from. Left to the
    // distances on screen, focus landed on the menu or on whichever filter happened to be nearest.
    const downToRow = (id: string) => {
      const pills = top.querySelectorAll(".pill");
      for (let i = 0; i < pills.length; i++) pills[i].setAttribute("data-down", id);
    };
    shelves.forEach((shelf, row) => {
      const strip = h("div", "strip");
      shelf.entries.forEach((e, i) => {
        const isShow = e.kind === "show";
        const c = posterCard({
          id: e.id, shelf: shelf.id, title: e.title, caption: e.title,
          poster: e.kind === "movie" ? (e.video.isPrivate ? privateThumbnail(e.video.id) : e.video.posterUrl) : e.show.poster,
          fallbackPoster: e.kind === "movie" ? e.video.posterFallbackUrl : e.show.posterFallback,
          progress: entryProgress(e), inMyList: entryInMyList(e),
          badge: isShow ? (e.show.episodes.length === 1 ? episodeBadge(e.show.episodes[0]) : undefined) ?? `${e.show.episodes.length} EP` : undefined,
          sourceBadge: entrySourceBadge(e), unavailable: entryUnavailable(e), first: i === 0,
          onFocus: () => { describeEntry(e); libraryState = { ...st, focusId: e.id }; },
          onSelect: () => {
            if (e.kind === "movie") play(e.video);
            else { libraryState = { ...st, show: fullShows[e.id] ?? e.show, focusId: null }; libraryScreen(); }
          },
          onLong: () => toggleMyList(e),
        });
        if (row === 0) {
          c.id = `first-row-${i}`;
          c.setAttribute("data-up", `filter-${st.type}`);
          c.addEventListener("focus", () => downToRow(c.id));
          if (i === 0) downToRow(c.id);
        }
        strip.appendChild(c);
      });
      list.appendChild(h("div", "shelf", undefined, [
        h("div", "shelf-head", undefined, [h("span", "shelf-title", shelf.title), h("span", "shelf-count", String(shelf.entries.length))]),
        h("div", "strip-wrap", undefined, [strip]),
      ]));
    });
    main.appendChild(list);
  }

  show([h("div", "library", undefined, [ambient, h("div", "lib-row", undefined, [rail, main])])], libraryBack);
  const restore = st.focusId ? root.querySelector(`.card[data-id="${cssEscape(st.focusId)}"]`) as HTMLElement | null : null;
  if (restore) focusCard(restore);
  else focusEl(document.getElementById(`rail-${st.rail}`)!);
  installLibraryKeys(rail, () => lastContent, (el) => { lastContent = el; });

  /*
   * Back never leaves the app by surprise:
   *  1. from any section, filter or genre → the main library (Home);
   *  2. on Home with focus in the rows or menu → the profile avatar at the top of the menu;
   *  3. on the avatar → "Press Back again to exit"; a second Back within 2.5 s closes the app.
   */
  function libraryBack() {
    if (!onMainView()) {
      libraryState = { rail: "home", type: "all", genre: null, show: null, focusId: null };
      libraryScreen();
      focusEl(document.getElementById("rail-home")!);
      return;
    }
    if (document.activeElement !== document.getElementById("rail-avatar")) { focusEl(document.getElementById("rail-avatar")!); return; }
    if (backExits()) exitApp();
  }
}

function focusPill(which: LibraryType | "genre") {
  const pills = root.querySelectorAll(".topbar .pill");
  const index = { all: 0, movie: 1, tv: 2, titles: 3, genre: 4 } as Record<string, number>;
  const el = pills[index[which] ?? 0] as HTMLElement | undefined;
  if (el) focusEl(el);
}

/** Right from the menu returns to where the viewer was in the rows (Compose's focusRestorer). */
function installLibraryKeys(rail: HTMLElement, last: () => HTMLElement | null, remember: (el: HTMLElement) => void) {
  const main = rail.nextSibling as HTMLElement;
  main.addEventListener("focusin", (e) => remember(e.target as HTMLElement));
  screenKeys = (key) => {
    const active = document.activeElement;
    if (key === "right" && active && rail.contains(active)) {
      const target = last();
      if (target && document.body.contains(target)) { focusEl(target); return true; }
    }
    return false;
  };
}

interface CardSpec {
  id: string; shelf: string; title: string; caption?: string; poster?: string; progress: number; landscape?: boolean;
  /** #245: drawn when `poster` (the phone's copy of a channel photo) can't be loaded. */
  fallbackPoster?: string;
  badge?: string; sourceBadge?: string; unavailable?: boolean; inMyList?: boolean; first: boolean;
  onFocus: () => void; onSelect: () => void; onLong?: () => void;
}

function posterCard(spec: CardSpec): HTMLElement {
  const art = h("div", "card-art");
  const placeholder = () => {
    const [a, b] = placeholderColors(spec.title);
    art.style.backgroundImage = `linear-gradient(to bottom right, ${a}, ${b})`;
    art.insertBefore(h("div", "monogram", monogram(spec.title)), art.firstChild);
  };
  if (spec.poster) {
    const img = document.createElement("img");
    img.src = spec.poster;
    img.alt = "";
    let fallback = spec.fallbackPoster;
    img.onerror = () => {
      if (fallback) { img.src = fallback; fallback = undefined; return; }
      art.removeChild(img); placeholder();
    };
    art.appendChild(img);
  } else placeholder();
  // No source can play it now: the art is dimmed and a red Unavailable badge replaces the source badge.
  if (spec.unavailable) art.appendChild(h("div", "card-dim"));
  const placeBadge = spec.unavailable ? "Unavailable" : spec.sourceBadge;
  // Top left, where poster art rarely puts its title: the episode badge, then where the title plays from.
  if (spec.badge || placeBadge) {
    const col = h("div", "badges");
    if (spec.badge) col.appendChild(h("div", "card-badge", spec.badge));
    if (placeBadge) col.appendChild(h("div", `card-badge${spec.badge ? " tucked" : ""}${spec.unavailable ? " unavailable" : ""}`, placeBadge));
    art.appendChild(col);
  }
  if (spec.inMyList) art.appendChild(h("div", "card-badge check", "✓"));
  if (spec.progress > 0) {
    const fill = h("i");
    fill.style.width = `${Math.max(4, Math.min(100, spec.progress * 100))}%`;
    art.appendChild(h("div", "card-progress", undefined, [fill]));
  }
  const el = focusable("div", `card${spec.landscape ? " landscape" : ""}`, spec.onSelect, [h("div", "card-frame", undefined, [art])]);
  if (spec.caption) el.appendChild(h("div", "caption", spec.caption));
  if (spec.onLong) el.onLong = spec.onLong;
  el.setAttribute("data-id", spec.id);
  el.setAttribute("data-shelf", spec.shelf);
  if (spec.first) el.setAttribute("data-left", "rail-home");
  el.addEventListener("focus", () => { spec.onFocus(); bringIntoView(el); });
  return el;
}

function focusCard(el: HTMLElement) {
  focusEl(el);
  bringIntoView(el);
}

/** Keeps a focused card (and its shelf) on screen, the way a LazyRow inside a LazyColumn scrolls. */
function bringIntoView(card: HTMLElement) {
  const strip = card.parentElement as HTMLElement;
  if (strip.className === "titles-grid") {
    // The All titles grid scrolls vertically, keeping the focused row in view.
    const wrap = strip.parentElement as HTMLElement;
    let y = -(parseFloat(strip.getAttribute("data-y") || "0"));
    const top = card.offsetTop - 40;
    const bottom = card.offsetTop + card.offsetHeight + 100;
    if (top < y) y = top;
    else if (bottom > y + wrap.clientHeight) y = bottom - wrap.clientHeight;
    y = Math.max(0, y);
    strip.setAttribute("data-y", String(-y));
    strip.style.transform = `translateY(${-y}px)`;
    return;
  }
  const wrap = strip.parentElement as HTMLElement;
  const pad = 8;
  const left = card.offsetLeft - pad;
  const right = card.offsetLeft + card.offsetWidth + 80;
  let x = -(parseFloat(strip.getAttribute("data-x") || "0"));
  if (left < x) x = left;
  else if (right > x + wrap.clientWidth) x = right - wrap.clientWidth;
  x = Math.max(0, x);
  strip.setAttribute("data-x", String(-x));
  strip.style.transform = `translateX(${-x}px)`;
  const shelf = wrap.parentElement as HTMLElement;
  const list = shelf.parentElement as HTMLElement;
  if (!list || list.className !== "shelves") return;
  // The focused shelf sits at the top of the list, so no half-scrolled row peeks out under the hero.
  const y = Math.max(0, shelf.offsetTop);
  list.setAttribute("data-y", String(-y));
  for (let i = 0; i < list.children.length; i++) (list.children[i] as HTMLElement).style.transform = `translateY(${-y}px)`;
}

/** A glanceable wall clock, the way every living-room screen has one. */
function clock(): HTMLElement {
  const el = h("div", "clock");
  const tick = () => { const d = new Date(); el.textContent = `${("0" + d.getHours()).slice(-2)}:${("0" + d.getMinutes()).slice(-2)}`; };
  tick();
  every(10_000, tick);
  return el;
}

const ICONS = {
  home: '<path d="M2.4 9.6 10 2.8l7.6 6.8M4.4 8.4v8.8h11.2V8.4"/>',
  player: '<circle cx="10" cy="10" r="8.5"/><path d="M8.4 6.4 14.4 10l-6 3.6z"/>',
  library: '<path d="M5.2 2h9.6v16L10 13.6 5.2 18z"/>',
  telegram: '<circle cx="10" cy="10" r="7.6"/><path d="M6.4 10.4 13.6 7.2"/>',
  settings: '<circle cx="10" cy="10" r="3.2"/><circle cx="10" cy="10" r="8.4"/>',
};
type IconName = keyof typeof ICONS;

/** The menu's line icons, drawn like LibraryScreen.kt's LineIcon. */
function lineIcon(name: IconName): HTMLElement {
  const span = h("span", "line-icon");
  span.innerHTML = `<svg viewBox="0 0 20 20" width="40" height="40" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round">${ICONS[name]}</svg>`;
  return span;
}

function settingsPanel(): HTMLElement {
  const value = (label: string, v: string) => h("div", "setting-value", undefined, [h("div", "setting-label", label), h("div", "setting-v", v)]);
  const customServer = store.serverUrl();
  const playbackPath = value("Playback path", "Relay through Cablegram");
  const playbackNote = h("div", "settings-text small", "This TV reaches your phone through the Cablegram relay, so it plays whether or not both are on the same Wi‑Fi.");
  if (customServer) {
    void api.server().then((server) => {
      if (server.features.relay) return;
      playbackPath.lastElementChild!.textContent = "Not available on this server";
      playbackNote.textContent = "This TV app reaches your phone only through the Cablegram relay, which your server doesn't have. The Android TV app plays your phone's videos over Wi‑Fi.";
    }).catch(() => undefined);
  }
  const connNodes: Node[] = [
    h("div", "settings-heading", "Connection"),
    value("This TV", deviceName()),
    value("Server", api.baseUrl()),
    value("Media source", "Your paired phone"),
    playbackPath,
    playbackNote,
  ];
  if (customServer) {
    connNodes.push(button("Return to Cablegram", () => {
      confirmUnpair(() => {
        store.setServerUrl(null);
        current = null;
        videos = [];
        profileEntries = [];
        void pair(false);
      }, "Return to Cablegram?", "This TV will disconnect from the custom server and return to the default Cablegram server.", "Return");
    }, "panel"));
  }
  connNodes.push(
    h("div", "settings-heading", "Telegram"),
    h("div", "settings-text small", import.meta.env.VITE_TG_DIRECT === "1"
      ? "Telegram playback and discovery on this TV."
      : "Telegram playback isn't available on this TV yet. Titles stored in Telegram play on the Android TV app."),
    button("Ask in Telegram before opening", async () => {
      try {
        const me = await api.me();
        const thisDev = me.devices.find((d) => d.kind === "tv");
        const disabled = thisDev?.profileLockDisabled === true;
        if (disabled) {
          await api.setDeviceProfileLock(true);
          settingsPanel();
          libraryScreen();
        } else if (current) {
          const sw = await api.requestProfileSwitch(current.profile.id, deviceName(), current.account.token);
          if (sw.status === "approved") {
            await api.setDeviceProfileLock(false, sw.requestId);
          } else {
            // Poll for bot approval before disabling
            for (let i = 0; i < 60; i++) {
              await new Promise((r) => setTimeout(r, 2000));
              const st = await api.profileSwitch(sw.requestId, current.account.token);
              if (st.status === "approved") {
                await api.setDeviceProfileLock(false, sw.requestId);
                break;
              }
              if (st.status === "denied" || st.status === "expired") break;
            }
          }
          libraryScreen();
        }
      } catch { /* ignore */ }
    }, "panel"),
    button("Delete account", () => void deleteAccountScreen(), "panel"),
    h("div", "settings-heading", "Help"),
    button("Diagnostics", () => diagnosticsScreen(), "panel"),
    h("div", "settings-heading", "Legal"),
    button("Licence and notices", () => legalScreen(), "panel"),
  );
  const actions = h("div", "settings-col settings-scroll", undefined, connNodes);
  followFocus(actions);
  return h("div", "settings", undefined, [
    h("div", "settings-col wide", undefined, [
      h("div", "settings-title", "About Cablegram"),
      h("div", "settings-tagline", "Your own videos, streamed from your phone to your TV"),
      h("div", "settings-text", "Cablegram plays videos you own or are allowed to watch. It provides no media of its own and never stores your videos on its servers."),
      h("div", "settings-text small", "Privacy policy: https://cablegram.app/privacy.html"),
      h("div", "settings-text small", "Source code: https://github.com/seep-labs/cablegram-apps (GPL-3.0)"),
      // Credits TheTVDB and TMDB ask for, in their own wording.
      h("div", "settings-text small", "Metadata provided by TheTVDB. Please consider adding missing information or subscribing. https://thetvdb.com"),
      h("div", "settings-text small", "This product uses the TMDB API but is not endorsed or certified by TMDB. https://www.themoviedb.org"),
    ]),
    actions,
  ]);
}

// ---- Licence and notices -----------------------------------------------------------------------------------------

/** The repository's NOTICE (legal/NOTICE in the build). The text has focus: Up and Down scroll it, Down at its end reaches Back, Back closes. */
/**
 * Delete the open account, confirmed in the Cablegram bot (accounts made with Telegram have no email for a code). This
 * TV's own Telegram session presses Start when it has one; the QR opens the bot on a phone otherwise. The bot then asks
 * Delete account / Cancel. Waits up to 5 minutes.
 */
async function deleteAccountScreen(back: () => void = () => libraryScreen()) {
  if (!current) return;
  const account = current.account;
  let run = true;
  const leave = () => { run = false; back(); };
  const status = h("div", "pairing-note", "");
  let del: Awaited<ReturnType<typeof api.deleteAccountTelegramStart>>;
  try {
    del = await api.deleteAccountTelegramStart();
  } catch {
    errorScreen("Can't delete this account here", "Check the TV's internet connection, or delete it in the Cablegram phone app or at cablegram.app.", [], back);
    return;
  }
  const link = `https://t.me/${del.botUsername}?start=${del.startParam}`;
  // Until this TV's own Telegram has pressed Start for the person, the QR code is the way in.
  const sub = h("div", "pairing-sub", "Scan this with your phone, then tap Delete account in Telegram. The account, its library, profiles and TV sign-ins are deleted. This can't be undone.");
  const captions = h("div", undefined, undefined, []);
  show([h("div", "pairing", undefined, [
    h("div", "pairing-text", undefined, [
      brandMark(),
      h("div", "screen-title", "Delete this account?"),
      sub,
      h("div", "row-buttons", undefined, [button("Cancel", leave, "raised", true)]),
      status,
    ]),
    h("div", "qr-card", undefined, [
      h("div", "qr-white", undefined, [qrCanvas(link, 576, 1)]),
      captions,
    ]),
  ])], leave);

  // This TV's Telegram session presses Start, so the question appears in the owner's Telegram right away.
  const tgSession = import.meta.env.VITE_TG_DIRECT === "1" ? savedSession(account.sessionId) : null;
  let cfg: { apiId: number; apiHash: string } | null = null;
  if (tgSession) {
    try {
      cfg = await api.telegramClientConfig();
      const tg = await telegramModule();
      if (tg) {
        await tg.sendBotStartWithSession(cfg, tgSession, del.botUsername, del.startParam);
        if (run) {
          sub.textContent = "Open Telegram and tap Delete account in the Cablegram bot. The account, its library, profiles and TV sign-ins are deleted. This can't be undone.";
          captions.appendChild(h("div", "qr-caption", "No message from the bot?"));
          captions.appendChild(h("div", "qr-caption-small", "Scan with your phone, then tap Delete account in Telegram"));
        }
      }
    } catch { /* the QR still works */ }
  }
  for (let i = 0; i < 150 && run; i++) {
    await new Promise((r) => setTimeout(r, 2000));
    if (!run) return;
    let st: string;
    try { st = (await api.deleteAccountTelegramStatus(del.id, del.pollToken)).status; } catch { continue; }
    if (st === "deleted") {
      new DiscoveryStore(account.sessionId, localStorage).clear();
      forgetAccount(account.sessionId, cfg ? Promise.resolve(cfg) : undefined);
      if (current?.account.sessionId === account.sessionId) current = null;
      void pair(false, "Your account was deleted.");
      return;
    }
    if (st === "cancelled") { status.textContent = "Cancelled in Telegram. Nothing was deleted."; return; }
    if (st === "expired") break;
  }
  if (run) status.textContent = "That didn't work or took too long. Nothing was deleted.";
}

function legalScreen(back: () => void = () => libraryScreen()) {
  const text = focusable("div", "legal-text", () => {}, [], "Loading…");
  text.setAttribute("data-autofocus", "");
  show([h("div", "legal-screen", undefined, [
    h("div", "legal-title", "Licence and notices"),
    text,
    button("Back", back, "panel"),
  ])], back);
  screenKeys = (key) => {
    if ((key !== "up" && key !== "down") || document.activeElement !== text) return false;
    const top = text.scrollTop;
    const next = nextScrollTop(top, key, text.clientHeight, text.scrollHeight);
    if (next === top) return false; // at an end: let focus move on to Back
    text.scrollTop = next;
    return true;
  };
  void loadNotice(readText).then((notice) => { text.textContent = notice; });
}

// ---- Diagnostics -------------------------------------------------------------------------------------------------

/** What this TV can do and how fast it is; also reachable at #diag. Results can be photographed or scanned as a QR code. */
function diagnosticsScreen(back: () => void = () => libraryScreen()) {
  const rowsEl = h("div", "diag-rows");
  const status = h("div", "diag-sub", "Running checks…");
  const preview = h("div", "diag-preview");
  const qrBox = h("div", "diag-qr");
  let run = 0;
  let clip: Uint8Array | null = null;
  let report = new diag.Report();
  const mark: Record<diag.Status, string> = { ok: "✓", fail: "✗", warn: "!", info: "·" };

  const draw = (rows: diag.Row[]) => {
    rowsEl.textContent = "";
    rows.forEach((r) => rowsEl.appendChild(h("div", "diag-row", undefined, [
      h("div", `diag-mark ${r.status}`, mark[r.status]), h("div", "diag-label", r.label), h("div", "diag-detail", r.detail),
    ])));
  };
  const finish = () => {
    qrBox.textContent = "";
    try { qrBox.appendChild(qrCanvas(diag.compactSummary(report.facts, report.rows), 300)); } catch { /* too long for a QR: the list on screen still says it all */ }
  };
  const getClip = async () => (clip ??= await diag.loadBytes("diag/clip.mkv"));

  const runAll = async () => {
    const id = ++run;
    const live = () => id === run;
    report = new diag.Report(draw);
    qrBox.textContent = "";
    status.textContent = "Running checks…";
    try {
      diag.checkEnvironment(report);
      diag.checkDecoders(report);
      await diag.checkSpeed(report);
      if (!live()) return;
      await diag.checkNetwork(report, api.baseUrl());
      if (!live()) return;
      const bytes = await getClip().catch((e: Error) => { report.add("clip", "Test clip", "fail", `could not load it (${e.message})`); return null; });
      if (bytes && live()) await diag.checkPlayback(report, bytes, preview);
    } catch (e) {
      report.add("error", "Diagnostics", "fail", (e as Error).message);
    }
    if (!live()) return;
    status.textContent = "Done. Photograph this screen or scan the code to send the results.";
    finish();
  };
  const measure = async () => {
    const id = ++run;
    status.textContent = "Measuring the video buffer (about a minute; the TV may flicker)…";
    try {
      await diag.measureBuffer(report, await getClip(), (mb) => { if (id === run) status.textContent = `Measuring the video buffer… ${Math.round(mb)} MB accepted so far`; });
    } catch (e) {
      report.add("buffer", "MSE buffer size", "fail", (e as Error).message);
    }
    if (id !== run) return;
    status.textContent = "Done. Photograph this screen or scan the code to send the results.";
    finish();
  };

  const again = button("Run again", () => void runAll(), "panel");
  const buffer = button("Measure buffer size", () => void measure(), "panel");
  const done = button("Back", back, "primary", true);
  show([h("div", "diag", undefined, [
    h("div", "diag-main", undefined, [h("div", "diag-title", "Diagnostics"), status, rowsEl]),
    h("div", "diag-side", undefined, [preview, qrBox, h("div", "stack", undefined, [again, buffer, done])]),
  ])], back);
  screenCleanup.push(() => { run = -1; });
  void runAll();
}

// ---- Playback ----------------------------------------------------------------------------------------------------

/**
 * The silent waiting clip, looping. Leaving the screen releases it fully (no src, reloaded empty), not just pauses it:
 * many TVs have one hardware video decoder, and the film's player needs it.
 */
function loadingClip(): { el: HTMLVideoElement; release: () => void } | null {
  if (!LOADING_CLIP_URL) return null;
  const el = document.createElement("video");
  el.className = "start-clip";
  el.muted = true;
  el.setAttribute("muted", "");
  el.loop = true;
  el.autoplay = true;
  el.setAttribute("playsinline", "");
  // Decoration only: a clip that can't load disappears and the card still shows.
  el.onerror = () => { el.style.display = "none"; };
  el.src = LOADING_CLIP_URL;
  return {
    el,
    release: () => {
      el.onerror = null;
      el.pause();
      el.removeAttribute("src");
      el.load();
    },
  };
}

async function startPlayback(v: Title) {
  const entry = current;
  if (!entry) return;
  // Chosen in the Telegram section: there is nothing to ask the control plane, and nothing to tell it.
  if (v.telegram) { playerScreen(v, entry.profile, "", undefined, 0, [], "engine", v.telegram); return; }
  const back = () => libraryScreen();
  let cancelled = false;
  const controller = new AbortController();
  const cancel = () => {
    cancelled = true;
    controller.abort();
    back();
  };
  const clip = loadingClip();
  show([h("div", "player-start", undefined, [h("div", "start-card", undefined, [
    ...(clip ? [clip.el] : []),
    h("div", "start-title", "Starting playback…"),
    h("div", "start-sub", displayTitle(v)),
  ])])], cancel);
  if (clip) screenCleanup.push(clip.release);
  let playback: Playback;
  try {
    playback = await api.resolvePlayback(v, entry.account.lanCapability, {
      signal: controller.signal,
      onAwaitingApproval: () => {
        if (cancelled) return;
        show([h("div", "center-screen pad", undefined, [h("div", "approval-panel", undefined, [
          brandMark(),
          h("div", "pin-eyebrow", "Waiting for approval"),
          h("div", "pin-name", displayTitle(v)),
          h("div", "approval-text", "This title is private. Open Cablegram or its notification on your phone and tap “Allow once”."),
          button("Cancel", cancel, "raised", true),
        ])])], cancel);
      },
    });
  } catch (e) {
    if (cancelled) return;
    const offline = e instanceof ApiError && e.status === 503;
    errorScreen(offline ? "Your phone isn't online" : "Couldn't start this video",
      offline ? "Open Cablegram on your phone, or check that it has a connection, then try again." : "Check the TV's connection and try again.",
      [button("Back to library", back), button("Try again", () => void startPlayback(v), "panel")], back);
    return;
  }
  if (cancelled) return;
  if (playback.status === "denied") {
    const reason = playback.failure_reason ?? playback.reason;
    if (reason === "telegram_not_connected") {
      errorScreen("Connect Telegram", playback.message ?? "Telegram isn't connected on this TV or your phone.",
        [button("Connect Telegram", () => askToConnectTelegram(v), "raised", true)], back);
      return;
    }
    const singleButtonTitles: Record<string, string> = {
      phone_lost_file: "Video unavailable",
      phone_replaced: "Video unavailable",
      phone_offline: "Phone offline",
      cloud_disconnected: "Storage disconnected",
      cloud_credentials_rejected: "Storage sign-in required",
      cloud_limited: "Storage download limit",
      unknown: "Can't play this video",
    };
    const retryReasons = new Set(["cloud_limited", "phone_offline", "unknown"]);
    if (reason && retryReasons.has(reason)) {
      const title = singleButtonTitles[reason] ?? "Can't play this video";
      errorScreen(title, playback.message ?? "This video can't play right now.",
        [button("Back to library", back), button("Try again", () => void startPlayback(v), "panel")], back);
      return;
    }
    if (reason && singleButtonTitles[reason]) {
      errorScreen(singleButtonTitles[reason], playback.message ?? "This video can't play right now.",
        [button("Back to library", back, "raised", true)], back);
      return;
    }
    errorScreen("Couldn't play this private title", playback.message ?? "Playback wasn't approved on the phone",
      [button("Back to library", back), button("Try again", () => void startPlayback(v), "panel")], back);
    return;
  }
  if (playback.status !== "ready" || (!playback.url && !playback.telegram)) {
    errorScreen("This video can't play here", playback.message ?? "This video can't play right now.",
      [button("Back to library", back), button("Try again", () => void startPlayback(v), "panel")], back);
    return;
  }
  if (playback.telegram && !savedSession(entry.account.sessionId)) { askToConnectTelegram(v); return; }
  // A missing subtitle never stops playback.
  const smart = await api.subtitles(v.id).catch(() => [] as SmartSubtitle[]);
  if (cancelled) return;
  clip?.release(); // before the film's <video> exists, so it gets the decoder
  playerScreen(v, entry.profile, playback.url ?? "", undefined, 0, smart, playback.engine ? "engine" : "plain", playback.telegram);
}

/** Telegram bytes over MTProto (VITE_TG_DIRECT=1 builds only); failures become typed source errors the player explains. */
async function telegramSource(ref: TelegramRef): Promise<ByteSource> {
  try {
    // Written out here (not via TG_DIRECT) so the bundler drops the whole Telegram chunk from builds without the flag.
    if (import.meta.env.VITE_TG_DIRECT === "1") {
      const [mod, config] = await Promise.all([import("./telegram"), api.telegramClientConfig()]);
      return await mod.openTelegramSource(ref, config, current ? savedSession(current.account.sessionId) : null);
    }
    throw new SourceError("telegram_error", "direct Telegram playback is not built in", undefined, "not_built");
  } catch (e) {
    if (e instanceof SourceError) throw e;
    if (e instanceof ApiError) throw new SourceError(e.status === 403 ? "telegram_auth" : "telegram_error", e.code, e.status, e.code);
    const reason = (e as { reason?: string }).reason;
    if (reason === "no_session") throw new SourceError("telegram_auth", reason, undefined, reason);
    if (reason === "no_video" || reason === "not_found" || reason === "protected") throw new SourceError("telegram_file", reason, undefined, reason);
    throw new SourceError("telegram_error", e instanceof Error ? e.message : "telegram failed", undefined, "connect_failed");
  }
}

// ---- Telegram sign-in on the TV ------------------------------------------------------------------------------------

/** The GramJS side, only in builds with VITE_TG_DIRECT=1 (written out so other builds drop the whole chunk). */
async function telegramModule() {
  if (import.meta.env.VITE_TG_DIRECT === "1") return import("./telegram");
  throw new Error("direct Telegram playback is not built in");
}

/** A card in the middle of the screen: what is happening, what to do, and a way out. */
function telegramCard(title: string, lines: string[], actions: Focusable[], big?: string, back: (() => void) | null = null) {
  if (actions[0]) actions[0].setAttribute("data-autofocus", "");
  show([h("div", "player-start", undefined, [h("div", "start-card tg-card", undefined, [
    h("div", "start-title", title),
    ...lines.map((l) => h("div", "start-sub", l)),
    ...(big ? [h("div", "tg-code ltr", big)] : []),
    h("div", "stack tg-actions", undefined, actions),
  ])])], back);
}

/** The first time a Telegram title is played on this TV: explain, and ask before signing in to anyone's Telegram. */
async function askToConnectTelegram(v: Title) {
  const back = () => libraryScreen();
  telegramCard("Connect Telegram to this TV?", ["Checking your account…"], [button("Back to library", back, "raised")], undefined, back);
  try {
    const link = await api.telegramLink();
    if (!link.linked) {
      errorScreen("Telegram isn't connected yet", "Open Cablegram on your phone, go to Import, connect your Telegram account, then try this video again.",
        [button("Back to library", back), button("Try again", () => void askToConnectTelegram(v), "panel")], back);
      return;
    }
    if (!link.direct) {
      errorScreen("Telegram isn't allowed on this TV", "This TV is a temporary TV, so Telegram videos play through your phone instead. The owner can allow Telegram on this TV in the phone app.",
        [button("Back to library", back)], back);
      return;
    }
  } catch {
    errorScreen("Can't reach Cablegram", "Check the TV's internet connection and try again.", [button("Back to library", back), button("Try again", () => void askToConnectTelegram(v), "panel")], back);
    return;
  }
  // The connection takes about 20 s on older TVs: start it while the viewer reads the card. A failure shows up, and is
  // retried, when they press Connect.
  void Promise.all([telegramModule(), api.telegramClientConfig()]).then(([mod, config]) => mod.prepareSignIn(config)).catch(() => undefined);
  telegramCard("Connect Telegram to this TV?", [
    "This video is stored in your Telegram. To play it, this TV signs in to your Telegram account, and your phone approves it.",
    "Your Telegram password never goes through Cablegram. You can end the TV's access any time from Telegram's Devices list or the Cablegram app.",
  ], [button("Connect with my phone", () => void connectTelegram(v)), button("Not now", back, "raised")], undefined, back);
}

const TG_TAB_TITLE = "Watch your Telegram on this TV";

/**
 * The Telegram tab while this TV isn't signed in to Telegram: why to sign in, then a Telegram QR code with the steps to
 * scan it. The same login link also goes to the phone, so Allow in the Cablegram phone app works as well.
 */
function telegramConnectTab(host: HTMLElement, accountId: string, backToMenu: () => void, reopen: () => void) {
  const here = () => host.isConnected;
  const panel = (lines: HTMLElement[], actions: Focusable[], qr?: HTMLElement) => {
    if (!here()) return;
    host.innerHTML = "";
    const text = h("div", "tg-prompt", undefined, [
      h("h2", undefined, TG_TAB_TITLE),
      ...lines,
      h("p", "tg-small", "Cablegram is an unofficial app, not made or endorsed by Telegram. It uses your own Telegram account."),
      h("div", "tg-actions", undefined, actions),
    ]);
    host.appendChild(qr ? h("div", "tg-connect", undefined, [text, h("div", "qr-card", undefined, [qr])]) : text);
    focusFirst(host);
  };
  const p = (line: string, cls?: string) => h("p", cls, line);
  const back = () => button("Back to library", backToMenu, "raised");
  panel([p("Checking your account…")], [back()]);
  void (async () => {
    let link: Awaited<ReturnType<typeof api.telegramLink>>;
    try {
      link = await api.telegramLink();
    } catch {
      panel([p("Can't reach Cablegram. Check the TV's internet connection and try again.")], [button("Try again", reopen), back()]);
      return;
    }
    if (!link.direct) {
      panel([p("This TV is a temporary TV, so Telegram videos play through your phone instead. The owner can allow Telegram on this TV in the phone app.")], [back()]);
      return;
    }
    if (!link.linked) {
      // tv-web can't connect Telegram for an account by itself: the phone does, and this TV goes on once it has.
      const steps = ["Open Cablegram on your phone.", "Go to Import → Telegram and connect your Telegram account.", "This TV continues by itself once Telegram is connected."];
      panel([p("Telegram isn't connected for this account yet. Connect it with the Cablegram app on your phone."),
        h("ol", "tg-steps", undefined, steps.map((t) => h("li", undefined, t)))], [back()]);
      while (here()) {
        await new Promise<void>((r) => setTimeout(r, 5_000));
        const again = await api.telegramLink().catch(() => null);
        if (again?.linked && here()) { void signIn(again.userId, "app"); return; }
      }
      return;
    }
    // The connection takes about 20 s on older TVs: start it while the viewer reads the intro.
    void Promise.all([telegramModule(), api.telegramClientConfig()]).then(([mod, config]) => mod.prepareSignIn(config)).catch(() => undefined);
    panel(
      [p("Sign this TV in to Telegram to browse the videos in your channels and groups here, and to play your Telegram titles without your phone."),
        p("Have Cablegram on your phone? Use it to let this TV in. Or scan a QR code with Telegram on your phone.")],
      [button("Use the Cablegram app", () => void signIn(link.userId, "app")), button("Scan a QR code in Telegram", () => void signIn(link.userId, "qr")), back()],
    );
  })();

  /** One sign-in for both ways: the login link goes to the phone for Allow and shows as a QR code; [how] picks the view. */
  async function signIn(expectedUserId: string | null, how: "app" | "qr") {
    let cancelled = false;
    const cancel = () => { cancelled = true; reopen(); };
    panel([p("Getting ready…"), p("This can take up to 30 seconds on older TVs.", "tg-small")], [button("Cancel", cancel, "raised")]);
    const qrHost = h("div", "qr-white");
    let shown = false;
    const showWaiting = () => {
      if (how === "app") {
        panel([p("Open Cablegram on your phone and tap Allow to let this TV use your Telegram. This takes a few seconds.", "tg-accent")],
          [button("Scan a QR code instead", () => { how = "qr"; showWaiting(); }), button("Cancel", cancel, "raised")]);
        return;
      }
      const steps = ["Open Telegram on your phone.", "Go to Settings → Devices → Link Desktop Device.", "Point your phone at this code."];
      panel([
        p("Your phone was asked to let this TV in: tap Allow in Cablegram. Or scan this code in Telegram instead.", "tg-accent"),
        h("ol", "tg-steps", undefined, steps.map((t) => h("li", undefined, t))),
        p("If your Telegram has a two-step password, Cablegram on your phone asks for it next.", "tg-small"),
        p("This TV gets its own session. End it any time in Telegram → Settings → Devices.", "tg-small"),
      ], [button("Cancel", cancel, "raised")], qrHost);
    };
    let requestId = "";
    // The phone's password card replaces the whole screen, tab included: from then on leaving the tab isn't cancelling.
    let askedPassword = false;
    try {
      const [mod, config] = await Promise.all([telegramModule(), api.telegramClientConfig()]);
      const session = await mod.loginWithPhone(config, {
        cancelled: () => cancelled || (!askedPassword && !here()),
        postLink: async (l) => {
          qrHost.innerHTML = "";
          qrHost.appendChild(qrCanvas(l, 576, 1));
          if (!shown) {
            shown = true;
            showWaiting();
          }
          // Without the phone the QR code still works: a failed post only means no Allow prompt.
          requestId = await api.postTelegramLogin(l).catch(() => requestId);
        },
        phoneState: async () => (requestId ? api.telegramLoginState(requestId) : { state: "pending" }),
        password: (hint, attempt) => { askedPassword = true; return passwordFromPhone(hint, attempt, () => cancelled, cancel); },
      });
      if (cancelled || (!askedPassword && !here())) {
        void mod.signOut(config, session).catch(() => undefined);
        return;
      }
      // Scanned with another Telegram account than the one this Cablegram account uses: not this account's session.
      const me = await mod.getSelfUserIdWithSession(config, session).catch(() => null);
      if (expectedUserId && me && me !== expectedUserId) {
        void mod.signOut(config, session).catch(() => undefined);
        fail("Signed in to a different Telegram account. Scan the code with the Telegram account this Cablegram account uses.");
        return;
      }
      saveSession(accountId, session);
      reopen();
    } catch (e) {
      if (cancelled || (!askedPassword && !here())) return;
      const reason = (e as { reason?: string }).reason;
      const msg = reason === "denied" ? "Your phone didn't allow it. Nothing was connected."
        : reason === "password" ? "Telegram needs your two-step password to finish. Try again and type it on your phone when it asks."
          : "Couldn't connect Telegram. Check the TV's internet connection and try again.";
      fail(msg);
    }
  }

  /** After the phone's password card the tab is gone: the message then gets a screen of its own. */
  function fail(message: string) {
    if (here()) panel([p(message, "tg-error")], [button("Try again", reopen), back()]);
    else errorScreen(TG_TAB_TITLE, message, [button("Try again", reopen), button("Back to library", backToMenu, "raised")], backToMenu);
  }
}

/** Posts the login link for the phone, waits for it to approve, and asks for the two-step password on the phone if needed. */
async function connectTelegram(v: Title) {
  const entry = current;
  if (!entry) return;
  const accountId = entry.account.sessionId;
  let cancelled = false;
  const back = () => { cancelled = true; libraryScreen(); };
  const cancel = () => button("Cancel", back, "raised");
  telegramCard("Connecting Telegram…", ["Getting ready"], [cancel()], undefined, back);
  const retry = [button("Back to library", () => libraryScreen()), button("Try again", () => void askToConnectTelegram(v), "panel")];
  let waitingShown = false;
  const slow = window.setTimeout(() => {
    if (!waitingShown && !cancelled) {
      telegramCard("Connecting Telegram…", ["Securing the connection to Telegram.", "This can take up to 30 seconds on older TVs."], [cancel()], undefined, back);
    }
  }, 2_500);
  try {
    const [mod, config] = await Promise.all([telegramModule(), api.telegramClientConfig()]);
    let requestId = "";
    const session = await mod.loginWithPhone(config, {
      cancelled: () => cancelled,
      postLink: async (link) => {
        requestId = await api.postTelegramLogin(link);
        if (!waitingShown && !cancelled) {
          waitingShown = true;
          telegramCard("Approve on your phone", [`Open Cablegram on your phone and tap Allow to let ${deviceName()} use your Telegram.`, "This takes a few seconds."], [cancel()], undefined, back);
        }
      },
      phoneState: async () => (requestId ? api.telegramLoginState(requestId) : { state: "pending" }),
      password: (hint, attempt) => passwordFromPhone(hint, attempt, () => cancelled, back),
    });
    if (cancelled) return;
    saveSession(accountId, session);
    void startPlayback(v);
  } catch (e) {
    if (cancelled) return;
    const code = e instanceof ApiError ? e.code : (e as { errorMessage?: string; code?: string }).errorMessage ?? (e as { code?: string }).code;
    const reason = (e as { reason?: string }).reason;
    if (e instanceof ApiError && e.code === "telegram_not_linked") {
      errorScreen("Telegram isn't connected yet", "Open Cablegram on your phone, go to Import, connect your Telegram account, then try again.", retry, () => libraryScreen());
    } else if (e instanceof ApiError && e.code === "telegram_not_allowed_on_temporary_tv") {
      errorScreen("Telegram isn't allowed on this TV", "The owner can allow it for this temporary TV in the phone app.", [retry[0]], () => libraryScreen());
    } else if (reason === "denied") {
      errorScreen("Your phone didn't allow it", "Nothing was connected. You can try again whenever you like.", retry, () => libraryScreen());
    } else if (reason === "password") {
      errorScreen("The password wasn't entered", "Telegram needs your two-step password to finish. Try again and type it on your phone when it asks.", retry, () => libraryScreen());
    } else {
      errorScreen("Couldn't connect Telegram", code ? `Telegram answered: ${code}.` : "Check the TV's internet connection and your phone, then try again.", retry, () => libraryScreen());
    }
  } finally {
    clearTimeout(slow);
  }
}

/** The Telegram two-step password, typed on the phone and sealed to a key made here; the control plane cannot read it. */
async function passwordFromPhone(hint: string | undefined, attempt: number, cancelled: () => boolean, back: () => void): Promise<string> {
  const keys = await newTvKeys();
  const id = await api.postTelegramPasswordRequest(keys.publicKey, hint);
  const code = await checkCode(keys.publicKey);
  telegramCard("Type your Telegram password on your phone", [
    attempt > 1 ? "That password wasn't right. Open Cablegram on your phone and try again." : "Your Telegram account has a two-step password. Open Cablegram on your phone and type it there.",
    ...(hint ? [`Hint: ${hint}`] : []),
    "Check that your phone shows this code:",
  ], [button("Cancel", back, "raised")], code, back);
  const end = Date.now() + 5 * 60_000;
  try {
    while (Date.now() < end && !cancelled()) {
      await new Promise<void>((r) => setTimeout(r, 2_000));
      const st = await api.telegramPasswordState(id);
      if (st.state === "delivered" && st.sealed) {
        const password = await openSealed(keys.privateKey, id, st.sealed);
        if (password) return password;
        throw new Error("the sealed password did not open");
      }
      if (st.state === "cancelled" || st.state === "expired") throw new Error(st.state);
    }
    throw new Error(cancelled() ? "cancelled" : "timeout");
  } catch (e) {
    await api.cancelTelegramPasswordRequest(id);
    throw e;
  }
}

/** The phone can end this TV's Telegram session; when it has, sign out here too and say so (contracts: logout-ack). */
async function telegramHousekeeping() {
  if (import.meta.env.VITE_TG_DIRECT !== "1" || !current) return;
  const accountId = current.account.sessionId;
  const session = savedSession(accountId);
  if (!session) return;
  try {
    const link = await api.telegramLink();
    if (!link.logoutRequired) return;
    const [mod, config] = await Promise.all([telegramModule(), api.telegramClientConfig()]);
    await mod.signOut(config, session);
    clearSession(accountId);
    await api.telegramLogoutAck();
  } catch { /* try again the next time the library opens */ }
}

/** How long Back waits for the last progress save before showing the library again. */
const EXIT_SAVE_WAIT_MS = 3_000;

/** How often a refused relay slot is retried before the player gives up (the browser's own extra range request often holds it briefly). */
const SLOT_RETRIES = 4;

/** A Telegram stream that was opened again and played this long may be opened again after another loss (as on Android TV). */
const REOPEN_RECOVERED_SECONDS = 15;

function playerScreen(t: Title, p: Profile, url: string, startAt?: number, attempt = 0, smart: SmartSubtitle[] = [], mode: "engine" | "plain" = "plain", telegram?: TelegramRef) {
  const video = document.createElement("video");
  video.autoplay = true;
  let engine: EngineHandle | null = null;
  let embeddedOn: string | null = null;
  const resumeAt = startAt ?? t.resumeSeconds;
  // The engine starts at the resume point itself; plain <video> seeks once its metadata is in.
  const engineStart = resumeAt && (!t.durationSeconds || resumeAt < t.durationSeconds - 10) ? resumeAt : 0;
  // The library is fetched again once the last progress save is in (or after 3 s): fetched alongside it, the catalog
  // could still hold the old resume point, and nothing refetches it while the live connection is up (#254).
  let exitSave: Promise<void> = Promise.resolve();
  // A video from the Telegram section goes back there; the catalog only catches up with changes made meanwhile.
  const back = () => {
    if (t.telegram) { libraryScreen(); void refreshQuietly(); return; }
    void settled(exitSave, EXIT_SAVE_WAIT_MS).then(() => loadLibrary());
  };
  const backLabel = t.telegram ? "Back to Telegram" : "Back to library";

  let hud: HudState = { ...initialHud };
  let started = false;
  let speed = 1;
  let aspect: Aspect = "Fit";
  let interaction = 0;

  // Top left while starting or interacting: the brand.
  const brandImg = document.createElement("img");
  brandImg.src = "img/cablegram_brand_mark.png";
  const topLeft = h("div", "player-brand", undefined, [brandImg]);
  const flash = h("div", "seek-flash");
  const starting = h("div", "start-card centered", undefined, [h("div", "start-title", "Starting playback…"), h("div", "start-sub", "Opening the video file")]);

  const tTitle = h("div", "hud-title", displayTitle(t));
  const tPaused = h("div", "hud-paused", "Paused");
  const btnRew = h("div", "tbtn ltr", "◀ 10s");
  const btnPlay = h("div", "tbtn");
  const btnFwd = h("div", "tbtn ltr", "10s ▶");
  const previewTime = h("div", "preview-time");
  const previewSpeed = h("div", "preview-speed");
  const preview = h("div", "preview", undefined, [h("div", "preview-label", "Preview"), previewTime, previewSpeed]);
  const barFill = h("i");
  const barKnob = h("b");
  const bar = h("div", "timeline", undefined, [h("div", "timeline-track", undefined, [barFill]), barKnob]);
  const time = h("div", "hud-time ltr");
  const btnTracks = h("div", "tbtn", "Audio / Subtitles");
  const btnSettings = h("div", "tbtn", "Player Settings");
  const controls = h("div", "hud", undefined, [
    h("div", "hud-head", undefined, [tTitle, tPaused]),
    h("div", "hud-transport ltr", undefined, [btnRew, btnPlay, btnFwd]),
    h("div", "hud-timeline ltr", undefined, [preview, bar, time]),
    h("div", "hud-transport", undefined, [btnTracks, btnSettings]),
  ]);
  const menu = h("div", "player-menu");
  // Cablegram subtitles are drawn here; ids "smart:<id>" in the menu, native text tracks keep their index.
  const subLine = h("div", "subtitle-line");
  const subtitleBox = h("div", "subtitles", undefined, [subLine]);
  let smartTracks = smart.slice();
  let parsed: Record<string, Cue[]> = {};
  smartTracks.forEach((s) => { parsed[s.id] = parseVtt(s.content); });
  let smartOn: string | null = startWithSmart(smartTracks[0], savedChoice(t.id)) ? smartTracks[0].id : null;
  let shownText = "";
  // Timing fixes for the tracks inside the file (ms, by track key), saved from the phone's Subtitles screen.
  let embeddedTimings: Record<string, number> = {};
  // A text track the browser found in the file is drawn by the app too (its index), so the look and timing apply to it.
  let nativeOn: string | null = null;
  let nativeCues: Cue[] = [];
  let nativeCueCount = -1;
  const nativeTrackCues = (): Cue[] => {
    const tr = nativeOn != null ? video.textTracks[Number(nativeOn)] : undefined;
    if (!tr) return [];
    // The browser adds cues as it reads the file; convert again only when the list grew.
    const count = tr.cues ? tr.cues.length : 0;
    if (count !== nativeCueCount) { nativeCueCount = count; nativeCues = textTrackCues(tr as unknown as Parameters<typeof textTrackCues>[0]); }
    return nativeCues;
  };
  /** The tracks inside the file in file order: the engine's, or the browser's own text tracks. */
  const embeddedList = (): Array<{ id: string; language: string | null; label: string }> => {
    const out: Array<{ id: string; language: string | null; label: string }> = [];
    if (engine) {
      const langs = engine.subtitleLanguages();
      engine.subtitleTracks().forEach((tr, i) => out.push({ id: tr.id ?? "", language: langs[i] ?? null, label: tr.label }));
    }
    for (let i = 0; i < video.textTracks.length; i++) {
      const tr = video.textTracks[i];
      if (tr.kind === "subtitles" || tr.kind === "captions") out.push({ id: String(i), language: tr.language || null, label: tr.label || tr.language || `Subtitle ${i + 1}` });
    }
    return out;
  };
  const embeddedKey = (id: string | null): string | null => {
    if (!id) return null;
    const list = embeddedList();
    const i = list.findIndex((x) => x.id === id);
    return i < 0 ? null : subtitleTrackKeys(list.map((x) => x.language))[i];
  };
  const embeddedOffsetMs = (): number => { const key = embeddedKey(embeddedOn ?? nativeOn); return key ? embeddedTimings[key] ?? 0 : 0; };
  const drawSubtitle = () => {
    // A positive fix shows the subtitle later.
    const shifted = video.currentTime - embeddedOffsetMs() / 1000;
    const text = smartOn && parsed[smartOn] ? cueText(parsed[smartOn], video.currentTime)
      : embeddedOn && engine ? cueText(engine.cues(embeddedOn), shifted)
      : nativeOn ? cueText(nativeTrackCues(), shifted) : "";
    if (text === shownText) return;
    shownText = text;
    subLine.textContent = "";
    text.split("\n").forEach((line, i) => { if (i) subLine.appendChild(document.createElement("br")); subLine.appendChild(document.createTextNode(line)); });
    subtitleBox.style.display = text ? "" : "none";
  };
  subtitleBox.style.display = "none";
  // The profile's subtitle look. Changed here it is saved for the phone and the other TVs; changed there it arrives with
  // the "profiles" live hint. A hint answering this TV's own recent change is ignored, so stepping never jumps back.
  let subtitleStyle = p.subtitleStyle;
  let styleEditedAt = 0;
  let styleSaveTimer = 0;
  applySubtitleStyle(subLine, subtitleStyle);
  const setSubtitleStyle = (style: SubtitleStyle) => {
    subtitleStyle = style;
    applySubtitleStyle(subLine, style);
    p.subtitleStyle = style;
    if (current && current.profile.id === p.id) current.profile.subtitleStyle = style;
  };
  const editSubtitleStyle = (style: SubtitleStyle) => {
    setSubtitleStyle(style);
    styleEditedAt = Date.now();
    clearTimeout(styleSaveTimer);
    styleSaveTimer = window.setTimeout(() => { styleSaveTimer = 0; void api.saveSubtitleStyle(p.id, subtitleStyle).catch(() => {}); }, 700);
  };
  restyleSubtitles = (style) => { if (Date.now() - styleEditedAt > 4_000) setSubtitleStyle(style); };
  // After a seek a slow source can take a minute: say so until the picture moves again, instead of a frozen frame.
  const seekingCard = h("div", "start-card centered", undefined, [h("div", "start-title", "Getting the picture ready…")]);
  seekingCard.style.display = "none";
  const wrap = h("div", "player", undefined, [video, subtitleBox, topLeft, flash, controls, menu, starting, seekingCard]);
  show([wrap], null);
  // After show(): it clears the timers of the screen it replaces.
  every(200, drawSubtitle);
  // The phone's Subtitles screen follows what is on screen here (the reporter sends only a change).
  const reportSubtitle = () => {
    if (exited) return;
    let current: ReportedSubtitle = { kind: "off" };
    if (smartOn) {
      const s = smartTracks.find((x) => x.id === smartOn);
      current = { kind: "cablegram", id: `smart:${smartOn}`, ...(s ? { label: s.label.slice(0, 120) } : {}), text: true };
    } else {
      const id = embeddedOn ?? nativeOn;
      const list = embeddedList();
      const i = id ? list.findIndex((x) => x.id === id) : -1;
      if (i >= 0) {
        const key = subtitleTrackKeys(list.map((x) => x.language))[i];
        const lang = subtitleLanguage(list[i].language);
        current = { kind: "embedded", id: list[i].id.slice(0, 100), key, ...(lang !== "und" ? { language: lang } : {}), label: list[i].label.slice(0, 120), text: true, delay_ms: embeddedTimings[key] ?? 0 };
      }
    }
    playbackReporter.subtitle(current);
  };
  every(1_000, reportSubtitle);
  // Keeps the server's report fresh while the title is open, paused included (#249).
  every(PLAYBACK_REFRESH_MS, () => { if (!document.hidden) playbackReporter.refresh(); });
  const originId = t.sources.find((s) => s.originIdentity)?.originIdentity ?? null;
  const currentVolume = () => (video.muted ? undefined : Math.round(Math.max(0, Math.min(1, video.volume)) * 100));
  const onPageHide = () => playbackReporter.stopped();
  window.addEventListener("pagehide", onPageHide);
  const refreshSubtitles = async () => {
    if (t.telegram) return;
    const fetched = await api.subtitlePlayback(t.id).catch(() => null);
    if (!fetched || exited || !document.body.contains(wrap)) return;
    if (JSON.stringify(fetched.embeddedTimings) !== JSON.stringify(embeddedTimings)) {
      embeddedTimings = fetched.embeddedTimings;
      shownText = "\u0000";
      drawSubtitle();
      reportSubtitle();
    }
    const next = fetched.tracks;
    const same = next.length === smartTracks.length && next.every((s, i) => s.id === smartTracks[i].id && s.content === smartTracks[i].content && s.label === smartTracks[i].label);
    if (same) return;
    smartTracks = next;
    parsed = {};
    smartTracks.forEach((s) => { parsed[s.id] = parseVtt(s.content); });
    if (smartTracks[0]) {
      smartOn = smartTracks[0].id;
      embeddedOn = null;
      nativeOn = null;
      for (let i = 0; i < video.textTracks.length; i++) video.textTracks[i].mode = "disabled";
      saveChoice(t.id, { off: false, smartId: smartTracks[0].id });
    } else if (smartOn) {
      smartOn = null;
    }
    shownText = "\u0000";
    drawSubtitle();
    render();
  };
  const onSubtitleHint = () => { void refreshSubtitles(); };
  reloadSubtitles = onSubtitleHint;
  // The saved timing fixes for tracks inside the file (the saved Cablegram subtitle came with the playback).
  onSubtitleHint();

  // Where a stream that is being opened again will go on (seconds): the element says 0 until then.
  let reopeningAt: number | null = null;
  const position = () => reopeningAt ?? video.currentTime;
  const positionMs = () => (isFinite(position()) ? position() * 1000 : 0);
  const durationMs = () => (isFinite(video.duration) ? video.duration * 1000 : (t.durationSeconds ?? 0) * 1000);

  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const v = video as any;
  const audioTracks = (): HudTrack[] => {
    if (engine) return engine.audioTracks();
    const list = v.audioTracks;
    if (!list || !list.length) return [];
    const out: HudTrack[] = [];
    for (let i = 0; i < list.length; i++) out.push({ id: String(i), label: list[i].label || list[i].language || `Track ${i + 1}` });
    return out;
  };
  const selectedAudio = (): string | null => {
    if (engine) return engine.selectedAudio();
    const list = v.audioTracks;
    if (!list) return null;
    for (let i = 0; i < list.length; i++) if (list[i].enabled) return String(i);
    return null;
  };
  const subtitleTracks = (): HudTrack[] => {
    const out: HudTrack[] = smartTracks.map((s) => ({ id: `smart:${s.id}`, label: s.label }));
    if (engine) out.push(...engine.subtitleTracks());
    for (let i = 0; i < video.textTracks.length; i++) {
      const tr = video.textTracks[i];
      if (tr.kind === "subtitles" || tr.kind === "captions") out.push({ id: String(i), label: tr.label || tr.language || `Subtitle ${i + 1}` });
    }
    return out;
  };
  const selectedSubtitle = (): string | null => {
    if (smartOn) return `smart:${smartOn}`;
    if (embeddedOn) return embeddedOn;
    if (nativeOn) return nativeOn;
    for (let i = 0; i < video.textTracks.length; i++) if (video.textTracks[i].mode === "showing") return String(i);
    return null;
  };
  const ctx = (): HudContext => ({
    isPlaying: !video.paused, positionMs: positionMs(), durationMs: durationMs(),
    audioTracks: audioTracks(), subtitleTracks: subtitleTracks(), selectedAudioId: selectedAudio(), selectedSubtitleId: selectedSubtitle(),
    speed, aspect,
  });

  const applyAspect = () => {
    const fit: Record<Aspect, string> = { Fit: "contain", Fill: "fill", Crop: "cover", "16:9": "fill", "4:3": "contain", Zoom: "cover" };
    video.style.objectFit = fit[aspect];
    video.style.transform = aspect === "Zoom" ? "scale(1.33)" : aspect === "4:3" ? "scaleX(0.75)" : "";
  };

  const render = () => {
    const c = ctx();
    const interacting = !started || hud.controlsVisible || hud.seekFlashDeltaMs != null;
    topLeft.style.opacity = interacting ? "1" : "0";
    flash.style.opacity = hud.seekFlashDeltaMs != null && !hud.controlsVisible ? "1" : "0";
    if (hud.seekFlashDeltaMs != null) {
      const s = Math.round(Math.abs(hud.seekFlashDeltaMs) / 1000);
      flash.textContent = hud.seekFlashDeltaMs < 0 ? `↶  ${s} sec` : `${s} sec  ↷`;
    }
    controls.style.opacity = hud.controlsVisible ? "1" : "0";
    controls.style.pointerEvents = hud.controlsVisible ? "" : "none";
    subtitleBox.className = hud.controlsVisible ? "subtitles above-hud" : "subtitles";
    tPaused.style.display = c.isPlaying ? "none" : "";
    btnPlay.textContent = c.isPlaying ? "❚❚" : "▶";
    const focus = (el: HTMLElement, on: boolean) => { el.className = el.className.replace(/ focused/g, "") + (on ? " focused" : ""); };
    const open = menuOpen(hud);
    focus(btnRew, hud.focus === "rewind" && !open);
    focus(btnPlay, hud.focus === "playPause" && !open);
    focus(btnFwd, hud.focus === "fastForward" && !open);
    focus(btnTracks, hud.focus === "audioSubtitles" && !open);
    focus(btnSettings, hud.focus === "playerSettings" && !open);
    focus(bar, hud.focus === "timeline" && !open);
    const shown = hud.previewPositionMs ?? c.positionMs;
    const frac = c.durationMs > 0 ? Math.max(0, Math.min(1, shown / c.durationMs)) : 0;
    barFill.style.width = `${frac * 100}%`;
    barKnob.style.left = `${frac * 100}%`;
    time.textContent = `${formatTime(shown)} / ${c.durationMs > 0 ? formatTime(c.durationMs) : "--:--"}`;
    preview.style.display = timelineActive(hud) ? "" : "none";
    previewTime.textContent = formatTime(shown);
    previewSpeed.textContent = hud.holdMultiplier > 1 ? `${shown < c.positionMs ? "◀◀" : "▶▶"}  ${hud.holdMultiplier}x` : "";
    renderMenu(c);
  };

  let pointerHoveringTimeline = false;

  const renderMenu = (c: HudContext) => {
    menu.textContent = "";
    menu.style.display = menuOpen(hud) ? "" : "none";
    if (hud.overlay === "audioSubtitles") {
      const block = (title: string, section: "audio" | "subtitles", selected: string | null) => {
        const items = menuOptions(section, c).map((o, i) => {
          const focused = hud.menuSection === section && hud.menuIndex === i;
          const opt = h("div", `menu-option${focused ? " focused" : ""}${o.id === selected ? " selected" : ""}${o.disabled ? " disabled" : ""}`, `${o.id === selected ? "●  " : "    "}${o.id == null ? "Off" : o.label}`);
          opt.addEventListener("mouseenter", () => {
            if (hud.menuSection !== section || hud.menuIndex !== i) {
              hud = { ...hud, menuSection: section, menuIndex: i };
              render();
            }
          });
          opt.addEventListener("click", (e) => {
            e.stopPropagation();
            if (o.disabled) return;
            apply(section === "audio" ? (o.id != null ? [{ type: "audio", id: o.id }] : []) : [{ type: "subtitle", id: o.id }]);
            hud = { ...hud, overlay: "closed", focus: "audioSubtitles" };
            render(); arm();
          });
          return opt;
        });
        return h("div", "menu-block", undefined, [h("div", "menu-heading", title)].concat(items));
      };
      const panel = h("div", "menu-panel", undefined, [
        h("div", "menu-title", "Audio & Subtitles"),
        block("Audio", "audio", c.selectedAudioId),
        block("Subtitles", "subtitles", c.selectedSubtitleId),
      ]);
      panel.addEventListener("click", (e) => e.stopPropagation());
      menu.appendChild(panel);
    } else if (hud.overlay === "playerSettings") {
      const row = (rowKey: SettingsRow, title: string, value: string, focused: boolean, onCycle: () => void) => {
        const el = h("div", `setting-row${focused ? " focused" : ""}`, undefined, [h("span", undefined, title), h("b", undefined, focused ? `◀  ${value}  ▶` : value)]);
        el.addEventListener("mouseenter", () => {
          if (hud.settingsRow !== rowKey) {
            hud = { ...hud, settingsRow: rowKey };
            render();
          }
        });
        el.addEventListener("click", (e) => {
          e.stopPropagation();
          hud = { ...hud, settingsRow: rowKey };
          onCycle();
          render(); arm();
        });
        return el;
      };
      const panel = h("div", "menu-panel player-settings", undefined, [
        h("div", "menu-title", "Player Settings"),
        h("div", "menu-sub", "Left / Right or Click to adjust"),
        row("speed", "Playback Speed", formatSpeed(speed), hud.settingsRow === "speed", () => {
          const idx = SPEEDS.indexOf(speed);
          apply([{ type: "speed", rate: SPEEDS[(idx + 1) % SPEEDS.length] }]);
        }),
        row("aspect", "Aspect Ratio", aspect, hud.settingsRow === "aspect", () => {
          const idx = ASPECTS.indexOf(aspect);
          apply([{ type: "aspect", mode: ASPECTS[(idx + 1) % ASPECTS.length] }]);
        }),
        h("div", "menu-heading", "Subtitle look"),
      ].concat(([["subSize", "Size"], ["subColor", "Color"], ["subBackground", "Background"], ["subEdge", "Edge"], ["subBold", "Bold"]] as [SettingsRow, string][])
        .map(([key, title]) => {
          const field = SUBTITLE_STYLE_ROWS[key]!;
          return row(key, title, subtitleStyleValue(subtitleStyle, field), hud.settingsRow === key, () => apply([{ type: "subtitleStyle", field, delta: 1 }]));
        })));
      panel.addEventListener("click", (e) => e.stopPropagation());
      menu.appendChild(panel);
    }
  };

  // Auto-hide, the seek flash, and the timeline letting go: re-armed on every interaction like Android's effects.
  let hideTimer = 0, flashTimer = 0, scrubTimer = 0;
  const arm = () => {
    clearTimeout(hideTimer); clearTimeout(flashTimer); clearTimeout(scrubTimer);
    if (hud.seekFlashDeltaMs != null && !hud.controlsVisible) {
      flashTimer = window.setTimeout(() => { hud = { ...hud, seekFlashDeltaMs: null }; render(); }, SEEK_FLASH_MS);
    }
    if (hud.controlsVisible && !video.paused && !menuOpen(hud) && hud.focus !== "timeline") {
      hideTimer = window.setTimeout(() => { hud = { ...hud, controlsVisible: false, previewPositionMs: null, holdMultiplier: 1 }; render(); }, AUTO_HIDE_MS);
    }
    if (timelineActive(hud) && !pointerHoveringTimeline) {
      const preview0 = hud.previewPositionMs;
      const skimming = preview0 != null && Math.abs(preview0 - positionMs()) > 500;
      scrubTimer = window.setTimeout(() => {
        if (preview0 != null && skimming) video.currentTime = preview0 / 1000;
        hud = { ...hud, focus: "playPause", previewPositionMs: null, holdMultiplier: 1 };
        render(); arm();
      }, skimming ? SCRUB_COMMIT_MS : AUTO_HIDE_MS);
    }
  };
  screenCleanup.push(() => {
    clearTimeout(hideTimer); clearTimeout(flashTimer); clearTimeout(scrubTimer);
    window.removeEventListener("pagehide", onPageHide);
    if (reloadSubtitles === onSubtitleHint) reloadSubtitles = null;
    restyleSubtitles = null;
    // Leaving straight after a change still saves it.
    if (styleSaveTimer) { clearTimeout(styleSaveTimer); void api.saveSubtitleStyle(p.id, subtitleStyle).catch(() => {}); }
    playbackReporter.stopped();
  });

  let lastSave = 0;
  // Nothing is saved before the picture is there: opening a title and going straight back would move its resume point to 0.
  const save = (state: "playing" | "paused" | "stopped" | "completed", at = position()): Promise<void> =>
    t.telegram || !started ? Promise.resolve() : api.saveProgress(p.id, t.id, at, isFinite(video.duration) ? video.duration : t.durationSeconds, state).catch(() => {});
  let exited = false;
  const stop = (then: () => void = back) => {
    if (exited) return;
    exited = true;
    playbackReporter.stopped();
    // One last word: a "stopped" after "completed" would leave a finished episode unfinished, and the show with it.
    exitSave = save(video.ended ? "completed" : "stopped");
    if (engine) engine.destroy();
    else {
      video.removeAttribute("src");
      video.load();
    }
    then();
  };

  // A stream that is opened again interrupts play(); its own "playing" event says when the picture is back.
  const play = () => { void video.play().catch(() => undefined); };
  const apply = (effects: HudEffect[]) => {
    effects.forEach((e) => {
      if (reopeningAt !== null && (e.type === "seekBy" || e.type === "seekTo")) return; // nothing to seek in yet
      switch (e.type) {
        case "exit": stop(); break;
        case "play": play(); break;
        case "pause": video.pause(); break;
        case "seekBy": video.currentTime = Math.max(0, video.currentTime + e.deltaMs / 1000); break;
        case "seekTo": video.currentTime = e.positionMs / 1000; break;
        case "speed": speed = e.rate; video.playbackRate = e.rate; break;
        case "aspect": aspect = e.mode; applyAspect(); break;
        case "subtitleStyle": editSubtitleStyle(cycleSubtitleStyle(subtitleStyle, e.field, e.delta)); break;
        case "audio": {
          if (engine) { if (e.id) engine.selectAudio(e.id); break; }
          const list = v.audioTracks;
          if (list) for (let i = 0; i < list.length; i++) list[i].enabled = String(i) === e.id;
          break;
        }
        case "subtitle": {
          const id = e.id;
          smartOn = id && id.indexOf("smart:") === 0 ? id.slice(6) : null;
          embeddedOn = id && id.indexOf(EMBEDDED) === 0 ? id : null;
          // The browser's own track is read ("hidden") and drawn by the app, in the profile's look and with its timing fix.
          nativeOn = id && !smartOn && !embeddedOn ? id : null;
          nativeCueCount = -1;
          for (let i = 0; i < video.textTracks.length; i++) video.textTracks[i].mode = String(i) === id ? "hidden" : "disabled";
          // Remembered per video, and for which Cablegram subtitle, so a newly added one still shows next time.
          if (smartTracks[0]) saveChoice(t.id, { off: !smartOn, smartId: smartTracks[0].id });
          drawSubtitle();
          break;
        }
      }
    });
  };

  video.addEventListener("loadedmetadata", () => {
    if (engine) return;
    const resume = startAt ?? t.resumeSeconds;
    if (resume && resume < video.duration - 10) video.currentTime = resume;
  });
  video.addEventListener("seeking", () => { if (started) seekingCard.style.display = ""; });
  video.addEventListener("seeked", () => { if (video.paused) reopeningAt = null; if (video.paused || video.readyState >= 3) seekingCard.style.display = "none"; });
  video.addEventListener("playing", () => {
    seekingCard.style.display = "none";
    reopeningAt = null;
    if (!started) { started = true; starting.style.display = "none"; }
    if (!t.telegram) playbackReporter.playing(t.id, originId, positionMs(), currentVolume());
    render(); arm();
  });
  video.addEventListener("pause", () => {
    if (!video.seeking) seekingCard.style.display = "none";
    if (!t.telegram && !exited && !video.ended) playbackReporter.paused(t.id, originId, positionMs(), currentVolume());
    // At the end "ended" follows, and saves the title as completed.
    if (!exited && !video.ended && reopeningAt === null) void save("paused");
    render(); arm();
  });
  video.addEventListener("timeupdate", () => {
    if (hud.controlsVisible) render();
    if (exited || !started || reopeningAt !== null) return; // the element is being emptied or filled: its time means nothing
    if (!t.telegram && !exited && started && !video.paused) playbackReporter.playing(t.id, originId, positionMs(), currentVolume());
    if (Date.now() - lastSave > 15_000) { lastSave = Date.now(); void save(video.paused ? "paused" : "playing"); }
  });
  video.addEventListener("ended", () => stop());
  video.addEventListener("error", () => {
    if (exited || engine) return; // the engine reports media errors itself
    const at = started ? position() : startAt;
    // Release our own relay stream before asking why: the relay counts open requests.
    exited = true;
    playbackReporter.stopped();
    video.removeAttribute("src");
    video.load();
    starting.style.display = "";
    screenKeys = (k) => { if (k === "back" || k === "stop") libraryScreen(); return true; };
    void (async () => {
      const failure = await preflight(url);
      if (!document.body.contains(wrap)) return;
      if (failure && failure.error === "relay_streams_exceeded" && attempt < SLOT_RETRIES) {
        window.setTimeout(() => { if (document.body.contains(wrap)) playerScreen(t, p, url, at, attempt + 1, smart); }, 2_000 * (attempt + 1));
        return;
      }
      exitSave = save("stopped", at);
      const message = failure ? relayMessage(failure.status, failure.error, isPhoneTelegramUrl(url))
        : "This TV can't play this video's format. It plays on the Android TV app.";
      errorScreen("Couldn't play this video", message,
        [button("Back to library", back), button("Try again", () => void startPlayback(resumedAt(at)), "panel")], back);
    })();
  });

  // "Try again" goes on where the film stopped, not where it was when the library was fetched.
  const resumedAt = (at?: number): Title => (started && at ? { ...t, resumeSeconds: Math.floor(at) } : t);
  // Seconds played since the Telegram stream was opened again: only then may another loss open it once more.
  let playedSinceReopen = REOPEN_RECOVERED_SECONDS;
  if (telegram) every(1_000, () => { if (reopeningAt === null && !video.paused && video.readyState >= 3) playedSinceReopen++; });
  /** The same film from the same place on a new stream; the picture, the sound track and the subtitle stay as chosen. */
  const reopen = () => {
    const at = position();
    const audio = selectedAudio();
    video.autoplay = !video.paused;
    reopeningAt = at;
    playedSinceReopen = 0;
    console.info(`[tg] opening the stream again at ${Math.round(at)} s`);
    engine?.destroy();
    seekingCard.style.display = "";
    startEngine(at);
    const opened = engine;
    opened?.player.ready.then(() => {
      if (engine !== opened) return;
      video.playbackRate = speed;
      if (audio && opened && audio !== opened.selectedAudio()) opened.selectAudio(audio);
    }).catch(() => undefined);
  };
  const startEngine = (from: number) => {
    engine = openEngine(video, telegram ? lazySource(() => telegramSource(telegram)) : url, from, {
      onError: (e) => {
        if (exited) return;
        if (telegram && started && worthReopening(e) && playedSinceReopen >= REOPEN_RECOVERED_SECONDS) { reopen(); return; }
        exited = true;
        playbackReporter.stopped();
        const at = started ? position() : startAt;
        engine?.destroy();
        engine = null;
        const message = engineFailureMessage(e, !telegram && isPhoneTelegramUrl(url));
        if (message === null && url) {
          // A format the engine can't handle: the TV's own player may still manage it.
          playerScreen(t, p, url, at, 0, smart, "plain");
          return;
        }
        exitSave = save("stopped", at);
        // Telegram ended this TV's session (or it never worked): signing in again fixes it, trying again does not.
        const reconnect = telegram && e.kind === "telegram_auth" && e.code !== "telegram_direct_not_allowed";
        errorScreen("Couldn't play this video", message ?? "This TV can't play this video's format. It plays on the Android TV app.",
          [button(backLabel, back),
            reconnect ? button("Connect Telegram again", () => { clearSession(current?.account.sessionId ?? ""); askToConnectTelegram(t); }, "panel")
              : button("Try again", () => void startPlayback(resumedAt(at)), "panel")], back);
      },
    });
  };
  if (mode === "engine") {
    startEngine(engineStart);
    // For inspection from a debugger on the TV (tracks, codecs); not used by the app.
    (window as unknown as { __player?: unknown }).__player = engine!.player;
    engine!.player.ready.then(() => {
      const say = silentVideoNotice(engine?.audioTracks().filter((t) => !t.disabled).length ?? 0, engine?.player.unplayableAudio.map((t) => t.codec) ?? []);
      if (say) notice(say, 9_000);
    }).catch(() => undefined);
  } else video.src = url;

  // LG Magic Remote / mouse pointer handlers for HUD, transport buttons, timeline, and overlay menus.
  const pointerTimeMs = (e: MouseEvent): number => {
    const rect = bar.getBoundingClientRect();
    const dur = durationMs();
    if (rect.width <= 0 || dur <= 0) return positionMs();
    const ratio = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
    return Math.round(ratio * dur);
  };
  let lastMoveWakeAt = 0;
  wrap.addEventListener("mousemove", () => {
    if (exited) return;
    const now = Date.now();
    if (!hud.controlsVisible) {
      lastMoveWakeAt = now;
      hud = { ...hud, controlsVisible: true, seekFlashDeltaMs: null };
      render(); arm();
    } else if (now - lastMoveWakeAt > 350 && !pointerHoveringTimeline) {
      lastMoveWakeAt = now;
      arm();
    }
  });
  wrap.addEventListener("click", () => {
    if (exited || Date.now() - lastKeySelectAt < 250) return;
    if (menuOpen(hud)) {
      hud = { ...hud, overlay: "closed" };
      render(); arm();
      return;
    }
    if (!hud.controlsVisible) {
      hud = { ...hud, controlsVisible: true, focus: "playPause", seekFlashDeltaMs: null };
    } else {
      apply([{ type: ctx().isPlaying ? "pause" : "play" }]);
    }
    render(); arm();
  });
  controls.addEventListener("click", (e) => e.stopPropagation());
  menu.addEventListener("click", (e) => {
    e.stopPropagation();
    if (menuOpen(hud)) {
      hud = { ...hud, overlay: "closed" };
      render(); arm();
    }
  });
  btnRew.addEventListener("mouseenter", () => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "rewind", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  btnRew.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "rewind", previewPositionMs: null, seekFlashDeltaMs: null };
    apply([{ type: "seekBy", deltaMs: -SEEK_STEP_MS }]);
    render(); arm();
  });
  btnPlay.addEventListener("mouseenter", () => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "playPause", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  btnPlay.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "playPause", previewPositionMs: null, seekFlashDeltaMs: null };
    apply([{ type: ctx().isPlaying ? "pause" : "play" }]);
    render(); arm();
  });
  btnFwd.addEventListener("mouseenter", () => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "fastForward", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  btnFwd.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "fastForward", previewPositionMs: null, seekFlashDeltaMs: null };
    apply([{ type: "seekBy", deltaMs: SEEK_STEP_MS }]);
    render(); arm();
  });
  btnTracks.addEventListener("mouseenter", () => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "audioSubtitles", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  btnTracks.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    const [next, effects] = reduceHud({ ...hud, controlsVisible: true, overlay: "closed", focus: "audioSubtitles" }, "ok", 0, ctx());
    hud = next;
    apply(effects);
    render(); arm();
  });
  btnSettings.addEventListener("mouseenter", () => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, controlsVisible: true, focus: "playerSettings", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  btnSettings.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    const [next, effects] = reduceHud({ ...hud, controlsVisible: true, overlay: "closed", focus: "playerSettings" }, "ok", 0, ctx());
    hud = next;
    apply(effects);
    render(); arm();
  });
  bar.addEventListener("mousemove", (e) => {
    if (menuOpen(hud)) return;
    pointerHoveringTimeline = true;
    hud = { ...hud, controlsVisible: true, focus: "timeline", previewPositionMs: pointerTimeMs(e), skimmed: false, holdMultiplier: 1, seekFlashDeltaMs: null };
    render(); arm();
  });
  bar.addEventListener("mouseleave", () => {
    if (!pointerHoveringTimeline) return;
    pointerHoveringTimeline = false;
    hud = { ...hud, focus: "playPause", previewPositionMs: null, holdMultiplier: 1 };
    render(); arm();
  });
  bar.addEventListener("click", (e) => {
    e.stopPropagation();
    if (Date.now() - lastKeySelectAt < 250) return;
    pointerHoveringTimeline = false;
    const targetMs = pointerTimeMs(e);
    hud = { ...hud, controlsVisible: true, focus: "timeline", previewPositionMs: null, holdMultiplier: 1, seekFlashDeltaMs: null };
    apply([{ type: "seekTo", positionMs: targetMs }, { type: "play" }]);
    render(); arm();
  });

  const dpad: Partial<Record<Key, DpadKey>> = { up: "up", down: "down", left: "left", right: "right", enter: "ok", back: "back" };
  screenKeys = (key, _e, repeat) => {
    interaction++;
    pointerHoveringTimeline = false;
    const d = dpad[key];
    if (d) {
      const [next, effects] = reduceHud(hud, d, repeat, ctx());
      hud = next;
      apply(effects);
    } else if (key === "playpause") { if (video.paused) play(); else video.pause(); hud = { ...hud, controlsVisible: true }; }
    else if (key === "play") { play(); hud = { ...hud, controlsVisible: true, overlay: "closed" }; }
    else if (key === "pause") { video.pause(); hud = { ...hud, controlsVisible: true, overlay: "closed" }; }
    else if (key === "ff" || key === "rw") {
      const delta = key === "ff" ? SEEK_STEP_MS : -SEEK_STEP_MS;
      apply([{ type: "seekBy", deltaMs: delta }]);
      hud = { ...hideControls(hud), seekFlashDeltaMs: delta };
    } else if (key === "stop") stop();
    else return false;
    if (!exited) { render(); arm(); }
    return true;
  };
  backHandler = null;
  applyAspect();
  render();
}

// ---- Keys --------------------------------------------------------------------------------------------------------

function hexAlpha(hex: string, alpha: number): string {
  const n = parseInt(hex.slice(1), 16);
  return `rgba(${(n >> 16) & 255},${(n >> 8) & 255},${n & 255},${alpha})`;
}

function cssEscape(s: string): string { return s.replace(/["\\]/g, "\\$&"); }

let held: { code: number; count: number } | null = null;
let enterDown: { at: number; timer: number; long: boolean } | null = null;

ignoreRestingPointer();
document.addEventListener("keydown", (e) => {
  const key = keyFromEvent(e);
  if (!key) return;
  // The Telegram password field: digits, Backspace and Delete type there instead of driving the app.
  if (e.target instanceof HTMLInputElement && (key === "digit" || key === "delete" || e.keyCode === 8)) return;
  e.preventDefault();
  const repeat = held && held.code === e.keyCode ? ++held.count : 0;
  if (!held || held.code !== e.keyCode) held = { code: e.keyCode, count: 0 };
  if (screenKeys && screenKeys(key, e, repeat)) return;
  if (key === "back") {
    if (repeat) return;
    if (modal) { modal.back(); return; }
    backHandler?.();
    return;
  }
  if (key === "enter") {
    // OK acts on release so holding it can mean something else (Hold OK adds to My List).
    if (enterDown) return;
    const el = document.activeElement as Focusable | null;
    enterDown = { at: Date.now(), long: false, timer: window.setTimeout(() => {
      if (enterDown && el && el === document.activeElement && el.onLong) { enterDown.long = true; el.onLong(); }
    }, LONG_PRESS_MS) };
    return;
  }
  if (key === "up" || key === "down" || key === "left" || key === "right") moveFocus(key, modal ? modal.el : root);
});

document.addEventListener("keyup", (e) => {
  if (held && held.code === e.keyCode) held = null;
  if (keyFromEvent(e) !== "enter" || !enterDown) return;
  const press = enterDown;
  enterDown = null;
  clearTimeout(press.timer);
  if (press.long) return;
  lastKeySelectAt = Date.now();
  const el = document.activeElement as Focusable | null;
  if (el && el.onSelect && (!modal || modal.el.contains(el))) el.onSelect();
});

registerPlatformKeys();

async function start() {
  const params = new URLSearchParams(location.search);
  const serverParam = params.get("server");
  if (serverParam) {
    store.setServerUrl(serverParam);
    params.delete("server");
    const rest = params.toString();
    history.replaceState(null, "", `${location.pathname}${rest ? `?${rest}` : ""}${location.hash}`);
  }
  if (location.hash === "#diag") { diagnosticsScreen(); return; }
  if (location.hash === "#legal") { legalScreen(() => { location.hash = ""; void start(); }); return; }
  await secrets()?.unlock();
  if (!store.accounts().length) { void pair(false); return; }
  await loadProfiles();
  // Reopen the profile this TV was on, unless it needs a PIN or a phone's approval.
  const last = store.activeProfileId();
  const entry = profileEntries.filter((x) => x.profile.id === last)[0];
  if (entry && !entry.profile.pinSet && root.querySelector(".picker")) void proceedWithProfile(entry);
}
void start();

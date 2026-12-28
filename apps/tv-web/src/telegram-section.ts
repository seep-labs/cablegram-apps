import type { DiscoveryChat, DiscoveryController, DiscoveryScanResult, DiscoveryVideo } from "./telegram-discovery";
import { focusEl } from "./nav";
import type { Focusable } from "./nav";
import { Slots } from "./telegram-slots";

/** The app's own element helpers (main.ts), so every item here answers OK, hold-OK and the pointer like the rest of the app. */
export interface SectionUi {
  h(tag: string, cls?: string, text?: string, children?: Node[]): HTMLElement;
  focusable(tag: string, cls: string, onSelect: () => void, children?: Node[], text?: string): Focusable;
}

/** Where the viewer was when a video started, so Back from the player returns there. */
/** [next]: where the chat's older videos start, null when all are listed. */
export interface TelegramPlace { chat: DiscoveryChat; videos: DiscoveryVideo[]; next: number | null; focusKey: string }

export interface TelegramSectionHost {
  ui: SectionUi;
  controller: DiscoveryController;
  hasLibraryChannel: () => boolean;
  isFirstTime: () => boolean;
  onFirstConsentAgreed: () => Promise<void>;
  onPlayVideo: (video: DiscoveryVideo, place: TelegramPlace) => void;
  onAddedToLibrary: (video: DiscoveryVideo) => void;
  onBackToMenu: () => void;
  /** Telegram ended this TV's session: sign in again. */
  onReconnect: () => void;
  /** A short message over the screen; it is seen wherever the list is scrolled to. */
  notify: (text: string) => void;
}

export interface TelegramSection {
  /** Back inside the section: true when it went one step up, false when the section is at its first screen. */
  back(): boolean;
  /** The section leaves the screen: stops loading pictures and frees them. */
  close(): void;
}

/** Items are laid out in rows of this many (see .tg-grid in style.css). */
const COLUMNS = 3;

function formatDuration(sec?: number): string {
  if (!sec || sec <= 0) return "";
  const m = Math.floor(sec / 60);
  const s = Math.floor(sec % 60);
  return m >= 60 ? `${Math.floor(m / 60)}h ${m % 60}m` : `${m}m ${s}s`;
}

function formatSize(bytes?: number): string {
  if (!bytes || bytes <= 0) return "";
  const mb = bytes / (1024 * 1024);
  return mb >= 1024 ? `${(mb / 1024).toFixed(1)} GB` : `${Math.round(mb)} MB`;
}

function formatCountLabel(r: DiscoveryScanResult): string {
  if (r.videoCount > 0 && r.fileCount > 0) return `about ${r.videoCount + r.fileCount} videos`;
  if (r.videoCount > 0) return `${r.videoCount} ${r.videoCount === 1 ? "video" : "videos"}`;
  if (r.fileCount > 0) return `about ${r.fileCount} ${r.fileCount === 1 ? "file" : "files"} that may be videos`;
  return "No videos";
}

/** What to tell the viewer when Telegram didn't answer; [signedOut] when only signing in again helps. */
export function sectionFailure(e: unknown): { text: string; signedOut: boolean } {
  const err = e as { errorMessage?: unknown; message?: unknown; status?: unknown } | null;
  if (err?.status === 403) return { text: "Direct Telegram playback isn't turned on for this TV.", signedOut: false };
  if (/AUTH_KEY_|SESSION_|USER_DEACTIVATED/.test(String(err?.errorMessage ?? err?.message ?? ""))) {
    return { text: "This TV isn't signed in to Telegram any more.", signedOut: true };
  }
  return { text: "Couldn't connect Telegram. Check the TV's internet connection and try again.", signedOut: false };
}

/** A message with what to do next, in place of the section. */
export function failurePanel(ui: SectionUi, e: unknown, retry: () => void, reconnect: () => void, back: Focusable): HTMLElement {
  const { text, signedOut } = sectionFailure(e);
  const again = signedOut ? ui.focusable("div", "btn btn-primary", reconnect, [], "Connect Telegram again")
    : ui.focusable("div", "btn btn-primary", retry, [], "Try again");
  again.setAttribute("data-autofocus", "");
  return ui.h("div", "tg-prompt", undefined, [ui.h("p", "tg-error", text), ui.h("div", "tg-actions", undefined, [again, back])]);
}

export function renderTelegramSection(container: HTMLElement, host: TelegramSectionHost, place: TelegramPlace | null = null): TelegramSection {
  const { h, focusable } = host.ui;
  const controller = host.controller;
  type Mode = "home" | "prompt" | "scanning" | "results" | "loading" | "chat" | "advanced" | "failed";
  const firstMode = (): Mode => (controller.getDoc().chosenChats.length > 0 ? "home" : "prompt");
  let mode: Mode = place ? "chat" : firstMode();
  let showZero = false;
  let activeChat: DiscoveryChat | null = place ? place.chat : null;
  let videos: DiscoveryVideo[] = place ? place.videos : [];
  let older: number | null = place ? place.next : null;
  let loadingOlder = false;
  let scanProgress = { done: 0, total: 0, results: controller.getDoc().scanResults };
  let failure: { error: unknown; retry: () => void } | null = null;
  /** Answers that arrive after the viewer went elsewhere are dropped. */
  let request = 0;
  const adding = new Set<string>();

  // ---- Pictures of the open chat's videos, fetched a few at a time and only near the screen: a TV has little memory.
  let pictures: { urls: Map<number, string>; asked: Set<number>; stop: AbortController; slots: Slots } | null = null;
  let onShow: Map<number, HTMLElement> = new Map();
  let watcher: IntersectionObserver | null = null;
  const dropPictures = () => {
    watcher?.disconnect();
    watcher = null;
    pictures?.stop.abort();
    pictures?.urls.forEach((url) => URL.revokeObjectURL(url));
    pictures = null;
  };
  const showPicture = (box: HTMLElement, url: string) => {
    const img = h("img") as HTMLImageElement;
    img.src = url;
    box.appendChild(img);
  };
  const loadPicture = async (chatId: string, messageId: number) => {
    const mine = pictures;
    if (!mine || mine.asked.has(messageId)) return;
    mine.asked.add(messageId);
    try {
      const blob = await mine.slots.run(mine.stop.signal, () => controller.loadPicture(chatId, messageId));
      if (!blob || mine !== pictures) return;
      const url = URL.createObjectURL(blob);
      mine.urls.set(messageId, url);
      const box = onShow.get(messageId);
      if (box) showPicture(box, url);
    } catch { /* the card stays without a picture */ }
  };
  const watchPictures = (chatId: string) => {
    watcher?.disconnect();
    watcher = null;
    if (typeof IntersectionObserver === "undefined") return;
    const seen = watcher = new IntersectionObserver((entries) => entries.forEach((e) => {
      if (!e.isIntersecting) return;
      seen.unobserve(e.target);
      void loadPicture(chatId, Number(e.target.getAttribute("data-picture")));
    }), { root: container, rootMargin: "600px 0px" });
    onShow.forEach((box, id) => { if (!pictures?.asked.has(id)) seen.observe(box); });
  };

  // ---- Items: each has a key, so a redraw keeps the focus where it was.
  let items: Array<{ key: string; el: Focusable }> = [];
  const item = (key: string, cls: string, onSelect: () => void, text?: string, children: Node[] = []): Focusable => {
    const el = focusable("div", cls, onSelect, children, text);
    el.setAttribute("data-key", key);
    items.push({ key, el });
    return el;
  };
  const button = (key: string, label: string, onSelect: () => void, primary = false) => item(key, `btn btn-${primary ? "primary" : "panel"}`, onSelect, label);
  const tile = (key: string, label: string, onSelect: () => void, selected = false) => item(key, `tg-tile${selected ? " selected" : ""}`, onSelect, label);
  const toMenu = (el: HTMLElement) => { el.setAttribute("data-left", "rail-telegram"); return el; };
  const grid = (els: HTMLElement[]) => {
    els.forEach((el, i) => { if (i % COLUMNS === 0) toMenu(el); });
    return h("div", "tg-grid", undefined, els);
  };
  /** The first row brings the heading above it back into view. */
  const topRow = (els: HTMLElement[], count: number) => {
    els.slice(0, count).forEach((el) => el.addEventListener("focus", () => { container.scrollTop = 0; }));
    return els;
  };
  const page = (title: string, nodes: Node[]) => h("div", "tg-page", undefined, [h("h2", undefined, title), ...nodes]);

  const go = (next: Mode, focusKey?: string) => {
    request++;
    loadingOlder = false;
    mode = next;
    if (next !== "chat") dropPictures();
    draw(focusKey);
  };
  const fail = (error: unknown, retry: () => void) => { failure = { error, retry }; go("failed"); };

  // ---- Actions
  const scan = async () => {
    scanProgress = { done: 0, total: 0, results: [] };
    go("scanning");
    const mine = request;
    try {
      await host.onFirstConsentAgreed();
      if (mine !== request) return;
      const results = await controller.scan((done, total, soFar) => {
        if (mine !== request) return;
        scanProgress = { done, total, results: soFar };
        draw();
      });
      if (mine !== request) return;
      scanProgress = { done: results.length, total: results.length, results };
      go("results");
    } catch (e) {
      if (mine === request) fail(e, () => void scan());
    }
  };

  const openChat = async (chat: DiscoveryChat) => {
    activeChat = chat;
    go("loading");
    const mine = request;
    try {
      const loaded = await controller.loadChatVideos(chat.id);
      if (mine !== request) return;
      videos = loaded.videos;
      older = loaded.next;
      go("chat");
    } catch (e) {
      if (mine === request) fail(e, () => void openChat(chat));
    }
  };

  const loadOlder = async (chat: DiscoveryChat) => {
    if (loadingOlder || older === null) return;
    loadingOlder = true;
    draw();
    const mine = request;
    try {
      const loaded = await controller.loadChatVideos(chat.id, older);
      if (mine !== request) return;
      loadingOlder = false;
      older = loaded.next;
      videos = videos.concat(loaded.videos);
      // On to the first new video, unless the viewer moved elsewhere meanwhile.
      const waiting = document.activeElement?.getAttribute("data-key") === "older";
      draw(!waiting ? undefined : loaded.videos.length ? `video:${loaded.videos[0].messageId}` : older === null ? "back" : "older");
      if (!loaded.videos.length) host.notify(older === null ? "No more long videos in this chat." : "No long videos there. Load more to look further back.");
    } catch {
      if (mine !== request) return;
      loadingOlder = false;
      draw();
      host.notify("Couldn't get more videos. Try again.");
    }
  };

  const addToLibrary = async (v: DiscoveryVideo) => {
    if (v.protectedContent) { host.notify("This chat doesn't allow saving."); return; }
    if (!host.hasLibraryChannel()) { host.notify("Connect Telegram in the Cablegram phone app to add videos to your library."); return; }
    // Holding OK again must not post the video twice.
    const id = `${v.chatId}:${v.messageId}`;
    if (adding.has(id)) return;
    adding.add(id);
    try {
      await controller.addToLibrary(v.chatId, v.messageId);
    } catch {
      adding.delete(id);
      host.notify("Couldn't add this video to your library. Try again.");
      return;
    }
    // The post is all this TV does: a phone or Android TV puts it in the catalog, when Cablegram runs there and reads the channel.
    host.notify("Sent to your library channel. To see it in your library, open Cablegram on your phone.");
    host.onAddedToLibrary(v);
  };

  // ---- Screens
  const promptPage = () => h("div", "tg-prompt", undefined, [
    h("h2", undefined, "On this TV"),
    h("p", undefined, "Cablegram will look in your channels and groups on this TV for long videos. Nothing from other chats leaves this TV."),
    ...(host.isFirstTime() ? [h("p", undefined, "From now on, opening this account on this TV needs your OK in Telegram.")] : []),
    h("div", "tg-actions", undefined, [
      button("look", "Look for videos", () => void scan(), true),
      button("not-now", "Not now", () => { if (controller.getDoc().chosenChats.length > 0) go("home"); else host.onBackToMenu(); }),
    ]),
  ]);

  const scanningPage = () => h("div", "tg-prompt", undefined, [
    h("h2", undefined, "Looking for videos on this TV..."),
    h("p", undefined, `${scanProgress.done} / ${scanProgress.total || "?"} chats`),
    h("div", "tg-actions", undefined, [button("stop", "Stop", () => { controller.stopScan(); go("results"); }, true)]),
  ]);

  const resultsPage = () => {
    const ranked = [...scanProgress.results].sort((a, b) => (b.videoCount + b.fileCount) - (a.videoCount + a.fileCount));
    const withVideos = ranked.filter((r) => r.videoCount + r.fileCount > 0);
    const hidden = showZero ? 0 : ranked.length - withVideos.length;
    const rows: HTMLElement[] = (showZero ? ranked : withVideos).map((r) => {
      const chosen = controller.isChosen(r.chat.id);
      return item(`chat:${r.chat.id}`, `tg-row${chosen ? " selected" : ""}`, () => { controller.toggleChat(r.chat); draw(); },
        undefined, [h("span", undefined, chosen ? "[x] " : "[ ] "), h("span", "tg-name", r.chat.title), h("span", undefined, ` — ${formatCountLabel(r)}`)]);
    });
    const none = rows.length === 0;
    if (hidden > 0) rows.push(item("show-empty", "tg-row", () => { showZero = true; draw(); }, `Show ${hidden} chats without videos`));
    rows.push(item("done", "tg-row", () => go(firstMode()), "Done"));
    return page("Manage chats", [
      h("p", undefined, none ? "No chats with long videos were found." : "Select chats to show in My Telegram chats."),
      h("div", "tg-rows", undefined, topRow(rows.map(toMenu), 1)),
    ]);
  };

  const advancedPage = () => {
    const opts = controller.getDoc().options;
    const set = (next: Parameters<DiscoveryController["updateOptions"]>[0]) => () => {
      controller.updateOptions(next);
      scanProgress = { ...scanProgress, results: controller.getDoc().scanResults };
      draw();
    };
    const lengths: Array<[string, number]> = [["5 min", 300], ["10 min", 600], ["15 min", 900], ["30 min", 1800], ["Any length", 0]];
    return page("Advanced settings", [
      h("p", undefined, "Shortest video to look for"),
      grid(topRow(lengths.map(([label, sec]) => {
        const on = opts.minDurationSeconds === sec;
        return tile(`length:${sec}`, `${on ? "* " : ""}${label}`, set({ minDurationSeconds: sec }), on);
      }), COLUMNS)),
      h("p", undefined, "Also look in"),
      grid([
        tile("personal", `Personal chats: ${opts.includePersonalChats ? "On" : "Off"}`, set({ includePersonalChats: !opts.includePersonalChats }), opts.includePersonalChats),
        tile("saved", `Saved Messages: ${opts.includeSavedMessages ? "On" : "Off"}`, set({ includeSavedMessages: !opts.includeSavedMessages }), opts.includeSavedMessages),
        tile("back", "Back", () => go(firstMode())),
      ]),
    ]);
  };

  const toChats = () => {
    const from = activeChat;
    activeChat = null;
    go(firstMode(), from ? `chat:${from.id}` : undefined);
  };
  const backToChats = () => button("back", "Back to My Telegram chats", toChats);

  const chatPage = (chat: DiscoveryChat) => {
    pictures = pictures ?? { urls: new Map(), asked: new Set(), stop: new AbortController(), slots: new Slots(3) };
    const loaded = pictures.urls;
    onShow = new Map();
    const cards = videos.map((v) => {
      const key = `video:${v.messageId}`;
      const picture = h("div", "tg-video-picture");
      const url = loaded.get(v.messageId);
      if (url) showPicture(picture, url);
      if (v.hasPicture) { picture.setAttribute("data-picture", String(v.messageId)); onShow.set(v.messageId, picture); }
      const card = item(key, "tg-tile tg-video", () => host.onPlayVideo(v, { chat, videos, next: older, focusKey: key }), undefined, [
        picture,
        h("div", "tg-video-text", undefined, [h("div", "tg-video-title", v.title), h("div", "tg-video-details", v.details ?? "")]),
        h("div", "tg-video-meta", [formatDuration(v.durationSeconds), formatSize(v.sizeBytes)].filter(Boolean).join(" · ")),
      ]);
      card.onLong = () => void addToLibrary(v);
      return card;
    });
    return page(chat.title, [
      h("p", undefined, cards.length ? "OK to play · Hold OK to add to your library" : older === null ? "No long videos in this chat." : "No long videos among the newest messages."),
      grid(topRow(cards, COLUMNS)),
      ...(older === null ? [] : [grid([tile("older", loadingOlder ? "Getting more videos…" : "Load more", () => void loadOlder(chat))])]),
      toMenu(backToChats()),
    ]);
  };

  const homePage = () => page("My Telegram chats", [
    grid(topRow(controller.getDoc().chosenChats.map((c) => tile(`chat:${c.id}`, c.title, () => void openChat(c))), COLUMNS)),
    grid([
      tile("look-again", "Look again", () => go("prompt")),
      tile("manage", "Manage chats", () => go("results")),
      tile("advanced", "Advanced settings", () => go("advanced")),
    ]),
  ]);

  const screen = (): HTMLElement => {
    switch (mode) {
      case "prompt": return promptPage();
      case "scanning": return scanningPage();
      case "results": return resultsPage();
      case "advanced": return advancedPage();
      case "loading": return page(activeChat?.title ?? "", [h("p", undefined, "Getting the videos…"), backToChats()]);
      case "chat": if (activeChat) return chatPage(activeChat); break;
      case "failed": if (failure) {
        const back = button("back", "Back to My Telegram chats", toChats);
        return failurePanel(host.ui, failure.error, failure.retry, host.onReconnect, back);
      }
    }
    return homePage();
  };

  let drawn: Mode | null = null;
  /** Redraws; the focus stays in the section if it was there, on [focusKey], else on the same item, else on the first one. */
  function draw(focusKey?: string) {
    const active = document.activeElement as HTMLElement | null;
    const inside = !!active && container.contains(active);
    const samePage = drawn === mode;
    const key = focusKey ?? (inside && samePage ? active!.getAttribute("data-key") : null);
    const scrollTop = samePage ? container.scrollTop : 0;
    items = [];
    container.textContent = "";
    container.appendChild(screen());
    if (mode === "chat" && activeChat) watchPictures(activeChat.id);
    drawn = mode;
    const target = items.filter((i) => i.key === key)[0] ?? (mode === "failed" ? null : items[0]);
    if (target) target.el.setAttribute("data-autofocus", ""); // where the focus lands when it comes in from outside
    container.scrollTop = scrollTop;
    const el = target ? target.el : container.querySelector("[data-autofocus]") as HTMLElement | null;
    if (inside && el) focusEl(el);
  }

  draw(place ? place.focusKey : undefined);

  return {
    close: dropPictures,
    back() {
      if (mode === "scanning") { controller.stopScan(); go(firstMode()); return true; }
      if (mode === "loading" || mode === "chat" || mode === "failed") { toChats(); return true; }
      if (mode === "results" || mode === "advanced" || (mode === "prompt" && firstMode() === "home")) { go(firstMode()); return true; }
      return false;
    },
  };
}

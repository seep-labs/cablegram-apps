// Pure TypeScript port of libs/telegram-discovery (spec 008 + tv-telegram-section.md).
// No GramJS imports here so unit tests run fast without Telegram, and non-VITE_TG_DIRECT builds stay small.

import type { Title } from "./types";

export type DiscoveryChatKind = "channel" | "group" | "personal" | "saved" | "bot" | "secret";

export interface DiscoveryChat {
  id: string;
  title: string;
  kind: DiscoveryChatKind;
  pinned?: boolean;
  archived?: boolean;
}

export interface DiscoveryScanResult {
  chat: DiscoveryChat;
  videoCount: number;
  fileCount: number;
  scannedAt: number;
}

export interface DiscoveryVideo {
  chatId: string;
  messageId: number;
  title: string;
  /** What else the caption says (episode, quality), in one line; the file's name when the caption is only a title. */
  details?: string;
  durationSeconds?: number;
  sizeBytes?: number;
  dateUnix: number;
  mimeType?: string;
  remoteUniqueId?: string;
  protectedContent: boolean;
  /** Telegram has a preview picture of it: see [DiscoveryTransport.loadPicture]. */
  hasPicture?: boolean;
}

/** A video of the Telegram section as the player takes it; `telegram` marks it as not being in the library. */
export function discoveredTitle(v: DiscoveryVideo): Title {
  return {
    id: `tg:${v.chatId}:${v.messageId}`, title: v.title, durationSeconds: v.durationSeconds, mediaType: "movie", inMyList: false,
    sources: [], genres: [], addedAt: "", isPrivate: false, sourceKinds: ["telegram"],
    telegram: { chatId: v.chatId, messageId: v.messageId },
  };
}

export interface DiscoveryOptions {
  minDurationSeconds: number; // 0 = any length, default 600 (10 min)
  includePersonalChats: boolean;
  includeSavedMessages: boolean;
}

export const DEFAULT_DISCOVERY_OPTIONS: DiscoveryOptions = {
  minDurationSeconds: 600,
  includePersonalChats: false,
  includeSavedMessages: false,
};

/** Some videos of a chat, newest first; [next] is where the older ones start, null when there are none. */
export interface VideoPage { videos: DiscoveryVideo[]; next: number | null }

/** What one Telegram search returned: the videos in it, and the oldest message it reached (null: nothing older is left). */
export interface SearchPage { videos: DiscoveryVideo[]; oldest: number | null }

/** A file without a length is offered as a long video from this size on (spec 008 FR-006). */
const MIN_FILE_BYTES = 100 * 1024 * 1024;

/** The one rule for the scan's counts and the chat's list, so a chat never promises videos it doesn't show. */
export function longEnough(v: Pick<DiscoveryVideo, "durationSeconds" | "sizeBytes">, minDurationSeconds: number): boolean {
  if (minDurationSeconds === 0) return true;
  return v.durationSeconds ? v.durationSeconds >= minDurationSeconds : (v.sizeBytes ?? 0) >= MIN_FILE_BYTES;
}

/** Films sent as files often carry no video type, only their name says what they are. */
export function isVideoFile(mimeType: string | undefined, fileName: string | undefined): boolean {
  if (mimeType && mimeType.indexOf("video/") === 0) return true;
  return (!mimeType || mimeType === "application/octet-stream") && /\.(mkv|mp4|m4v|mov|webm)$/i.test(fileName ?? "");
}

/** The emoji that channels put in front of every line; they only take room on a card. */
const EMOJI = /[\uD83C-\uD83E][\uDC00-\uDFFF]|[\u2190-\u21FF\u2300-\u27BF\u2B00-\u2BFF\uFE0F\u20E3\u200D]/g;

/** A video's title (the caption's first line) and details (its other lines, without links and channel names). */
export function describeVideo(caption: string, fileName: string | undefined): { title?: string; details?: string } {
  const lines = caption.split("\n").map((s) => s.trim()).filter(Boolean);
  if (!lines.length) return { title: fileName };
  const rest = lines.slice(1)
    .map((s) => s.replace(/(https?:\/\/|t\.me\/|@)\S+/gi, "").replace(EMOJI, "").replace(/\s+/g, " ").trim())
    .filter((s) => /[^\s!-\/:-@\[-`{-~|·•–—_]/.test(s)); // more than punctuation is left
  return { title: lines[0], details: rest.join(" · ") || fileName };
}

/**
 * Joins the search for videos and the one for files into one list, newest first. One search reaches further back than the
 * other; whatever is older than the nearer end waits for the next page, which starts there, so nothing is skipped or shown twice.
 */
export function joinSearches(pages: SearchPage[]): VideoPage {
  const ends = pages.map((p) => p.oldest).filter((id): id is number => id !== null);
  const next = ends.length ? Math.max(...ends) : null;
  const byId = new Map<number, DiscoveryVideo>();
  pages.forEach((p) => p.videos.forEach((v) => { if (next === null || v.messageId >= next) byId.set(v.messageId, v); }));
  return { videos: Array.from(byId.values()).sort((a, b) => b.messageId - a.messageId), next };
}

/** How many videos a chat shows at a time, and how many pages of messages are read at most to find them. */
const VIDEOS_AT_ONCE = 30;
const PAGES_AT_ONCE = 5;

export interface DiscoveryTransport {
  listChats(): Promise<DiscoveryChat[]>;
  countChatVideos(chatId: string, minDurationSeconds: number): Promise<{ videoCount: number; fileCount: number }>;
  /** The videos among the messages older than [offsetId] (0: from the newest), both sent as videos and as files. */
  listChatVideos(chatId: string, minDurationSeconds: number, offsetId: number): Promise<VideoPage>;
  forwardToLibrary(libraryChatId: string, chatId: string, messageIds: number[]): Promise<void>;
  /** The small preview picture of a video that was listed before, straight from Telegram; null when there is none. */
  loadPicture(chatId: string, messageId: number): Promise<Blob | null>;
}

export interface KeyValueStore {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
  removeItem(key: string): void;
}

const DISCOVERY_KEY_PREFIX = "cablegram.tv.tgDiscovery";

export function discoveryStorageKey(accountId: string): string {
  return `${DISCOVERY_KEY_PREFIX}.${accountId}`;
}

export class DiscoveryGate {
  constructor(
    private readonly getChosenIds: () => Set<string>,
    private readonly getLibraryChatId: () => string | null,
  ) {}

  isAllowedChat(chatId: string): boolean {
    const lib = this.getLibraryChatId();
    if (lib && chatId === lib) return false;
    return this.getChosenIds().has(chatId);
  }

  assertAllowedChat(chatId: string): void {
    if (!this.isAllowedChat(chatId)) {
      throw new Error(`Discovery read refused for unchosen chat: ${chatId}`);
    }
  }
}

export function extractFloodWaitSeconds(err: unknown): number | null {
  if (!err || typeof err !== "object") return null;
  const anyErr = err as { seconds?: unknown; message?: unknown; errorMessage?: unknown };
  if (typeof anyErr.seconds === "number" && anyErr.seconds > 0) return anyErr.seconds;
  const msg = String(anyErr.errorMessage ?? anyErr.message ?? "");
  const m = /(?:FLOOD_WAIT_|retry after )(\d+)/.exec(msg);
  return m ? Number(m[1]) : null;
}

export class RequestThrottle {
  private pausedUntil = 0;
  private nextStart = 0;

  constructor(
    private readonly perSecond = 20,
    private readonly now: () => number = () => Date.now(),
    private readonly sleep: (ms: number) => Promise<void> = (ms) => new Promise((r) => setTimeout(r, ms)),
  ) {}

  async run<T>(fn: () => Promise<T>, onPause?: (seconds: number) => void): Promise<T> {
    while (true) {
      await this.waitSlot();
      try {
        return await fn();
      } catch (err) {
        const waitSec = extractFloodWaitSeconds(err);
        if (!waitSec) throw err;
        this.pausedUntil = Math.max(this.pausedUntil, this.now() + waitSec * 1000);
        onPause?.(waitSec);
      }
    }
  }

  private async waitSlot(): Promise<void> {
    const interval = Math.max(1, Math.floor(1000 / this.perSecond));
    const t = this.now();
    const start = Math.max(t, this.pausedUntil, this.nextStart);
    this.nextStart = start + interval;
    const delay = start - t;
    if (delay > 0) await this.sleep(delay);
  }
}

export interface PersistedDiscoveryDoc {
  chosenChats: DiscoveryChat[];
  scanResults: DiscoveryScanResult[];
  options: DiscoveryOptions;
}

export class DiscoveryStore {
  constructor(
    private readonly accountId: string,
    private readonly store: KeyValueStore,
  ) {}

  load(): PersistedDiscoveryDoc {
    const raw = this.store.getItem(discoveryStorageKey(this.accountId));
    if (!raw) {
      return { chosenChats: [], scanResults: [], options: { ...DEFAULT_DISCOVERY_OPTIONS } };
    }
    try {
      const parsed = JSON.parse(raw) as Partial<PersistedDiscoveryDoc>;
      return {
        chosenChats: Array.isArray(parsed.chosenChats) ? parsed.chosenChats : [],
        scanResults: Array.isArray(parsed.scanResults) ? parsed.scanResults : [],
        options: { ...DEFAULT_DISCOVERY_OPTIONS, ...(parsed.options ?? {}) },
      };
    } catch {
      return { chosenChats: [], scanResults: [], options: { ...DEFAULT_DISCOVERY_OPTIONS } };
    }
  }

  save(doc: PersistedDiscoveryDoc): void {
    this.store.setItem(discoveryStorageKey(this.accountId), JSON.stringify(doc));
  }

  clear(): void {
    this.store.removeItem(discoveryStorageKey(this.accountId));
  }
}

export function filterChatsForDiscovery(
  chats: DiscoveryChat[],
  options: DiscoveryOptions,
  libraryChatId: string | null,
): DiscoveryChat[] {
  return chats.filter((c) => {
    if (libraryChatId && c.id === libraryChatId) return false;
    if (c.kind === "secret" || c.kind === "bot") return false; // bots stay out on TV in v1
    if (c.kind === "personal" && !options.includePersonalChats) return false;
    if (c.kind === "saved" && !options.includeSavedMessages) return false;
    return true;
  });
}

export class DiscoveryController {
  private doc: PersistedDiscoveryDoc;
  private readonly gate: DiscoveryGate;
  /** The scan that may still report and save; stopping, or a newer scan, moves it on. */
  private currentScan = 0;

  constructor(
    private readonly transport: DiscoveryTransport,
    private readonly store: DiscoveryStore,
    private readonly getLibraryChatId: () => string | null,
    private readonly throttle = new RequestThrottle(20),
  ) {
    this.doc = this.store.load();
    this.gate = new DiscoveryGate(
      () => new Set(this.doc.chosenChats.map((c) => c.id)),
      this.getLibraryChatId,
    );
  }

  getDoc(): PersistedDiscoveryDoc {
    return this.doc;
  }

  isChosen(chatId: string): boolean {
    return this.doc.chosenChats.some((c) => c.id === chatId);
  }

  toggleChat(chat: DiscoveryChat): boolean {
    const exists = this.isChosen(chat.id);
    if (exists) {
      this.doc.chosenChats = this.doc.chosenChats.filter((c) => c.id !== chat.id);
    } else {
      this.doc.chosenChats = [...this.doc.chosenChats, chat];
    }
    this.store.save(this.doc);
    return !exists;
  }

  updateOptions(next: Partial<DiscoveryOptions>): void {
    const prev = this.doc.options;
    this.doc.options = { ...prev, ...next };
    if (!this.doc.options.includePersonalChats) {
      this.doc.chosenChats = this.doc.chosenChats.filter((c) => c.kind !== "personal");
      this.doc.scanResults = this.doc.scanResults.filter((r) => r.chat.kind !== "personal");
    }
    if (!this.doc.options.includeSavedMessages) {
      this.doc.chosenChats = this.doc.chosenChats.filter((c) => c.kind !== "saved");
      this.doc.scanResults = this.doc.scanResults.filter((r) => r.chat.kind !== "saved");
    }
    if (next.minDurationSeconds !== undefined && next.minDurationSeconds !== prev.minDurationSeconds) {
      this.doc.scanResults = [];
    }
    this.store.save(this.doc);
  }

  stopScan(): void {
    this.currentScan++;
  }

  async scan(
    onProgress: (done: number, total: number, results: DiscoveryScanResult[]) => void,
    onPause?: (seconds: number) => void,
  ): Promise<DiscoveryScanResult[]> {
    const mine = ++this.currentScan;
    const ended = () => mine !== this.currentScan;
    const all = await this.throttle.run(() => this.transport.listChats(), onPause);
    if (ended()) return [];
    const eligible = filterChatsForDiscovery(all, this.doc.options, this.getLibraryChatId());
    const existingMap = new Map(this.doc.scanResults.map((r) => [r.chat.id, r]));
    const results: DiscoveryScanResult[] = [];
    let done = 0;

    for (const chat of eligible) {
      if (ended()) break;
      const cached = existingMap.get(chat.id);
      if (cached) {
        results.push(cached);
        done++;
        onProgress(done, eligible.length, [...results]);
        continue;
      }
      const counts = await this.throttle.run(
        // Checked again here: the request may have waited for its turn, or for Telegram's flood wait.
        async () => (ended() ? null : this.transport.countChatVideos(chat.id, this.doc.options.minDurationSeconds)),
        onPause,
      );
      if (!counts || ended()) break;
      const entry: DiscoveryScanResult = {
        chat,
        videoCount: counts.videoCount,
        fileCount: counts.fileCount,
        scannedAt: Date.now(),
      };
      results.push(entry);
      this.doc.scanResults = [...results];
      this.store.save(this.doc);
      done++;
      onProgress(done, eligible.length, [...results]);
    }
    return results;
  }

  /** Reads on past short clips until there is a screenful; a chat full of clips ends early, with [VideoPage.next] set. */
  async loadChatVideos(chatId: string, offsetId = 0): Promise<VideoPage> {
    this.gate.assertAllowedChat(chatId);
    const videos: DiscoveryVideo[] = [];
    let next: number | null = offsetId;
    for (let i = 0; i < PAGES_AT_ONCE && next !== null && videos.length < VIDEOS_AT_ONCE; i++) {
      const from: number = next;
      const page = await this.throttle.run(() => this.transport.listChatVideos(chatId, this.doc.options.minDurationSeconds, from));
      videos.push(...page.videos);
      next = page.next;
    }
    return { videos, next };
  }

  async loadPicture(chatId: string, messageId: number): Promise<Blob | null> {
    this.gate.assertAllowedChat(chatId);
    return this.throttle.run(() => this.transport.loadPicture(chatId, messageId));
  }

  async addToLibrary(chatId: string, messageId: number): Promise<void> {
    this.gate.assertAllowedChat(chatId);
    const lib = this.getLibraryChatId();
    if (!lib) throw new Error("library_channel_missing");
    await this.throttle.run(() => this.transport.forwardToLibrary(lib, chatId, [messageId]));
  }

  wipe(): void {
    this.doc = { chosenChats: [], scanResults: [], options: { ...DEFAULT_DISCOVERY_OPTIONS } };
    this.store.clear();
  }
}

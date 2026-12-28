// Stands in for src/telegram.ts in the browser check (E2E_FAKE_TELEGRAM=1, see vite.config.ts): a signed-in Telegram
// account with many chats and videos, no network. The videos' bytes are the fixture the mock control plane serves.
import { HttpRangeSource, SourceError } from "tv-media";
import { describeVideo } from "../src/telegram-discovery";
import type { DiscoveryChat, DiscoveryTransport, DiscoveryVideo } from "../src/telegram-discovery";
import type { StandaloneTelegramBackend } from "../src/telegram-standalone";

const LIBRARY = "-1009999999999";
const chats: DiscoveryChat[] = Array.from({ length: 24 }, (_, i) => ({ id: `-100${1000 + i}`, title: `Channel ${i + 1}`, kind: "channel" as const }));
chats.push({ id: LIBRARY, title: "Cablegram Library", kind: "channel" });

const video = (chatId: string, n: number): DiscoveryVideo => ({
  chatId, messageId: n, title: n === 2 ? "Gone <b>video</b>" : `Secret film ${n}`, durationSeconds: 3600 + n, sizeBytes: 700 * 1048576,
  dateUnix: 1, protectedContent: n === 3, hasPicture: n !== 6,
  ...(n === 5 || n === 6 ? describeVideo("🖥 #برنامه «فایت کلاب»\n💯 قسمت 5\n☑️ نسخه اورجینال\n📌 موضوع: تاک شو | ورزشی\n🔎 کیفیت 720p\n🔜 @serialbazNews", undefined) as { title: string } : {}),
});

/** A preview as Telegram has them: 320 pixels wide. */
async function picture(n: number): Promise<Blob | null> {
  const c = document.createElement("canvas");
  c.width = 320; c.height = 180;
  const g = c.getContext("2d")!;
  g.fillStyle = `hsl(${n * 47}, 45%, 35%)`;
  g.fillRect(0, 0, 320, 180);
  return new Promise((resolve) => c.toBlob(resolve, "image/jpeg"));
}

/** `lost`: how many of the next reads fail the way a stalled download does once TelegramSource has given up on it. */
const log: { forwards: unknown[]; opened: unknown[]; lost: number; pictures: number[] } = { pictures: [], forwards: [], opened: [], lost: 0 };
(window as unknown as { __fakeTelegram: typeof log }).__fakeTelegram = log;

export function createGramJsDiscoveryTransport(): DiscoveryTransport {
  return {
    listChats: async () => chats,
    countChatVideos: async (id) => ({ videoCount: 100 - chats.findIndex((c) => c.id === id), fileCount: 0 }),
    // The first page as always, then five older ones, of which the first was sent as a file.
    listChatVideos: async (id, _min, offsetId) => offsetId
      ? { videos: Array.from({ length: 5 }, (_, i) => (i ? video(id, i + 31) : { ...video(id, 31), title: "Older.film.mkv", durationSeconds: undefined })), next: null }
      : { videos: Array.from({ length: 30 }, (_, i) => video(id, i + 1)), next: 30 },
    loadPicture: async (_id, n) => { log.pictures.push(n); return picture(n); },
    forwardToLibrary: async (library, chatId, ids) => { log.forwards.push([library, chatId, ids]); },
  };
}

export async function openTelegramSource(ref: { chatId: string; messageId: number }) {
  log.opened.push(ref);
  if (ref.messageId === 2) throw Object.assign(new Error("not_found"), { reason: "not_found" });
  const source = new HttpRangeSource(`${import.meta.env.VITE_API_BASE}/relay/fake-telegram`, { chunkSize: 65536, readAheadBytes: 0 });
  const read = source.read.bind(source);
  source.read = async (offset, length, signal) => {
    if (log.lost > 0) { log.lost--; throw new SourceError("telegram_error", "Telegram stopped answering", undefined, "stalled"); }
    return read(offset, length, signal);
  };
  return source;
}

export async function sendBotStartWithSession() { /* the bot is not there */ }
/** Signing in on the TV with a QR code: the phone approves the first one, and the account has the two-step password "pass2468". */
export async function createStandaloneBackend(): Promise<StandaloneTelegramBackend> {
  let links = 0;
  const auth = { sessionString: "fake-session", userId: "42" };
  return {
    exportQrLoginToken: async () => (links++ ? new Promise((resolve) => { setTimeout(() => resolve({ passwordRequired: true }), 800); }) : { token: new Uint8Array([1, 2, 3]), expires: Date.now() / 1000 + 30 }),
    scanned: () => new Promise<void>((resolve) => { setTimeout(resolve, 1500); }),
    sendPhoneCode: async (phone) => { if (phone.length < 8) throw new Error("PHONE_NUMBER_INVALID"); return { phoneCodeHash: "h" }; },
    signInWithCode: async () => ({ kind: "password_required" }),
    signInWithPassword: async (password) => { if (password !== "pass2468") throw new Error("PASSWORD_HASH_INVALID"); return auth; },
    startBot: async () => {},
    unblockAndStartBot: async () => {},
    disconnect: async () => {},
  };
}
export async function prepareSignIn() { /* never signs in */ }
export async function signOut() { /* nothing to end */ }

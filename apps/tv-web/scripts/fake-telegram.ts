// Stands in for src/telegram.ts in the browser check (E2E_FAKE_TELEGRAM=1, see vite.config.ts): a signed-in Telegram
// account with many chats and videos, no network. The videos' bytes are the fixture the mock control plane serves.
import { HttpRangeSource } from "tv-media";
import type { DiscoveryChat, DiscoveryTransport, DiscoveryVideo } from "../src/telegram-discovery";

const LIBRARY = "-1009999999999";
const chats: DiscoveryChat[] = Array.from({ length: 24 }, (_, i) => ({ id: `-100${1000 + i}`, title: `Channel ${i + 1}`, kind: "channel" as const }));
chats.push({ id: LIBRARY, title: "Cablegram Library", kind: "channel" });

const video = (chatId: string, n: number): DiscoveryVideo => ({
  chatId, messageId: n, title: n === 2 ? "Gone <b>video</b>" : `Secret film ${n}`, durationSeconds: 3600 + n, sizeBytes: 700 * 1048576,
  dateUnix: 1, protectedContent: n === 3,
});

const log: { forwards: unknown[]; opened: unknown[] } = { forwards: [], opened: [] };
(window as unknown as { __fakeTelegram: typeof log }).__fakeTelegram = log;

export function createGramJsDiscoveryTransport(): DiscoveryTransport {
  return {
    listChats: async () => chats,
    countChatVideos: async (id) => ({ videoCount: 100 - chats.findIndex((c) => c.id === id), fileCount: 0 }),
    listChatVideos: async (id) => Array.from({ length: 30 }, (_, i) => video(id, i + 1)),
    forwardToLibrary: async (library, chatId, ids) => { log.forwards.push([library, chatId, ids]); },
  };
}

export async function openTelegramSource(ref: { chatId: string; messageId: number }) {
  log.opened.push(ref);
  if (ref.messageId === 2) throw Object.assign(new Error("not_found"), { reason: "not_found" });
  return new HttpRangeSource(`${import.meta.env.VITE_API_BASE}/relay/fake-telegram`);
}

export async function sendBotStartWithSession() { /* the bot is not there */ }
export async function prepareSignIn() { /* never signs in */ }
export async function signOut() { /* nothing to end */ }

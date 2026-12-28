import { afterEach, describe, expect, it, vi } from "vitest";
import bigInt from "big-integer";
import { Api, TelegramClient } from "telegram";
import { createGramJsDiscoveryTransport } from "../src/telegram";

vi.hoisted(() => { Object.assign(globalThis, { window: globalThis, location: { protocol: "https:" } }); }); // the code under test expects a browser

const CHAT = "-1001234";
const MB = 1024 * 1024;

const message = (id: number, mimeType: string, attributes: Api.TypeDocumentAttribute[], size = 900 * MB) => new Api.Message({
  id, message: "", date: 1, peerId: new Api.PeerChannel({ channelId: bigInt(1234) }),
  media: new Api.MessageMediaDocument({ document: new Api.Document({ id: bigInt(id), accessHash: bigInt(1), fileReference: Buffer.alloc(0), date: 1, mimeType, size: bigInt(size), dcId: 2, attributes }) }),
});
const film = (id: number, duration = 3600) => message(id, "video/mp4", [new Api.DocumentAttributeVideo({ duration, w: 1920, h: 1080 })]);
const file = (id: number, fileName: string, mimeType = "application/octet-stream", size?: number) => message(id, mimeType, [new Api.DocumentAttributeFilename({ fileName })], size);

/** A chat whose messages Telegram returns [pageSize] at a time, as it does: videos in one search, everything else in the other. */
function chatWith(videos: Api.Message[], files: Api.Message[], pageSize = 2) {
  vi.spyOn(TelegramClient.prototype, "connect").mockResolvedValue(true);
  vi.spyOn(TelegramClient.prototype, "getDialogs").mockResolvedValue([{ id: bigInt(CHAT), inputEntity: new Api.InputPeerChannel({ channelId: bigInt(1234), accessHash: bigInt(1) }) }] as never);
  vi.spyOn(TelegramClient.prototype, "invoke").mockImplementation((async (request: Api.messages.Search) => {
    const all = request.filter instanceof Api.InputMessagesFilterVideo ? videos : files;
    const messages = all.filter((m) => !request.offsetId || m.id < request.offsetId).slice(0, pageSize);
    return new Api.messages.ChannelMessages({ pts: 1, count: all.length, messages, topics: [], chats: [], users: [] });
  }) as never);
  return createGramJsDiscoveryTransport({ apiId: 1, apiHash: "x" }, "");
}

afterEach(() => vi.restoreAllMocks());

describe("the videos of a chat, as Telegram returns them", () => {
  it("lists films sent as files, and every page adds only older ones", async () => {
    const transport = chatWith([film(90), film(80), film(20)], [file(95, "A.mkv"), file(85, "notes.pdf", "application/pdf"), file(50, "B.mkv", "video/x-matroska"), file(10, "C.mp4")]);
    const seen: number[] = [];
    let next: number | null = 0;
    for (let i = 0; i < 10 && next !== null; i++) {
      const page = await transport.listChatVideos(CHAT, 600, next);
      seen.push(...page.videos.map((v) => v.messageId));
      next = page.next;
    }
    expect(next).toBe(null);
    expect(seen).toEqual([95, 90, 80, 50, 20, 10]);
  });

  it("counts by the same rule as it lists", async () => {
    const transport = chatWith([film(9), film(8, 30)], [file(7, "A.mkv"), file(6, "sample.mkv", undefined, 5 * MB)]);
    expect(await transport.countChatVideos(CHAT, 600)).toEqual({ videoCount: 1, fileCount: 1 });
    expect(await transport.listChatVideos(CHAT, 600, 0)).toMatchObject({ videos: [{ messageId: 9, chatId: CHAT }, { messageId: 7, title: "A.mkv" }], next: null });
  });
});

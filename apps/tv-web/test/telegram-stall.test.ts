import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import bigInt from "big-integer";

// A signed-in Telegram whose download connection can go quiet: a request is taken and never answered, with no error,
// until the connection is opened again (GramJS then sends the waiting requests once more).
const net = vi.hoisted(() => ({
  quiet: false, heals: true, connected: true, connects: 0, reconnects: 0, asked: [] as number[], waiting: [] as Array<() => void>,
}));
const MiB = 1024 * 1024;
const TITLE = "Secret film";

vi.mock("telegram", async (original) => {
  const real = await original<typeof import("telegram")>();
  const { Api } = real;
  const doc = () => new Api.Document({
    id: bigInt(1), accessHash: bigInt(2), fileReference: Buffer.from([1]), date: 0, mimeType: "video/mp4", size: bigInt(40 * MiB), dcId: 4,
    attributes: [new Api.DocumentAttributeFilename({ fileName: `${TITLE}.mp4` })],
  });
  const sender = {
    send: (request: { offset: { toJSNumber(): number } }) => new Promise((resolve) => {
      const offset = request.offset.toJSNumber();
      net.asked.push(offset);
      const answer = () => resolve(new Api.upload.File({ type: new Api.storage.FileMp4(), mtime: 0, bytes: Buffer.alloc(MiB, 7) }));
      if (net.quiet) net.waiting.push(answer); else answer();
    }),
    reconnect: () => {
      net.reconnects++;
      if (!net.heals) return;
      net.quiet = false;
      net.waiting.splice(0).forEach((answer) => answer());
    },
  };
  class TelegramClient {
    session = { dcId: 2, setDC() {}, save: () => "" };
    get connected() { return net.connected; }
    async connect() { net.connects++; net.connected = true; return true; }
    async disconnect() {}
    async getDialogs() { return Object.assign([{ id: bigInt(-1005), inputEntity: {} }], { total: 1 }); }
    async getMessages() { return [{ media: new Api.MessageMediaDocument({ document: doc() }) }]; }
    async getSender() { return sender; }
  }
  return { ...real, TelegramClient };
});
vi.mock("telegram/sessions", () => ({ StringSession: class { dcId = 2; setDC() {} } }));

describe("a Telegram film whose download goes quiet", () => {
  const logs: string[] = [];
  beforeAll(async () => { await import("telegram"); }); // before `window` exists: GramJS then loads as it does in Node
  beforeEach(() => {
    vi.useFakeTimers();
    vi.stubGlobal("window", globalThis);
    vi.spyOn(console, "info").mockImplementation((...a) => { logs.push(a.join(" ")); });
    Object.assign(net, { quiet: false, heals: true, connected: true, connects: 0, reconnects: 0, asked: [], waiting: [] });
    logs.length = 0;
  });
  afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  const open = async () => {
    const { openTelegramSource } = await import("../src/telegram");
    return openTelegramSource({ chatId: "-1005", messageId: 9 }, { apiId: 1, apiHash: "x" }, "session");
  };
  /** The read's outcome, and how many seconds it took. */
  const read = async (source: Awaited<ReturnType<typeof open>>, offset: number) => {
    const from = Date.now();
    const result = source.read(offset, 10).then((b) => ({ bytes: b.length, seconds: 0 }), (e) => ({ error: e, seconds: 0 }))
      .then((r) => ({ ...r, seconds: Math.round((Date.now() - from) / 1000) }));
    await vi.advanceTimersByTimeAsync(120_000);
    return result;
  };

  it("asks Telegram again after 10 seconds, and the film goes on", async () => {
    const source = await open();
    expect(await read(source, 0)).toMatchObject({ bytes: 10, seconds: 0 });
    net.quiet = true;
    expect(await read(source, 30 * MiB)).toEqual({ bytes: 10, seconds: 10 });
    expect(net.reconnects).toBe(1);
  });

  it("gives up after a minute with a message about Telegram", async () => {
    const source = await open();
    await read(source, 0);
    Object.assign(net, { quiet: true, heals: false });
    const failed = await read(source, 30 * MiB);
    expect(failed).toMatchObject({ seconds: 60, error: { kind: "telegram_error", code: "stalled" } });
    expect(net.reconnects).toBe(2);
  });

  it("says in the log where it waited, without the film's title", async () => {
    const source = await open();
    await read(source, 0);
    net.quiet = true;
    await read(source, 30 * MiB);
    expect(logs.some((l) => /no answer.*30 MB/.test(l))).toBe(true);
    expect(logs.join("\n")).not.toContain(TITLE);
  });

  it("connects again when the kept connection was lost before the film is reopened", async () => {
    await open();
    const before = net.connects;
    net.connected = false;
    await open();
    expect(net.connects).toBe(before + 1);
  });
});

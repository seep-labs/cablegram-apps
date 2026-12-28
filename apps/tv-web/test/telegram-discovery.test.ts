import { describe, it } from "vitest";
import assert from "node:assert/strict";
import {
  DiscoveryController,
  DiscoveryGate,
  DiscoveryStore,
  RequestThrottle,
  filterChatsForDiscovery,
  isVideoFile,
  describeVideo,
  joinSearches,
  longEnough,
  type DiscoveryChat,
  type DiscoveryTransport,
  type DiscoveryVideo,
  type KeyValueStore,
} from "../src/telegram-discovery";

function memStore(): KeyValueStore {
  const m = new Map<string, string>();
  return {
    getItem: (k) => m.get(k) ?? null,
    setItem: (k, v) => { m.set(k, v); },
    removeItem: (k) => { m.delete(k); },
  };
}

function fakeTransport(chats: DiscoveryChat[]): DiscoveryTransport {
  return {
    async listChats() { return chats; },
    async countChatVideos(chatId) { return { videoCount: chatId === "c1" ? 5 : 0, fileCount: 0 }; },
    async loadPicture() { return null; },
    async listChatVideos(chatId) {
      return { videos: [{ chatId, messageId: 10, title: "Movie", durationSeconds: 3600, dateUnix: 1700000000, protectedContent: false }], next: null };
    },
    async forwardToLibrary() {},
  };
}

describe("tv-web telegram-discovery", () => {
  it("DiscoveryGate refuses unchosen chats and the library channel", () => {
    const gate = new DiscoveryGate(() => new Set(["c1", "lib"]), () => "lib");
    assert.equal(gate.isAllowedChat("c1"), true);
    assert.equal(gate.isAllowedChat("lib"), false);
    assert.equal(gate.isAllowedChat("c2"), false);
    assert.throws(() => gate.assertAllowedChat("lib"));
    assert.throws(() => gate.assertAllowedChat("c2"));
  });

  it("excludes bots, secret chats, personal chats and Saved Messages by default", () => {
    const chats: DiscoveryChat[] = [
      { id: "c1", title: "Cinema", kind: "channel" },
      { id: "g1", title: "Friends", kind: "group" },
      { id: "p1", title: "Alice", kind: "personal" },
      { id: "s1", title: "Saved Messages", kind: "saved" },
      { id: "b1", title: "Bot", kind: "bot" },
      { id: "sec", title: "Secret", kind: "secret" },
      { id: "lib", title: "Cablegram Library", kind: "channel" },
    ];
    const def = filterChatsForDiscovery(chats, { minDurationSeconds: 600, includePersonalChats: false, includeSavedMessages: false }, "lib");
    assert.deepEqual(def.map((c) => c.id), ["c1", "g1"]);

    const withPersonal = filterChatsForDiscovery(chats, { minDurationSeconds: 600, includePersonalChats: true, includeSavedMessages: true }, "lib");
    assert.deepEqual(withPersonal.map((c) => c.id), ["c1", "g1", "p1", "s1"]);
  });

  it("RequestThrottle pauses on FLOOD_WAIT and retries", async () => {
    let t = 1000;
    const sleeps: number[] = [];
    const throttle = new RequestThrottle(20, () => t, async (ms) => { sleeps.push(ms); t += ms; });
    let attempts = 0;
    const pauses: number[] = [];
    const res = await throttle.run(async () => {
      attempts++;
      if (attempts === 1) throw new Error("FLOOD_WAIT_3");
      return "ok";
    }, (s) => pauses.push(s));
    assert.equal(res, "ok");
    assert.equal(attempts, 2);
    assert.deepEqual(pauses, [3]);
    assert.ok(sleeps.some((ms) => ms >= 3000));
  });

  it("turning off personal chats wipes them and wipe() clears storage", async () => {
    const kv = memStore();
    const store = new DiscoveryStore("acc1", kv);
    const chats: DiscoveryChat[] = [
      { id: "c1", title: "Cinema", kind: "channel" },
      { id: "p1", title: "Alice", kind: "personal" },
    ];
    const ctrl = new DiscoveryController(fakeTransport(chats), store, () => "lib");
    ctrl.updateOptions({ includePersonalChats: true });
    ctrl.toggleChat(chats[0]);
    ctrl.toggleChat(chats[1]);
    assert.equal(ctrl.getDoc().chosenChats.length, 2);

    ctrl.updateOptions({ includePersonalChats: false });
    assert.deepEqual(ctrl.getDoc().chosenChats.map((c) => c.id), ["c1"]);

    await assert.rejects(() => ctrl.loadChatVideos("p1"));
    const { videos } = await ctrl.loadChatVideos("c1");
    assert.equal(videos.length, 1);

    ctrl.wipe();
    assert.equal(ctrl.getDoc().chosenChats.length, 0);
    assert.equal(kv.getItem("cablegram.tv.tgDiscovery.acc1"), null);
  });

  describe("a chat's videos", () => {
    const at = (messageId: number): DiscoveryVideo => ({ chatId: "c1", messageId, title: `Film ${messageId}`, dateUnix: 0, protectedContent: false });
    const ids = (videos: DiscoveryVideo[]) => videos.map((v) => v.messageId);

    it("knows a film sent as a file, with or without a video type", () => {
      assert.equal(isVideoFile("video/x-matroska", undefined), true);
      assert.equal(isVideoFile("application/octet-stream", "Film.2020.MKV"), true);
      assert.equal(isVideoFile("application/octet-stream", "book.epub"), false);
      assert.equal(isVideoFile("application/zip", "film.mkv"), false);
    });

    it("goes by the length, and by the size when a file has none", () => {
      const mb = 1024 * 1024;
      assert.equal(longEnough({ durationSeconds: 599, sizeBytes: 900 * mb }, 600), false);
      assert.equal(longEnough({ durationSeconds: 600 }, 600), true);
      assert.equal(longEnough({ sizeBytes: 100 * mb }, 600), true);
      assert.equal(longEnough({ sizeBytes: 99 * mb }, 600), false);
      assert.equal(longEnough({ sizeBytes: 1 }, 0), true);
    });

    it("joins videos and files newest first, and leaves what is older than the nearer end for the next page", () => {
      const first = joinSearches([{ videos: [at(90), at(80)], oldest: 80 }, { videos: [at(95), at(40)], oldest: 40 }]);
      assert.deepEqual([ids(first.videos), first.next], [[95, 90, 80], 80]);
      const last = joinSearches([{ videos: [at(30)], oldest: null }, { videos: [at(40)], oldest: null }]);
      assert.deepEqual([ids(last.videos), last.next], [[40, 30], null]);
    });

    function reading(page: (offsetId: number) => { videos: DiscoveryVideo[]; next: number | null }) {
      const asked: number[] = [];
      const transport: DiscoveryTransport = { ...fakeTransport([]), listChatVideos: async (_id, _min, offsetId) => { asked.push(offsetId); return page(offsetId); } };
      const ctrl = new DiscoveryController(transport, new DiscoveryStore("a", memStore()), () => null, new RequestThrottle(1000, () => 0, async () => {}));
      ctrl.toggleChat({ id: "c1", title: "Cinema", kind: "channel" });
      return { ctrl, asked };
    }

    it("reads past pages of short clips to the long videos behind them", async () => {
      const { ctrl, asked } = reading((o) => (o === 0 ? { videos: [], next: 500 } : o === 500 ? { videos: [], next: 450 } : { videos: [at(410)], next: null }));
      assert.deepEqual(await ctrl.loadChatVideos("c1"), { videos: [at(410)], next: null });
      assert.deepEqual(asked, [0, 500, 450]);
    });

    it("stops after a screenful, and after a few pages with nothing, and goes on from there", async () => {
      const full = reading((o) => ({ videos: Array.from({ length: 30 }, (_, i) => at((o || 1000) - 1 - i)), next: (o || 1000) - 30 }));
      const page = await full.ctrl.loadChatVideos("c1");
      assert.deepEqual([page.videos.length, page.next, full.asked], [30, 970, [0]]);
      assert.equal((await full.ctrl.loadChatVideos("c1", 970)).videos[0].messageId, 969);
      const clips = reading((o) => ({ videos: [], next: (o || 1000) - 50 }));
      assert.deepEqual(await clips.ctrl.loadChatVideos("c1"), { videos: [], next: 750 });
      assert.equal(clips.asked.length, 5);
    });
  });

  describe("a stopped scan", () => {
    const chats: DiscoveryChat[] = [1, 2, 3, 4].map((n) => ({ id: `c${n}`, title: `Chat ${n}`, kind: "channel" }));
    /** Each request waits until the test answers it, in order. */
    function held() {
      const waiting: Array<() => void> = [];
      const asked: string[] = [];
      const hold = <T>(name: string, value: T) => new Promise<T>((r) => { asked.push(name); waiting.push(() => r(value)); });
      const transport: DiscoveryTransport = {
        ...fakeTransport(chats),
        listChats: () => hold("list", chats),
        countChatVideos: (id) => hold(id, { videoCount: asked.length, fileCount: 0 }),
      };
      const store = new DiscoveryStore("acc", memStore());
      const controller = new DiscoveryController(transport, store, () => null, new RequestThrottle(1000, () => 0, async () => {}));
      const settle = () => new Promise((r) => setTimeout(r, 0));
      const answer = async (at = 0) => { waiting.splice(at, 1)[0](); await settle(); };
      return { controller, store, asked, waiting, answer, settle };
    }

    it("stays stopped when another scan starts, and saves nothing over it", async () => {
      const t = held();
      let oldReports = 0;
      const old = t.controller.scan(() => { oldReports++; });
      await t.settle(); await t.answer(); // the list; the old scan now waits for c1
      t.controller.stopScan();
      const next = t.controller.scan(() => {});
      await t.settle();
      await t.answer(1); // the new scan's list
      await t.answer(1); // the new scan's c1
      const saved = JSON.stringify(t.store.load().scanResults);
      await t.answer(0); // the old scan's c1 arrives late
      assert.equal(JSON.stringify(t.store.load().scanResults), saved);
      assert.deepEqual(await old, []);
      while (t.waiting.length) await t.answer();
      assert.equal((await next).length, 4);
      assert.equal(oldReports, 0);
      assert.deepEqual(t.asked, ["list", "c1", "list", "c1", "c2", "c3", "c4"]);
    });

    it("counts nothing when stopped while the chats are still being listed", async () => {
      const t = held();
      const scan = t.controller.scan(() => {});
      await t.settle();
      t.controller.stopScan();
      await t.answer();
      assert.deepEqual(await scan, []);
      assert.deepEqual(t.asked, ["list"]);
    });

    it("ends when a newer scan starts without a stop", async () => {
      const t = held();
      const old = t.controller.scan(() => {});
      await t.settle();
      const next = t.controller.scan(() => {});
      await t.settle();
      while (t.waiting.length) await t.answer();
      assert.deepEqual(await old, []);
      assert.equal((await next).length, 4);
      assert.deepEqual(t.asked, ["list", "list", "c1", "c2", "c3", "c4"]);
    });
  });
});

describe("what a card says about a video", () => {
  it("keeps the episode and the quality, without emoji, links and channel names", () => {
    const { title, details } = describeVideo("🖥 #برنامه «فایت کلاب»\n💯 قسمت 5\n☑️ نسخه اورجینال\n📌 موضوع: تاک شو | ورزشی\n🔎 کیفیت 720p\n🔜 @serialbazNews", "file.mp4");
    assert.equal(title, "🖥 #برنامه «فایت کلاب»");
    assert.equal(details, "قسمت 5 · نسخه اورجینال · موضوع: تاک شو | ورزشی · کیفیت 720p");
    assert.equal(describeVideo("Film\n---\nhttps://example.com/a\n S01E05 | t.me/x", undefined).details, "S01E05 |");
  });

  it("falls back to the file's name", () => {
    assert.deepEqual(describeVideo("", "Show.S01E05.mkv"), { title: "Show.S01E05.mkv" });
    assert.deepEqual(describeVideo("Show\n@channel", "Show.S01E05.mkv"), { title: "Show", details: "Show.S01E05.mkv" });
    assert.deepEqual(describeVideo("", undefined), { title: undefined });
  });
});

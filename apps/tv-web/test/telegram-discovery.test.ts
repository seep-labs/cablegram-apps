import { describe, it } from "vitest";
import assert from "node:assert/strict";
import {
  DiscoveryController,
  DiscoveryGate,
  DiscoveryStore,
  RequestThrottle,
  filterChatsForDiscovery,
  type DiscoveryChat,
  type DiscoveryTransport,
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
    async listChatVideos(chatId) {
      return [{ chatId, messageId: 10, title: "Movie", durationSeconds: 3600, dateUnix: 1700000000, protectedContent: false }];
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
    const videos = await ctrl.loadChatVideos("c1");
    assert.equal(videos.length, 1);

    ctrl.wipe();
    assert.equal(ctrl.getDoc().chosenChats.length, 0);
    assert.equal(kv.getItem("cablegram.tv.tgDiscovery.acc1"), null);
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

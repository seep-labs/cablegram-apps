import { beforeEach, describe, expect, it, vi } from "vitest";
import { DEFAULT_DISCOVERY_OPTIONS, discoveredTitle } from "../src/telegram-discovery";
import type { DiscoveryChat, DiscoveryController, DiscoveryVideo, VideoPage } from "../src/telegram-discovery";
import { renderTelegramSection, sectionFailure } from "../src/telegram-section";
import type { TelegramPlace, TelegramSectionHost } from "../src/telegram-section";

/** Just enough of an element for the section: a tree, attributes and focus. */
class FakeElement {
  children: FakeElement[] = [];
  attributes: Record<string, string> = {};
  scrollTop = 0;
  onSelect?: () => void;
  onLong?: () => void;
  private own = "";
  constructor(readonly className = "", text = "", children: FakeElement[] = []) { this.own = text; this.children = children; }
  get textContent(): string { return this.own + this.children.map((c) => c.textContent).join(""); }
  set textContent(v: string) { this.own = v; if (this.contains(doc.activeElement)) doc.activeElement = null; this.children = []; }
  appendChild(c: FakeElement) { this.children.push(c); }
  setAttribute(k: string, v: string) { this.attributes[k] = v; }
  getAttribute(k: string) { return this.attributes[k] ?? null; }
  addEventListener() { /* focus only scrolls */ }
  contains(el: FakeElement | null): boolean { return el === this || this.children.some((c) => c.contains(el)); }
  querySelector() { return this.all().filter((e) => "data-autofocus" in e.attributes)[0] ?? null; }
  focus() { doc.activeElement = this; }
  all(): FakeElement[] { return [this, ...this.children.flatMap((c) => c.all())]; }
}
const doc: { activeElement: FakeElement | null } = { activeElement: null };
vi.stubGlobal("document", doc);

const chat = (n: number): DiscoveryChat => ({ id: `-100${n}`, title: `Chat ${n}`, kind: "channel" });
const video = (n: number, protectedContent = false): DiscoveryVideo => ({ chatId: "-1001", messageId: n, title: `Film ${n}`, dateUnix: 0, protectedContent });
const settle = () => new Promise((r) => setTimeout(r, 0));

function setup(opts: { chosen?: DiscoveryChat[]; place?: TelegramPlace; library?: boolean; load?: (chatId: string, offsetId?: number) => Promise<VideoPage>; add?: () => Promise<void> } = {}) {
  const docState = { chosenChats: opts.chosen ?? [], scanResults: [], options: { ...DEFAULT_DISCOVERY_OPTIONS } };
  const controller = {
    getDoc: () => docState,
    isChosen: (id: string) => docState.chosenChats.some((c) => c.id === id),
    toggleChat: vi.fn((c: DiscoveryChat) => { docState.chosenChats = [...docState.chosenChats, c]; }),
    updateOptions: vi.fn(),
    stopScan: vi.fn(),
    scan: vi.fn(async () => [1, 2, 3].map((n) => ({ chat: chat(n), videoCount: 10 - n, fileCount: 0, scannedAt: 0 }))),
    loadChatVideos: vi.fn(opts.load ?? (async () => ({ videos: [video(1), video(2, true)], next: null }))),
    loadPicture: vi.fn(async (_chat: string, n: number) => (n === 2 ? Promise.reject(new Error("gone")) : new Blob(["x"]))),
    addToLibrary: vi.fn(opts.add ?? (async () => undefined)),
  };
  const container = new FakeElement();
  const host = {
    ui: {
      h: (_t: string, cls = "", text = "", children: FakeElement[] = []) => new FakeElement(cls, text, children),
      focusable: (_t: string, cls: string, onSelect: () => void, children: FakeElement[] = [], text = "") =>
        Object.assign(new FakeElement(`focusable ${cls}`, text, children), { onSelect }),
    },
    controller: controller as unknown as DiscoveryController,
    hasLibraryChannel: () => opts.library !== false, isFirstTime: () => true, onFirstConsentAgreed: async () => undefined,
    onPlayVideo: vi.fn(), onAddedToLibrary: vi.fn(), onBackToMenu: vi.fn(), onReconnect: vi.fn(), notify: vi.fn(),
  };
  const section = renderTelegramSection(container as unknown as HTMLElement, host as unknown as TelegramSectionHost, opts.place ?? null);
  const items = () => container.all().filter((e) => e.className.startsWith("focusable"));
  const find = (label: string) => {
    const el = items().find((e) => e.textContent.includes(label));
    if (!el) throw new Error(`no item "${label}" in: ${items().map((e) => e.textContent).join(" | ")}`);
    return el;
  };
  const ok = async (label: string) => { const el = find(label); el.focus(); el.onSelect!(); await settle(); };
  return { container, controller, host, section, items, find, ok };
}

beforeEach(() => { doc.activeElement = null; });

describe("the Telegram section with a remote", () => {
  it("gives every item on every screen something to do on OK", async () => {
    const s = setup();
    const every = () => { expect(s.items().length).toBeGreaterThan(0); expect(s.items().every((e) => typeof e.onSelect === "function")).toBe(true); };
    every();
    await s.ok("Look for videos"); every();
    await s.ok("Chat 1"); await s.ok("Done"); every();
    await s.ok("Advanced settings"); every();
    await s.ok("Back"); await s.ok("Chat 1"); every();
  });

  it("keeps the focus on a chat when choosing it redraws the list", async () => {
    const s = setup();
    await s.ok("Look for videos");
    await s.ok("Chat 2");
    expect(s.controller.toggleChat).toHaveBeenCalledWith(chat(2));
    expect(doc.activeElement!.textContent).toContain("[x] Chat 2");
  });

  it("doesn't take the focus from the menu when a scan ends", async () => {
    const s = setup();
    s.find("Look for videos").onSelect!();
    const menu = new FakeElement(); menu.focus();
    await settle();
    expect(s.find("Chat 1")).toBeTruthy();
    expect(doc.activeElement).toBe(menu);
  });

  it("plays a video on OK and reopens on it", async () => {
    const s = setup({ chosen: [chat(1)] });
    await s.ok("Chat 1"); await s.ok("Film 2");
    const [played, place] = s.host.onPlayVideo.mock.calls[0] as [DiscoveryVideo, TelegramPlace];
    expect(played.messageId).toBe(2);
    const again = setup({ chosen: [chat(1)], place });
    expect(again.controller.loadChatVideos).not.toHaveBeenCalled();
    expect((again.container.querySelector() as FakeElement).textContent).toContain("Film 2");
  });

  it("loads older videos on OK, moves on to the first of them, and keeps them after the player", async () => {
    const s = setup({ chosen: [chat(1)], load: async (_id, from) => (from ? { videos: [video(3), video(4)], next: null } : { videos: [video(1), video(2)], next: 2 }) });
    await s.ok("Chat 1");
    await s.ok("Film 2");
    const first = s.host.onPlayVideo.mock.calls[0][1] as TelegramPlace;
    expect(setup({ chosen: [chat(1)], place: first }).find("Load more")).toBeTruthy();
    const more = s.find("Load more"); more.focus(); more.onSelect!();
    expect(doc.activeElement!.textContent).toBe("Getting more videos…");
    doc.activeElement!.onSelect!(); // OK again while it loads
    await settle();
    expect(s.controller.loadChatVideos.mock.calls).toEqual([["-1001"], ["-1001", 2]]);
    expect(doc.activeElement!.textContent).toContain("Film 3");
    expect(s.items().filter((e) => /Film/.test(e.textContent)).length).toBe(4);
    expect(() => s.find("Load more")).toThrow();
  });

  it("offers to look further back in a chat full of clips, and keeps the list when that fails", async () => {
    let calls = 0;
    const s = setup({ chosen: [chat(1)], load: async () => { if (++calls === 2) throw new Error("offline"); return { videos: [], next: calls === 1 ? 700 : null }; } });
    await s.ok("Chat 1");
    expect(s.container.textContent).toContain("No long videos among the newest messages.");
    await s.ok("Load more");
    expect(s.host.notify).toHaveBeenCalledWith("Couldn't get more videos. Try again.");
    await s.ok("Load more");
    expect(s.host.notify).toHaveBeenCalledWith("No more long videos in this chat.");
    expect(s.container.textContent).toContain("No long videos in this chat.");
    expect(doc.activeElement!.textContent).toBe("Back to My Telegram chats");
  });

  it("gets pictures only for cards near the screen, keeps them on Load more, and frees them on the way out", async () => {
    let arrive: (els: FakeElement[]) => void = () => {};
    const watched: FakeElement[] = [];
    vi.stubGlobal("IntersectionObserver", class {
      constructor(cb: (e: unknown[]) => void) { arrive = (els) => cb(els.map((target) => ({ target, isIntersecting: true }))); }
      observe(el: FakeElement) { watched.push(el); } unobserve() {} disconnect() {}
    });
    const make = vi.spyOn(URL, "createObjectURL").mockReturnValue("blob:1"), free = vi.spyOn(URL, "revokeObjectURL").mockReturnValue();
    try {
      const pic = (n: number) => ({ ...video(n), hasPicture: true });
      const s = setup({ chosen: [chat(1)], load: async (_id, from) => (from ? { videos: [pic(3)], next: null } : { videos: [pic(1), pic(2), video(9)], next: 2 }) });
      const shown = () => s.container.all().filter((e) => (e as unknown as { src?: string }).src === "blob:1").length;
      await s.ok("Chat 1");
      expect(watched.length).toBe(2);
      expect(s.controller.loadPicture).not.toHaveBeenCalled();
      arrive(watched.slice()); await settle();
      expect(shown()).toBe(1); // the one that failed just has none
      await s.ok("Load more");
      expect(shown()).toBe(1);
      expect(watched.length).toBe(3); // only the new one is asked for
      expect(free).not.toHaveBeenCalled();
      s.section.back();
      expect(free).toHaveBeenCalledTimes(1);
      expect(make).toHaveBeenCalledTimes(1);
    } finally { vi.stubGlobal("IntersectionObserver", undefined); make.mockRestore(); free.mockRestore(); }
  });

  it("adds a video to the library on hold-OK, once", async () => {
    const s = setup({ chosen: [chat(1)] });
    await s.ok("Chat 1");
    s.find("Film 1").onLong!(); s.find("Film 1").onLong!(); s.find("Film 2").onLong!();
    await settle();
    expect(s.controller.addToLibrary.mock.calls).toEqual([["-1001", 1]]);
    expect(s.host.notify).toHaveBeenCalledWith("This chat doesn't allow saving.");
    // Only posted to the channel here: the message must not claim it is in the library already.
    expect(s.host.notify).toHaveBeenCalledWith("Sent to your library channel. To see it in your library, open Cablegram on your phone.");
    expect(s.host.onPlayVideo).not.toHaveBeenCalled();
  });

  it("adds nothing without a library channel, and lets a failed add be tried again", async () => {
    const none = setup({ chosen: [chat(1)], library: false });
    await none.ok("Chat 1"); none.find("Film 1").onLong!();
    expect(none.controller.addToLibrary).not.toHaveBeenCalled();
    const failing = setup({ chosen: [chat(1)], add: async () => { throw new Error("x"); } });
    await failing.ok("Chat 1");
    failing.find("Film 1").onLong!(); await settle(); failing.find("Film 1").onLong!(); await settle();
    expect(failing.controller.addToLibrary).toHaveBeenCalledTimes(2);
    expect(failing.host.onAddedToLibrary).not.toHaveBeenCalled();
  });

  it("says when a chat can't be opened, and offers the way on", async () => {
    const s = setup({ chosen: [chat(1)], load: async () => { throw new Error("offline"); } });
    await s.ok("Chat 1");
    expect(s.container.textContent).toContain("Couldn't connect Telegram");
    expect(doc.activeElement!.textContent).toBe("Try again");
    await s.ok("Try again");
    expect(s.controller.loadChatVideos).toHaveBeenCalledTimes(2);
    expect(sectionFailure({ errorMessage: "AUTH_KEY_UNREGISTERED" }).signedOut).toBe(true);
  });

  it("goes back one screen at a time, and drops videos that arrive after Back", async () => {
    const s = setup({ chosen: [chat(1)] });
    s.find("Chat 1").onSelect!();
    expect(s.section.back()).toBe(true);
    await settle();
    expect(s.container.textContent).toContain("My Telegram chats");
    expect(s.container.textContent).not.toContain("Film 1");
    expect(s.section.back()).toBe(false);
  });
});

it("marks a discovered video as played straight from its chat, with no library source", () => {
  const t = discoveredTitle(video(7));
  expect(t.telegram).toEqual({ chatId: "-1001", messageId: 7 });
  expect(t.sources).toEqual([]);
});

import { describe, expect, it } from "vitest";
import { PlayerError } from "tv-media";
import { audioMenu, engineFailureMessage, insertCues, silentVideoNotice, trackLabel, worthReopening } from "../src/engine-adapter";

describe("a Telegram film that lost its connection", () => {
  it("names Telegram, not the phone or Cablegram", () => {
    for (const e of [new PlayerError("telegram_error", "", undefined, "stalled"), new PlayerError("source_network", "", undefined, "telegram_unreachable")]) {
      expect(engineFailureMessage(e)).toMatch(/^Telegram isn't answering/);
      expect(worthReopening(e)).toBe(true);
    }
    expect(engineFailureMessage(new PlayerError("source_network", ""))).toMatch(/Can't reach Cablegram/);
    expect(worthReopening(new PlayerError("telegram_file", "", undefined, "not_found"))).toBe(false);
  });
});

describe("trackLabel", () => {
  it("uses the language name and a distinct track name", () => {
    expect(trackLabel({ language: "eng" }, 0)).toBe("English");
    expect(trackLabel({ language: "deu", name: "Commentary" }, 1)).toBe("German · Commentary");
    expect(trackLabel({ language: "eng", name: "English" }, 0)).toBe("English");
    expect(trackLabel({ language: "xyz" }, 0)).toBe("XYZ");
    expect(trackLabel({}, 2)).toBe("Track 3");
  });
});

describe("audioMenu", () => {
  it("keeps a track this TV cannot decode in the menu, marked and not selectable", () => {
    const tracks = [{ id: 2, codec: "aac", language: null, name: null }, { id: 3, codec: "mp3", language: "per", name: null }] as never;
    expect(audioMenu(tracks, (t) => t.codec !== "mp3")).toEqual([
      { id: "emb:2", label: "Track 1" },
      { id: "emb:3", label: "Persian · MP3 (not supported on this TV)", disabled: true },
    ]);
  });
});

describe("insertCues", () => {
  it("keeps cues sorted and drops duplicates re-read after a seek", () => {
    const list: { start: number; end: number; text: string }[] = [];
    insertCues(list, [{ start: 5, end: 6, text: "b" }, { start: 1, end: 2, text: "a" }]);
    insertCues(list, [{ start: 1, end: 2, text: "a" }, { start: 3, end: 4, text: "c" }]);
    expect(list.map((c) => c.text)).toEqual(["a", "c", "b"]);
  });
});

describe("engineFailureMessage", () => {
  const err = (kind: string, status?: number, code?: string) => ({ kind, status, code }) as never;
  it("explains relay and Telegram failures, and lets format problems fall back", () => {
    expect(engineFailureMessage(err("source_http", 503, "phone_offline"))).toContain("phone isn't reachable");
    expect(engineFailureMessage(err("source_http", 429, "relay_streams_exceeded"))).toContain("Too many relay streams");
    expect(engineFailureMessage(err("source_network"))).toContain("Can't reach Cablegram");
    expect(engineFailureMessage(err("telegram_flood"))).toContain("Telegram");
    expect(engineFailureMessage(err("telegram_file", undefined, "protected"))).toContain("doesn't allow saving");
    expect(engineFailureMessage(err("telegram_file", undefined, "not_found"))).toContain("no longer available");
    expect(engineFailureMessage(err("unsupported_codec"))).toBeNull();
    expect(engineFailureMessage(err("decode"))).toBeNull();
  });
});

describe("silentVideoNotice", () => {
  it("tells the viewer only when there is sound this TV cannot decode and nothing else to hear", () => {
    expect(silentVideoNotice(0, ["ac3"])).toContain("Dolby Digital (AC-3)");
    expect(silentVideoNotice(0, ["eac3", "eac3", "dts"])).toContain("Dolby Digital Plus (E-AC-3), DTS");
    expect(silentVideoNotice(1, ["ac3"])).toBeNull();
    expect(silentVideoNotice(0, [])).toBeNull();
  });
});

import { describe, expect, it } from "vitest";
import { createApi } from "../src/api";
import { createPlaybackReporter, type PlaybackReport } from "../src/playback-reporter";
import { cueText, subtitleLanguage, subtitleTrackKeys, textTrackCues } from "../src/subtitles";

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });
const flush = () => new Promise<void>((r) => setTimeout(r, 0));

describe("tracks inside the file", () => {
  it("come down to the same language codes and keys as on Android TV", () => {
    expect(subtitleLanguage("eng")).toBe("en");
    expect(subtitleLanguage("English")).toBe("en");
    expect(subtitleLanguage("en-US")).toBe("en");
    expect(subtitleLanguage("per")).toBe("fa");
    expect(subtitleLanguage("ger")).toBe("de");
    expect(subtitleLanguage("")).toBe("und");
    expect(subtitleLanguage("Track 3")).toBe("und");
    expect(subtitleTrackKeys(["eng", "per", "en", null])).toEqual(["en:1", "fa:1", "en:2", "und:1"]);
  });

  it("a browser text track is drawn by the app, so a timing fix shifts it", () => {
    const cues = textTrackCues({ cues: [{ startTime: 12, endTime: 14, text: "<i>Later</i>" }, { startTime: 2, endTime: 4, text: "First" }] });
    expect(cues).toEqual([{ start: 2, end: 4, text: "First" }, { start: 12, end: 14, text: "Later" }]);
    // A +1.5 s fix shows "First" from 3.5 s on video time.
    expect(cueText(cues, 3 - 1.5)).toBe("");
    expect(cueText(cues, 4 - 1.5)).toBe("First");
    expect(textTrackCues({ cues: null })).toEqual([]);
  });

  it("the timing fixes come with the saved subtitles", async () => {
    const api = createApi({ base: "https://api.example", fetch: async () => json(200, {
      subtitles: [{ trackId: "s1", label: "English", content: "WEBVTT" }],
      embeddedTimings: [{ track: "en:1", offsetMs: 1500 }, { track: "bad", offsetMs: "x" }],
    }) });
    const got = await api.subtitlePlayback("item-1");
    expect(got.tracks).toEqual([{ id: "s1", label: "English · Cablegram", content: "WEBVTT" }]);
    expect(got.embeddedTimings).toEqual({ "en:1": 1500 });
    expect(await api.subtitles("item-1")).toEqual(got.tracks);
  });
});

describe("the subtitle in the playback report", () => {
  it("is sent at once when it changes during playback, and dropped when stopped", async () => {
    const sent: PlaybackReport[] = [];
    const reporter = createPlaybackReporter(async (r) => { sent.push(r); }, () => 0, 15_000, 100);
    const english = { kind: "embedded" as const, id: "emb:3", key: "en:1", language: "en", label: "English", text: true, delay_ms: 0 };
    reporter.subtitle(english);
    await flush();
    expect(sent).toHaveLength(0);
    reporter.playing("v1", null, 1_000);
    await flush();
    reporter.subtitle({ ...english, delay_ms: 1500 });
    await flush();
    reporter.subtitle({ ...english, delay_ms: 1500 });
    await flush();
    reporter.stopped();
    await flush();
    expect(sent.map((r) => r.subtitle?.delay_ms)).toEqual([0, 1500, undefined]);
    expect(sent.map((r) => r.seq)).toEqual([101, 102, 103]);
    expect(sent[1].position_ms).toBe(1_000);
  });
});

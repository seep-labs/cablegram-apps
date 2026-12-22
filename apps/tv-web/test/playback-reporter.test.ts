import { describe, expect, it } from "vitest";
import { createPlaybackReporter, type PlaybackReport } from "../src/playback-reporter";

const flush = () => new Promise<void>((r) => setTimeout(r, 0));

describe("createPlaybackReporter", () => {
  it("reports state transitions immediately and throttles steady playing refreshes", async () => {
    let now = 1_000;
    const sent: PlaybackReport[] = [];
    const reporter = createPlaybackReporter(async (r) => { sent.push(r); }, () => now, 15_000, 100);

    reporter.playing("v1", "o1", 5_000, 80);
    await flush();
    expect(sent).toEqual([{ state: "playing", video_id: "v1", origin_id: "o1", position_ms: 5_000, volume: 80, seq: 101 }]);

    // Within 15s: ignored for same state & video.
    now += 10_000;
    reporter.playing("v1", "o1", 15_000, 80);
    await flush();
    expect(sent).toHaveLength(1);

    // Past 15s: refreshes position.
    now += 6_000;
    reporter.playing("v1", "o1", 21_000, 75);
    await flush();
    expect(sent).toHaveLength(2);
    expect(sent[1]).toEqual({ state: "playing", video_id: "v1", origin_id: "o1", position_ms: 21_000, volume: 75, seq: 102 });

    // Pause goes out immediately.
    reporter.paused("v1", "o1", 21_500);
    await flush();
    expect(sent).toHaveLength(3);
    expect(sent[2]).toEqual({ state: "paused", video_id: "v1", origin_id: "o1", position_ms: 21_500, seq: 103 });

    // Stop goes out once and deduplicates repeat stops.
    reporter.stopped();
    reporter.stopped();
    await flush();
    expect(sent).toHaveLength(4);
    expect(sent[3]).toEqual({ state: "stopped", seq: 104 });
  });

  it("conflates bursts while a previous send is in flight", async () => {
    let release!: () => void;
    const firstGate = new Promise<void>((r) => { release = r; });
    const sent: PlaybackReport[] = [];
    const reporter = createPlaybackReporter(async (r) => {
      sent.push(r);
      if (sent.length === 1) await firstGate;
    }, () => 1_000, 15_000, 1);

    reporter.playing("v1", null, 0);
    reporter.paused("v1", null, 1_000);
    reporter.stopped();
    release();
    await flush();
    await flush();
    expect(sent.map((r) => [r.state, r.seq])).toEqual([["playing", 2], ["stopped", 4]]);
  });

  it("refresh resends a paused report only after the refresh interval, never a stop", async () => {
    let now = 1_000;
    const sent: PlaybackReport[] = [];
    const reporter = createPlaybackReporter(async (r) => { sent.push(r); }, () => now, 15_000, 10);

    reporter.refresh();
    reporter.paused("v1", "o1", 2_000, 40);
    reporter.refresh();
    await flush();
    expect(sent).toEqual([{ state: "paused", video_id: "v1", origin_id: "o1", position_ms: 2_000, volume: 40, seq: 11 }]);

    now += 15_000;
    reporter.refresh();
    await flush();
    expect(sent[1]).toEqual({ state: "paused", video_id: "v1", origin_id: "o1", position_ms: 2_000, volume: 40, seq: 12 });

    reporter.stopped();
    now += 15_000;
    reporter.refresh();
    await flush();
    expect(sent.map((r) => r.state)).toEqual(["paused", "paused", "stopped"]);
  });
});

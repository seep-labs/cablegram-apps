import { describe, expect, it } from "vitest";
import { Mp4Demuxer } from "../src/demux/mp4";
import type { Sample } from "../src/demux/types";
import { FileSource, hasFixture, fixturePath, loadProbe } from "./helpers";
import { MemorySource } from "../src/source/memory";
import { readFileSync } from "node:fs";

const MP4S = ["mp4-faststart.mp4", "mp4-moov-end.mp4", "mp4-tx3g.mp4", "mp4-hevc.mp4", "mp4-ac3.mp4", "mp4-late-video.mp4", "mp4-late-audio.mp4"];

async function readAll(d: Mp4Demuxer): Promise<Sample[]> {
  const all: Sample[] = [];
  for (let b = await d.next(256 * 1024); b; b = await d.next(256 * 1024)) all.push(...b);
  return all;
}

describe.each(MP4S.filter(hasFixture))("mp4 demuxer: %s", (name) => {
  it("matches ffprobe packet by packet", async () => {
    const d = new Mp4Demuxer(new FileSource(fixturePath(name)));
    const info = await d.init();
    const probe = loadProbe(name);
    expect(info.tracks).toHaveLength(probe.streams.length);

    const samples = await readAll(d);
    for (const [i, stream] of probe.streams.entries()) {
      // tracks are in file order, like ffprobe's stream indexes
      const track = info.tracks[i];
      const want = probe.packets.filter((p) => p.stream_index === stream.index);
      let got = samples.filter((s) => s.trackId === track.id);
      // the file ends with an empty gap sample that ffprobe does not list
      if (track.kind === "subtitle") got = got.slice(0, want.length);
      expect(got.length, `${name} stream ${i} count`).toBe(want.length);
      for (const [k, p] of want.entries()) {
        const s = got[k];
        if (s.dts !== p.dts || s.pts !== p.pts || s.data.length !== Number(p.size) || s.keyframe !== p.flags.startsWith("K")) {
          throw new Error(`${name} stream ${i} packet ${k}: got dts=${s.dts} pts=${s.pts} size=${s.data.length} key=${s.keyframe}, ffprobe ${JSON.stringify(p)}`);
        }
      }
    }
  });

  it("describes the tracks", async () => {
    const info = await new Mp4Demuxer(new FileSource(fixturePath(name))).init();
    expect(info.duration).toBeGreaterThan(11);
    expect(info.duration).toBeLessThan(13);
    const video = info.tracks.find((t) => t.kind === "video")!;
    expect(video.width).toBe(320);
    expect(video.height).toBe(180);
    expect(video.config?.length).toBeGreaterThan(4);
    expect(video.codec).toBe(name.includes("hevc") ? "hevc" : "h264");
    const audio = info.tracks.find((t) => t.kind === "audio")!;
    expect(audio.codec).toBe(name.includes("ac3") ? "ac3" : "aac");
    expect(audio.sampleRate).toBe(48000);
    expect(audio.channels).toBe(name.includes("ac3") ? 1 : 1);
    expect(audio.config?.length).toBeGreaterThan(0);
  });
});

const u32 = (n: number) => { const b = Buffer.alloc(4); b.writeUInt32BE(n >>> 0); return b; };
const box = (type: string, ...parts: Buffer[]) => { const body = Buffer.concat(parts); return Buffer.concat([u32(body.length + 8), Buffer.from(type, "latin1"), body]); };

/** The file with this edit list on its [n]th track: entries are [duration in seconds, media time in track ticks]. */
function withEdits(name: string, n: number, edits: Array<[number, number]>, version = 0): Uint8Array {
  const file = readFileSync(fixturePath(name));
  const boxes = (b: Buffer) => { const out: Array<{ type: string; at: number; body: Buffer }> = []; for (let p = 0; p < b.length; p += b.readUInt32BE(p)) out.push({ type: b.toString("latin1", p + 4, p + 8), at: p, body: b.subarray(p + 8, p + b.readUInt32BE(p)) }); return out; };
  const wide = (v: number) => (version ? Buffer.concat([u32(v < 0 ? -1 : 0), u32(v)]) : u32(v));
  const moov = boxes(file).find((b) => b.type === "moov")!;
  const mvhd = boxes(moov.body).find((b) => b.type === "mvhd")!.body;
  const perSec = mvhd.readUInt32BE(mvhd[0] ? 20 : 12);
  const elst = box("elst", u32(version << 24), u32(edits.length), ...edits.flatMap(([d, m]) => [wide(d * perSec), wide(m), u32(0x10000)]));
  let trak = -1;
  const changed = box("moov", ...boxes(moov.body).map((b) => (b.type === "trak" && ++trak === n
    ? box("trak", ...boxes(b.body).filter((c) => c.type !== "edts").map((c) => box(c.type, c.body)), box("edts", elst)) : box(b.type, b.body))));
  const out = Buffer.concat([file, changed]); // at the end, so the samples stay where they are
  out.write("free", moov.at + 4, "latin1");
  return new Uint8Array(out);
}

describe.skipIf(!hasFixture("mp4-tx3g.mp4"))("tracks that start late", () => {
  const cuesWith = async (edits: Array<[number, number]>, version?: number) => {
    const bytes = withEdits("mp4-tx3g.mp4", 2, edits, version);
    const d = new Mp4Demuxer(new MemorySource(bytes));
    const info = await d.init();
    const sub = info.tracks.find((t) => t.kind === "subtitle")!;
    return (await readAll(d)).filter((s) => s.trackId === sub.id && s.cue).map((s) => Math.round(s.cue!.start * 100) / 100);
  };

  it("shows subtitles later by the track's delay, also with several empty edits", async () => {
    const usual = await cuesWith([[12, 0]]);
    expect(usual[0]).toBe(1);
    const later = usual.map((t) => t + 2.5);
    expect(await cuesWith([[2.5, -1], [12, 0]])).toEqual(later);
    expect(await cuesWith([[2.5, -1], [12, 0]], 1)).toEqual(later);
    expect(await cuesWith([[1, -1], [1.5, -1], [12, 0]])).toEqual(later);
  });

  it.skipIf(!hasFixture("mp4-late-video.mp4"))("says when a late track starts", async () => {
    const starts = async (name: string) => (await new Mp4Demuxer(new FileSource(fixturePath(name))).init()).tracks.map((t) => Math.round(t.start! * 10) / 10);
    expect(await starts("mp4-late-video.mp4")).toEqual([3, 0]);
    expect(await starts("mp4-late-audio.mp4")).toEqual([0, 3]);
    expect(await starts("mp4-faststart.mp4")).toEqual([0, 0]);
  });
});

describe("mp4 demuxer details", () => {
  it.skipIf(!hasFixture("mp4-moov-end.mp4"))("finds a moov at the end with few reads", async () => {
    const src = new FileSource(fixturePath("mp4-moov-end.mp4"));
    await new Mp4Demuxer(src).init();
    expect(src.reads.length).toBeLessThan(8);
  });

  it.skipIf(!hasFixture("mp4-faststart.mp4"))("seeks to the keyframe at or before the target", async () => {
    const d = new Mp4Demuxer(new FileSource(fixturePath("mp4-faststart.mp4")));
    const info = await d.init();
    const video = info.tracks.find((t) => t.kind === "video")!;
    const audio = info.tracks.find((t) => t.kind === "audio")!;
    const t = await d.seek(7.3); // keyframes every 25 frames = 1 s
    expect(t).toBe(7);
    const batch = (await d.next(64 * 1024))!;
    const firstVideo = batch.find((s) => s.trackId === video.id)!;
    expect(firstVideo.keyframe).toBe(true);
    expect(firstVideo.pts / video.timescale).toBeCloseTo(7, 3);
    const firstAudio = batch.find((s) => s.trackId === audio.id)!;
    expect(firstAudio.dts / audio.timescale).toBeGreaterThanOrEqual(7 - 0.001);
    expect(firstAudio.dts / audio.timescale).toBeLessThan(7.1);
  });

  it.skipIf(!hasFixture("mp4-faststart.mp4"))("reads only the enabled tracks", async () => {
    const d = new Mp4Demuxer(new FileSource(fixturePath("mp4-faststart.mp4")));
    const info = await d.init();
    const video = info.tracks.find((t) => t.kind === "video")!;
    d.setEnabledTracks([video.id]);
    const samples = await readAll(d);
    expect(new Set(samples.map((s) => s.trackId))).toEqual(new Set([video.id]));
  });

  it.skipIf(!hasFixture("mp4-tx3g.mp4"))("turns tx3g samples into cues", async () => {
    const d = new Mp4Demuxer(new FileSource(fixturePath("mp4-tx3g.mp4")));
    const info = await d.init();
    const sub = info.tracks.find((t) => t.kind === "subtitle")!;
    expect(sub.codec).toBe("tx3g");
    const cues = (await readAll(d)).filter((s) => s.trackId === sub.id && s.cue).map((s) => s.cue!);
    expect(cues.map((c) => c.text)).toEqual(["Hello world", "Second line\nwith a break"]);
    expect(cues[0].start).toBeCloseTo(1, 2);
    expect(cues[0].end).toBeCloseTo(3, 2);
  });
});

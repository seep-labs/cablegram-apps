// Glue between the tv-media engine and the player screen: turns the engine's tracks into menu entries, keeps the
// embedded subtitle cues sorted for drawing, and maps engine errors to the app's wording.
import { createPlayer, HttpRangeSource, SourceError } from "tv-media";
import type { ByteSource, Player, PlayerError, Track } from "tv-media";
import { relayMessage } from "./api";
import type { HudTrack } from "./hud";
import type { Cue } from "./subtitles";

const LANGUAGES: Record<string, string> = {
  eng: "English", deu: "German", ger: "German", fra: "French", fre: "French", spa: "Spanish", ita: "Italian",
  por: "Portuguese", rus: "Russian", jpn: "Japanese", kor: "Korean", zho: "Chinese", chi: "Chinese", ara: "Arabic",
  tur: "Turkish", nld: "Dutch", dut: "Dutch", pol: "Polish", swe: "Swedish", fas: "Persian", per: "Persian",
  hin: "Hindi", ukr: "Ukrainian", ces: "Czech", cze: "Czech", ell: "Greek", gre: "Greek", heb: "Hebrew",
};

export const EMBEDDED = "emb:";

const CODEC_NAMES: Record<string, string> = { ac3: "Dolby Digital (AC-3)", eac3: "Dolby Digital Plus (E-AC-3)", dts: "DTS", truehd: "Dolby TrueHD", flac: "FLAC", mp3: "MP3", opus: "Opus", aac: "AAC" };

/** What the viewer is told when the file has sound but this TV cannot decode any of it; null when there is nothing to say. */
export function silentVideoNotice(playable: number, unplayable: string[]): string | null {
  if (playable > 0 || unplayable.length === 0) return null;
  const names = unplayable.map((c) => CODEC_NAMES[c.toLowerCase()] ?? c).filter((n, i, all) => all.indexOf(n) === i);
  return `This TV can't play this video's sound (${names.join(", ")}). The picture plays without it.`;
}

/** "English · Commentary" from a track's language and name; falls back to "Track 2". */
export function trackLabel(t: { language?: string; name?: string }, position: number): string {
  const lang = t.language ? LANGUAGES[t.language.toLowerCase()] ?? t.language.toUpperCase() : "";
  const name = t.name && t.name.toLowerCase() !== lang.toLowerCase() ? t.name : "";
  return [lang, name].filter(Boolean).join(" · ") || `Track ${position + 1}`;
}

/**
 * Every audio track in the file, in file order. One this TV cannot decode is listed but not selectable, with the reason,
 * so a track the phone plays does not just vanish (MP3 on Samsung's 2019 TVs, AC-3 on some others).
 */
export function audioMenu(tracks: Array<Pick<Track, "id" | "codec" | "language" | "name">>, canPlay: (t: Pick<Track, "codec">) => boolean): HudTrack[] {
  return tracks.map((t, i) => {
    const label = trackLabel({ language: t.language ?? undefined, name: t.name ?? undefined }, i);
    if (canPlay(t)) return { id: EMBEDDED + t.id, label };
    return { id: EMBEDDED + t.id, label: `${label} · ${CODEC_NAMES[t.codec.toLowerCase()] ?? t.codec} (not supported on this TV)`, disabled: true };
  });
}

/** Inserts keeping the list sorted by start time; cues re-read after a seek are ignored. */
export function insertCues(list: Cue[], fresh: Cue[]): void {
  for (const c of fresh) {
    let i = list.length;
    while (i > 0 && list[i - 1].start > c.start) i--;
    if (i > 0 && list[i - 1].start === c.start && list[i - 1].text === c.text) continue;
    list.splice(i, 0, { start: c.start, end: c.end, text: c.text });
  }
}

export interface EngineHandle {
  player: Player;
  audioTracks(): HudTrack[];
  selectedAudio(): string | null;
  selectAudio(id: string): void;
  /** Text subtitles inside the file, ids "emb:<track id>". */
  subtitleTracks(): HudTrack[];
  /** The same tracks' languages, in the same order, for their timing-fix keys. */
  subtitleLanguages(): Array<string | null>;
  cues(id: string): Cue[];
  destroy(): void;
}

export interface EngineEvents {
  onError(e: PlayerError): void;
}

/** A source that is only created when the engine opens it (Telegram needs a connection first). */
export function lazySource(create: () => Promise<ByteSource>): ByteSource {
  let inner: ByteSource | null = null;
  let closed = false;
  return {
    get size() { return inner ? inner.size : null; },
    async open() {
      const made = await create();
      if (closed) { made.close(); throw new SourceError("source_aborted", "closed before it opened"); }
      inner = made;
      await made.open();
    },
    read(offset, length, signal) {
      if (!inner) throw new SourceError("source_network", "source is not open");
      return inner.read(offset, length, signal);
    },
    close() { closed = true; inner?.close(); },
  };
}

/** [source] is a URL for HTTP range reads, or a ready ByteSource (Telegram). */
export function openEngine(video: HTMLVideoElement, source: string | ByteSource, startAt: number, events: EngineEvents): EngineHandle {
  const player = createPlayer(video, typeof source === "string" ? new HttpRangeSource(source) : source, { startAt: startAt > 0 ? startAt : undefined });
  const cues = new Map<string, Cue[]>();
  player.on("cues", (trackId, fresh) => {
    const key = EMBEDDED + trackId;
    let list = cues.get(key);
    if (!list) cues.set(key, (list = []));
    insertCues(list, fresh);
  });
  player.on("error", events.onError);
  return {
    player,
    audioTracks: () => audioMenu(player.audioTracks, (t) => player.canPlay(t as Track)),
    selectedAudio: () => (player.currentAudio ? EMBEDDED + player.currentAudio.id : null),
    selectAudio: (id) => { void player.selectAudio(Number(id.slice(EMBEDDED.length))).catch(() => undefined); },
    subtitleTracks: () => player.subtitleTracks.map((t: Track, i: number) => ({ id: EMBEDDED + t.id, label: `${trackLabel(t, i)} · in file` })),
    subtitleLanguages: () => player.subtitleTracks.map((t: Track) => t.language ?? null),
    cues: (id) => cues.get(id) ?? [],
    destroy: () => player.destroy(),
  };
}

const TELEGRAM_QUIET = "Telegram isn't answering. Check the TV's internet connection, then try again.";

/** A film that was playing from Telegram and lost it: opening the stream once more may bring it back. */
export const worthReopening = (e: Pick<PlayerError, "kind" | "code">): boolean =>
  e.code === "stalled" || e.code === "telegram_unreachable";

/** What to tell the viewer, or null when the engine failed in a way plain <video> might still survive. */
export function engineFailureMessage(e: PlayerError, telegramThroughPhone = false): string | null {
  switch (e.kind) {
    case "source_http": return relayMessage(e.status ?? null, e.code, telegramThroughPhone);
    case "source_network": return e.code === "telegram_unreachable" ? TELEGRAM_QUIET : relayMessage(null, undefined);
    case "telegram_flood": return "Telegram is limiting downloads right now. Try again in a few minutes.";
    case "telegram_auth":
      if (e.code === "telegram_direct_not_allowed") return "Direct Telegram playback isn't turned on for this TV.";
      if (e.code === "no_session") return "Telegram isn't set up on this TV yet.";
      return "This TV isn't signed in to Telegram any more.";
    case "telegram_file":
      if (e.code === "protected") return "This Telegram channel doesn't allow saving its videos, so Cablegram can't play them.";
      return "This video is no longer available in Telegram.";
    case "telegram_error": return e.code === "stalled" ? TELEGRAM_QUIET : "Telegram couldn't deliver this video.";
    default: return null; // unsupported_*, decode, malformed, buffer: fall back to the plain player
  }
}

// Cablegram subtitles: the track a person picked and synchronized on the phone, delivered inline as WebVTT with the
// playback (GET /api/subtitles/playback/item/:id). The player draws them itself instead of using <track>: a blob or
// cross-origin track is unreliable on old TV browsers, and drawing them keeps the look the same on every TV.

export interface SmartSubtitle { id: string; label: string; content: string }
export interface Cue { start: number; end: number; text: string }

const TIME = /(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})/;

function seconds(stamp: string): number | null {
  const m = TIME.exec(stamp);
  if (!m) return null;
  return (m[1] ? +m[1] : 0) * 3600 + +m[2] * 60 + +m[3] + +(m[4] + "00").slice(0, 3) / 1000;
}

/** WebVTT (or SRT) to cues, sorted by start. Styling tags are dropped; line breaks are kept. */
export function parseVtt(text: string): Cue[] {
  const cues: Cue[] = [];
  const blocks = text.replace(/\r\n?/g, "\n").split(/\n{2,}/);
  for (const block of blocks) {
    const lines = block.split("\n");
    const at = lines.findIndex((l) => l.indexOf("-->") >= 0);
    if (at < 0) continue;
    const [from, to] = lines[at].split("-->");
    const start = seconds(from), end = seconds(to);
    if (start == null || end == null) continue;
    const body = lines.slice(at + 1).join("\n").replace(/<[^>]*>/g, "").replace(/&amp;/g, "&").replace(/&lt;/g, "<")
      .replace(/&gt;/g, ">").replace(/&nbsp;/g, " ").trim();
    if (body) cues.push({ start, end, text: body });
  }
  return cues.sort((a, b) => a.start - b.start);
}

/** The text showing at [time] (seconds); overlapping cues are joined. */
export function cueText(cues: Cue[], time: number): string {
  let lo = 0, hi = cues.length;
  while (lo < hi) { const mid = (lo + hi) >> 1; if (cues[mid].start <= time) lo = mid + 1; else hi = mid; }
  const out: string[] = [];
  // Cues are short; look back a few in case an earlier, longer one still covers [time].
  for (let i = lo - 1; i >= 0 && i >= lo - 8; i--) if (cues[i].end > time) out.unshift(cues[i].text);
  return out.join("\n");
}

const KEY = "cablegram.tv.subtitles";

/** The viewer's subtitle choice for one video: Off, or which Cablegram subtitle it was made for. */
export interface SubtitleChoice { off: boolean; smartId?: string }

function readAll(): Record<string, SubtitleChoice> {
  try { return JSON.parse(localStorage.getItem(KEY) || "{}") || {}; } catch { return {}; }
}

export function savedChoice(videoId: string): SubtitleChoice | undefined { return readAll()[videoId]; }

export function saveChoice(videoId: string, choice: SubtitleChoice) {
  const all = readAll();
  all[videoId] = choice;
  try { localStorage.setItem(KEY, JSON.stringify(all)); } catch { /* storage blocked */ }
}

/**
 * Whether to start with the Cablegram subtitle on, as the Android TV app does: one the person just added or changed
 * shows even over an older "Off" for this video; once they choose again for that subtitle, that choice is kept.
 */
export function startWithSmart(smart: SmartSubtitle | undefined, saved: SubtitleChoice | undefined): boolean {
  if (!smart) return false;
  if (!saved || saved.smartId !== smart.id) return true;
  return !saved.off;
}

// ---- How subtitles look: one style per profile, kept on the server (PATCH api/profiles/:id/subtitle-style) so the
// phone and every TV share it. The same values and defaults as the Android TV app and the phones.

export const SUBTITLE_SIZES = ["small", "medium", "large", "x_large"] as const;
export const SUBTITLE_COLORS = ["white", "yellow", "cyan", "green"] as const;
export const SUBTITLE_BACKGROUNDS = ["none", "translucent", "solid"] as const;
export const SUBTITLE_EDGES = ["none", "outline", "shadow"] as const;

export interface SubtitleStyle {
  size: (typeof SUBTITLE_SIZES)[number];
  color: (typeof SUBTITLE_COLORS)[number];
  background: (typeof SUBTITLE_BACKGROUNDS)[number];
  edge: (typeof SUBTITLE_EDGES)[number];
  bold: boolean;
}

/** The look before styles existed: white, outlined, on a light box. */
export const DEFAULT_SUBTITLE_STYLE: SubtitleStyle = { size: "medium", color: "white", background: "translucent", edge: "outline", bold: false };

export const SUBTITLE_STYLE_LABELS: Record<string, string> = {
  small: "Small", medium: "Medium", large: "Large", x_large: "Extra large",
  white: "White", yellow: "Yellow", cyan: "Cyan", green: "Green",
  none: "None", translucent: "Semi-transparent", solid: "Solid",
  outline: "Outline", shadow: "Drop shadow",
};

function pick<T extends string>(options: readonly T[], value: unknown, fallback: T): T {
  return options.indexOf(value as T) >= 0 ? (value as T) : fallback;
}

/** From the server's `subtitle_style`: null or missing means the defaults, and an unknown value that field's default. */
export function parseSubtitleStyle(raw: unknown): SubtitleStyle {
  const o = (raw && typeof raw === "object" ? raw : {}) as Record<string, unknown>;
  const d = DEFAULT_SUBTITLE_STYLE;
  return {
    size: pick(SUBTITLE_SIZES, o.size, d.size),
    color: pick(SUBTITLE_COLORS, o.color, d.color),
    background: pick(SUBTITLE_BACKGROUNDS, o.background, d.background),
    edge: pick(SUBTITLE_EDGES, o.edge, d.edge),
    bold: typeof o.bold === "boolean" ? o.bold : d.bold,
  };
}

export function sameSubtitleStyle(a: SubtitleStyle, b: SubtitleStyle): boolean {
  return a.size === b.size && a.color === b.color && a.background === b.background && a.edge === b.edge && a.bold === b.bold;
}

export type SubtitleStyleField = keyof SubtitleStyle;

/** The next value of one field, wrapping around; the player's settings rows step through them with Left / Right. */
export function cycleSubtitleStyle(style: SubtitleStyle, field: SubtitleStyleField, delta: number): SubtitleStyle {
  if (field === "bold") return { ...style, bold: !style.bold };
  const options: readonly string[] = field === "size" ? SUBTITLE_SIZES : field === "color" ? SUBTITLE_COLORS
    : field === "background" ? SUBTITLE_BACKGROUNDS : SUBTITLE_EDGES;
  const i = options.indexOf(style[field]);
  const next = options[(i + delta + options.length) % options.length];
  return { ...style, [field]: next } as SubtitleStyle;
}

export function subtitleStyleValue(style: SubtitleStyle, field: SubtitleStyleField): string {
  return field === "bold" ? (style.bold ? "On" : "Off") : SUBTITLE_STYLE_LABELS[style[field]];
}

const FONT_PX: Record<SubtitleStyle["size"], number> = { small: 40, medium: 52, large: 66, x_large: 80 };
const COLOR_CSS: Record<SubtitleStyle["color"], string> = { white: "#fff", yellow: "#ffe94d", cyan: "#5ff4ff", green: "#7dff7a" };
const BACKGROUND_CSS: Record<SubtitleStyle["background"], string> = { none: "transparent", translucent: "rgba(0,0,0,.35)", solid: "#000" };
const EDGE_CSS: Record<SubtitleStyle["edge"], string> = {
  none: "none",
  outline: "0 0 4px #000, 2px 2px 2px #000, -2px -2px 2px #000, 2px -2px 2px #000, -2px 2px 2px #000",
  shadow: "3px 3px 4px rgba(0,0,0,.9)",
};

/** The CSS for one subtitle line (the box around the text and the text itself). */
export function subtitleStyleCss(style: SubtitleStyle): Record<string, string> {
  return {
    fontSize: `${FONT_PX[style.size]}px`,
    color: COLOR_CSS[style.color],
    background: BACKGROUND_CSS[style.background],
    textShadow: EDGE_CSS[style.edge],
    fontWeight: style.bold ? "700" : "500",
  };
}

export function applySubtitleStyle(el: HTMLElement, style: SubtitleStyle) {
  const css = subtitleStyleCss(style);
  for (const key in css) (el.style as unknown as Record<string, string>)[key] = css[key];
}

/** Two-letter code, ISO 639-2 codes (terminology and bibliographic) and English name; Android TV has the same table. */
const LANGUAGE_TABLE = [
  "en eng English", "fa fas per Persian", "ar ara Arabic", "de deu ger German", "fr fra fre French",
  "es spa Spanish", "it ita Italian", "pt por Portuguese", "ru rus Russian", "tr tur Turkish", "nl nld dut Dutch",
  "sv swe Swedish", "no nor Norwegian", "nb nob Bokmål", "da dan Danish", "fi fin Finnish", "pl pol Polish",
  "cs ces cze Czech", "sk slk slo Slovak", "hu hun Hungarian", "ro ron rum Romanian", "bg bul Bulgarian",
  "el ell gre Greek", "he heb Hebrew", "hi hin Hindi", "ur urd Urdu", "bn ben Bengali", "zh zho chi Chinese",
  "ja jpn Japanese", "ko kor Korean", "th tha Thai", "vi vie Vietnamese", "id ind Indonesian", "ms msa may Malay",
  "uk ukr Ukrainian", "hr hrv Croatian", "sr srp Serbian", "sl slv Slovenian", "et est Estonian", "lv lav Latvian",
  "lt lit Lithuanian", "ku kur Kurdish", "ps pus Pashto", "hy hye arm Armenian", "ka kat geo Georgian",
  "az aze Azerbaijani", "sq sqi alb Albanian", "mk mkd mac Macedonian", "is isl ice Icelandic", "ca cat Catalan",
  "eu eus baq Basque", "gl glg Galician", "ta tam Tamil", "te tel Telugu", "ml mal Malayalam", "tl tgl Tagalog",
];
const LANGUAGE_CODES: Record<string, string> = (() => {
  const out: Record<string, string> = {};
  for (const row of LANGUAGE_TABLE) {
    const parts = row.split(" ");
    for (const code of parts.slice(0, -1)) out[code] = parts[0];
    out[parts[parts.length - 1].toLowerCase()] = parts[0];
  }
  return out;
})();

/** A two-letter code where one is known ("eng", "English", "en-US" → "en"), another code as given, otherwise "und". */
export function subtitleLanguage(raw: string | null | undefined): string {
  const v = (raw ?? "").trim().toLowerCase();
  if (!v) return "und";
  if (LANGUAGE_CODES[v]) return LANGUAGE_CODES[v];
  const base = v.split(/[-_]/)[0];
  if (LANGUAGE_CODES[base]) return LANGUAGE_CODES[base];
  return /^[a-z]{2,3}$/.test(base) && base !== "und" ? base : "und";
}

/**
 * The key a timing fix for a track inside the file is saved under: its language and its place among the file's tracks
 * in that language ("en:1", "en:2", "und:1"). Android TV builds the same keys, so a fix made on one TV is used by all.
 */
export function subtitleTrackKeys(languages: Array<string | null | undefined>): string[] {
  const seen: Record<string, number> = {};
  return languages.map((raw) => {
    const code = subtitleLanguage(raw);
    const n = (seen[code] ?? 0) + 1;
    seen[code] = n;
    return `${code}:${Math.min(n, 99)}`;
  });
}

/** A browser text track's cues, for the app to draw them in the profile's look and with a timing fix. */
export function textTrackCues(track: { cues: ArrayLike<{ startTime: number; endTime: number; text?: string }> | null }): Cue[] {
  const list = track.cues;
  if (!list) return [];
  const out: Cue[] = [];
  for (let i = 0; i < list.length; i++) {
    const c = list[i];
    const text = (c.text ?? "").replace(/<[^>]*>/g, "");
    if (text) out.push({ start: c.startTime, end: c.endTime, text });
  }
  return out.sort((a, b) => a.start - b.start);
}

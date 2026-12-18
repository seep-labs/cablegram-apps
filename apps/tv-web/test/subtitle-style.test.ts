import { describe, expect, it } from "vitest";
import { reduceHud, initialHud, type HudContext } from "../src/hud";
import {
  cycleSubtitleStyle, DEFAULT_SUBTITLE_STYLE, parseSubtitleStyle, sameSubtitleStyle, subtitleStyleCss, subtitleStyleValue,
} from "../src/subtitles";

describe("subtitle style", () => {
  it("reads the server's style, with defaults for null, missing or unknown values", () => {
    expect(parseSubtitleStyle(null)).toEqual(DEFAULT_SUBTITLE_STYLE);
    expect(parseSubtitleStyle({ size: "large", color: "yellow", background: "solid", edge: "shadow", bold: true }))
      .toEqual({ size: "large", color: "yellow", background: "solid", edge: "shadow", bold: true });
    expect(parseSubtitleStyle({ size: "huge", color: "yellow", bold: "yes" }))
      .toEqual({ ...DEFAULT_SUBTITLE_STYLE, color: "yellow" });
  });

  it("steps each field both ways and wraps around", () => {
    const s = DEFAULT_SUBTITLE_STYLE;
    expect(cycleSubtitleStyle(s, "size", 1).size).toBe("large");
    expect(cycleSubtitleStyle(s, "size", -1).size).toBe("small");
    expect(cycleSubtitleStyle({ ...s, size: "x_large" }, "size", 1).size).toBe("small");
    expect(cycleSubtitleStyle(s, "color", -1).color).toBe("green");
    expect(cycleSubtitleStyle(s, "bold", -1).bold).toBe(true);
    expect(sameSubtitleStyle(cycleSubtitleStyle(cycleSubtitleStyle(s, "edge", 1), "edge", -1), s)).toBe(true);
  });

  it("keeps today's look as the default and maps every value to CSS", () => {
    const css = subtitleStyleCss(DEFAULT_SUBTITLE_STYLE);
    expect(css).toMatchObject({ fontSize: "52px", color: "#fff", background: "rgba(0,0,0,.35)", fontWeight: "500" });
    expect(subtitleStyleCss({ ...DEFAULT_SUBTITLE_STYLE, background: "none", edge: "none", bold: true }))
      .toMatchObject({ background: "transparent", textShadow: "none", fontWeight: "700" });
    expect(subtitleStyleValue({ ...DEFAULT_SUBTITLE_STYLE, size: "x_large" }, "size")).toBe("Extra large");
  });
});

describe("player settings rows", () => {
  const ctx: HudContext = {
    isPlaying: true, positionMs: 0, durationMs: 1000, audioTracks: [], subtitleTracks: [],
    selectedAudioId: null, selectedSubtitleId: null, speed: 1, aspect: "Fit",
  };
  it("Left / Right and OK on a subtitle-look row step that field", () => {
    const open = { ...initialHud, controlsVisible: true, overlay: "playerSettings" as const, settingsRow: "aspect" as const };
    const [down] = reduceHud(open, "down", 0, ctx);
    expect(down.settingsRow).toBe("subSize");
    expect(reduceHud(down, "left", 0, ctx)[1]).toEqual([{ type: "subtitleStyle", field: "size", delta: -1 }]);
    expect(reduceHud(down, "ok", 0, ctx)[1]).toEqual([{ type: "subtitleStyle", field: "size", delta: 1 }]);
    const [last] = reduceHud({ ...open, settingsRow: "subBold" }, "down", 0, ctx);
    expect(last.settingsRow).toBe("subBold");
    expect(reduceHud(open, "ok", 0, ctx)[1]).toEqual([]);
  });
});

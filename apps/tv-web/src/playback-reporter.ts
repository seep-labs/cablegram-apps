/**
 * CAB-57: tells the server what the player is doing, so the phone's Library and Remote follow a title playing,
 * paused or stopped on a web TV (LG/Samsung/browser). Changes go out immediately; while playing, the position
 * refreshes every `refreshMs`, and `refresh()` keeps a paused report fresh too. Reports serialize one at a time and only the newest waiting report is sent.
 */
export interface PlaybackReport {
  state: "playing" | "paused" | "stopped";
  video_id?: string | null;
  origin_id?: string | null;
  position_ms?: number;
  volume?: number;
  seq: number;
}

export interface PlaybackReporter {
  playing(videoId: string, originId: string | null, positionMs: number, volume?: number): void;
  paused(videoId: string, originId: string | null, positionMs: number, volume?: number): void;
  stopped(): void;
  /**
   * Sends the last report again (new sequence) once `refreshMs` has passed, so the server's copy stays fresh while a
   * title sits paused: the phone treats an old playing or paused report as a player that is gone (#249).
   */
  refresh(): void;
}

export const PLAYBACK_REFRESH_MS = 15_000;

export function createPlaybackReporter(
  send: (report: PlaybackReport) => Promise<void>,
  nowMs: () => number = () => Date.now(),
  refreshMs: number = PLAYBACK_REFRESH_MS,
  initialSeq: number = Date.now(),
): PlaybackReporter {
  let seq = initialSeq;
  let last: PlaybackReport | null = null;
  let lastQueuedAt = 0;
  let pending: PlaybackReport | null = null;
  let sending = false;

  async function pump() {
    if (sending) return;
    sending = true;
    try {
      while (pending) {
        const next = pending;
        pending = null;
        try { await send(next); } catch { /* next change or refresh will try again */ }
      }
    } finally {
      sending = false;
    }
  }

  function report(
    state: PlaybackReport["state"],
    videoId: string | null,
    originId: string | null,
    positionMs?: number,
    volume?: number,
  ) {
    const changed = last === null || last.state !== state || (last.video_id ?? null) !== videoId;
    if (!changed && (state === "stopped" || nowMs() - lastQueuedAt < refreshMs)) return;
    const next: PlaybackReport = {
      state,
      ...(videoId != null ? { video_id: videoId } : {}),
      ...(originId != null ? { origin_id: originId } : {}),
      ...(positionMs != null ? { position_ms: Math.max(0, Math.round(positionMs)) } : {}),
      ...(volume != null ? { volume: Math.max(0, Math.min(100, Math.round(volume))) } : {}),
      seq: ++seq,
    };
    last = next;
    lastQueuedAt = nowMs();
    pending = next;
    void pump();
  }

  return {
    playing: (videoId, originId, positionMs, volume) => report("playing", videoId, originId, positionMs, volume),
    paused: (videoId, originId, positionMs, volume) => report("paused", videoId, originId, positionMs, volume),
    stopped: () => report("stopped", null, null),
    refresh: () => {
      if (!last || last.state === "stopped" || nowMs() - lastQueuedAt < refreshMs) return;
      const next: PlaybackReport = { ...last, seq: ++seq };
      last = next;
      lastQueuedAt = nowMs();
      pending = next;
      void pump();
    },
  };
}

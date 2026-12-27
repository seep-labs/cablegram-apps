import type { SubtitleStyle } from "./subtitles";
export interface DeviceSession { sessionId: string; pin: string; pairingToken: string; expiresAt: string }
export interface PairingStatus { status: string; accessToken?: string; lanCapability?: string }
export interface Profile {
  id: string; name: string; pinSet: boolean; avatarUrl?: string;
  /** How this profile's subtitles look on every TV; the defaults when the server has none. */
  subtitleStyle: SubtitleStyle;
}
export interface Source {
  kind?: string; originIdentity?: string; isPrivate: boolean; servingDeviceId?: string;
  availability?: string; archiveState?: string;
}
export interface Title {
  id: string; title?: string; posterUrl?: string; backdropUrl?: string; overview?: string; year?: number;
  durationSeconds?: number; resumeSeconds?: number; mediaType: string; season?: number; episode?: number;
  episodeTitle?: string; inMyList: boolean; sources: Source[];
  /** Played to the end by this profile (then `resumeSeconds` is undefined). */
  finished?: boolean;
  /** When this profile last played it, in epoch milliseconds; undefined when never, or from a server that doesn't say. */
  watchedAt?: number;
  genres: string[]; addedAt: string; tmdbId?: number; isPrivate: boolean;
  /** Where the title can play from (usable source kinds), for the poster's source badge. */
  sourceKinds: string[];
  /** Every source is gone (e.g. the phone no longer has the file): dimmed with an Unavailable badge, as on the phone. */
  unavailable?: boolean;
  /** The account's own collections this title is in (Kids, Favourites…), from the catalog. */
  collections?: { id: string; name: string }[];
  /** #245: the library channel post whose photo is the poster; the phone keeps that photo. */
  channelPosterMessageId?: number;
  /** #245: the catalog poster, drawn when the phone's copy of the photo can't be loaded. */
  posterFallbackUrl?: string;
  /**
   * A video chosen in the Telegram section, played straight from its chat. It is not in the library, so nothing about it
   * (progress, what is playing, subtitles) is sent to the control plane.
   */
  telegram?: { chatId: string; messageId: number };
}
export interface Device { id: string; kind: string; revokedAt?: string; telegramSection?: boolean; profileLockDisabled?: boolean }
export interface MeInfo {
  user?: { email: string | null; telegramUserId: string | null };
  household: { id: string; name: string; profileLock: boolean; telegramBotLinked: boolean; telegramBotBlocked: boolean };
  devices: Device[];
}
export interface Playback {
  status: "ready" | "denied" | "preparing" | "unsupported";
  url?: string; headers: Record<string, string>; message?: string;
  failure_reason?: string;
  reason?: string;
  /** Play through the tv-media engine (own demuxing into MSE) instead of a plain <video src>. */
  engine?: boolean;
  /** A Telegram message to play over MTProto (only with VITE_TG_DIRECT=1); `url` is empty then. */
  telegram?: { chatId: string; messageId: number };
}
export interface SwitchRequest { requestId: string; status: string; botBlocked?: boolean }
export interface ServerFeatures {
  artwork: boolean;
  aiTitleResolution: boolean;
  subtitles: boolean;
  relay: boolean;
  webImport: boolean;
  cloudStorage: boolean;
  telegram: boolean;
  lanPlayback: boolean;
  profileLock: boolean;
}
export interface ServerCapabilities {
  apiVersion: number;
  edition: string;
  serverVersion: string;
  authMode: "account" | "device";
  features: ServerFeatures;
}

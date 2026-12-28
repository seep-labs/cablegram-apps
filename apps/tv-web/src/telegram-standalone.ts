// Standalone TV Telegram sign-in state machine & bot start helpers.

/**
 * Issue #242: Telegram in a TV browser runs over WebSockets to Telegram's web endpoints, and a web page can't open the raw TCP or
 * SOCKS connections an MTProto or SOCKS5 proxy needs (Telegram's own web apps have no proxy setting for the same reason). So this
 * TV can't use a Telegram proxy; a phone paired with it can, and plays Telegram videos to it.
 */
export const NO_PROXY_NOTE =
  "Telegram blocked on your network? This TV can't use a Telegram proxy. Pair it with your phone instead: set the proxy in Cablegram on your phone, and your phone plays Telegram videos to this TV.";
// GramJS calls are behind StandaloneTelegramBackend so unit tests run without Telegram.

export type StandaloneSignInError =
  | { kind: "flood_wait"; seconds: number; message: string }
  | { kind: "qr_expired"; message: string }
  | { kind: "phone_invalid"; message: string }
  | { kind: "code_invalid"; message: string }
  | { kind: "password_invalid"; remainingTries: number; message: string }
  | { kind: "password_locked"; message: string }
  | { kind: "bot_unreachable"; message: string }
  | { kind: "ambiguous"; message: string }
  | { kind: "user_mismatch"; message: string };

/** The scan was approved: signed in, or Telegram still wants the account's two-step password (signInWithPassword). */
export type QrSignIn = { sessionString: string; userId: string } | { passwordRequired: true };

export interface StandaloneTelegramBackend {
  exportQrLoginToken(exceptIds: number[]): Promise<{ token: Uint8Array; expires: number } | QrSignIn>;
  /** Resolves when a phone has approved the link exportQrLoginToken gave last. */
  scanned(): Promise<void>;
  sendPhoneCode(phoneNumber: string): Promise<{ phoneCodeHash: string }>;
  signInWithCode(phoneNumber: string, phoneCodeHash: string, code: string): Promise<{ kind: "signed_in"; sessionString: string; userId: string } | { kind: "password_required" }>;
  signInWithPassword(password: string): Promise<{ sessionString: string; userId: string }>;
  startBot(botUsername: string, startParam: string): Promise<void>;
  unblockAndStartBot(botUsername: string, startParam: string): Promise<void>;
  disconnect(): Promise<void>;
}

export function mapTelegramError(err: unknown): { code: string; floodSeconds?: number } {
  const msg = String((err as { errorMessage?: unknown; message?: unknown })?.errorMessage ?? (err as { message?: unknown })?.message ?? err ?? "");
  const flood = /FLOOD_WAIT_(\d+)/.exec(msg);
  if (flood) return { code: "FLOOD_WAIT", floodSeconds: Number(flood[1]) };
  if (/PHONE_NUMBER_INVALID/.test(msg)) return { code: "PHONE_NUMBER_INVALID" };
  if (/PHONE_CODE_INVALID|PHONE_CODE_EXPIRED/.test(msg)) return { code: "PHONE_CODE_INVALID" };
  if (/PASSWORD_HASH_INVALID/.test(msg)) return { code: "PASSWORD_HASH_INVALID" };
  return { code: msg || "UNKNOWN" };
}

export function formatFloodWaitMinutes(seconds: number): string {
  const mins = Math.max(1, Math.ceil(seconds / 60));
  return `Try again in ${mins} ${mins === 1 ? "minute" : "minutes"}.`;
}

/** Why Telegram sign-in failed, with the real reason: Telegram's own error code, or that it couldn't be reached at all. */
export function signInFailure(e: unknown, hint = ""): string {
  const { code, floodSeconds } = mapTelegramError(e);
  if (code === "FLOOD_WAIT" && floodSeconds) return formatFloodWaitMinutes(floodSeconds);
  if (code === "QR_EXPIRED_5M") return "QR code expired. Try again.";
  if (/^[A-Z][A-Z0-9]*(_[A-Z0-9]+)+$/.test(code)) return `Telegram answered: ${code}.${hint}`;
  return `Couldn't connect to Telegram (${code.slice(0, 120)}). ${NO_PROXY_NOTE}`;
}

export async function runQrSignInLoop(
  backend: StandaloneTelegramBackend,
  onQrLink: (loginLink: string) => void,
  isCancelled: () => boolean,
  sleep: (ms: number) => Promise<void> = (ms) => new Promise((r) => setTimeout(r, ms)),
  now: () => number = () => Date.now(),
  maxDurationMs = 5 * 60 * 1000,
  onScanned: () => void = () => {},
): Promise<QrSignIn> {
  const startedAt = now();
  while (!isCancelled()) {
    if (now() - startedAt >= maxDurationMs) {
      throw new Error("QR_EXPIRED_5M");
    }
    const res = await backend.exportQrLoginToken([]);
    if ("sessionString" in res || "passwordRequired" in res) {
      return res;
    }
    const b64url = btoa(String.fromCharCode(...res.token)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
    onQrLink(`tg://login?token=${b64url}`);
    const waitMs = Math.min(30_000, Math.max(1_000, res.expires * 1000 - now()));
    // Telegram says when the phone approved the link: collect the sign-in then, not when the link runs out.
    const seen = await Promise.race([backend.scanned().then(() => true), sleep(waitMs).then(() => false)]);
    if (seen && !isCancelled()) onScanned();
  }
  throw new Error("CANCELLED");
}

export function verifyTelegramUserIdMatch(expectedUserId: string | null | undefined, actualUserId: string): boolean {
  if (!expectedUserId) return false;
  return String(expectedUserId) === String(actualUserId);
}

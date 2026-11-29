/**
 * Where the Cablegram control plane lives; change it when you host your own. `VITE_API_BASE` overrides it at build
 * time (the dev proxy in scripts/dev-proxy.mjs uses this).
 */
export const API_BASE: string = (import.meta.env?.VITE_API_BASE as string | undefined) || "https://api.cablegram.app";
/**
 * The waiting clip shown while a title starts: the Cablegram TV holding a "Your ad here" banner, the same as on Android
 * TV. It has no sound track. Only on Cablegram's own server; a self-hosted build shows the plain card.
 */
export const LOADING_CLIP_URL: string = API_BASE === "https://api.cablegram.app"
  ? "https://media.cablegram.app/gemini_generated_video_70f03baf-nosound.mp4" : "";
/** The page the pairing QR opens (the web remote); the PIN also works in the phone app. */
export const WEB_APP_BASE = "https://app.cablegram.app";
/** Built with VITE_TG_DIRECT=1: Telegram titles play over MTProto from this TV (needs a Telegram session, see src/telegram.ts). */
export const TG_DIRECT: boolean = import.meta.env?.VITE_TG_DIRECT === "1";
/** Sentry DSN for Smart TV crash/error reporting (empty when disabled). */
export const SENTRY_DSN: string = (import.meta.env?.VITE_SENTRY_DSN as string | undefined) || "";

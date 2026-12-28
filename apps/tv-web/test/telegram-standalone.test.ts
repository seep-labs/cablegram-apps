import { describe, it } from "vitest";
import assert from "node:assert/strict";
import {
  formatFloodWaitMinutes,
  mapTelegramError,
  runQrSignInLoop,
  signInFailure,
  verifyTelegramUserIdMatch,
  type StandaloneTelegramBackend,
} from "../src/telegram-standalone";

describe("tv-web telegram-standalone", () => {
  it("runQrSignInLoop refreshes QR links until LoginTokenSuccess", async () => {
    let calls = 0;
    const links: string[] = [];
    const backend: StandaloneTelegramBackend = {
      async exportQrLoginToken() {
        calls++;
        if (calls < 3) {
          return { token: new Uint8Array([1, 2, 3, calls]), expires: Math.floor(Date.now() / 1000) + 1 };
        }
        return { sessionString: "sess-1", userId: "42" };
      },
      scanned: () => new Promise<void>(() => {}),
      async sendPhoneCode() { return { phoneCodeHash: "h" }; },
      async signInWithCode() { return { kind: "signed_in", sessionString: "s", userId: "42" }; },
      async signInWithPassword() { return { sessionString: "s", userId: "42" }; },
      async startBot() {},
      async unblockAndStartBot() {},
      async disconnect() {},
    };
    const res = await runQrSignInLoop(backend, (l) => links.push(l), () => false, async () => {});
    assert.deepEqual(res, { sessionString: "sess-1", userId: "42" });
    assert.equal(links.length, 2);
    assert.ok(links[0].startsWith("tg://login?token="));
  });

  it("runQrSignInLoop stops when the account has a two-step password", async () => {
    let calls = 0;
    const links: string[] = [];
    const backend = {
      async exportQrLoginToken() {
        return calls++ ? { passwordRequired: true as const } : { token: new Uint8Array([1]), expires: 30 };
      },
      scanned: () => new Promise<void>(() => {}),
    } as unknown as StandaloneTelegramBackend;
    const res = await runQrSignInLoop(backend, (l) => links.push(l), () => false, async () => {});
    assert.deepEqual(res, { passwordRequired: true });
    assert.equal(calls, 2);
    assert.equal(links.length, 1);
  });

  it("runQrSignInLoop collects the sign-in as soon as the phone approves, not when the link runs out", async () => {
    let calls = 0;
    const steps: string[] = [];
    const backend = {
      async exportQrLoginToken() {
        steps.push("export");
        return calls++ ? { sessionString: "s", userId: "42" } : { token: new Uint8Array([1]), expires: Date.now() / 1000 + 30 };
      },
      scanned: () => Promise.resolve(),
    } as unknown as StandaloneTelegramBackend;
    const never = () => new Promise<void>(() => {});
    const res = await runQrSignInLoop(backend, () => steps.push("link"), () => false, never, undefined, undefined, () => steps.push("scanned"));
    assert.deepEqual(res, { sessionString: "s", userId: "42" });
    assert.deepEqual(steps, ["export", "link", "scanned", "export"]);
  });

  it("signInFailure tells Telegram's answers from a connection that failed", () => {
    assert.equal(signInFailure({ errorMessage: "FLOOD_WAIT_120" }), "Try again in 2 minutes.");
    assert.equal(signInFailure(new Error("QR_EXPIRED_5M")), "QR code expired. Try again.");
    assert.match(signInFailure({ errorMessage: "AUTH_TOKEN_EXPIRED", message: "400: AUTH_TOKEN_EXPIRED" }), /^Telegram answered: AUTH_TOKEN_EXPIRED\./);
    assert.doesNotMatch(signInFailure({ errorMessage: "AUTH_TOKEN_EXPIRED" }), /proxy|blocked/);
    assert.match(signInFailure(new Error("Telegram did not answer (connect)")), /^Couldn't connect to Telegram \(Telegram did not answer \(connect\)\)\. .*proxy/);
  });

  it("runQrSignInLoop expires after 5 minutes", async () => {
    let now = 0;
    const backend: StandaloneTelegramBackend = {
      async exportQrLoginToken() { return { token: new Uint8Array([1]), expires: 30 }; },
      scanned: () => new Promise<void>(() => {}),
      async sendPhoneCode() { return { phoneCodeHash: "h" }; },
      async signInWithCode() { return { kind: "signed_in", sessionString: "s", userId: "1" }; },
      async signInWithPassword() { return { sessionString: "s", userId: "1" }; },
      async startBot() {},
      async unblockAndStartBot() {},
      async disconnect() {},
    };
    await assert.rejects(
      () => runQrSignInLoop(backend, () => {}, () => false, async () => { now += 60_000; }, () => now, 5 * 60 * 1000),
      /QR_EXPIRED_5M/,
    );
  });

  it("maps Telegram RPC errors and checks user id match", () => {
    assert.deepEqual(mapTelegramError({ errorMessage: "FLOOD_WAIT_120" }), { code: "FLOOD_WAIT", floodSeconds: 120 });
    assert.equal(formatFloodWaitMinutes(120), "Try again in 2 minutes.");
    assert.deepEqual(mapTelegramError(new Error("PHONE_NUMBER_INVALID")), { code: "PHONE_NUMBER_INVALID" });
    assert.deepEqual(mapTelegramError(new Error("PHONE_CODE_EXPIRED")), { code: "PHONE_CODE_INVALID" });
    assert.deepEqual(mapTelegramError(new Error("PASSWORD_HASH_INVALID")), { code: "PASSWORD_HASH_INVALID" });

    assert.equal(verifyTelegramUserIdMatch("12345", "12345"), true);
    assert.equal(verifyTelegramUserIdMatch("12345", "99999"), false);
    assert.equal(verifyTelegramUserIdMatch(null, "12345"), false);
  });
});

import { describe, expect, it } from "vitest";
import { SecretStore } from "../src/secret-store";
import { moveSession, saveSession, savedSession, takeAllSessions, takeSession } from "../src/telegram-link";

const A = "cablegram.tv.tgSession.a";
function local(start: Record<string, string> = {}) {
  const m = new Map(Object.entries(start));
  return {
    m, getItem: (k: string) => m.get(k) ?? null, setItem: (k: string, v: string) => void m.set(k, v), removeItem: (k: string) => void m.delete(k),
    get length() { return m.size; }, key: (i: number) => [...m.keys()][i] ?? null,
  };
}
const newKey = () => crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]) as Promise<CryptoKey>;
const noKey = () => Promise.reject(new Error("IndexedDB blocked"));

describe("Telegram secrets on this TV", () => {
  it("are readable at once, stored encrypted, and back after a restart", async () => {
    const l = local(), key = await newKey();
    const s = new SecretStore(l, async () => key);
    saveSession("a", "1SECRET", s);
    s.setItem("cablegram.tv.tgSignInKey.7", "1SIGNIN");
    expect(savedSession("a", s)).toBe("1SECRET");
    await s.settled();
    expect([...l.m.values()].every((v) => v.startsWith("enc1.") && !/SECRET|SIGNIN/.test(v))).toBe(true);
    expect(savedSession("a", s)).toBe("1SECRET");

    const restarted = new SecretStore(l, async () => key);
    expect(savedSession("a", restarted)).toBeNull();
    await restarted.unlock();
    expect(savedSession("a", restarted)).toBe("1SECRET");
    expect(restarted.getItem("cablegram.tv.tgSignInKey.7")).toBe("1SIGNIN");
  });

  it("left readable by an older version are encrypted on the next start, without signing out", async () => {
    const l = local({ [A]: "1OLD", "cablegram.tv.accounts": "{}" });
    const s = new SecretStore(l, newKey);
    await s.unlock();
    expect(savedSession("a", s)).toBe("1OLD");
    expect(l.m.get(A)).toMatch(/^enc1\./);
    expect(l.m.get("cablegram.tv.accounts")).toBe("{}");
  });

  it("copied to another TV are useless, and are dropped", async () => {
    const l = local();
    const s = new SecretStore(l, newKey);
    saveSession("a", "1SECRET", s);
    await s.settled();
    const thief = local(Object.fromEntries(l.m));
    const other = new SecretStore(thief, newKey);
    await other.unlock();
    expect(savedSession("a", other)).toBeNull();
    expect(thief.m.size).toBe(0);
  });

  it("without a key, a new session is never stored readable; an existing one keeps working", async () => {
    const l = local({ [A]: "1OLD" });
    const s = new SecretStore(l, noKey);
    await s.unlock();
    expect(savedSession("a", s)).toBe("1OLD");
    saveSession("b", "1NEW", s);
    await s.settled();
    expect(savedSession("b", s)).toBe("1NEW");
    expect(Object.fromEntries(l.m)).toEqual({ [A]: "1OLD" });
  });

  it("a key that is not available keeps the encrypted session for the next start; a hanging one does not block", async () => {
    const l = local({ [A]: "enc1.AAAA" });
    await new SecretStore(l, noKey).unlock();
    await new SecretStore(l, () => new Promise(() => undefined)).unlock(20);
    expect(l.m.get(A)).toBe("enc1.AAAA");
  });

  it("removed before it was written stays removed", async () => {
    const l = local();
    const s = new SecretStore(l, newKey);
    saveSession("a", "1A", s);
    expect(takeSession("a", s)).toBe("1A");
    saveSession("b", "1B", s);
    expect(moveSession("b", "c", s)).toBeNull();
    saveSession("d", "1D", s);
    expect(takeAllSessions(s).sort()).toEqual(["1B", "1D"]);
    await s.settled();
    expect(l.m.size).toBe(0);
  });

  it("removed by another page are gone here too", async () => {
    const l = local();
    const s = new SecretStore(l, newKey);
    saveSession("a", "1A", s);
    await s.settled();
    l.m.delete(A);
    expect(savedSession("a", s)).toBeNull();
  });
});

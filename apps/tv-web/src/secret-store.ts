// Where this TV keeps what gives access to someone's Telegram: each account's session, and the sign-in key that becomes
// one when a phone approves it. localStorage holds only AES-GCM ciphertext; the key lives in IndexedDB as a CryptoKey the
// browser refuses to export, so a copy of localStorage (a backup, a debugger dump, an injected script reading it) is
// useless elsewhere. It does not stop code already running in this page, which can ask for a decryption: the
// Content-Security-Policy (csp.ts) is what keeps such code out.

export interface StringStore { getItem(k: string): string | null; setItem(k: string, v: string): void; removeItem(k: string): void; readonly length: number; key(i: number): string | null }

const PROTECTED = ["cablegram.tv.tgSession.", "cablegram.tv.tgSignInKey."];
const SEALED = "enc1.";
const IV_LENGTH = 12;
/** A browser whose IndexedDB never answers must not keep the app from opening. */
const UNLOCK_MS = 3_000;

const isProtected = (k: string) => PROTECTED.some((p) => k.startsWith(p));

function toBase64(bytes: Uint8Array): string {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s);
}

function fromBase64(text: string): Uint8Array {
  const s = atob(text);
  const out = new Uint8Array(s.length);
  for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
  return out;
}

async function seal(key: CryptoKey, value: string): Promise<string> {
  const iv = crypto.getRandomValues(new Uint8Array(IV_LENGTH));
  const body = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, new TextEncoder().encode(value)));
  const all = new Uint8Array(IV_LENGTH + body.length);
  all.set(iv, 0);
  all.set(body, IV_LENGTH);
  return SEALED + toBase64(all);
}

async function open(key: CryptoKey, raw: string): Promise<string> {
  const all = fromBase64(raw.slice(SEALED.length));
  const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: all.slice(0, IV_LENGTH) }, key, all.slice(IV_LENGTH));
  return new TextDecoder().decode(plain);
}

/** This TV's key, made on first use. Two pages opening at once end up with the same one: the first stored wins. */
async function deviceKey(): Promise<CryptoKey> {
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open("cablegram.tv.secrets", 1);
    request.onupgradeneeded = () => { request.result.createObjectStore("keys"); };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  try {
    const fresh = (await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"])) as CryptoKey;
    return await new Promise<CryptoKey>((resolve, reject) => {
      const tx = db.transaction("keys", "readwrite");
      const keys = tx.objectStore("keys");
      let key = fresh;
      const existing = keys.get("telegram");
      existing.onsuccess = () => { if (existing.result) key = existing.result as CryptoKey; else keys.put(fresh, "telegram"); };
      // Only a key that is really stored may encrypt anything.
      tx.oncomplete = () => resolve(key);
      tx.onerror = tx.onabort = () => reject(tx.error);
    });
  } finally {
    db.close();
  }
}

interface Entry { value: string; /** What localStorage holds for it, or null until it is written. */ raw: string | null }

/**
 * localStorage, except that Telegram secrets are encrypted in it. Reading stays synchronous: [unlock] decrypts them into
 * memory once, before the app opens, and a new one is readable at once and written as soon as it is encrypted.
 */
export class SecretStore implements StringStore {
  private readonly memory = new Map<string, Entry>();
  private keyPromise: Promise<CryptoKey> | null = null;
  private work: Promise<void> = Promise.resolve();

  constructor(private readonly local: StringStore, private readonly loadKey: () => Promise<CryptoKey> = deviceKey) {}

  private key_(): Promise<CryptoKey> {
    if (!this.keyPromise) {
      this.keyPromise = this.loadKey();
      this.keyPromise.catch(() => { this.keyPromise = null; });
    }
    return this.keyPromise;
  }

  /** Decrypts what this TV has, and encrypts sessions an older version left readable. Never throws. */
  async unlock(timeoutMs = UNLOCK_MS): Promise<void> {
    try {
      const names: string[] = [];
      for (let i = 0; i < this.local.length; i++) { const k = this.local.key(i); if (k && isProtected(k)) names.push(k); }
      if (!names.length) return;
      let timer: ReturnType<typeof setTimeout> | undefined;
      const late = new Promise<never>((_, reject) => { timer = setTimeout(() => reject(new Error("timeout")), timeoutMs); });
      const key = await Promise.race([this.key_(), late]).finally(() => clearTimeout(timer));
      for (const k of names) {
        const raw = this.local.getItem(k);
        if (!raw) continue;
        if (!raw.startsWith(SEALED)) { this.write(k, raw, true); continue; }
        try { this.memory.set(k, { value: await open(key, raw), raw }); }
        catch { this.local.removeItem(k); /* its key is gone: nobody can read it again, so Telegram is connected anew */ }
      }
      await this.work;
    } catch { console.warn("[secrets] this TV's key is not available"); }
  }

  /** Resolves when everything set so far is written. */
  settled(): Promise<void> { return this.work; }

  /** [readable]: the value is already in localStorage unencrypted; it stays when this browser cannot encrypt, rather than signing the TV out. */
  private write(k: string, value: string, readable = false): void {
    const entry: Entry = { value, raw: null };
    this.memory.set(k, entry);
    this.work = this.work.then(async () => {
      try {
        const raw = await seal(await this.key_(), value);
        if (this.memory.get(k) !== entry) return; // replaced or removed meanwhile
        this.local.setItem(k, raw);
        entry.raw = raw;
      } catch {
        // Kept in memory only: Telegram works until the app closes, and nothing readable is stored.
        if (!readable && this.memory.get(k) === entry) try { this.local.removeItem(k); } catch { /* storage blocked */ }
      }
    });
  }

  getItem(k: string): string | null {
    const raw = this.local.getItem(k);
    if (!isProtected(k)) return raw;
    const entry = this.memory.get(k);
    if (entry && (entry.raw === null || entry.raw === raw)) return entry.value;
    // Changed by another page, or never unlocked.
    return raw && !raw.startsWith(SEALED) ? raw : null;
  }

  setItem(k: string, v: string): void {
    if (isProtected(k)) this.write(k, v); else this.local.setItem(k, v);
  }

  removeItem(k: string): void {
    this.memory.delete(k);
    this.local.removeItem(k);
  }

  private names(): string[] {
    const all: string[] = [];
    for (let i = 0; i < this.local.length; i++) { const k = this.local.key(i); if (k) all.push(k); }
    this.memory.forEach((entry, k) => { if (entry.raw === null && all.indexOf(k) < 0) all.push(k); });
    return all;
  }

  get length(): number { return this.names().length; }
  key(i: number): string | null { return this.names()[i] ?? null; }
}

let shared: SecretStore | null | undefined;

/** The one store the whole app uses, or null where storage is blocked. */
export function secrets(): SecretStore | null {
  if (shared === undefined) { try { shared = new SecretStore(localStorage); } catch { shared = null; } }
  return shared;
}

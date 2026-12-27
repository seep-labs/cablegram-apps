import { describe, expect, it, vi } from "vitest";
import { Api, Logger } from "telegram";
import { AuthKey } from "telegram/crypto/AuthKey";
import { LogLevel } from "telegram/extensions/Logger";
import { MTProtoSender } from "telegram/network";

/** Takes what is sent and never answers, like a connection that died without telling anyone. */
class SilentConnection {
  static opened: SilentConnection[] = [];
  _connected = false;
  sent = 0;
  private hangUp: (e: Error) => void = () => undefined;
  constructor() { SilentConnection.opened.push(this); }
  async connect() { this._connected = true; }
  async disconnect() { this._connected = false; this.hangUp(new Error("closed")); }
  isConnected() { return this._connected; }
  async send() { this.sent++; }
  recv() { return new Promise((_, reject) => { this.hangUp = reject; }); }
}

// telegram.ts's askAgain relies on this behaviour of GramJS, so an update that changes it has to fail here.
describe("GramJS's sender", () => {
  it("sends a request that waits for its answer again after reconnect(), with the same login key", async () => {
    const key = new AuthKey();
    await key.setKey(Buffer.alloc(256, 3));
    const agreed = vi.fn();
    const sender = new MTProtoSender(key, {
      logger: new Logger(LogLevel.NONE), dcId: 4, retries: 3, delay: 10, autoReconnect: true, connectTimeout: 10, authKeyCallback: agreed,
      isMainSender: false, client: {}, securityChecks: true, _exportedSenderPromises: new Map(), reconnectRetries: 3,
    } as never);
    await sender.connect(new SilentConnection() as never, false);
    void sender.send(new Api.help.GetConfig());
    const [first] = SilentConnection.opened;
    await vi.waitFor(() => expect(first.sent).toBe(1));
    sender.reconnect();
    await vi.waitFor(() => expect(SilentConnection.opened[1]?.sent).toBeGreaterThan(0), { timeout: 4_000 });
    expect(first.isConnected()).toBe(false);
    expect(agreed).not.toHaveBeenCalled();
    await sender.disconnect();
  });
});

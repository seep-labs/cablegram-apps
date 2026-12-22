import { describe, expect, it, vi } from "vitest";
import { settled } from "../src/library";

describe("settled (#254: Back waits for the last progress save)", () => {
  it("resolves as soon as the work is done", async () => {
    vi.useFakeTimers();
    let done = false;
    void settled(Promise.resolve(), 3_000).then(() => { done = true; });
    await vi.advanceTimersByTimeAsync(0);
    expect(done).toBe(true);
    vi.useRealTimers();
  });

  it("resolves when the work fails", async () => {
    await expect(settled(Promise.reject(new Error("offline")), 3_000)).resolves.toBeUndefined();
  });

  it("gives up waiting after the timeout", async () => {
    vi.useFakeTimers();
    let done = false;
    void settled(new Promise(() => {}), 3_000).then(() => { done = true; });
    await vi.advanceTimersByTimeAsync(2_999);
    expect(done).toBe(false);
    await vi.advanceTimersByTimeAsync(1);
    expect(done).toBe(true);
    vi.useRealTimers();
  });
});

import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { headersFor } from "../csp";

describe("security headers", () => {
  const html = `<script type="module" src="./a.js"></script><script>go()</script><script nomodule id="x" data-src="./b.js">old()</script>`;
  const policy = () => Object.fromEntries(/Content-Security-Policy: (.*)/.exec(headersFor(html))![1]!.split("; ").map((d) => [d.split(" ")[0], d]));

  it("allow the page's own files and exactly its inline scripts", () => {
    const sha = (s: string) => `'sha256-${createHash("sha256").update(s).digest("base64")}'`;
    expect(policy()["script-src"]).toBe(`script-src 'self' ${sha("go()")} ${sha("old()")}`);
    expect(headersFor(html)).not.toMatch(/unsafe|data:/);
    expect(policy()["default-src"]).toBe("default-src 'none'");
  });

  it("let a household use its own server, also an http:// one at home", () => {
    expect(policy()["connect-src"]).toBe("connect-src 'self' https: wss: http: ws:");
    expect(policy()["img-src"]).toBe("img-src 'self' blob: https: http:"); // blob: the pictures of Telegram videos
    expect(policy()["media-src"]).toBe("media-src 'self' blob: https: http:");
  });
});

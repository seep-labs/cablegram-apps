import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { describe, expect, it } from "vitest";
import { lookBehindAt, withoutLookBehind } from "../old-engines";

const require = createRequire(import.meta.url);
const file = require.resolve("telegram/extensions/markdownv2.js");
const source = readFileSync(file, "utf8");

/** GramJS's parser from this source, with its HTML step left out: what comes back is the HTML it would read. */
function parser(code: string): (message: string) => string {
  const exports = {} as { MarkdownV2Parser: { parse(message: string): string } };
  new Function("exports", "require", code)(exports, () => ({ HTMLParser: { parse: (html: string) => html } }));
  return (message) => exports.MarkdownV2Parser.parse(message);
}

describe("GramJS's Markdown parser for old TVs", () => {
  it("has no look-behind left", () => {
    expect(lookBehindAt(source)).toBeGreaterThan(-1); // once GramJS drops it, old-engines.ts can go
    expect(lookBehindAt(withoutLookBehind(source))).toBe(-1);
  });
  it("reads messages as before", () => {
    const before = parser(source), after = parser(withoutLookBehind(source));
    for (const message of ["[a](https://x.y)", "see [a](u)[b](v), [c](w)", "![😀](tg://emoji?id=12)", "x![😀](tg://emoji?id=12)[a](u)", "![no](u) [a]($1$&)", "*bold* [a](u)", "plain"])
      expect(after(message), message).toBe(before(message));
  });
});

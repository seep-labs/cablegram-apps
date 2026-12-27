import type { Plugin } from "vite";

/**
 * GramJS's Markdown parser holds a regular expression with a look-behind, which needs Chromium 62. The build translates
 * newer syntax for old TVs but not regular expressions, and one an engine cannot read is a syntax error for the whole file:
 * on webOS 4 (Chromium 53) the Telegram part did not load at all. This says the same without the look-behind.
 */
const LOOK_BEHIND = String.raw`message.replace(/(?<!\!)\[([^\]]+)\]\(([^)]+)\)/g, '<a href="$2">$1</a>')`;
const WITHOUT = String.raw`message.replace(/(!?)\[([^\]]+)\]\(([^)]+)\)/g, (all, emoji, text, url) => emoji ? all : '<a href="' + url + '">' + text + '</a>')`;

export function withoutLookBehind(code: string): string {
  return code.replace(LOOK_BEHIND, () => WITHOUT);
}

/** The position of a look-behind in built code, or -1. */
export const lookBehindAt = (code: string): number => code.search(/\(\?<[=!]/);

export const oldEngineRegex = (): Plugin => ({
  name: "cablegram-old-engine-regex",
  enforce: "pre",
  transform(code, id) {
    return /telegram[\\/]extensions[\\/]markdownv2\.js/.test(id) ? { code: withoutLookBehind(code), map: null } : null;
  },
  // A dependency's update must not bring one back unnoticed: the release builds with this too.
  generateBundle(_options, bundle) {
    for (const file of Object.values(bundle)) {
      const at = file.type === "chunk" ? lookBehindAt(file.code) : -1;
      if (file.type === "chunk" && at >= 0) this.error(`${file.fileName} has a regular expression old TVs cannot read: ${file.code.slice(at - 20, at + 60)}`);
    }
  },
});

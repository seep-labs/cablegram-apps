import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

const read = (path: string) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

describe("the app's version", () => {
  const version = JSON.parse(read("package.json")).version as string;
  it("is the same in every place that states it", () => {
    const lock = JSON.parse(read("package-lock.json"));
    const widget = (path: string) => /<widget[^>]* version="([^"]+)"/.exec(read(path))?.[1];
    expect({
      lock: lock.version, lockRoot: lock.packages[""].version,
      webos: JSON.parse(read("platforms/webos/appinfo.json")).version,
      webosHosted: JSON.parse(read("platforms/webos-hosted/appinfo.json")).version,
      tizen: widget("platforms/tizen/config.xml"), tizenHosted: widget("platforms/tizen-hosted/config.xml"),
    }).toEqual({ lock: version, lockRoot: version, webos: version, webosHosted: version, tizen: version, tizenHosted: version });
  });
});

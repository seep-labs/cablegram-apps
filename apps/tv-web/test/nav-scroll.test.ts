import { describe, expect, it } from "vitest";
import { scrollTopToShow } from "../src/nav";

const view = { top: 100, bottom: 900 };

describe("scrollTopToShow", () => {
  it("stays put while the item is inside the view", () => {
    expect(scrollTopToShow(40, view, { top: 300, bottom: 380 }, 50)).toBe(40);
  });
  it("scrolls down to an item below the view, with room under it", () => {
    expect(scrollTopToShow(0, view, { top: 950, bottom: 1030 }, 50)).toBe(180);
  });
  it("scrolls up to an item above the view, never past the top", () => {
    expect(scrollTopToShow(300, view, { top: 20, bottom: 100 }, 50)).toBe(170);
    expect(scrollTopToShow(60, view, { top: 20, bottom: 100 }, 50)).toBe(0);
  });
});

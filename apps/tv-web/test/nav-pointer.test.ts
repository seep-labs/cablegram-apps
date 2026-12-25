import { describe, expect, it } from "vitest";
import { ignoreRestingPointer } from "../src/nav";

/** Sends mouse events through the listeners; says whether a mouseenter reached the item. */
function pointer() {
  const on: Record<string, (e: unknown) => void> = {};
  ignoreRestingPointer({ addEventListener: (type: string, fn: (e: unknown) => void) => { on[type] = fn; } } as unknown as Document);
  const enter = (clientX: number, clientY: number) => {
    let reached = true;
    on.mouseenter({ clientX, clientY, stopPropagation: () => { reached = false; } });
    return reached;
  };
  return { enter, move: (clientX: number, clientY: number) => on.mousemove({ clientX, clientY }) };
}

describe("ignoreRestingPointer", () => {
  it("lets a pointer that moves onto an item select it, also when it is inside another one", () => {
    const p = pointer();
    p.move(10, 10);
    expect(p.enter(50, 60)).toBe(true);
    expect(p.enter(50, 60)).toBe(true);
  });
  it("ignores an item that appears under a resting pointer", () => {
    const p = pointer();
    p.move(50, 60);
    expect(p.enter(50, 60)).toBe(false);
    expect(p.enter(50, 61)).toBe(true);
  });
  it("lets the pointer's first move select, through every element it enters", () => {
    const p = pointer();
    expect(p.enter(50, 60)).toBe(true);
    expect(p.enter(50, 60)).toBe(true);
    p.move(50, 60);
    expect(p.enter(50, 60)).toBe(false);
  });
});

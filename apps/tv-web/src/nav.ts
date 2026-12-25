export type Key = "up" | "down" | "left" | "right" | "enter" | "back" | "play" | "pause" | "playpause" | "stop" | "ff" | "rw" | "digit" | "delete";

/** Remote key codes on Samsung Tizen and LG webOS, plus keyboard equivalents for desktop testing. */
const KEY_CODES: Record<number, Key> = {
  38: "up", 40: "down", 37: "left", 39: "right", 13: "enter",
  10009: "back", 461: "back", 27: "back", 8: "back", // Tizen, webOS, keyboard (Backspace deletes a PIN digit)
  46: "delete",
  415: "play", 19: "pause", 10252: "playpause", 179: "playpause", 413: "stop", 417: "ff", 412: "rw",
};

export function keyFromEvent(e: { keyCode: number }): Key | null {
  if (e.keyCode >= 48 && e.keyCode <= 57) return "digit";
  return KEY_CODES[e.keyCode] ?? null;
}

/** Tizen only delivers media keys after they are registered. No-op elsewhere. */
export function registerPlatformKeys() {
  try {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const tv = (window as any).tizen?.tvinputdevice;
    const names = ["MediaPlay", "MediaPause", "MediaPlayPause", "MediaStop", "MediaFastForward", "MediaRewind"];
    for (const name of names.concat("0123456789".split(""))) tv?.registerKey(name);
  } catch { /* not Tizen */ }
}

/** An item the remote can choose: OK runs onSelect (on release), holding OK runs onLong. Made by focusable() in main.ts. */
export type Focusable = HTMLElement & { onSelect?: () => void; onLong?: () => void };

export interface Rect { left: number; top: number; right: number; bottom: number }

/** The closest rect in [dir] from [from]; overlap on the cross axis beats distance. Pure, so it is testable. */
export function pickNext(from: Rect, candidates: Rect[], dir: "up" | "down" | "left" | "right"): number {
  const cx = (r: Rect) => (r.left + r.right) / 2;
  const cy = (r: Rect) => (r.top + r.bottom) / 2;
  let best = -1;
  let bestScore = Infinity;
  candidates.forEach((c, i) => {
    const dx = cx(c) - cx(from);
    const dy = cy(c) - cy(from);
    const ahead = dir === "up" ? dy < -1 : dir === "down" ? dy > 1 : dir === "left" ? dx < -1 : dx > 1;
    if (!ahead) return;
    const main = dir === "up" || dir === "down" ? Math.abs(dy) : Math.abs(dx);
    const cross = dir === "up" || dir === "down" ? Math.abs(dx) : Math.abs(dy);
    const score = main + cross * 3;
    if (score < bestScore) { bestScore = score; best = i; }
  });
  return best;
}

export function focusables(root: ParentNode = document): HTMLElement[] {
  return (Array.prototype.slice.call(root.querySelectorAll(".focusable")) as HTMLElement[])
    .filter((el) => el.offsetWidth > 0 || el.offsetHeight > 0);
}

/** Focus without the browser's own scroll jump; rows and shelves scroll themselves. */
export function focusEl(el: HTMLElement) {
  try { el.focus({ preventScroll: true }); } catch { el.focus(); }
}

/**
 * Where a clipped container has to scroll so that the focused item is inside it, [pad] away from the edge. Pure, so it is testable.
 * Positions are on screen, as getBoundingClientRect gives them.
 */
export function scrollTopToShow(scrollTop: number, view: { top: number; bottom: number }, item: { top: number; bottom: number }, pad: number): number {
  const below = item.bottom + pad - view.bottom;
  const above = view.top + pad - item.top;
  if (above > 0) return Math.max(0, scrollTop - above);
  return below > 0 ? scrollTop + below : scrollTop;
}

/** focusEl never scrolls: a page that can be taller than the TV follows the focus with this. */
export function followFocus(container: HTMLElement, pad = 56) {
  container.addEventListener("focusin", (e) => {
    const item = (e.target as HTMLElement).getBoundingClientRect();
    container.scrollTop = scrollTopToShow(container.scrollTop, container.getBoundingClientRect(), item, pad);
  });
}

/**
 * A page that opens or scrolls under a pointer that isn't moving also sends mouseenter, and the item there would take the
 * selection from the remote's keys. Once the pointer has moved in this page, only moving it again may select.
 */
export function ignoreRestingPointer(doc: Pick<Document, "addEventListener"> = document) {
  let x = NaN;
  let y = NaN;
  // A real move sends mouseenter first and mousemove after it, so the position is still the old one here.
  doc.addEventListener("mouseenter", (e) => {
    const m = e as MouseEvent;
    if (m.clientX === x && m.clientY === y) e.stopPropagation();
  }, true);
  doc.addEventListener("mousemove", (e) => { x = (e as MouseEvent).clientX; y = (e as MouseEvent).clientY; }, true);
}

export function focusFirst(root: ParentNode = document) {
  const el = (root.querySelector(".focusable[data-autofocus]") as HTMLElement | null) ?? focusables(root)[0];
  if (el) focusEl(el);
}

export function moveFocus(dir: "up" | "down" | "left" | "right", root: ParentNode = document): boolean {
  let all = focusables(root);
  const current = document.activeElement as HTMLElement | null;
  if (!current || all.indexOf(current) < 0) { focusFirst(root); return true; }
  // Up and Down stay inside a vertical menu (the library's rail), like a Compose Column.
  const group = (dir === "up" || dir === "down") && current.closest ? current.closest("[data-nav-group]") : null;
  if (group) all = all.filter((el) => group.contains(el));
  // An explicit target wins: the first card in a row goes Left to the menu's Home, as on Android TV.
  const explicit = current.getAttribute(`data-${dir}`);
  const forced = explicit ? document.getElementById(explicit) : null;
  if (forced && all.indexOf(forced) >= 0) { focusEl(forced); return true; }
  const rects = all.map((el) => el.getBoundingClientRect());
  const next = pickNext(current.getBoundingClientRect(), rects.filter((_, i) => all[i] !== current), dir);
  if (next < 0) return false;
  const target = all.filter((el) => el !== current)[next];
  focusEl(target);
  return true;
}

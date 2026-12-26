import { useLayoutEffect, useRef, useState, type RefObject } from "react";

// Animate the change in place. Keeping the same nodes preserves focus, drafts and scroll.
function play(element: HTMLElement, frames: Keyframe[], duration: number) {
  const preference = window.matchMedia?.("(prefers-reduced-motion: reduce)");
  if (preference?.matches || !element.animate) return;
  const animation = element.animate(frames, { duration, easing: "cubic-bezier(.2,0,0,1)" });
  const cancel = () => animation.cancel();
  const release = () => preference?.removeEventListener?.("change", cancel);
  preference?.addEventListener?.("change", cancel);
  animation.onfinish = animation.oncancel = release;
  return cancel;
}

export function usePanelMotion(ref: RefObject<HTMLElement>, section: string) {
  useLayoutEffect(() => {
    if (ref.current) return play(ref.current, [
      { opacity: .38, translate: "0 7px" }, { opacity: 1, translate: "0 0" },
    ], 210);
  }, [ref, section]);
}

/** Measure only explicit toggles. An interrupted toggle starts from the visible height. */
export function useDisclosureMotion() {
  const [expanded, setExpanded] = useState(false);
  const ref = useRef<HTMLDivElement>(null);
  const previousHeight = useRef<number>();
  const toggle = () => {
    previousHeight.current = ref.current?.offsetHeight;
    setExpanded(value => !value);
  };
  useLayoutEffect(() => {
    const element = ref.current;
    const from = previousHeight.current;
    previousHeight.current = undefined;
    if (!element || from === undefined) return;
    // Collapsed tag rows finish measuring in a child layout effect. Read the
    // resulting height after that render, still before the browser paints.
    let disposed = false;
    let cancel: (() => void) | undefined;
    queueMicrotask(() => {
      if (disposed) return;
      const to = element.offsetHeight;
      if (from === to) return;
      cancel = play(element, [
        { height: `${from}px`, overflow: "clip" },
        { height: `${to}px`, overflow: "clip" },
      ], 220);
    });
    return () => { disposed = true; cancel?.(); };
  }, [expanded]);
  return { ref, expanded, toggle };
}

/** The moving part is a decoration. Labels and click targets never move with it. */
export function useSelectionMotion(value: string | number | undefined) {
  const marker = useRef<HTMLElement>(null);
  const previous = useRef<HTMLElement | null>(null);
  useLayoutEffect(() => {
    const current = marker.current;
    const before = previous.current;
    const after = current?.parentElement ?? null;
    previous.current = after;
    if (!current || !before?.isConnected || !after || before === after) return;
    const from = before.getBoundingClientRect();
    const to = after.getBoundingClientRect();
    if (!from.width || !to.width) return;
    const dx = from.left - to.left;
    const dy = from.top - to.top;
    // Don't sweep through unrelated sections on long jumps or wrap to a different line.
    if (Math.abs(dy) > 180 || (dx && dy)) return;
    return play(current, [
      { transform: `translate(${dx}px, ${dy}px) scaleX(${from.width / to.width})` },
      { transform: "none" },
    ], 230);
  }, [value]);
  return marker;
}

/** Animate only committed order changes, never player progress or scroll events. */
export function useListMotion(ref: RefObject<HTMLElement>, items: readonly unknown[], layout: boolean) {
  type Positions = Map<HTMLElement, { x: number; y: number }>;
  const previous = useRef<{ width: number; layout: boolean; positions: Positions }>();
  useLayoutEffect(() => {
    const list = ref.current;
    if (!list || !list.clientWidth || !list.animate || window.matchMedia?.("(prefers-reduced-motion: reduce)").matches) {
      previous.current = undefined;
      return;
    }
    const width = list.clientWidth;
    const first = previous.current?.layout === layout && previous.current.width === width ? previous.current.positions : undefined;
    const last: Positions = new Map();
    for (const item of list.children) {
      if (item instanceof HTMLElement) last.set(item, { x: item.offsetLeft, y: item.offsetTop });
    }
    previous.current = { width, layout, positions: last };
    if (!first) return;
    // Batch geometry reads before starting any animation, including large removals.
    const changes: [HTMLElement, Keyframe][] = [];
    const viewport = list.getBoundingClientRect();
    const top = Math.max(0, viewport.top);
    const bottom = Math.min(window.innerHeight, viewport.bottom);
    for (const [item, { x, y }] of last) {
      const old = first.get(item);
      if (old?.x === x && old.y === y) continue;
      const rect = item.getBoundingClientRect();
      if (rect.bottom < top || rect.top > bottom || rect.right < viewport.left || rect.left > viewport.right) continue;
      const start = old && Math.abs(old.y - y) < window.innerHeight
        ? { translate: `${old.x - x}px ${old.y - y}px` }
        : { opacity: 0, translate: "0 5px" };
      changes.push([item, start]);
    }
    const cancel = changes.map(([item, start]) => play(item, [start, { translate: "0 0", opacity: 1 }], 220));
    return () => cancel.forEach(stop => stop?.());
  }, [ref, items, layout]);
}

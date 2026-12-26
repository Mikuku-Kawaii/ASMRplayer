import { useLayoutEffect, type RefObject } from "react";

/** The parent is the fixed slot. The text itself must have a natural height.
 * Measure the rendered fonts and line breaks, including bilingual lines. */
export function fitSubtitle(text: HTMLElement) {
  const slot = text.parentElement;
  if (!slot || !slot.clientWidth || !slot.clientHeight) return;
  const width = slot.clientWidth;
  const height = slot.clientHeight;
  // The locked desktop caption has a padded ::before background. Its overflow
  // contributes to scrollWidth but must not force wrapped text onto one line.
  const fits = () => text.offsetHeight <= height && text.offsetWidth <= width;

  // Always start with the user's font. Extra context (next cue or work title)
  // may use spare space but must never shrink the current subtitle.
  text.style.removeProperty("font-size");
  const preview = text.querySelector<HTMLElement>("[data-subtitle-preview]");
  if (preview) preview.hidden = false;
  if (fits()) return;
  if (preview) {
    preview.hidden = true;
    if (fits()) return;
  }

  // Binary search in quarter pixels. Keep fractional sizes for small widgets.
  let low = 1;
  let high = Math.ceil(parseFloat(getComputedStyle(text).fontSize) * 4);
  if (!Number.isFinite(high)) return;
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    text.style.fontSize = `${mid / 4}px`;
    if (fits()) low = mid;
    else high = mid - 1;
  }
  text.style.fontSize = `${low / 4}px`;
}

export function useFittedSubtitle(ref: RefObject<HTMLElement>, content: string, appearance: string) {
  useLayoutEffect(() => {
    const text = ref.current;
    const slot = text?.parentElement;
    if (!text || !slot) return;
    const fit = () => fitSubtitle(text);
    fit();
    // Observe the slot, not the text whose size we change.
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(fit);
    observer?.observe(slot);
    document.fonts?.addEventListener?.("loadingdone", fit);
    window.addEventListener("resize", fit);
    return () => {
      observer?.disconnect();
      document.fonts?.removeEventListener?.("loadingdone", fit);
      window.removeEventListener("resize", fit);
    };
  }, [ref, content, appearance]);
}

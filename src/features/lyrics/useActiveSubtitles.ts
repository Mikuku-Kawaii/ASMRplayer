import { useEffect, useState } from "react";
import { callCommand, subscribeActiveSubtitles, type SubtitleCueDto } from "../../lib/api";

const noCues: SubtitleCueDto[] = [];

/** Every window consumes the Rust-owned selection, including generated bilingual cues. */
export function useActiveSubtitles(versionId: string | null | undefined, refresh = 0) {
  const [selection, setSelection] = useState<{ versionId: string; cues: SubtitleCueDto[] } | null>(null);
  useEffect(() => {
    let disposed = false;
    let sequence = -1;
    let stop: (() => void) | undefined;
    setSelection(null);
    if (!versionId) return;
    const accept = (next: { eventSeq: number; versionId: string; cues: SubtitleCueDto[] }) => {
      if (!disposed && next?.versionId === versionId && next.eventSeq >= sequence) {
        sequence = next.eventSeq;
        setSelection({ versionId, cues: next.cues });
      }
    };
    void subscribeActiveSubtitles(accept).then(async fn => {
      if (disposed) { fn(); return; }
      stop = fn;
      accept(await callCommand("get_active_subtitles"));
    }).catch(() => {});
    return () => { disposed = true; stop?.(); };
  }, [versionId, refresh]);
  // A track switch renders before the subscription effect can clear the old cues.
  return selection && selection.versionId === versionId ? selection.cues : noCues;
}

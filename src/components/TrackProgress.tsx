import { memo, useMemo } from "react";
import { CircleCheck } from "lucide-react";
import { formatDurationMs, type PlaybackSnapshot } from "../lib/api";
import "./trackProgress.css";

type SavedProgress = { positionMs?: number; durationMs?: number | null; completed?: boolean };
type PlayingProgress = Pick<PlaybackSnapshot, "positionMs" | "durationMs" | "state">;

// A fresh playback snapshot includes the saved positions of tracks we just left.
// The open detail and playlist pages can outlive their initial database read.
export function useQueuePositions(queue?: PlaybackSnapshot["queue"]) {
  return useMemo(() => new Map(queue?.map(item => [item.versionId, item])), [queue]);
}

export function hasLivePosition(state?: PlaybackSnapshot["state"]) {
  return state === "playing" || state === "paused" || state === "buffering" ||
    state === "loading" || state === "resolving";
}

export const TrackProgress = memo(function TrackProgress({ saved, current }: {
  saved: SavedProgress; current?: PlayingProgress;
}) {
  const live = current && hasLivePosition(current.state) ? current : undefined;
  const loading = live?.state === "loading" || live?.state === "resolving";
  const duration = live?.durationMs && live.durationMs > 0 ? live.durationMs : saved.durationMs;
  const known = duration != null && duration > 0;
  const position = live && !(loading && !live.positionMs) ? live.positionMs : saved.positionMs ?? 0;
  const done = !live && saved.completed;
  const started = !done && (position > 0 || !!live);
  const elapsed = formatDurationMs(known ? Math.min(position, duration) : position);
  const total = known ? formatDurationMs(duration) : "—";
  const label = [done ? "已听完" : started ? "听到 " + elapsed : "", known ? "时长 " + total : "时长未知"]
    .filter(Boolean).join("，");

  return <span className="track-progress" role="group" aria-label={label} title={label}
    data-long={total.length > 5 || elapsed.length > 5} data-active={!!live}>
    {done ? <span className="track-progress-done"><CircleCheck size={15} aria-hidden="true"/>已听完</span>
      : started && <>
        {!known && <span className="track-progress-prefix">听到</span>}
        <span className="track-progress-now">{elapsed}</span>
        {known && <span className="track-progress-divider" aria-hidden="true">/</span>}
      </>}
    {(known || (!done && !started)) && <span className="track-progress-total">{total}</span>}
    {known && started && <span className="track-progress-line" aria-hidden="true">
      <span style={{width: Math.max(0, Math.min(100, position / duration * 100)) + "%"}}/>
    </span>}
  </span>;
});

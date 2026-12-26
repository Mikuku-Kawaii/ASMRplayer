import { useLayoutEffect, useRef, useState } from "react";
import { AudioLines, ChevronUp, Headphones, ListMusic, Maximize2, Pin, SkipBack, SkipForward } from "lucide-react";
import { PlayPauseIcon } from "../../components/PlayPauseIcon";
import { formatDurationMs, type PlaybackSnapshot, type QueueItemDto, type SubtitleCueDto } from "../../lib/api";
import { subtitleLines } from "../lyrics/subtitleDisplay";
import { useFittedSubtitle } from "../lyrics/useFittedSubtitle";
import { useSubtitleFollow } from "../lyrics/useSubtitleFollow";

export interface MiniWindowControls {
  expanded: boolean;
  pinned: boolean;
  cues: SubtitleCueDto[];
  cueIndex: number;
  error?: string;
  onRestore: () => void;
  onExpand: (expanded: boolean) => void;
  onPin: () => void;
}

interface MiniPlayerProps extends MiniWindowControls {
  snapshot: PlaybackSnapshot;
  cover: string | null;
  waveform: number[];
  onPlayPause: () => void;
  onStep: (delta: number) => void;
  onSeek: (ms: number) => void;
  onTrack: (track: QueueItemDto) => void;
}

function MiniTimeline({ snapshot, waveform, onSeek }: Pick<MiniPlayerProps, "snapshot" | "waveform" | "onSeek">) {
  const [preview, setPreview] = useState<number | null>(null);
  const duration = Math.max(0, snapshot.durationMs ?? 0);
  const position = preview ?? snapshot.positionMs;
  const ratio = duration ? Math.max(0, Math.min(1, position / duration)) : 0;
  const seekable = !!snapshot.currentVersionId && duration > 0;
  const commit = (target: number) => {
    setPreview(null);
    if (seekable) onSeek(target);
  };

  return (
    <div className="mini-timeline tabular-nums">
      <time>{formatDurationMs(position)}</time>
      <div className="mini-wave">
        <div className="mini-wave-bars" aria-hidden="true">
          {waveform.map((peak, index) => (
            <i key={index} className={index < ratio * waveform.length ? "played" : ""}
              style={{ height: Math.min(100, Math.max(16, Math.round(peak * 100))) + "%" }} />
          ))}
        </div>
        <input type="range" aria-label="迷你窗播放进度" aria-valuetext={formatDurationMs(position)}
          min={0} max={duration || 1} step="any" value={Math.min(duration, position)} disabled={!seekable}
          onPointerDown={event => event.currentTarget.setPointerCapture?.(event.pointerId)}
          onChange={event => setPreview(event.currentTarget.valueAsNumber)}
          onPointerUp={event => commit(event.currentTarget.valueAsNumber)}
          onPointerCancel={() => setPreview(null)}
          onBlur={() => setPreview(null)}
          onKeyUp={event => {
            if (["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End", "PageUp", "PageDown"].includes(event.key)) {
              commit(event.currentTarget.valueAsNumber);
            }
          }}
        />
      </div>
      <time>{duration ? formatDurationMs(duration) : "--:--"}</time>
    </div>
  );
}

function MiniDialogue({ cues, cueIndex, snapshot, error }: Pick<MiniPlayerProps, "cues" | "cueIndex" | "snapshot" | "error">) {
  // cueIndex follows the latest start time, including gaps and backwards seeks.
  const empty = !snapshot.currentVersionId;
  let lines: string[] = [];
  for (let i = empty ? -1 : Math.min(cueIndex, cues.length - 1); i >= 0; --i) {
    const cue = cues[i];
    if (!cue || cue.startMs > snapshot.positionMs) continue;
    lines = subtitleLines(cue.text, "bilingual");
    if (lines.length) break;
  }
  const next = cues[cueIndex + 1];
  const paired = lines.length > 1;
  const playing = snapshot.state === "playing";
  const fallback = empty ? "选择音轨开始收听" : !cues.length ? "暂无同步字幕" : undefined;
  const first = lines[0] || (empty ? "尚未加载音轨" : playing ? "正在播放" : snapshot.state === "paused" ? "已暂停" : "等待播放");
  // A preview must never take space from the active cue.
  const second = paired ? lines.slice(1).join(" ") : !lines.length ? fallback : next && subtitleLines(next.text, "bilingual")[0];
  const text = useRef<HTMLDivElement>(null);
  const preview = !!lines.length && !paired;
  useFittedSubtitle(text, error || `${first}\n${second ?? ""}`, String(preview));
  return (
    <div className="mini-player-caption" data-tauri-drag-region>
      <div ref={text} className="mini-player-subtitle" role={error ? "alert" : undefined} data-tauri-drag-region>
        {error || <><span>{first}</span>{second && <span key={preview ? "preview" : "translation"} data-subtitle-preview={preview ? "" : undefined}>{second}</span>}</>}
      </div>
    </div>
  );
}

export function MiniPlayer({
  snapshot, cover, waveform, cues, cueIndex, pinned, expanded, error, onRestore, onPin,
  onPlayPause, onStep, onSeek, onTrack, onExpand,
}: MiniPlayerProps) {
  const { queue, currentVersionId, currentTrackTitle, currentQueueItemId } = snapshot;
  const [showCues, setShowCues] = useState(false);
  const [failedCover, setFailedCover] = useState<string | null>(null);
  const listButton = useRef<HTMLButtonElement>(null);
  const root = useRef<HTMLElement>(null);
  const playing = snapshot.state === "playing";
  const title = currentTrackTitle || "尚未加载音轨";
  const activeTrack = queue.findIndex(item => currentQueueItemId ? item.id === currentQueueItemId : item.versionId === currentVersionId);
  const follow = useSubtitleFollow(showCues ? cueIndex : activeTrack, showCues ? currentVersionId : "queue", expanded);

  useLayoutEffect(() => { root.current?.focus({ preventScroll: true }); }, []);

  const collapse = () => {
    listButton.current?.focus({ preventScroll: true });
    onExpand(false);
  };

  return (
    <section ref={root} className="mini-player-shell" aria-label="迷你播放器" tabIndex={-1} data-tauri-drag-region
      onKeyDown={event => {
        if (event.key !== "Escape" || event.repeat) return;
        event.preventDefault();
        if (expanded) collapse();
        else onRestore();
      }}>
      <div className="mini-player-main" data-tauri-drag-region>
        <button type="button" className="mini-player-cover" onClick={onRestore}
          aria-label="从封面还原主窗口" title="还原主窗口">
          {cover && cover !== failedCover
            ? <img src={cover} alt="" draggable={false} onError={() => setFailedCover(cover)} />
            : <Headphones size={24} aria-hidden="true" />}
        </button>
        <MiniDialogue cues={cues} cueIndex={cueIndex} snapshot={snapshot} error={error} />
        <div className="mini-player-track" title={title} data-tauri-drag-region>{title}</div>
        <div className="mini-player-secondary" data-tauri-drag-region>
          <div className="mini-player-controls" role="group" aria-label="迷你窗播放控制">
            <button type="button" className="btn-icon-sm" onClick={() => onStep(-1)} disabled={!queue.length}
              aria-label="上一首" title="上一首"><SkipBack size={15} aria-hidden="true" /></button>
            <button type="button" className="btn-play-main mini-play-btn" onClick={onPlayPause}
              disabled={!currentVersionId && !queue.length} aria-label={playing ? "暂停" : "播放"} title={playing ? "暂停" : "播放"}>
              <PlayPauseIcon playing={playing} />
            </button>
            <button type="button" className="btn-icon-sm" onClick={() => onStep(1)} disabled={!queue.length}
              aria-label="下一首" title="下一首"><SkipForward size={15} aria-hidden="true" /></button>
            <span className="mini-divider" aria-hidden="true" />
            <button ref={listButton} type="button" className="btn-icon-sm" onClick={() => onExpand(!expanded)}
              aria-label="播放队列与字幕" aria-expanded={expanded} title={expanded ? "收起列表" : "播放队列与字幕"}>
              <ListMusic size={17} aria-hidden="true" />
            </button>
            <button type="button" className="btn-icon-sm" onClick={onPin} aria-pressed={pinned}
              aria-label="迷你窗置顶" title={pinned ? "取消置顶" : "置顶迷你窗"}><Pin size={15} aria-hidden="true" /></button>
            <button type="button" className="btn-icon-sm" onClick={onRestore} aria-label="还原主窗口" title="还原主窗口">
              <Maximize2 size={15} aria-hidden="true" />
            </button>
          </div>
        </div>
        <MiniTimeline key={currentVersionId} snapshot={snapshot} waveform={waveform} onSeek={onSeek} />
      </div>
      {expanded && (
        <div className="mini-player-drawer">
          <div className="mini-drawer-header">
            <button type="button" aria-pressed={!showCues} onClick={() => setShowCues(false)}>播放队列</button>
            <button type="button" aria-pressed={showCues} onClick={() => setShowCues(true)}>字幕</button>
            <button type="button" className="btn-icon-sm" aria-label="收起列表" title="收起列表" onClick={collapse}>
              <ChevronUp size={16} aria-hidden="true" />
            </button>
          </div>
          <div {...follow} className="mini-drawer-list tabular-nums" role="group" aria-label={showCues ? "同步字幕" : "当前播放队列"}>
            {showCues ? cues.map((item, i) => (
              <button type="button" className="mini-drawer-btn mini-drawer-cue" key={item.index} data-cue-index={i}
                aria-current={i === cueIndex ? "time" : undefined} title={item.text} onClick={() => onSeek(item.startMs)}>
                <time>{formatDurationMs(item.startMs)}</time>
                <span>{item.text.replace(/\r?\n|\s*\/\/\s*/g, " · ")}</span>
              </button>
            )) : queue.map((item, i) => (
              <button type="button" className="mini-drawer-btn" key={item.id} data-cue-index={i}
                aria-current={i === activeTrack ? "true" : undefined} title={item.trackTitle} onClick={() => onTrack(item)}>
                <span className="mini-ordinal" aria-hidden="true">{i === activeTrack
                  ? <AudioLines size={15} /> : String(i + 1).padStart(2, "0")}</span>
                <span>{item.trackTitle}</span>
                <time>{item.durationMs ? formatDurationMs(item.durationMs) : "--:--"}</time>
              </button>
            ))}
            {!(showCues ? cues : queue).length && <p>{showCues ? "暂无同步字幕" : "播放队列为空"}</p>}
          </div>
        </div>
      )}
    </section>
  );
}

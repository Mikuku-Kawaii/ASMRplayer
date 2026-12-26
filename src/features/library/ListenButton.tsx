import type { MouseEventHandler } from "react";
import { formatDurationMs } from "../../lib/api";
import { PlayPauseIcon } from "../../components/PlayPauseIcon";

type ListenButtonProps = {
  onClick: MouseEventHandler<HTMLButtonElement>;
} & (
  | { variant: "card"; time: string; track: string }
  | { variant: "detail"; positionMs?: number; durationMs?: number | null; disabled: boolean }
);

export function ListenButton(props: ListenButtonProps) {
  const { onClick } = props;
  const card = props.variant === "card";
  const time = card ? props.time : props.positionMs != null ? formatDurationMs(props.positionMs) : undefined;
  const progress = !card && props.positionMs != null && props.durationMs && props.durationMs > 0
    ? Math.min(1, Math.max(0, props.positionMs / props.durationMs)) : 0;
  const description = card ? `继续收听 · ${props.track} · ${time}` : undefined;
  return (
    <button
      type="button"
      className={card ? "listen-action jacket-resume" : "listen-action btn"}
      aria-label={description}
      title={description}
      disabled={!card && props.disabled}
      onClick={onClick}
    >
      <PlayPauseIcon playing={false} />
      <span>{time ? "继续收听" : "播放"}</span>
      {time && <time data-long={time.length > 5}>{time}</time>}
      {progress > 0 && <i className="listen-progress" aria-hidden="true" style={{ width: `${progress * 100}%` }} />}
    </button>
  );
}

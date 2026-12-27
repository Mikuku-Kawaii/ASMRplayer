import type { SubtitleTaskDto } from "../../lib/recognition";

const lanes = [
  ["recognition", "当前识别", "段"],
  ["translation", "当前翻译", "句"],
  ["nextRecognition", "下一首预识别", "段"],
  ["nextTranslation", "下一首翻译", "句"],
] as const;

export function hasSubtitleLanes(task: SubtitleTaskDto) {
  return lanes.some(([key]) => task[key]);
}

export function SubtitleLanes({ task }: { task: SubtitleTaskDto }) {
  return <div className="subtitle-lanes">{lanes.map(([key, label, unit]) => {
    const lane = task[key];
    if (!lane) return null;
    const running = lane.state === "running" && task.state === "running";
    const status = lane.state === "failed" ? "失败" : lane.state === "completed" ? "已完成" :
      running ? lane.total ? "进行中" : unit === "句" ? "等待原文" : "准备中" : "已停止";
    return <div className="subtitle-lane" key={key}>
      <div><span>{label}{lane.trackTitle && " · " + lane.trackTitle}</span>
        <span>{lane.total > 0 && `${lane.completed} / ${lane.total} ${unit} · `}{status}</span></div>
      {(running || lane.total > 0) && <progress aria-label={label + "进度"}
        max={lane.total || 1} value={lane.total ? lane.completed : undefined} />}
      {lane.error && lane.error !== task.error && <span className="task-error">{lane.error}</span>}
    </div>;
  })}</div>;
}

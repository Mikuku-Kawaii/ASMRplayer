import { useCallback, useEffect, useRef, useState } from "react";
import { ArrowDown, ArrowUp, GripVertical, RotateCcw, X } from "lucide-react";
import { ContentDialog } from "../../components/ContentDialog";
import { ErrorNotice } from "../../components/ErrorNotice";
import { callCommand, normalizeAppError } from "../../lib/api";
import { continuationLabels, type Continuation } from "./filePreferences";

interface Order {
  mode: Continuation | null;
  order: string[];
  included: string[];
  excluded: string[];
}
interface Folder {
  key: string;
  path: string;
  format: string;
  count: number;
  autoCount: number;
  automatic: boolean;
  reason: string;
}
interface Preview { settings: Order; defaultMode: Continuation; folders: Folder[] }

function checked(folder: Folder, edits: Order) {
  return !edits.excluded.includes(folder.key) && (folder.automatic || edits.included.includes(folder.key));
}

export function FolderOrderDialog({ workId, onClose, onSaved }: {
  workId: string; onClose: () => void; onSaved: () => void;
}) {
  const [preview, setPreview] = useState<Preview>();
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [drag, setDrag] = useState<{ from: number; to: number }>();
  const seq = useRef(0);
  const read = useCallback(async (edits?: Order) => {
    const token = ++seq.current;
    setBusy(true); setError("");
    try {
      const data = await callCommand<Preview>("work_playback_order", { workId, edits: edits ?? null });
      if (seq.current === token) setPreview(data);
    } catch (e) { if (seq.current === token) setError(normalizeAppError(e).message); }
    finally { if (seq.current === token) setBusy(false); }
  }, [workId]);
  useEffect(() => { void read(); }, [read]);

  async function save() {
    if (!preview || busy) return;
    setBusy(true); setError("");
    try {
      await callCommand("work_playback_order", { workId, edits: preview.settings, save: true });
      onSaved();
      onClose();
    } catch (e) { setError(normalizeAppError(e).message); setBusy(false); }
  }

  function move(from: number, to: number) {
    if (!preview || busy || from === to || to < 0 || to >= preview.folders.length) return;
    const folders = [...preview.folders];
    folders.splice(to, 0, folders.splice(from, 1)[0]!);
    setPreview({ ...preview, folders, settings: { ...preview.settings, order: folders.map(f => f.key) } });
  }
  function toggle(folder: Folder, enabled: boolean) {
    if (!preview) return;
    const settings = { ...preview.settings, included: preview.settings.included.filter(k => k !== folder.key),
      excluded: preview.settings.excluded.filter(k => k !== folder.key) };
    if (folder.automatic !== enabled) (enabled ? settings.included : settings.excluded).push(folder.key);
    setPreview({ ...preview, settings });
  }

  const mode = preview?.settings.mode ?? preview?.defaultMode;
  const active = preview?.folders.filter(f => checked(f, preview.settings)).length ?? 0;
  return <ContentDialog size="wide" label="播放顺序" className="folder-order" busy={busy} onClose={onClose}>
    <header className="modal-header"><h3>播放顺序</h3>
      <button className="btn-icon" aria-label="关闭" disabled={busy} onClick={onClose}><X size={18}/></button></header>
    <div className="dialog-body">
      {busy && !preview && <p role="status">正在读取目录…</p>}
      {error && <ErrorNotice message={error}/>}
      {!preview && !busy && <button className="btn btn-secondary" onClick={() => void read()}>重新读取</button>}
      {preview && <>
        <fieldset className="file-preference-options" disabled={busy}>
          <legend>本作品的持续播放</legend>
          <div>{(Object.keys(continuationLabels) as Continuation[]).map(choice =>
            <label key={choice}><input type="radio" name="work-continuation" checked={mode === choice}
              onChange={() => void read({ ...preview.settings, mode: choice })}/><span>{continuationLabels[choice]}</span></label>)}</div>
          <p className="settings-field-hint">{preview.settings.mode === null ? "跟随文件偏好" : "本作品单独设置"} · 下次播放作品时生效</p>
          {preview.settings.mode !== null && <button type="button" className="btn btn-ghost btn-sm" onClick={() => void read({ ...preview.settings, mode: null })}>
            跟随文件偏好（{continuationLabels[preview.defaultMode]}）</button>}
        </fieldset>
        {mode === "off" ? <p className="settings-field-hint">只播放当前目录。选择持续播放后，可拖动排序并勾选要收听的目录。</p> : <>
          <div className="folder-order-caption">
            <span role="status">播放 {active} 个目录 · 跳过 {preview.folders.length - active} 个</span>
            <button type="button" className="btn btn-ghost btn-sm" disabled={busy}
              onClick={() => void read({ mode: preview.settings.mode, order: [], included: [], excluded: [] })}>
              <RotateCcw size={15}/>恢复自动排序</button>
          </div>
          <ol className="folder-order-list" aria-label="目录顺序">{preview.folders.map((folder, i) => {
            const enabled = checked(folder, preview.settings);
            const title = folder.path || "根目录";
            return <li key={folder.key} data-folder-index={i} data-active={enabled} data-target={drag?.to === i}>
              <button className="btn-icon folder-order-grip" title="拖动排序" aria-label={`拖动排序 ${title}`} disabled={busy}
                onPointerDown={event => {
                  if (event.button !== 0) return;
                  event.currentTarget.setPointerCapture(event.pointerId);
                  setDrag({ from: i, to: i });
                }}
                onPointerMove={event => {
                  if (drag?.from !== i) return;
                  const list = event.currentTarget.closest("ol")!;
                  const rect = list.getBoundingClientRect();
                  if (event.clientY < rect.top + 30) list.scrollTop -= 18;
                  if (event.clientY > rect.bottom - 30) list.scrollTop += 18;
                  const hit = document.elementFromPoint(event.clientX, Math.max(rect.top + 3, Math.min(rect.bottom - 3, event.clientY)))?.closest<HTMLElement>("[data-folder-index]");
                  if (hit && list.contains(hit)) setDrag({ from: i, to: Number(hit.dataset.folderIndex) });
                }}
                onPointerUp={() => { if (drag) move(drag.from, drag.to); setDrag(undefined); }}
                onLostPointerCapture={() => setDrag(undefined)}
                onKeyDown={e => { if (e.key === "ArrowUp" || e.key === "ArrowDown") { e.preventDefault(); move(i, i + (e.key === "ArrowUp" ? -1 : 1)); } }}>
                <GripVertical size={17}/></button>
              <label><input type="checkbox" disabled={busy} checked={enabled} onChange={e => toggle(folder, e.target.checked)}/>
                <span>{title}<small>{[folder.format.toUpperCase(), (enabled && folder.automatic ? folder.autoCount : folder.count) + " 轨", !enabled ? folder.reason || "已跳过" :
                  !folder.automatic ? "手动加入" : folder.reason].filter(Boolean).join(" · ")}</small></span>
              </label>
              <button className="btn-icon" aria-label={`上移 ${title}`} disabled={busy || !i} onClick={() => move(i, i-1)}><ArrowUp size={16}/></button>
              <button className="btn-icon" aria-label={`下移 ${title}`} disabled={busy || i+1 === preview.folders.length} onClick={() => move(i, i+1)}><ArrowDown size={16}/></button>
            </li>;
          })}</ol>
          {!active && <p role="alert">请至少保留一个可播放目录。</p>}
        </>}
      </>}
    </div>
    <footer className="modal-actions">
      <button className="btn btn-ghost" disabled={busy} onClick={onClose}>取消</button>
      <button className="btn btn-primary" disabled={busy || !preview || (mode !== "off" && !active)} onClick={() => void save()}>保存</button>
    </footer>
  </ContentDialog>;
}

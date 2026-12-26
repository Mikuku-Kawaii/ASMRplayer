import { convertFileSrc } from "@tauri-apps/api/core";
import { ChevronLeft, ChevronRight, File, FileText, Film, ImageOff, LoaderCircle, Maximize2, Minus, Plus, X } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { ContentDialog } from "../../components/ContentDialog";
import { callCommand, normalizeAppError } from "../../lib/api";
import { decodeText, fileName, fileTypes, type WorkFile } from "./workFiles";

function src(file: WorkFile) {
  return convertFileSrc(file.id, "workfile");
}

function fileSize(n: number | null) {
  if (n == null) return "";
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return Math.ceil(n / 1024) + " KB";
  return (n / 1024 / 1024).toFixed(1) + " MB";
}

function TextReader({ file }: { file: WorkFile }) {
  const [encoding, setEncoding] = useState("auto");
  const [content, setContent] = useState<ArrayBuffer>();
  const [error, setError] = useState("");
  const [size, setSize] = useState(16);
  useEffect(() => {
    let live = true;
    callCommand<ArrayBuffer>("read_work_text", { id: file.id }).then(data => {
      if (live) setContent(data);
    }).catch(reason => { if (live) setError(normalizeAppError(reason).message); });
    return () => { live = false; };
  }, [file.id]);
  const text = useMemo(() => content && decodeText(content, encoding), [content, encoding]);
  if (error) return <p role="alert">{error}</p>;
  if (text === undefined) return <p role="status">正在读取文本…</p>;
  return <>
    <div className="file-reader-tools">
      <label>编码 <select value={encoding} aria-label="文本编码" onChange={e => setEncoding(e.target.value)}>
        <option value="auto">自动</option><option value="utf-8">UTF-8</option>
        <option value="shift_jis">Shift-JIS</option><option value="gb18030">GB18030</option>
        <option value="big5">Big5</option><option value="utf-16le">UTF-16 LE</option>
        <option value="utf-16be">UTF-16 BE</option>
      </select></label>
      <button type="button" title="缩小文字" aria-label="缩小文字" disabled={size <= 12} onClick={() => setSize(size - 2)}><Minus size={15} /></button>
      <span>{size} px</span>
      <button type="button" title="放大文字" aria-label="放大文字" disabled={size >= 32} onClick={() => setSize(size + 2)}><Plus size={15} /></button>
    </div>
    <pre className="file-reader" tabIndex={0} style={{ fontSize: size }}>{text || "此文件没有内容"}</pre>
  </>;
}

function VisualPreview({ file }: { file: WorkFile }) {
  const [error, setError] = useState(false);
  const [zoom, setZoom] = useState(1);
  const [loading, setLoading] = useState(true);
  const image = file.kind === "image";
  if (error) return <p role="alert">{image ? "无法显示图片，请检查文件是否可用或超过 48 MB。" : "此视频无法播放，请检查文件状态、网络或系统编解码支持。"}</p>;
  return <>
    {image && <div className="file-reader-tools">
      <button type="button" title="缩小图片" aria-label="缩小图片" disabled={zoom <= 0.5} onClick={() => setZoom(zoom - .25)}><Minus size={16} /></button>
      <span>{Math.round(zoom * 100)}%</span>
      <button type="button" title="放大图片" aria-label="放大图片" disabled={zoom >= 4} onClick={() => setZoom(zoom + .25)}><Plus size={16} /></button>
      <button type="button" title="适应窗口" aria-label="适应窗口" onClick={() => setZoom(1)}><Maximize2 size={15} /></button>
    </div>}
    <div className="file-canvas">
      {loading && <LoaderCircle className="file-busy" size={22} aria-label="正在加载文件" />}
      {image ? <img alt={fileName(file.path)} src={src(file)} onLoad={() => setLoading(false)}
        onError={() => setError(true)} style={{ width: zoom * 100 + "%", height: zoom * 100 + "%" }} />
        : <video controls playsInline preload="metadata" aria-label={fileName(file.path)}
          src={src(file)} onLoadedMetadata={() => setLoading(false)} onError={() => setError(true)} />}
    </div>
  </>;
}

function Viewer({ files, start, close }: { files: WorkFile[]; start: WorkFile; close: () => void }) {
  const set = files.filter(f => f.kind === start.kind);
  const [index, setIndex] = useState(() => Math.max(0, set.indexOf(start)));
  const file = set[index] ?? start;
  return <ContentDialog label={fileTypes[file.kind] + "预览"} size="wide" className="work-file-dialog" onClose={close}>
    <div className="file-viewer" onKeyDown={event => {
      if ((event.target as HTMLElement).closest("video,select") || event.altKey || event.ctrlKey) return;
      if (event.key === "ArrowLeft" && index > 0) { event.preventDefault(); setIndex(index - 1); }
      if (event.key === "ArrowRight" && index + 1 < set.length) { event.preventDefault(); setIndex(index + 1); }
    }}>
      <div className="file-viewer-head">
        <strong title={file.path}>{fileName(file.path)}</strong>
        {set.length > 1 && <>
          <button type="button" title="上一个文件" aria-label="上一个文件" disabled={!index} onClick={() => setIndex(index - 1)}><ChevronLeft size={18} /></button>
          <span>{index + 1} / {set.length}</span>
          <button type="button" title="下一个文件" aria-label="下一个文件" disabled={index + 1 >= set.length} onClick={() => setIndex(index + 1)}><ChevronRight size={18} /></button>
        </>}
        <button type="button" aria-label="关闭预览" title="关闭预览" onClick={close}><X size={18} /></button>
      </div>
      {file.kind === "text" ? <TextReader file={file} key={file.id} /> : <VisualPreview key={file.id} file={file} />}
    </div>
  </ContentDialog>;
}

function Thumb({ file }: { file: WorkFile }) {
  const [failed, setFailed] = useState(false);
  if (file.kind === "image") return failed ? <ImageOff size={25} /> :
    <img loading="lazy" src={src(file)} alt="" onError={() => setFailed(true)} />;
  if (file.kind === "video") return <Film size={28} />;
  return file.kind === "text" ? <FileText size={26} /> : <File size={24} />;
}

export function WorkFileGrid({ files }: { files: WorkFile[] }) {
  const [current, setCurrent] = useState<WorkFile>();
  return <div className="work-file-grid">
    {files.map(file => {
      const title = fileName(file.path);
      const other = file.kind === "other";
      return <button key={file.id} type="button" className={'work-file-tile file-' + file.kind} disabled={other}
        title={file.path} aria-label={(other ? "不支持预览 " : "查看") + title} onClick={() => setCurrent(file)}>
        <span className="work-file-thumb"><Thumb file={file} /></span>
        <span>{title}</span>
        <small>{[other ? "不支持预览" : file.local ? "本地" : "在线", fileSize(file.size)].filter(Boolean).join(" · ")}</small>
      </button>;
    })}
    {current && files.includes(current) && <Viewer files={files} start={current} close={() => setCurrent(undefined)} />}
  </div>;
}

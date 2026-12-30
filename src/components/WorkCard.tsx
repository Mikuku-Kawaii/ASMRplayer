import { useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { CheckCircle2, HardDrive, Headphones, Mic2, Radio, Star, TriangleAlert, X } from "lucide-react";
import type { ProviderWork, WorkSummary } from "../lib/api";
import { useTypography } from "../app/TypographyProvider";
import { WorkContentBadges } from "./WorkContentBadges";
import { ContentDialog } from "./ContentDialog";
import { WorkCardTags } from "./WorkCardTags";
import { Select } from "./Select";

const densities = [
  { value: "compact", label: "紧凑" },
  { value: "standard", label: "标准" },
  { value: "relaxed", label: "宽松" },
];

export function useGridDensity() {
  const key = "asmr.workGridDensity";
  const [density, setDensity] = useState(() => {
    try { return densities.find(item => item.value === localStorage.getItem(key))?.value ?? "standard"; }
    catch { return "standard"; }
  });
  const control = <Select size="compact" variant="chip" aria-label="卡片密度" value={density}
    options={densities} onValueChange={value => {
      setDensity(value);
      try { localStorage.setItem(key, value); } catch { /* Session-only in restricted webviews. */ }
    }} />;
  return { density, control };
}

export function CardSkeletons({ online = false }: { online?: boolean }) {
  return <div role="status" aria-label="正在加载作品" data-scroll-placeholder>
    <div className="work-grid">
      {Array.from({ length: 8 }, (_, i) => <div className="work-card card-skeleton" key={i} aria-hidden="true">
        <div className="jacket-photo" />
        <div className="jacket-body"><i /><i /><i />{!online && <i />}</div>
      </div>)}
    </div>
  </div>;
}

type CardProps = {
  work: WorkSummary | ProviderWork;
  onTag: (tag: string) => void;
  onVoice?: (name: string) => void;
  footer?: ReactNode;
};

// Measure real type at the user's font size. Never split a combining mark or an emoji sequence.
const graphemes = new Intl.Segmenter(undefined, { granularity: "grapheme" });
function fitTitle(probe: HTMLElement, title: string, rows: number) {
  const text = probe.firstChild!;
  const more = probe.lastElementChild as HTMLElement;
  probe.dataset.cut = "false";
  const lineHeight = parseFloat(getComputedStyle(probe).lineHeight);
  if (!lineHeight) return { display: title, cut: false };
  const fits = () => probe.offsetHeight <= rows * lineHeight + 1;
  text.textContent = title;
  more.hidden = true;
  if (fits()) {
    // Prefer a natural phrase boundary when both halves still fit on two lines.
    const pair = title.match(/^(.{5,}?[，。！？、])(.{5,})$/u);
    if (pair && probe.offsetHeight > lineHeight + 1 && probe.offsetHeight <= 2 * lineHeight + 1) {
      const first = pair[1]!, second = pair[2]!;
      text.textContent = first + "\n" + second;
      if (probe.offsetHeight <= 2 * lineHeight + 1) return { display: text.textContent, cut: false };
    }
    return { display: title, cut: false };
  }
  probe.dataset.cut = "true";
  more.hidden = false;
  const letters = Array.from(graphemes.segment(title), part => part.segment);
  const prefix = (count: number) => letters.slice(0, count).join("").replace(/[\s，、。；：·「『（【《～]+$/u, "") + "…";
  let low = 0, high = letters.length - 1;
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    text.textContent = prefix(mid);
    if (fits()) low = mid;
    else high = mid - 1;
  }
  return { display: prefix(low), cut: true };
}

function CardCopy({ work, onTag, onVoice }: CardProps) {
  const { title, voiceActors: voices, tags } = work;
  const { value: typography, fontRevision } = useTypography();
  const root = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false);
  const [layout, setLayout] = useState({ display: title, cut: false, count: Math.min(3, voices.length) });
  useLayoutEffect(() => {
    const element = root.current!;
    const tagBox = element.querySelector<HTMLElement>(".work-card-tags");
    const heading = element.querySelector<HTMLElement>("h3")!;
    const cast = element.querySelector<HTMLElement>(".jacket-cast");
    let previousMetrics = "";
    const measure = (force = false) => {
      if (!element.offsetWidth) return;
      const twoRows = tagBox && tagBox.offsetHeight > (tagBox.querySelector("button")?.offsetHeight ?? 0) + 1;
      const style = getComputedStyle(heading);
      const rows = twoRows ? 2 : 3;
      const metrics = [style.width, style.fontFamily, style.fontSize, style.fontWeight, style.lineHeight, rows].join("|");
      if (!force && metrics === previousMetrics) return;
      previousMetrics = metrics;
      // Probes are temporary, out of flow and excluded from the accessibility tree.
      const probe = document.createElement("div");
      probe.setAttribute("aria-hidden", "true");
      probe.className = "jacket-measure";
      element.append(probe);
      const line = heading.cloneNode(false) as HTMLElement;
      const more = document.createElement("span");
      more.className = "jacket-more";
      more.textContent = "全文";
      line.append(document.createTextNode(""), more);
      probe.append(line);
      const { display, cut } = fitTitle(line, title, rows);
      let count = Math.min(3, voices.length);
      if (cast && count > 1) {
        const row = cast.cloneNode(false) as HTMLElement;
        const icon = cast.firstElementChild!.cloneNode(true);
        const label = document.createElement("span");
        const extra = document.createElement("span");
        extra.className = "cast-extra";
        row.append(icon, label, extra);
        probe.append(row);
        while (count > 1) {
          label.textContent = voices.slice(0, count).join(" · ");
          extra.hidden = count === voices.length;
          extra.textContent = "+" + (voices.length - count);
          if (row.scrollWidth <= row.clientWidth) break;
          count--;
        }
      }
      probe.remove();
      setLayout(prev => prev.display === display && prev.cut === cut && prev.count === count ? prev : { display, cut, count });
    };
    measure();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(() => measure());
    observer?.observe(heading);
    if (tagBox) observer?.observe(tagBox);
    let active = true;
    const remeasure = () => { if (active) measure(true); };
    if (document.fonts?.status === "loading") void document.fonts.ready.then(remeasure);
    return () => {
      active = false;
      observer?.disconnect();
    };
  }, [title, voices, tags, typography.font, typography.weight, fontRevision]);

  const full = () => setOpen(true);
  const { cut } = layout;
  const showVoice = (name: string, index: number) => <span className="jacket-name" key={index}>
    {index > 0 && <span aria-hidden="true"> · </span>}
    {onVoice ? <button type="button" title={`筛选声优: ${name}`} onClick={event => {
      event.stopPropagation(); setOpen(false); onVoice(name);
    }}>{name}</button> : <span title={name}>{name}</span>}
  </span>;
  return <div className="jacket-copy" ref={root}>
    <h3 className="jacket-title" title={title} aria-label={title} data-cut={cut}>
      {layout.display}{cut && <button type="button" className="jacket-more" aria-haspopup="dialog"
        aria-label="查看标题全文" onClick={event => { event.stopPropagation(); full(); }}>全文</button>}
    </h3>
    {voices.length > 0 && <div className="jacket-cast" title={`CV：${voices.join("、")}`}>
      <Mic2 size={14} aria-label="声优" />
      <span className="jacket-names">{voices.slice(0, layout.count).map(showVoice)}</span>
      {voices.length > layout.count && <button type="button" className="cast-extra" aria-haspopup="dialog"
        aria-label={`还有 ${voices.length - layout.count} 位声优，查看全部声优`}
        onClick={event => { event.stopPropagation(); full(); }}>+{voices.length - layout.count}</button>}
    </div>}
    <WorkCardTags tags={tags} onTag={onTag} onExpand={full} />
    {open && <div onClick={event => event.stopPropagation()} onContextMenu={event => event.stopPropagation()}>
      <ContentDialog label="作品信息" onClose={() => setOpen(false)} size="compact" className="jacket-dialog">
        <header className="modal-header"><h3>作品信息</h3>
          <button type="button" className="btn-icon" aria-label="关闭作品信息" title="关闭作品信息" onClick={() => setOpen(false)}><X size={18} /></button>
        </header>
        <div className="dialog-body">
          <h3>{title}</h3>
          {(work.circleName || work.rjCode) && <p>{[work.circleName, work.rjCode].filter(Boolean).join(" · ")}</p>}
          {voices.length > 0 && <section><h4>声优 · {voices.length}</h4><div>{voices.map(showVoice)}</div></section>}
          {tags.length > 0 && <section><h4>标签 · {tags.length}</h4>
            <div className="work-card-tag-dialog-list">{tags.map((tag, i) => <button type="button" key={i}
              className="tag-pill tag-pill-btn" onClick={() => { setOpen(false); onTag(tag); }}>{tag}</button>)}</div>
          </section>}
        </div>
      </ContentDialog>
    </div>}
  </div>;
}

export function WorkCardBody({ work, onTag, onVoice, footer }: CardProps) {
  const library = "id" in work;
  const cover = library ? work.coverRef : work.coverUrl;
  const [failed, setFailed] = useState<string>();
  return <>
    <div className="jacket-photo">
      {cover && cover !== failed ? <img src={cover} alt={work.title} loading="lazy" referrerPolicy="no-referrer"
        onError={() => setFailed(cover)} /> : <div className="jacket-placeholder">
          <Headphones size={38} aria-hidden="true" /><span>{cover ? "封面加载失败" : "暂无封面"}</span>
        </div>}
      <WorkContentBadges nsfw={work.nsfw} hasSubtitle={work.hasSubtitle}
        hasRecognizedSubtitle={library && work.hasRecognizedSubtitle} />
      <div className="jacket-caption">
        <div>
          {library && work.hasLocal && <span><HardDrive size={13} />本地</span>}
          {library && work.hasDownloaded && <span><CheckCircle2 size={13} />已下载</span>}
          {(!library || work.hasOnline) && <span><Radio size={14} />在线</span>}
          {library && work.availability !== "available" && <span className="source-missing"><TriangleAlert size={13} />来源缺失</span>}
          {!library && !!work.rateAverage2dp && work.rateAverage2dp > 0 && <span className="work-rating" aria-label={`评分 ${work.rateAverage2dp.toFixed(2)}`}>
            <Star aria-hidden="true" /><span>{work.rateAverage2dp.toFixed(2)}</span></span>}
        </div>
        {work.rjCode && <span title={work.rjCode}>{work.rjCode}</span>}
      </div>
    </div>
    <div className="jacket-body">
      <CardCopy work={work} onTag={onTag} onVoice={onVoice} />
      {footer && <div className="jacket-footer" onClick={event => event.stopPropagation()}>{footer}</div>}
    </div>
  </>;
}

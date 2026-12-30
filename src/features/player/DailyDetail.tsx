import { useEffect, useRef, useState } from "react";
import { listen } from "@tauri-apps/api/event";
import { FolderPlus, ListPlus, Play, Plus, Shuffle, SlidersHorizontal, Sparkles, Star, ThumbsDown, ThumbsUp, X } from "lucide-react";
import { ContentDialog, dialogAutofocus } from "../../components/ContentDialog";
import { Toast } from "../../components/Toast";
import { isTauriRuntime, normalizeAppError, subscribeSettingsUpdated, type PlaybackSnapshot } from "../../lib/api";
import { daily, dayString, today, type DailyFeed, type DailyOptions, type DailyPick } from "./daily";
import { requestPlaylist } from "./playlists";
import { DailyDate } from "./DailyDate";
import { Cover, More } from "./PlaylistView";

export function useDailyOptions() {
  const [options, set] = useState<DailyOptions>();
  useEffect(() => {
    let live = true;
    const stop = isTauriRuntime() ? listen<DailyOptions>("daily:changed", e => { if (live) set(e.payload); }) : null;
    void daily<DailyOptions>("options").then(next => { if (live) set(next); }).catch(() => {});
    return () => { live = false; void stop?.then(fn => fn()).catch(() => {}); };
  }, []);
  return options;
}

export function DailyEntry({ selected, count, open }: { selected: boolean; count?: number; open: () => void }) {
  return <div className="pl-entry">
    <button type="button" className="pl-open" aria-current={selected} onClick={open}>
      <span className="pl-cover"><DailyDate /></span>
      <span className="pl-caption"><strong>每日推荐</strong><small>{count == null ? "每天 06:00 更新" : count + " 部作品"}</small></span>
      <Sparkles size={17} className="pl-now"/>
    </button>
  </div>;
}

function Feedback({ item, act, close, busy, recorded }: {
  recorded: boolean;
  item: DailyPick; act: (kind?: string, value?: string) => void; close: () => void; busy: boolean;
}) {
  const [choose, setChoose] = useState<"tag" | "voice">();
  return <section className="daily-feedback" aria-label="推荐反馈">
    <div><strong role="status">{recorded ? "已更新推荐偏好" : "已移除《" + item.title + "》"}</strong>
      <button disabled={busy} onClick={() => act()}>撤销</button>
      <button className="pl-icon" aria-label="关闭反馈" onClick={close}><X size={16}/></button>
    </div>
    {!recorded && <div>{choose ? <>
      <button onClick={() => setChoose(undefined)}>返回</button>
      {(choose === "tag" ? item.tags : item.voices).map(value =>
        <button key={value} disabled={busy} onClick={() => act(choose, value)}>{value}</button>)}
    </> : <>
      {item.tags.length > 0 && <button onClick={() => setChoose("tag")}>少推荐某个标签</button>}
      {item.voices.length > 0 && <button onClick={() => setChoose("voice")}>少推荐某位声优</button>}
      {item.circle && <button disabled={busy} onClick={() => act("circle", item.circle)}>少推荐这个社团</button>}
      <button disabled={busy} onClick={() => act("heard")}>已经听过</button>
    </>}</div>}
  </section>;
}

type Props = {
  onSnapshot: (value: PlaybackSnapshot) => void; onSize: (n: number) => void;
  onSettings?: () => void; onLibrary?: () => void; onOpen?: (id: string, online?: boolean) => void;
};
export function DailyDetail({ onSnapshot, onSize, onSettings, onLibrary, onOpen }: Props) {
  const [feed, setFeed] = useState<DailyFeed>();
  const [date, setDate] = useState(today);
  const [feedback, setFeedback] = useState<DailyPick>();
  const [recorded, setRecorded] = useState(false);
  const [name, setName] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [request, setRequest] = useState({ offline: !navigator.onLine });
  const seq = useRef(0);
  const scroller = useRef<HTMLDivElement>(null);
  const day = feed?.day ?? date;
  const count = feed?.items.length ?? 0;
  const stale = day !== date;
  useEffect(() => {
    const timer = window.setInterval(() => setDate(today()), 15000);
    const offline = () => setRequest({offline:true});
    window.addEventListener("offline", offline);
    const synced = isTauriRuntime() ? listen<boolean>("daily:synced", event => {
      if (event.payload) setRequest(previous => ({ ...previous }));
    }) : null;
    let scope = "";
    const stop = subscribeSettingsUpdated(settings => {
      const current = JSON.stringify([settings.apiBaseUrl, settings.nsfwEnabled, settings.siteAccountName, settings.hasAuthToken]);
      if (scope !== current) {
        scope = current;
        setRequest({ offline: !navigator.onLine });
      }
    });
    return () => {
      clearInterval(timer);
      window.removeEventListener("offline", offline);
      void synced?.then(fn => fn()).catch(() => {});
      void stop.then(fn => fn()).catch(() => {});
    };
  }, []);
  useEffect(() => {
    const current = ++seq.current;
    setFeed(undefined); setFeedback(undefined); setName(undefined); setError(""); setBusy(true);
    void daily<DailyFeed>("feed", request).then(next => {
      if (seq.current === current) { setFeed(next); onSize(next.items.length); }
    }).catch(e => {
      if (seq.current === current) setError(normalizeAppError(e).message);
    }).finally(() => { if (seq.current === current) setBusy(false); });
    return () => { seq.current = current + 1; };
  }, [onSize, request]);

  async function run(action: string, item?: DailyPick, extra: object = {}) {
    if (!feed || busy) return;
    const current = seq.current;
    setBusy(true); setError(""); setNotice("");
    try {
      const result = await daily<DailyFeed | PlaybackSnapshot | boolean>(action, {
        day, scope: feed.scope, offline: feed.offline, key: item?.key, ...extra,
      });
      if (current !== seq.current) return;
      if (action === "play" || action === "append") {
        onSnapshot(result as PlaybackSnapshot);
        if (action === "append") setNotice("已加入播放队列");
      } else if (action === "save") {
        setName(undefined); setNotice("已另存为作品集");
        window.dispatchEvent(new Event("playlists:changed"));
      } else if (action === "favorite") {
        setFeed({ ...feed, items: feed.items.map(p => p === item ? { ...p, favorite: !!result } : p) });
      } else {
        const next = result as DailyFeed;
        setFeed(next); onSize(next.items.length);
        setRecorded(action === "reason");
        setFeedback(action === "undo" ? undefined : item);
        if (action === "reject") scroller.current?.scrollTo?.({top:0});
      }
    } catch (e) { setError(normalizeAppError(e).message); }
    finally { if (current === seq.current) setBusy(false); }
  }

  return <div className="pl-detail daily-detail" ref={scroller} aria-busy={busy}>
    <header className="pl-hero">
      <div className="daily-art"><DailyDate day={day}/></div>
      <div className="pl-info">
        <span className="pl-kind"><Sparkles size={16}/>{new Date(day * 86400000).toLocaleDateString("zh-CN", {month:"long", day:"numeric", weekday:"long", timeZone:"UTC"})}</span>
        <h2>每日推荐</h2>
        <div className="pl-meta">{feed && count + " 部作品　"}每天 06:00 更新</div>
      </div>
      <button className="pl-icon daily-config" aria-label="每日推荐设置" title="每日推荐设置" onClick={onSettings}><SlidersHorizontal size={20}/></button>
      <div className="pl-actions">
        <button className="pl-action primary" disabled={busy || !count} onClick={() => void run("play")}><Play size={16} fill="currentColor"/>播放全部</button>
        <button className="pl-action" disabled={busy || !count} onClick={() => void run("play", undefined, {shuffle:true})}><Shuffle size={16}/>随机播放</button>
        <button className="pl-action" disabled={busy || !count} onClick={() => setName("每日推荐 " + dayString(day))}><FolderPlus size={16}/>另存为作品集</button>
        <button className="pl-icon" disabled={busy || !count} aria-label="全部加入队列" title="全部加入队列" onClick={() => void run("append")}><ListPlus size={20}/></button>
      </div>
    </header>
    {(stale || feed?.offline) && <div className="daily-bar">
      {stale ? "今天的推荐已更新" : "离线推荐 · 仅显示本机可播放的作品"}
      <button className="pl-action" disabled={busy} onClick={() => setRequest({offline:stale && !navigator.onLine})}>{stale ? "查看今日推荐" : "查看在线推荐"}</button>
    </div>}
    {feedback && <Feedback key={feedback.key} item={feedback} busy={busy} recorded={recorded} close={() => setFeedback(undefined)}
      act={(kind, value = "") => void run(kind ? "reason" : "undo", feedback, {kind, value})}/>}
    {error && name == null && <p role="alert">{error}</p>}
    {!feed && busy ? <p role="status" className="pl-placeholder">正在挑选作品…</p> :
      !count ? <div className="pl-placeholder">
        <h3>暂时没有可推荐的作品</h3><p>可以重试，或到音频库添加未听过的作品。</p>
        <button className="pl-action primary" onClick={() => setRequest({offline:!navigator.onLine})}>重试</button>
        <button className="pl-action" onClick={onLibrary}>打开音频库</button>
      </div> : <div className="daily-list">
        <div className="daily-row daily-labels" aria-hidden="true"><span>#</span><span>作品</span><span>推荐理由</span><span>评分</span><span>操作</span></div>
        {feed?.items.map((p, i) => <div className="daily-row" key={p.key}>
          <button className="pl-icon daily-index" disabled={busy} aria-label={"播放 " + p.title} onClick={() => void run("play", p)}><span>{i+1}</span><Play size={16}/></button>
          <button className="daily-item" onClick={() => onOpen?.(p.sourceId ?? p.workId!, !!p.sourceId)} title={p.title}>
            <Cover src={p.cover}/><span className="pl-caption"><strong>{p.title}</strong>
              <small>{[p.voices.join("、") || p.circle, ...p.tags.slice(0, 3)].filter(Boolean).join(" · ")}</small>
              <small className="daily-compact">{p.why} {p.score ? "★ " + p.score.toFixed(2) : ""}</small>
            </span>
          </button>
          <span className="daily-why" title={p.why}>{p.why}</span>
          <span className="daily-score">{p.score ? <><Star size={13} fill="currentColor"/>{p.score.toFixed(2)}</> : "—"}</span>
          <span className="daily-actions">
            <button className="pl-icon" aria-pressed={p.favorite} aria-label={"喜欢 " + p.title} title="喜欢" disabled={busy} onClick={() => void run("favorite", p)}><ThumbsUp size={17} fill={p.favorite?"currentColor":"none"}/></button>
            <button className="pl-icon" aria-label={"不喜欢 " + p.title} title="不喜欢" disabled={busy || stale} onClick={() => void run("reject", p)}><ThumbsDown size={17}/></button>
            <More title={"更多操作 " + p.title} disabled={busy} items={[
              {title:"加入队列", icon:<ListPlus size={17}/>, action:() => void run("append", p)},
              {title:"加入作品集", icon:<Plus size={17}/>, action:() => requestPlaylist(p.sourceId ? {sourceWorkId:p.sourceId} : {workId:p.workId!})},
            ]}/>
          </span>
        </div>)}
      </div>}
    {name != null && <ContentDialog size="compact" label="另存为作品集" busy={busy} onClose={() => setName(undefined)}>
      <form className="dialog-form" onSubmit={e => { e.preventDefault(); if (name.trim()) void run("save", undefined, {name:name.trim()}); }}>
        <header className="modal-header"><h3>另存为作品集</h3></header>
        <div className="dialog-body"><label className="playlist-name-form">作品集名称<input ref={dialogAutofocus} className="input-text" maxLength={80} value={name} onChange={e => setName(e.target.value)}/></label>
          {error && <p role="alert">{error}</p>}</div>
        <footer className="modal-actions"><button type="button" className="btn btn-ghost" disabled={busy} onClick={() => setName(undefined)}>取消</button>
          <button className="btn btn-primary" disabled={busy || !name.trim()}>保存</button></footer>
      </form>
    </ContentDialog>}
    {notice && <Toast message={notice} onClose={() => setNotice("")}/>}
  </div>;
}

import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ListMusic, Plus, X } from "lucide-react";
import { useSavedState } from "../../app/usePagePreferences";
import { ContentDialog, dialogAutofocus } from "../../components/ContentDialog";
import { ErrorNotice } from "../../components/ErrorNotice";
import { Toast } from "../../components/Toast";
import { callCommand, formatDurationMs, normalizeAppError, type PlaybackSnapshot } from "../../lib/api";
import { markPlaylistUsed, playlistCommand, recentPlaylists, watchPlaylists, type Playlist, type PlaylistTrack } from "./playlists";

import { DailyDetail, DailyEntry, useDailyOptions } from "./DailyDetail";
import { dailyId } from "./daily";
import { PlaylistBrowser, PlaylistDetail } from "./PlaylistView";

interface Choice { id: string; title: string; detail?: string; coverRef?: string | null }
export function MemberPicker({ title, choices, existing = [], initial = [], name, loading, error, busy, onClose, onSubmit, verb = "添加", max = 500 }: {
  title: string; choices: Choice[]; existing?: string[]; initial?: string[]; name?: string; loading?: boolean; error?: string; busy?: boolean; max?:number;
  onClose: () => void; onSubmit: (ids: string[], name: string) => void; verb?: string;
}) {
  const [query,setQuery] = useState(""), [selected,setSelected] = useState<string[]>(initial), [newName,setName] = useState(name ?? "");
  const visible = choices.filter(c => (c.title+" "+(c.detail ?? "")).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()));
  return <ContentDialog label={title} busy={busy} onClose={onClose}>
    <header className="modal-header"><h3>{title}</h3><button className="btn-icon" aria-label="关闭" disabled={busy} onClick={onClose}><X size={18}/></button></header>
    <div className="dialog-body">
      {name !== undefined && <label className="playlist-name-form">新作品集名称<input className="input-text" maxLength={80} value={newName} onChange={e=>setName(e.target.value)}/></label>}
      <input ref={dialogAutofocus} className="input-text" type="search" aria-label="搜索条目" placeholder="搜索名称" value={query} onChange={e=>setQuery(e.target.value)} />
      {loading && <p role="status">正在读取…</p>}{error && <ErrorNotice message={error}/>}
      <div className="playlist-track-picker">{visible.map(c => {
        const included=existing.includes(c.id), checked=selected.includes(c.id);
        return <label key={c.id}><input type="checkbox" checked={included || checked} disabled={busy || included || (!checked && selected.length + existing.length >= max)} onChange={()=>setSelected(ids=>checked ? ids.filter(id=>id!==c.id) : [...ids,c.id])}/>
          <span><strong>{c.title}</strong><small>{included ? "已加入" : c.detail}</small></span></label>;
      })}{!loading && !visible.length && <p className="text-muted">没有符合条件的条目</p>}</div>
    </div>
    <footer className="modal-actions"><button className="btn btn-ghost" disabled={busy} onClick={onClose}>取消</button>
      <button className="btn btn-primary" disabled={busy || !selected.length || (name !== undefined && !newName.trim())}
        onClick={()=>onSubmit(choices.filter(c=>selected.includes(c.id)).map(c=>c.id),newName.trim())}>{verb}（{selected.length}）</button></footer>
  </ContentDialog>;
}
export function originWorks(tracks: PlaylistTrack[]): Choice[] {
  const groups = new Map<string, {track: PlaylistTrack; chapters: Set<string>}>();
  for (const t of tracks) {
    if (!t.workId || !t.trackId) continue;
    const g = groups.get(t.workId) ?? {track:t,chapters:new Set<string>()};
    g.chapters.add(t.trackId); groups.set(t.workId,g);
  }
  return [...groups].map(([id,{track,chapters}])=>({id,title:track.workTitle,detail:`已收 ${chapters.size} / ${track.workTrackCount ?? chapters.size} 轨`}));
}
function trackChoice(track: PlaylistTrack): Choice {
  return {id:track.versionId,title:track.title,coverRef:track.coverRef,detail:[track.workTitle,track.versionLabel,track.durationMs ? formatDurationMs(track.durationMs) : "",!track.available ? "暂不可用" : ""].filter(Boolean).join(" · ")};
}
function LibraryMemberPicker({group,busy,error,onClose,onAdd}:{group:Playlist;busy:boolean;error:string;onClose:()=>void;onAdd:(ids:string[])=>void}) {
  const [choices,setChoices]=useState<Choice[]>([]),[loading,setLoading]=useState(true),[failure,setFailure]=useState("");
  const works=group.workItems!=null;
  useEffect(()=>{
    let live=true;
    const list=works ? playlistCommand<Choice[]>("works") : playlistCommand<PlaylistTrack[]>("tracks").then(rows=>rows.map(trackChoice));
    void list.then(rows=>{if(live)setChoices(rows);}).catch(e=>{if(live)setFailure(normalizeAppError(e).message);}).finally(()=>{if(live)setLoading(false);});
    return ()=>{live=false;};
  },[works]);
  return <MemberPicker title={works?"添加作品":"添加音轨"} choices={choices} existing={group.workItems?.map(w=>w.id) ?? group.versionIds} max={works ? Infinity : 500} busy={busy} loading={loading} error={error || failure} onClose={onClose} onSubmit={onAdd}/>;
}
type Selection = { works: boolean; id: string | null };
type PlaylistProps = {
  onSnapshotChange: (value: PlaybackSnapshot) => void;
  onOpenWork?: (id: string, online?: boolean) => void;
  onSettings?: () => void;
  onLibrary?: () => void;
  currentVersionId?: string | null;
  currentWorkId?: string | null;
  playing?: boolean;
  queue?: PlaybackSnapshot["queue"];
  positionMs?: number;
  durationMs?: number | null;
  playbackState?: PlaybackSnapshot["state"];
};

export const Playlists = memo(function Playlists({ onSnapshotChange, onOpenWork, onSettings, onLibrary, ...playback }: PlaylistProps) {
  const options = useDailyOptions();
  const [dailySize, setDailySize] = useState<number>();
  const [showDaily, setShowDaily] = useState(false);
  const [groups, setGroups] = useState<Playlist[]>([]);
  const [ready, setReady] = useState(false);
  // Restore the browser independently of the picker's recently used destinations.
  const [selection, setSelection] = useSavedState<Selection | null>("playlist-selection", null,
    value => !!value && typeof value === "object" && "works" in value && typeof value.works === "boolean"
      && "id" in value && (value.id === null || typeof value.id === "string"));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [dialog, setDialog] = useState<"create" | "rename" | "remove" | "add" | "convert" | null>(null);
  const [name, setName] = useState("");
  const [editing, setEditing] = useState(false);
  const [playedId, setPlayedId] = useState<string>();
  const [undo, setUndo] = useState<null | { id: string; works: boolean; added: string[] }>(null);
  const epoch = useRef(0);
  const pending = useRef(false);
  const mutating = useRef(false);

  const reload = useCallback(async () => {
    const token = ++epoch.current;
    try {
      const rows = await playlistCommand<Playlist[]>("list");
      if (token !== epoch.current) return;
      setGroups(rows);
      setReady(true);
      setSelection(previous => {
        if (previous) return previous;
        const recent = recentPlaylists();
        const last = recent.map(id => rows.find(g => g.id === id)).find(Boolean);
        const initial = last ?? rows.find(g => g.workItems == null) ?? rows[0];
        return { works: initial?.workItems != null, id: initial?.id ?? null };
      });
    } catch (e) {
      if (token === epoch.current) setError(normalizeAppError(e).message);
    }
  }, [setSelection]);
  useEffect(() => {
    void reload();
    return watchPlaylists(() => {
      // Local changes already refresh the lists before opening the edited item.
      if (!mutating.current) void reload();
    });
  }, [reload]);

  const works = selection?.works ?? false;
  const enabled = !!options?.enabled;
  const inDaily = enabled && works && showDaily;
  useEffect(() => { if (!enabled) setShowDaily(false); }, [enabled]);
  const label = works ? "作品集" : "音轨歌单";
  const lists = useMemo(() => groups.filter(g => (g.workItems != null) === works), [groups, works]);
  const group = lists.find(g => g.id === selection?.id) ?? lists[0];
  const workCount = groups.filter(g => g.workItems != null).length;
  const tracks = group?.tracks ?? [];
  const ids = group?.workItems?.map(w => w.id) ?? group?.versionIds ?? [];
  const origins = dialog === "convert" ? originWorks(tracks) : [];
  const creating = dialog === "create";
  const formTitle = creating ? "新建" + label : "重命名";

  // A refresh from another window can remove the selected list. Never retarget an open editor.
  useEffect(() => {
    if (ready && selection && selection.id !== (group?.id ?? null)) {
      setSelection({ works, id: group?.id ?? null });
      setEditing(false);
      if (dialog !== "create") setDialog(null);
    }
  }, [ready, selection, group?.id, works, dialog, setSelection]);

  function open(id: string | null, nextWorks = works) {
    setShowDaily(false);
    setSelection({ id, works: nextWorks });
    setEditing(false);
    setDialog(null);
    setError("");
    if (id) markPlaylistUsed(id);
  }
  function show(next: NonNullable<typeof dialog>) {
    setError("");
    setDialog(next);
    if (next === "create" || next === "rename") setName(next === "create" ? "" : group?.name ?? "");
  }
  async function run<T = Playlist>(action: string, input: Record<string, unknown>, done?: (value: T) => void) {
    if (pending.current) return;
    pending.current = true;
    setBusy(true); setError(""); setUndo(null); setNotice("");
    try {
      if (action === "play" || action === "append" || action === "appendTrack") {
        const snapshot = action === "appendTrack"
          ? await callCommand<PlaybackSnapshot>("append_to_queue", { versionId: input.versionId, preferredSourceId: null })
          : await playlistCommand<PlaybackSnapshot>(action, input);
        onSnapshotChange(snapshot);
        if (action === "play") setPlayedId(String(input.id));
        else setNotice("已加入播放队列");
      } else {
        mutating.current = true;
        const value = await playlistCommand<T>(action, input);
        mutating.current = false;
        await reload();
        done?.(value);
      }
    } catch (e) {
      setError(normalizeAppError(e).message);
    } finally {
      mutating.current = false;
      pending.current = false;
      setBusy(false);
    }
  }

  function move(id: string, target: number) {
    if (group && ids.indexOf(id) !== target) {
      void run("changeMembers", { id: group.id, ...(works ? {workItems: []} : {}), itemId: id, target, expected: ids });
    }
  }

  return <section className="playlists-page" aria-label="我的歌单" aria-busy={busy}>
    <PlaylistBrowser lists={lists} playedId={playedId} selected={inDaily ? dailyId : group?.id} works={selection?.works}
      counts={[workCount + Number(enabled), groups.length - workCount]}
      first={works && enabled && <DailyEntry selected={inDaily} count={dailySize}
        open={() => {setShowDaily(true); setEditing(false); setError("");}}/>}
      {...playback} busy={busy} ready={ready} create={() => show("create")} open={open}
      play={id => void run("play", { id })} switchType={next => {
        if (next !== selection?.works) {
          open(groups.find(g => (g.workItems != null) === next)?.id ?? null, next);
          if (next && enabled) setShowDaily(true);
        }
      }}/>
    <div className="pl-content" data-page-content={ready}>
      {!dialog && error && <ErrorNotice message={error}>
        {!ready && <button className="btn btn-secondary" onClick={() => { setError(""); void reload(); }}>重试</button>}
      </ErrorNotice>}
      {!ready ? !error && <p className="pl-placeholder" role="status">正在读取歌单…</p>
        : inDaily ? <DailyDetail onSnapshot={onSnapshotChange} onSize={setDailySize} onSettings={onSettings}
          onLibrary={onLibrary} onOpen={onOpenWork}/>
        : !group ? <div key={label} className="pl-placeholder">
          <span className="pl-cover pl-stack" aria-hidden="true"><ListMusic /></span>
          <h3>还没有{label}</h3>
          <p>{works ? "从音频库或在线浏览加入整部作品。" : "从作品详情挑选音轨，按喜欢的顺序播放。"}</p>
          <button className="pl-action primary" disabled={busy} onClick={() => show("create")}><Plus size={16}/>新建{label}</button>
        </div>
        : <PlaylistDetail key={group.id} group={group} {...playback} busy={busy} editing={editing} edit={setEditing}
          play={versionId => void run("play", { id: group.id, ...(versionId ? { startVersionId: versionId } : {}) })}
          append={versionId => versionId ? void run("appendTrack", { versionId }) : void run("append", { id: group.id })}
          add={() => show("add")} convert={() => show("convert")} rename={() => show("rename")} remove={() => show("remove")}
          atStart={lists[0] === group} atEnd={lists[lists.length - 1] === group}
          moveGroup={groupDelta => void run("update", { id: group.id, groupDelta })}
          move={move} removeItem={id => void run("changeMembers", { id: group.id, remove: [id], ...(works ? {workItems: []} : {}) })}
          openWork={onOpenWork}/>}
    </div>
    {(creating || (dialog === "rename" && group)) && <ContentDialog size="compact" label={formTitle} busy={busy} onClose={() => setDialog(null)}>
      <form className="dialog-form" onSubmit={e => {
        e.preventDefault();
        if (!name.trim()) return;
        if (creating) void run("create", { name: name.trim(), ...(works ? { workItems: [] } : {}) }, p => open(p.id));
        else if (group) void run("update", { id: group.id, name: name.trim() }, () => open(group.id));
      }}>
        <header className="modal-header"><h3>{formTitle}</h3></header>
        <div className="dialog-body">
          <label className="playlist-name-form">{label}名称<input ref={dialogAutofocus} className="input-text" maxLength={80}
            value={name} onChange={e => setName(e.target.value)}/></label>
          {error && <ErrorNotice message={error}/>}
        </div>
        <footer className="modal-actions">
          <button type="button" className="btn btn-ghost" disabled={busy} onClick={() => setDialog(null)}>取消</button>
          <button className="btn btn-primary" disabled={busy || !name.trim()}>保存</button>
        </footer>
      </form>
    </ContentDialog>}
    {dialog==="remove" && group && <ContentDialog size="compact" label={`删除${label}`} busy={busy} onClose={()=>setDialog(null)}><header className="modal-header"><h3>删除「{group.name}」？</h3></header><div className="dialog-body">音频库中的内容会保留。{error && <ErrorNotice message={error}/>}</div><footer className="modal-actions"><button className="btn btn-ghost" disabled={busy} onClick={()=>setDialog(null)}>取消</button><button className="btn btn-danger" disabled={busy} onClick={()=>void run("delete",{id:group.id},()=>open(null))}>删除</button></footer></ContentDialog>}
    {dialog==="add" && group && <LibraryMemberPicker group={group} busy={busy} error={error} onClose={()=>setDialog(null)} onAdd={items=>void run<string[]>("changeMembers",{id:group.id,...(works?{workItems:items.map(id=>({id}))}:{versionIds:items})},added=>{
      setDialog(null);markPlaylistUsed(group.id);setNotice(`已加入「${group.name}」`);setUndo(added.length?{id:group.id,works,added}:null);
    })}/>}
    {dialog==="convert" && group && <MemberPicker title="整理为作品集" max={Infinity} name={group.name.slice(0,74)+" · 作品集"} choices={origins} initial={origins.map(w=>w.id)} verb="另存为作品集" busy={busy} error={error} onClose={()=>setDialog(null)}
      onSubmit={(items,newName)=>void run("create",{name:newName,workItems:items.map(id=>({id}))},p=>{open(p.id, true);setNotice("已另存为作品集，原音轨歌单已保留");})}/>}
    {notice && <Toast message={notice} onClose={()=>{setNotice("");setUndo(null);}}>
      {undo && <button className="btn btn-ghost btn-sm" onClick={()=>void run("changeMembers",{id:undo.id,remove:undo.added,...(undo.works?{workItems:[]}:{})},()=>{setNotice("");setUndo(null);})}>撤销</button>}
    </Toast>}
  </section>;
});

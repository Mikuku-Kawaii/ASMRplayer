import { useEffect, useRef, useState, type ReactNode } from "react";
import { ArrowDown, ArrowUp, AudioLines, Check, Ellipsis, FolderPlus, GripVertical, ListMusic, ListPlus, Pencil, Play, Plus, Trash2, X } from "lucide-react";
import { ContextMenu } from "../../components/ContextMenu";
import { useListMotion } from "../../components/useSurfaceMotion";
import { TrackProgress, useQueuePositions } from "../../components/TrackProgress";
import { formatDurationMs, type PlaybackSnapshot } from "../../lib/api";
import { requestPlaylist, type CollectionCard, type Playlist, type PlaylistTrack } from "./playlists";

type Playback = { currentVersionId?: string | null; currentWorkId?: string | null; playing?: boolean };
type Item = CollectionCard | PlaylistTrack;

export function Cover({ src, stacked = false }: { src?: string | null; stacked?: boolean }) {
  const [failed, setFailed] = useState<string>();
  return <span className={stacked ? "pl-cover pl-stack" : "pl-cover"} aria-hidden="true">
    {src && failed !== src
      ? <img src={src} alt="" loading="lazy" draggable={false} referrerPolicy="no-referrer" onError={() => setFailed(src)} />
      : <ListMusic />}
  </span>;
}

const members = (group: Playlist): Item[] => group.workItems != null ? group.works ?? [] : group.tracks;
const cover = (group: Playlist) => members(group).find(item => item.coverRef)?.coverRef;
const count = (group: Playlist) => group.workItems != null ? `${group.workItems.length} 部作品` : `${group.versionIds.length} 首音轨`;

function totalTime(tracks: PlaylistTrack[]) {
  const playable = tracks.filter(t => t.available);
  if (!playable.length || playable.some(t => !t.durationMs || t.durationMs <= 0)) return "";
  const ms = playable.reduce((sum, track) => sum + (track.durationMs ?? 0), 0);
  const minutes = Math.floor(ms / 60000);
  if (minutes < 1) return `${Math.floor(ms / 1000)} 秒`;
  return minutes >= 60 ? `${Math.floor(minutes / 60)} 小时 ${minutes % 60} 分` : `${minutes} 分`;
}

function workProgress(work: CollectionCard) {
  if (!work.available) return "暂不可用";
  return work.completed ? "已听完" : work.lastPositionMs ? `听到 ${formatDurationMs(work.lastPositionMs)}` : "未收听";
}

interface MenuItem { title: string; icon: ReactNode; action: () => void; disabled?: boolean; danger?: boolean }
export function More({ title, items, disabled }: { title: string; items: MenuItem[]; disabled: boolean }) {
  const [anchor, setAnchor] = useState<HTMLButtonElement | null>(null);
  return <>
    <button type="button" aria-label={title} title={title} disabled={disabled} aria-haspopup="menu" aria-expanded={!!anchor}
      className="pl-icon" onClick={e => setAnchor(anchor ? null : e.currentTarget)}><Ellipsis size={18} /></button>
    {anchor && <ContextMenu x={0} y={0} label={title} trigger={anchor} onClose={() => setAnchor(null)}>
      {items.map(item => <button key={item.title} type="button" role="menuitem" disabled={item.disabled || disabled}
        className={item.danger ? "m3-menu-item danger" : "m3-menu-item"}
        onClick={() => { setAnchor(null); item.action(); }}>{item.icon}{item.title}</button>)}
    </ContextMenu>}
  </>;
}

type BrowserProps = Playback & {
  first?: ReactNode; lists: Playlist[]; playedId?: string; queue?: PlaybackSnapshot["queue"]; selected?: string; works: boolean | undefined; counts: [number, number]; busy: boolean;
  ready: boolean; create: () => void; open: (id: string) => void; play: (id: string) => void;
  switchType: (works: boolean) => void;
};

export function PlaylistBrowser({ first, lists, selected, works, counts, busy, ready, create, open, play, switchType,
  currentWorkId, currentVersionId, playing, playedId, queue }: BrowserProps) {
  const label = works ? "作品集" : "音轨歌单";
  const list = useRef<HTMLDivElement>(null);
  useListMotion(list, lists, !ready ? "loading" : works && first ? "daily" : !!works);
  const matches = playing ? lists.filter(group => works
    ? currentWorkId && group.workItems?.some(w => w.id === currentWorkId)
    : currentVersionId && group.versionIds.includes(currentVersionId)) : [];
  // Several lists may include the playing version. Only mark a known source or an unambiguous match.
  const matchingQueue = matches.length > 1 && !works && queue?.length ? matches.filter(group => {
    const tracks = group.tracks.filter(t => t.available);
    return tracks.length === queue.length && tracks.every((t, i) => t.versionId === queue[i]?.versionId);
  }) : [];
  const active = matches.length === 1 ? matches[0] : matchingQueue.length === 1 ? matchingQueue[0]
    : matches.find(group => group.id === playedId);
  useEffect(() => {
    list.current?.querySelector<HTMLElement>('[aria-current="true"]')?.scrollIntoView?.({ block: "nearest", inline: "nearest" });
  }, [selected, works]);
  return <nav className="pl-sidebar" aria-label="选择歌单">
    <header><h2>我的歌单</h2>
      <button type="button" className="pl-icon pl-create" aria-label={`新建${label}`} title={`新建${label}`}
        disabled={busy} onClick={create}><Plus size={21}/></button>
    </header>
    <div className="pl-types" role="group" aria-label="歌单类型">
      {[true, false].map((value, i) =>
        <button type="button" key={String(value)} aria-pressed={value === works} disabled={busy} onClick={() => switchType(value)}>
          {value ? "作品集" : "音轨歌单"}<small aria-hidden="true">{ready ? counts[i] : "–"}</small>
        </button>)}
    </div>
    <div className="pl-lists" ref={list} key={label}>
      {first}
      {lists.map(group => {
        return <div className="pl-entry" key={group.id}>
          <button type="button" className="pl-open" aria-current={selected === group.id} aria-label={`打开${label} ${group.name}`}
            title={group.name} disabled={busy} onClick={() => open(group.id)}>
            <Cover src={cover(group)} />
            <span className="pl-caption"><strong>{group.name}</strong><small>{count(group)}</small></span>
            {active === group && <AudioLines className="pl-now" aria-label="正在播放" size={17}/>}
          </button>
          <button type="button" className="pl-direct" title={`播放${label} ${group.name}`} aria-label={`播放${label} ${group.name}`}
            disabled={busy || !members(group).some(row => row.available)} onClick={() => play(group.id)}>
            <Play size={17} fill="currentColor"/>
          </button>
        </div>;
      })}
    </div>
  </nav>;
}

type DetailProps = Playback & {
  queue?: PlaybackSnapshot["queue"];
  positionMs?: number; durationMs?: number | null; playbackState?: PlaybackSnapshot["state"];
  group: Playlist; busy: boolean; editing: boolean; edit: (editing: boolean) => void;
  add: () => void; play: (id?: string) => void; append: (id?: string) => void; convert: () => void;
  rename: () => void; remove: () => void; moveGroup: (delta: number) => void;
  atStart: boolean; atEnd: boolean; move: (id: string, target: number) => void; removeItem: (id: string) => void;
  openWork?: (id: string) => void;
};

export function PlaylistDetail({ group, busy, editing, edit, add, play, append, convert, rename, remove, moveGroup,
  atStart, atEnd, move, removeItem, openWork, currentWorkId, currentVersionId, playing,
  queue, positionMs, durationMs, playbackState }: DetailProps) {
  const positions = useQueuePositions(queue);
  const works = group.workItems != null;
  const rows = members(group);
  const roster = useRef<HTMLOListElement>(null);
  useListMotion(roster, rows, editing);
  const label = works ? "作品集" : "音轨歌单";
  const item = works ? "作品" : "音轨";
  const missing = rows.filter(row => !row.available).length;
  const duration = works ? "" : totalTime(group.tracks);
  const playable = rows.length > missing;
  const drag = useRef<string | null>(null);
  const [drop, setDrop] = useState<number | null>(null);
  const resetDrag = () => { drag.current = null; setDrop(null); };
  const manage: MenuItem[] = [
    { title: "重命名", icon: <Pencil size={16}/>, action: rename },
    ...(!works ? [{ title: "整理为作品集", icon: <FolderPlus size={16}/>, action: convert, disabled: !group.tracks.some(t => t.workId) }] : []),
    { title: "上移" + label, icon: <ArrowUp size={16}/>, action: () => moveGroup(-1), disabled: atStart },
    { title: "下移" + label, icon: <ArrowDown size={16}/>, action: () => moveGroup(1), disabled: atEnd },
    { title: "删除" + label, icon: <Trash2 size={16}/>, action: remove, danger: true },
  ];
  return <div className="pl-detail">
    <header className="pl-hero">
      <Cover src={cover(group)} stacked />
      <div className="pl-info">
        <div className="pl-kind"><ListMusic size={16} />{label}</div>
        <h2 title={group.name}>{group.name}</h2>
        <p className="pl-meta">{[count(group), duration, missing ? `${missing} ${works ? "部" : "首"}暂不可用` : ""].filter(Boolean).join(" · ")}</p>
      </div>
      <div className="pl-actions">
        {rows.length > 0 && <>
          <button type="button" className="pl-action primary" disabled={busy || !playable} onClick={() => play()}><Play size={16} fill="currentColor"/>播放全部</button>
          <button type="button" className="pl-action" disabled={busy || !playable} onClick={() => append()}><ListPlus size={17}/>加入队列</button>
        </>}
        <button type="button" className={rows.length ? "pl-action" : "pl-action primary"} disabled={busy} onClick={add}><Plus size={17}/>添加{item}</button>
        <button type="button" className="pl-icon" title={editing ? "完成" : "编辑"} aria-label={editing ? "完成" : "编辑"}
          aria-pressed={editing} disabled={busy} onClick={() => edit(!editing)}>{editing ? <Check size={18}/> : <Pencil size={17}/>}</button>
        <More title="歌单操作" items={manage} disabled={busy}/>
      </div>
    </header>
    <div className="pl-manage" hidden={!editing} role="group" aria-label="编辑歌单">
      {manage.map(option => <button key={option.title} type="button" className={option.danger ? "danger-text" : ""}
        disabled={!editing || busy || option.disabled} onClick={option.action}>{option.icon}{option.title}</button>)}
    </div>
    {!rows.length ? <div className="pl-placeholder"><ListMusic size={34}/><h3>还没有{item}</h3>
      <p>从音频库添加{item}，或在{works ? "作品卡片" : "作品详情"}中加入此{label}。</p></div>
    : <div className={`pl-roster${editing ? " is-editing" : ""}${works ? "" : " pl-tracks"}`}>
      <div className="pl-row pl-heading" aria-hidden="true"><span>#</span><span>{item}</span>
        <span className="pl-duration">{!editing && !works ? "听到 / 时长" : ""}</span><span>{editing && "调整顺序"}</span>
      </div>
      <ol ref={roster} aria-label={item + "列表"}>
        {rows.map((row, i) => {
          const track = "versionId" in row ? row : null;
          const work = "id" in row ? row : null;
          const id = "id" in row ? row.id : row.versionId;
          const current = id === (works ? currentWorkId : currentVersionId);
          const active = current && playing;
          const available = work ? (work.openable ?? work.available) && !!openWork : row.available;
          const detail = work ? workProgress(work) : [!row.available && "暂不可用", track?.workTitle, track?.versionLabel].filter(Boolean).join(" · ");
          const open = () => work ? openWork?.(id) : play(id);
          const commands: MenuItem[] = [
            { title: work ? "作品详情" : "从此音轨播放", icon: work ? <ListMusic size={16}/> : <Play size={16}/>, action: open, disabled: !available },
            ...(!work ? [
              { title: "加入队列", icon: <ListPlus size={16}/>, action: () => append(id), disabled: !available },
              { title: "加入音轨歌单", icon: <FolderPlus size={16}/>, action: () => requestPlaylist({ versionIds: [id] }), disabled: !available }
            ] : []),
            { title: "移出歌单", icon: <X size={16}/>, action: () => removeItem(id), danger: true }
          ];
          return <li key={id} className="pl-row" aria-current={current} data-drop={drop === i} draggable={editing && !busy}
            onDragStart={e => { drag.current=id; e.dataTransfer.effectAllowed = "move"; }}
            onDragOver={e => { if (editing && drag.current) { e.preventDefault(); setDrop(i); } }}
            onDrop={e => { e.preventDefault(); if (editing && drag.current) move(drag.current, i); resetDrag(); }}
            onDragEnd={resetDrag}>
            <span className="pl-number">{editing ? <GripVertical size={16}/> : active
              ? <AudioLines size={18} aria-label="正在播放"/> : String(i+1).padStart(2, "0")}</span>
            <button type="button" className="pl-member" disabled={busy || !available} title={row.title} onClick={open}>
              <Cover src={row.coverRef}/>
              <span className="pl-caption"><strong>{row.title}</strong><small title={detail}>{detail}</small></span>
            </button>
            <span className="pl-duration">{track && track.workId !== null && !editing &&
              <TrackProgress saved={positions.get(track.versionId) ?? track}
                current={current && playbackState && positionMs !== undefined
                  ? { state: playbackState, positionMs, durationMs } : undefined}/>}</span>
            {editing ? <div className="pl-edit">
              {[-1, 1].map(delta => <button key={delta} type="button" className="pl-icon"
                aria-label={`${delta < 0 ? "上移" : "下移"} ${row.title}`} disabled={busy || !rows[i+delta]} onClick={() => move(id, i+delta)}>
                {delta < 0 ? <ArrowUp size={16}/> : <ArrowDown size={16}/>}</button>)}
              <button type="button" className="pl-icon" aria-label={"移出 " + row.title} disabled={busy} onClick={() => removeItem(id)}><X size={16}/></button>
            </div> : <More title={`第 ${i+1} 项操作`} items={commands} disabled={busy}/>}
          </li>;
        })}
      </ol>
    </div>}
  </div>;
}

import { useMemo, useState } from "react";
import {
  AudioLines, Captions, CheckCircle2, Ellipsis, Flag, HardDrive, Languages,
  ListChecks, ListPlus, ListTree, Pause, Play, Radio, RefreshCw,
} from "lucide-react";
import { ContextMenu } from "../../components/ContextMenu";
import { ErrorNotice } from "../../components/ErrorNotice";
import {
  formatDurationMs, type DirectoryGroupOption, type MediaSourceDto, type PlaybackSnapshot,
  type TrackItemDto, type TrackVersionDto, type WorkDetailDto,
} from "../../lib/api";
import { MemberPicker } from "../player/PlaylistDrawer";
import { FolderOrderDialog } from "./FolderOrderDialog";
import { WorkFileBrowser } from "./WorkFileBrowser";
import { PlaylistMenuItem } from "../player/PlaylistPicker";
import { requestPlaylist } from "../player/playlists";
import { SubtitleSyncDialog } from "../player/SubtitleSyncDialog";
import { useSubtitleActions } from "../player/useSubtitleActions";

interface Props {
  work: WorkDetailDto;
  groups: DirectoryGroupOption[];
  group?: DirectoryGroupOption;
  playback?: PlaybackSnapshot;
  focusVersionId?: string;
  visibleLimit: number;
  onShowMore: () => void;
  onSelectGroup: (path: string) => void;
  onOrderSaved: () => void;
  onPlay: (path: string, versionId?: string) => void;
  onPlaySource: (versionId: string, sourceId: string) => void;
  onQueue: (versionId: string) => void;
  onFavorite: (versionId: string) => void;
  favoritePending: boolean;
}

type Menu = { x: number; y: number; trigger?: HTMLButtonElement; version?: TrackVersionDto };

// Keep names intact in the library. Only suppress an audio extension and an
// ordinal that duplicates the visible number in this particular directory.
function rowTitle(title: string, number: number) {
  const stem = title.replace(/\.(?:mp3|flac|wav|m4a|ogg|opus|aac|alac|wma|ape|aif|aiff)$/i, "");
  const prefix = stem.match(/^(\d{1,3})[.、_\s-]+/);
  return (prefix && Number(prefix[1]) === number ? stem.slice(prefix[0].length) : stem) || title;
}

function sourceName(source: MediaSourceDto) {
  const location = source.sourceKind === "local_imported" ? "本地" : source.sourceKind === "local_downloaded" ? "已下载" : "在线";
  return [location, source.format.toUpperCase()].filter(Boolean).join(" ");
}

function byline(track: TrackItemDto, version: TrackVersionDto, hasSub: boolean, noSubs: boolean, current?: PlaybackSnapshot) {
  if (current) {
    const status = current.state === "playing" ? "正在播放" : current.state === "paused" ? "已暂停" : "加载中";
    return status + " · " + formatDurationMs(current.positionMs);
  }
  const available = version.sources.filter(source => source.availability === "available");
  const formats = [...new Set(available.map(sourceName))];
  const source = formats.length ? formats.join(" / ") : "来源不可用";
  const subtitle = hasSub ? "含字幕" : noSubs ? "暂无字幕" : "";
  const progress = version.completed ? "已完成" : version.positionMs > 0 ? "已听 " + formatDurationMs(version.positionMs) : "";
  return [source, progress, track.versions.length > 1 && version.versionLabel, subtitle].filter(Boolean).join(" · ");
}

function directoryDuration(tracks: TrackItemDto[]) {
  let total = 0;
  for (const track of tracks) {
    const duration = track.versions[0]?.durationMs;
    if (!duration) return "";
    total += duration;
  }
  return total ? formatDurationMs(total) : "";
}

export function WorkTrackList({
  work, groups, group, playback, focusVersionId, visibleLimit, onShowMore,
  onSelectGroup, onOrderSaved, onPlay, onPlaySource, onQueue, onFavorite, favoritePending,
}: Props) {
  const [menu, setMenu] = useState<Menu | null>(null);
  const [picking, setPicking] = useState(false);
  const [ordering, setOrdering] = useState(false);
  const [syncVersions, setSyncVersions] = useState<string[] | null>(null);
  const tracks = useMemo(() => group
    ? work.tracks.filter(track => track.logicalDirPath === group.groupPath)
    : work.tracks, [work.tracks, group]);
  const versionIds = useMemo(() => [...new Set(tracks.flatMap(t => t.versions.map(v => v.id)))], [tracks]);
  const duration = useMemo(() => directoryDuration(tracks), [tracks]);
  const subtitleActions = useSubtitleActions(versionIds);
  const subtitles = useMemo(() => new Set((work.attachments ?? [])
    .filter(a => a.attachmentType === "subtitle" && a.availability === "available")
    .map(a => a.versionId)), [work.attachments]);
  const noSubs = !work.hasSubtitle && !work.hasRecognizedSubtitle && subtitles.size === 0;
  const activePlayback = playback && ["playing", "paused", "loading", "buffering", "resolving"].includes(playback.state)
    ? playback : undefined;
  const menuVersion = menu?.version;
  const targets = menuVersion ? [menuVersion.id] : versionIds;
  const closeMenu = () => setMenu(null);
  const openMenu = (trigger: HTMLButtonElement, version?: TrackVersionDto) => {
    if (menu?.trigger === trigger) return closeMenu();
    const rect = trigger.getBoundingClientRect();
    setMenu({ trigger, version, x: rect.right, y: rect.bottom });
  };

  return <WorkFileBrowser workId={work.id} groups={groups} group={group}
    focusVersionId={focusVersionId} onSelectGroup={onSelectGroup}>{lead => <>
      <div className="work-track-toolbar">
        {lead}
        <span className="work-track-summary" title={group?.groupPath}>
          {tracks.length} 轨{duration && <span> · {duration}</span>}
        </span>
        <div className="work-track-tools">
          {groups.length > 0 && <button type="button" title="播放顺序" aria-label="播放顺序"
            aria-haspopup="dialog" onClick={() => setOrdering(true)}>
            <ListTree size={16} aria-hidden="true"/><span>播放顺序</span>
          </button>}
          {group && <button type="button" className="play-directory" title="播放当前目录"
            aria-label="播放当前目录" disabled={!versionIds.length} onClick={() => onPlay(group.groupPath)}>
            <Play size={14} fill="currentColor" aria-hidden="true"/><span>播放目录</span>
          </button>}
          <button type="button" title="选择音轨" aria-label="选择音轨" disabled={!versionIds.length} onClick={() => setPicking(true)}>
            <ListChecks size={16} aria-hidden="true"/><span>选择音轨</span>
          </button>
          <button type="button" className="subtitle-tools" aria-haspopup="menu" title="字幕工具" aria-label="字幕工具"
            aria-expanded={!!menu && !menuVersion} disabled={!versionIds.length}
            onClick={event => openMenu(event.currentTarget)}>
            <Captions size={16} aria-hidden="true"/><span>字幕工具</span>
          </button>
        </div>
      </div>

      {ordering && <FolderOrderDialog workId={work.id} onSaved={onOrderSaved} onClose={() => setOrdering(false)}/>}
      {picking && <MemberPicker title="选择音轨" choices={tracks.flatMap(t => t.versions.map(v => ({
        id: v.id, title: t.title, detail: [v.versionLabel, formatDurationMs(v.durationMs)].join(" · ")
      })))} onClose={() => setPicking(false)} verb="加入音轨歌单"
        onSubmit={ids => { setPicking(false); requestPlaylist({versionIds:ids}); }}/>}
      {subtitleActions.dialog}
      {syncVersions && <SubtitleSyncDialog versionIds={syncVersions} onClose={() => setSyncVersions(null)}/>}
      {subtitleActions.error && <ErrorNotice message={subtitleActions.error}/>}
      {subtitleActions.notice && <p role="status" className="settings-field-hint">{subtitleActions.notice}</p>}
      {menu && <ContextMenu x={menu.x} y={menu.y} trigger={menu.trigger}
        label={menuVersion ? "音轨操作菜单" : "字幕工具"} onClose={closeMenu}>
        {menuVersion && <>
          <PlaylistMenuItem target={{versionIds: targets}} onClose={closeMenu}/>
          {menuVersion.sources.map(source => {
            const Icon = source.sourceKind === "online_provider" ? Radio : source.sourceKind === "local_downloaded" ? CheckCircle2 : HardDrive;
            const available = source.availability === "available";
            return <button key={source.id} type="button" role="menuitem" className="m3-menu-item"
              title={source.relativePath ?? source.remoteRelativePath ?? source.absolutePath ?? sourceName(source)}
              disabled={!available} onClick={() => { closeMenu(); onPlaySource(menuVersion.id, source.id); }}>
              <Icon size={16} aria-hidden="true"/>使用{sourceName(source)} 播放{!available && "（不可用）"}
            </button>;
          })}
          <div className="m3-menu-divider" role="separator"/>
        </>}
        <button type="button" className="m3-menu-item" role="menuitem" disabled={!subtitleActions.can(targets, false)}
          onClick={() => { closeMenu(); void subtitleActions.request(targets, false); }}>
          <AudioLines size={16} aria-hidden="true"/>识别
        </button>
        <button type="button" className="m3-menu-item" role="menuitem" disabled={!subtitleActions.can(targets, true)}
          onClick={() => { closeMenu(); void subtitleActions.request(targets, true); }}>
          <Languages size={16} aria-hidden="true"/>翻译
        </button>
        <button type="button" role="menuitem" className="m3-menu-item" disabled={subtitleActions.running}
          onClick={() => { closeMenu(); setSyncVersions(targets); }}>
          <RefreshCw size={16} aria-hidden="true"/>{menuVersion ? "同步识别字幕" : "同步字幕"}
        </button>
      </ContextMenu>}

      <table className="work-track-list" aria-label="音轨">
        <colgroup><col className="track-start-col"/><col/><col className="track-time-col"/><col className="track-tools-col"/></colgroup>
        <tbody>
          {tracks.slice(0, visibleLimit).map((track, index) => track.versions.map(version => {
            const current = activePlayback?.currentVersionId === version.id ? activePlayback : undefined;
            const duration = current?.durationMs || version.durationMs;
            const meta = byline(track, version, subtitles.has(version.id), noSubs, current);
            const play = () => onPlay(track.logicalDirPath, version.id);
            return <tr key={version.id} aria-current={current ? true : undefined}
              id={`bookmark-version-${version.id}`} tabIndex={-1}
              className={focusVersionId === version.id ? "bookmark-version-target" : undefined}
              onContextMenu={event => {
                event.preventDefault();
                setMenu({x: event.clientX, y: event.clientY, version});
              }}
              onDoubleClick={event => {
                if (!(event.target as Element).closest("button, a, input, select, textarea, [role='button']")) play();
              }}>
              <td>
                <button type="button" className="track-start" aria-label="播放" aria-describedby={`track-title-${version.id}`}
                  title="从该音轨开始播放所属目录"
                  onClick={event => { if (event.detail < 2) play(); }}>
                  {current
                    ? current.state === "paused" ? <Pause size={16}/> : <AudioLines size={17}/>
                    : <><span>{String(index + 1).padStart(2, "0")}</span><Play size={15} fill="currentColor"/></>}
                </button>
              </td>
              <td className="track-copy">
                <div className="track-name" id={`track-title-${version.id}`} title={track.title}>{rowTitle(track.title, index + 1)}</div>
                <div className="track-byline" title={version.associationState === "pending_confirm" ? "待确认变更 · " + meta : meta}>
                  {version.associationState === "pending_confirm" && <strong>待确认变更 · </strong>}
                  {meta}
                </div>
              </td>
              <td className="track-time" title="时长">{duration ? formatDurationMs(duration) : "—"}</td>
              <td>
                <div className="track-row-actions">
                  <button type="button" title="加入播放队列" aria-label="入队"
                    aria-describedby={`track-title-${version.id}`} onClick={() => onQueue(version.id)}>
                    <ListPlus size={17}/>
                  </button>
                  <button type="button" aria-pressed={!!version.isFavorite}
                    title={version.isFavorite ? "取消书签" : "添加书签，也将作品加入我的喜欢"}
                    aria-label={`${version.isFavorite ? "取消书签" : "添加书签"}：${track.title}`}
                    disabled={favoritePending} onClick={() => onFavorite(version.id)}>
                    <Flag size={16} fill={version.isFavorite ? "currentColor" : "none"}/>
                  </button>
                  <button type="button" aria-label={`更多操作：${track.title}`} title="更多操作"
                    aria-haspopup="menu" aria-expanded={menuVersion?.id === version.id}
                    onClick={event => openMenu(event.currentTarget, version)}>
                    <Ellipsis size={17}/>
                  </button>
                </div>
              </td>
            </tr>;
          }))}
        </tbody>
      </table>
      {tracks.length > visibleLimit && <div className="pagination-row">
        <button type="button" className="btn btn-secondary btn-sm" onClick={onShowMore}>
          展开更多音轨 ({visibleLimit} / {tracks.length})
        </button>
      </div>}
  </>}</WorkFileBrowser>;
}

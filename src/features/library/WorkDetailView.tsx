import { WorkCardTags } from "../../components/WorkCardTags";
import { useDisclosureMotion } from "../../components/useSurfaceMotion";
import { ListenButton } from "./ListenButton";
import { WorkTrackList } from "./WorkTrackList";
import { requestPlaylist } from "../player/playlists";
import { ErrorNotice } from "../../components/ErrorNotice";
import { Select } from "../../components/Select";
import { WorkContentBadges } from "../../components/WorkContentBadges";
import { WorkRatingSelect } from "./WorkRatingSelect";
import { ContentDialog } from "../../components/ContentDialog";
import React, { useEffect, useState, useCallback, useRef } from "react";
import {
  ArrowLeft,
  Plus,
  Download,
  Bookmark,
  Heart,
  RefreshCw,
  Edit3,
  Link2,
  RotateCcw,
  ChevronRight,
  SlidersHorizontal,
  X,
  LoaderCircle,
} from "lucide-react";
import {
  WorkDetailDto,
  DownloadPreviewDto,
  DownloadTaskDto,
  PlaybackSnapshot,
  AssociationHistoryDto,
  MediaAffinity,
  subscribeLibraryAffinity,
  callCommand,
  type SubtitleFetchResult,
  formatDurationMs,
  normalizeAppError,
  AppError,
} from "../../lib/api";
import { DownloadTaskModal } from "../../components/DownloadTaskModal";
import { CopyRjBadge } from "./CopyRjBadge";
import { defaultFilePreferences, normalizeFilePreferences, preferredDirectory, preferredDirectoryOrder, resumeDirectory, type FilePreferences } from "./filePreferences";

interface WorkDetailViewProps {
  sourceLabel?: string;
  focusVersionId?: string;
  playback?: PlaybackSnapshot;
  workId: string;
  online?: boolean;
  onBack: () => void;
  onSnapshotChange: (snap: PlaybackSnapshot) => void;
  onOpenDownloads: () => void;
  onSearchKeyword?: (keyword: string) => void;
  onError: (err: AppError) => void;
}

function DetailTitle({ value }: { value: string }) {
  const { ref, expanded: open, toggle } = useDisclosureMotion();
  const [overflow, setOverflow] = useState(false);
  React.useLayoutEffect(() => {
    const text = ref.current!.firstElementChild as HTMLElement;
    const check = () => setOverflow(text.scrollHeight > parseFloat(getComputedStyle(text).lineHeight) * 2 + 1);
    check();
    const observer = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(check);
    observer?.observe(text);
    return () => observer?.disconnect();
  }, [ref, value]);
  return <div className="detail-text" ref={ref} data-open={open}>
    <h2 title={value}>{value}</h2>
    {(overflow || open) && <button type="button" className="link-btn" aria-expanded={open}
      onClick={toggle}>{open ? "收起标题" : "展开标题"}</button>}
  </div>;
}

export function WorkDetailView(props: WorkDetailViewProps) {
  return <WorkDetailLoader key={`${props.online ? "online" : "local"}:${props.workId}`} {...props} />;
}

function WorkDetailLoader(props: WorkDetailViewProps) {
  const [detail, setDetail] = useState<WorkDetailDto | null>(null);
  const [filePreferences, setFilePreferences] = useState(defaultFilePreferences);
  const [error, setError] = useState<AppError | null>(null);
  const [attempt, setAttempt] = useState(0);
  const { workId, online, onBack } = props;
  useEffect(() => {
    let disposed = false;
    setError(null);
    const request = online
      ? callCommand<WorkDetailDto>("open_online_work", { workIdOrRj: workId, forDetail: true })
      : callCommand<WorkDetailDto>("get_work_detail", { workId });
    void Promise.all([request, callCommand<FilePreferences>("get_file_preferences")]).then(([next, preferences]) => {
      if (!disposed) { setFilePreferences(normalizeFilePreferences(preferences)); setDetail(next); }
    })
      .catch(reason => { if (!disposed) setError(normalizeAppError(reason)); });
    return () => { disposed = true; };
  }, [workId, online, attempt]);

  if (detail) return <WorkDetailContent {...props} workId={detail.id} initialDetail={detail} filePreferences={filePreferences} />;
  return <div className="page-container" aria-busy={!error}>
    <div className="detail-top-bar">
      <button type="button" className="btn btn-ghost btn-sm" onClick={onBack}><ArrowLeft size={16} />返回</button>
    </div>
    <div className="empty-state-box">
      <h2>作品详情</h2>
      {error ? <>
        <p>作品详情加载失败</p>
        <ErrorNotice message={[error.message, error.hint].filter(Boolean).join(" ")} />
        <button type="button" className="btn btn-secondary" onClick={() => setAttempt(value => value + 1)}>重新加载</button>
      </> : <div className="task-loading" role="status"><LoaderCircle size={20} aria-hidden="true" />正在加载作品与音轨…</div>}
    </div>
  </div>;
}

const WorkDetailContent: React.FC<WorkDetailViewProps & { initialDetail: WorkDetailDto; filePreferences: FilePreferences }> = ({
  workId,
  initialDetail,
  filePreferences,
  playback,
  focusVersionId,
  sourceLabel,
  onBack,
  onSnapshotChange,
  onOpenDownloads,
  onSearchKeyword,
  onError,
}) => {
  const [detail, setDetail] = useState<WorkDetailDto | null>(initialDetail);
  const [loading, setLoading] = useState(false);
  const [selectedGroupPath, setSelectedGroupPath] = useState(() => preferredDirectory(initialDetail.directoryGroups, filePreferences, resumeDirectory(initialDetail.tracks, initialDetail.lastVersionId)));
  const explicitDirectory = useRef(false);
  const [startingPlayback, setStartingPlayback] = useState(false);
  const [visibleTrackLimit, setVisibleTrackLimit] = useState<number>(100);
  const lastInitWorkIdRef = useRef<string | null>(null);

  // Override modal state
  const [coverFailed, setCoverFailed] = useState<string>();
  const voices = useDisclosureMotion();
  const tags = useDisclosureMotion();
  const [manageOpen, setManageOpen] = useState(false);
  const management = useRef<HTMLDivElement>(null);
  const manageButton = useRef<HTMLButtonElement>(null);
  const closeManagement = () => {
    setManageOpen(false);
    manageButton.current?.focus({ preventScroll: true });
  };
  useEffect(() => {
    if (!manageOpen) return;
    const outside = (event: Event) => {
      if (!management.current?.contains(event.target as Node)) setManageOpen(false);
    };
    document.addEventListener("pointerdown", outside);
    document.addEventListener("focusin", outside);
    return () => {
      document.removeEventListener("pointerdown", outside);
      document.removeEventListener("focusin", outside);
    };
  }, [manageOpen]);
  const [editingOverrides, setEditingOverrides] = useState(false);
  const [ovTitle, setOvTitle] = useState("");
  const [ovCircle, setOvCircle] = useState("");
  const [ovDesc, setOvDesc] = useState("");
  const [ovVas, setOvVas] = useState("");
  const [ovTags, setOvTags] = useState("");

  // Sync metadata & cloud subtitles from asmr.one state
  const [workCodeInput, setWorkCodeInput] = useState("");
  const sourceInput = detail?.onlineSources[0]?.sourceWorkId || detail?.rjCode || workCodeInput.trim();
  const [syncingMeta, setSyncingMeta] = useState(false);
  const [fetchingSubs, setFetchingSubs] = useState(false);
  const [subtitleNotice, setSubtitleNotice] = useState("");

  const [favoritePending, setFavoritePending] = useState<string | null>(null);
  const favoriteGate = useRef(false);

  // Download preview modal state (web asmr.one style file tree selector)
  const [dlPreview, setDlPreview] = useState<DownloadPreviewDto | null>(null);
  const [dlSelectedIds, setDlSelectedIds] = useState<Record<string, boolean>>({});
  const [preparingDownload, setPreparingDownload] = useState(false);

  // Association & Undo panel
  const [showAssocPanel, setShowAssocPanel] = useState(false);
  const [assocOnlineInput, setAssocOnlineInput] = useState("");
  const [mergeTargetVer, setMergeTargetVer] = useState("");
  const [mergeSourceVer, setMergeSourceVer] = useState("");
  const [assocHistory, setAssocHistory] = useState<AssociationHistoryDto[]>([]);

  const applyDetail = useCallback((d: WorkDetailDto) => {
      setDetail(d);
      setOvTitle(d.title);
      setOvCircle(d.circleName);
      setOvDesc(d.description);
      setOvVas(d.voiceActors.join(", "));
      setOvTags(d.tags.join(", "));
      if (d.directoryGroups.length > 0) {
        const bestGroup = preferredDirectory(d.directoryGroups, filePreferences, resumeDirectory(d.tracks, d.lastVersionId));
        if (lastInitWorkIdRef.current !== workId) {
          lastInitWorkIdRef.current = workId;
          explicitDirectory.current = false;
          setSelectedGroupPath(bestGroup);
        } else {
          setSelectedGroupPath((prev) =>
            d.directoryGroups.some((g) => g.groupPath === prev)
              ? prev
              : bestGroup
          );
        }
      } else {
        lastInitWorkIdRef.current = workId;
        setSelectedGroupPath("");
      }
  }, [workId, filePreferences]);

  const loadDetail = useCallback(async () => {
    setLoading(true);
    try {
      applyDetail(await callCommand<WorkDetailDto>("get_work_detail", { workId }));
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setLoading(false);
    }
  }, [workId, onError, applyDetail]);

  useEffect(() => {
    applyDetail(initialDetail);
  }, [initialDetail, applyDetail]);
  useEffect(() => {
    let disposed = false; let stop: (() => void) | undefined;
    let revision = 0;
    void subscribeLibraryAffinity(id => {
      if (disposed || (id && id !== workId)) return;
      const request = ++revision;
      void callCommand<WorkDetailDto>("get_work_detail", { workId }).then(next => {
        if (!disposed && request === revision) setDetail(prev => prev && next && prev.id === next.id ? next : prev);
      }).catch(e => { if (!disposed) onError(normalizeAppError(e)); });
    }).then(fn => { if (disposed) fn(); else stop = fn; });
    return () => { disposed = true; stop?.(); };
  }, [workId, onError]);

  useEffect(() => {
    if (!focusVersionId || detail?.id !== workId) return;
    const track = detail.tracks.find(t => t.versions.some(v => v.id === focusVersionId));
    if (!track) return;
    setSelectedGroupPath(track.logicalDirPath);
    setVisibleTrackLimit(detail.tracks.length);
    const frame = requestAnimationFrame(() => {
      const row = document.getElementById(`bookmark-version-${focusVersionId}`);
      row?.scrollIntoView?.({ block: "center", behavior: "auto" });
      row?.focus({ preventScroll: true });
    });
    return () => cancelAnimationFrame(frame);
  }, [detail, focusVersionId, workId]);

  const handlePlayVersion = async (
    versionId: string,
    preferredSourceId?: string | null
  ) => {
    try {
      const snap = await callCommand<PlaybackSnapshot>("play_version", {
        versionId,
        preferredSourceId: preferredSourceId ?? null,
      });
      onSnapshotChange(snap);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleAppendQueue = async (
    versionId: string,
    preferredSourceId?: string | null
  ) => {
    try {
      const snap = await callCommand<PlaybackSnapshot>("append_to_queue", {
        versionId,
        preferredSourceId: preferredSourceId ?? null,
      });
      onSnapshotChange(snap);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handlePlayGroup = async (groupPath: string, startVersionId?: string) => {
    try {
      const snap = await callCommand<PlaybackSnapshot>("play_directory_group", {
        workId,
        groupPath,
        startVersionId: startVersionId ?? null,
      });
      onSnapshotChange(snap);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handlePlayWork = async (fromStart: boolean) => {
    if (startingPlayback) return;
    setStartingPlayback(true);
    try {
      const snap = explicitDirectory.current ? await callCommand<PlaybackSnapshot>("play_directory_group", {
        workId, groupPath: selectedGroupPath, fromStart, startVersionId: null,
      }) : await callCommand<PlaybackSnapshot>("play_work", {
        workId, fromStart,
        groupPath: fromStart || !detail?.lastVersionId ? selectedGroupPath : null,
      });
      onSnapshotChange(snap);
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setStartingPlayback(false);
    }
  };

  const handleToggleCollected = async () => {
    try {
      const next = await callCommand<boolean>("toggle_collected", { workId });
      setDetail((prev) => (prev ? { ...prev, isCollected: next } : prev));
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleToggleFavorite = async () => {
    try {
      const next = await callCommand<boolean>("toggle_favorite", { workId });
      setDetail((prev) => (prev ? { ...prev, isFavorite: next } : prev));
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleSyncFromAsmrOne = async (preferOnlineCover: boolean) => {
    setSyncingMeta(true);
    try {
      const updated = await callCommand<WorkDetailDto>(
        "sync_work_from_asmr_one",
        {
          workId,
          rjOrId: sourceInput || null,
          preferOnlineCover,
        }
      );
      setDetail(updated);
      setOvTitle(updated.title);
      setOvCircle(updated.circleName);
      setOvDesc(updated.description);
      setOvVas(updated.voiceActors.join(", "));
      setOvTags(updated.tags.join(", "));
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setSyncingMeta(false);
    }
  };

  const handleFetchOnlineSubtitles = async () => {
    setFetchingSubs(true);
    setSubtitleNotice("");
    try {
      const result = await callCommand<SubtitleFetchResult>(
        "fetch_online_subtitles_for_work",
        {
          workId,
          rjOrId: sourceInput || null,
        }
      );
      setDetail(result.detail);
      setSubtitleNotice(result.message);
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setFetchingSubs(false);
    }
  };

  const handleFavoriteTrack = async (versionId: string) => {
    if (favoriteGate.current) return;
    favoriteGate.current = true; setFavoritePending(versionId);
    try {
      const next = await callCommand<MediaAffinity>("toggle_version_favorite", { versionId });
      setDetail(prev => prev && prev.id === next.workId ? { ...prev, isFavorite: next.isFavorite,
        tracks: prev.tracks.map(t => ({ ...t, versions: t.versions.map(v => v.id === versionId ? { ...v, isFavorite: next.isVersionFavorite } : v) })) } : prev);
    } catch (e) { onError(normalizeAppError(e)); }
    finally { favoriteGate.current = false; setFavoritePending(null); }
  };

  const applyOverrideField = (field: string, updated: WorkDetailDto) => {
    setDetail(updated);
    if (field === "title") setOvTitle(updated.title);
    if (field === "circle_name") setOvCircle(updated.circleName);
    if (field === "description") setOvDesc(updated.description);
    if (field === "voice_actors") setOvVas(updated.voiceActors.join(", "));
    if (field === "tags") setOvTags(updated.tags.join(", "));
  };
  const handleSaveOverrideField = async (
    field: string,
    mode: "set" | "cleared",
    valueText: string | null
  ) => {
    try {
      const updated = await callCommand<WorkDetailDto>("set_work_override", {
        workId,
        field,
        overrideMode: mode,
        valueText,
      });
      applyOverrideField(field, updated);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleResetOverrideField = async (field: string) => {
    try {
      const updated = await callCommand<WorkDetailDto>("reset_work_override", {
        workId,
        field,
      });
      applyOverrideField(field, updated);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleOpenDownloadPreview = async (sourceIds?: string[]) => {
    setPreparingDownload(true);
    try {
      let prev = await callCommand<DownloadPreviewDto | null>(
        "prepare_work_download",
        {
          workId,
          rjOrId:
            detail?.onlineSources[0]?.sourceWorkId ?? detail?.rjCode ?? null,
        }
      );
      if (!prev || !Array.isArray(prev.items)) {
        prev = await callCommand<DownloadPreviewDto>("preview_download", {
          workId,
          sourceIds: sourceIds ?? null,
        });
      }
      setDlPreview(prev);
      const filterSet =
        sourceIds && sourceIds.length > 0 ? new Set(sourceIds) : null;
      const map: Record<string, boolean> = {};
      for (const item of prev.items) {
        const canSelect = !item.alreadyDownloaded && !item.alreadyQueued;
        map[item.sourceId] = filterSet
          ? canSelect && filterSet.has(item.sourceId)
          : canSelect;
      }
      setDlSelectedIds(map);
      await loadDetail();
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setPreparingDownload(false);
    }
  };

  const handleConfirmDownload = async () => {
    if (!dlPreview) return;
    const chosen = dlPreview.items
      .filter((i) => dlSelectedIds[i.sourceId])
      .map((i) => i.sourceId);
    if (chosen.length === 0) return;
    try {
      await callCommand<DownloadTaskDto[]>("enqueue_downloads", {
        workId,
        sourceIds: chosen,
      });
      setDlPreview(null);
      onOpenDownloads();
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleLoadAssocHistory = async () => {
    try {
      const hist = await callCommand<AssociationHistoryDto[]>(
        "list_association_history"
      );
      setAssocHistory(hist);
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleAssociateOnlineByInput = async () => {
    if (!assocOnlineInput.trim()) return;
    try {
      const onlineDetail = await callCommand<WorkDetailDto>("open_online_work", {
        workIdOrRj: assocOnlineInput.trim(),
      });
      if (onlineDetail.id !== workId) {
        await callCommand<string>("associate_works", {
          localWorkId: workId,
          onlineWorkId: onlineDetail.id,
        });
      }
      setAssocOnlineInput("");
      await loadDetail();
      await handleLoadAssocHistory();
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleMergeVersions = async () => {
    if (!mergeTargetVer || !mergeSourceVer || mergeTargetVer === mergeSourceVer)
      return;
    try {
      await callCommand<string>("associate_versions", {
        targetVersionId: mergeTargetVer,
        sourceVersionId: mergeSourceVer,
      });
      setMergeSourceVer("");
      await loadDetail();
      await handleLoadAssocHistory();
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const handleUndoAssociation = async (historyId: string) => {
    try {
      await callCommand("undo_association", { historyId });
      await loadDetail();
      await handleLoadAssocHistory();
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const groups = React.useMemo(() => preferredDirectoryOrder(detail?.directoryGroups ?? [], filePreferences),
    [detail?.directoryGroups, filePreferences]);
  const lastVersion = React.useMemo(() => {
    if (!detail?.lastVersionId) return;
    for (const track of detail.tracks) {
      const version = track.versions.find(v => v.id === detail.lastVersionId);
      if (version) return version;
    }
  }, [detail]);

  if (loading || !detail) {
    return (
      <div className="page-container">
        <div className="detail-top-bar">
          <button type="button" className="btn btn-ghost btn-sm" onClick={onBack}>
            <ArrowLeft size={16} />
            <span>返回</span>
          </button>
        </div>
      </div>
    );
  }

  const activeGroup = detail.directoryGroups.find(
    (g) => g.groupPath === selectedGroupPath
  );
  // 在线作品即使音频已下载，仍可下载封面、字幕和文档。
  const isLocalWork = detail.tracks.some((t) =>
    t.versions.some((v) =>
      v.sources.some((s) => s.sourceKind === "local_imported")
    )
  );

  const hasDownloadableOnline = detail.tracks.some((t) =>
    t.versions.some(
      (v) =>
        v.sources.some((s) => s.sourceKind === "online_provider")
    )
  );

  const canResume = detail.lastVersionId && !lastVersion?.completed;
  const current = playback && playback.currentVersionId === detail.lastVersionId &&
    (!playback.currentWorkId || playback.currentWorkId === detail.id) &&
    (playback.state === "playing" || playback.state === "paused") ? playback : undefined;
  const positionMs = current?.positionMs ?? detail.lastPositionMs ?? lastVersion?.positionMs ?? 0;
  const durationMs = current?.durationMs || lastVersion?.durationMs;

  const canDownloadOnline =
    !isLocalWork &&
    (hasDownloadableOnline ||
      (detail.tracks.length === 0 &&
        (detail.onlineSources.length > 0 || Boolean(detail.rjCode))));

  const allVersionsFlat = detail.tracks.flatMap((t) =>
    t.versions.map((v) => ({
      versionId: v.id,
      label: `[${t.logicalDirPath || "根"}] ${t.title} (${v.versionLabel}, 进度 ${formatDurationMs(v.positionMs)})`,
    }))
  );

  return (
    <div className="page-container work-detail-page">
      <div className="detail-top-bar">
        <button type="button" className="btn btn-ghost btn-sm detail-back" onClick={onBack}
          aria-label={sourceLabel ? "返回" + sourceLabel : "返回"}>
          <ArrowLeft size={16} aria-hidden="true" />
          <span>{sourceLabel || "返回"}</span>
        </button>
        <span className="detail-origin" aria-current="page"><ChevronRight size={13} aria-hidden="true" />作品详情</span>
        <div ref={management} className="detail-management" onKeyDown={event => {
          if (event.key === "Escape" && manageOpen) {
            event.preventDefault(); event.stopPropagation(); closeManagement();
          }
        }}>
          <button ref={manageButton} type="button" className="btn btn-ghost btn-sm" aria-expanded={manageOpen}
            onClick={() => setManageOpen(!manageOpen)}><SlidersHorizontal size={16} aria-hidden="true" />管理作品</button>
          {manageOpen && <div className="detail-top-actions" role="group" aria-label="作品管理操作">
            {!detail.rjCode && !detail.onlineSources.length && (
              <label className="detail-work-code">
                作品编号
                <input
                  type="text"
                  className="input-text input-sm"
                  placeholder="RJ、VJ、BJ 编号或站内 ID"
                  value={workCodeInput}
                  onChange={(e) => setWorkCodeInput(e.target.value)}
                />
              </label>
            )}

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              disabled={syncingMeta || !sourceInput}
              onClick={() => { closeManagement(); void handleSyncFromAsmrOne(true); }}
              title="优先从 ASMR.one 获取资料，未收录时按作品编号查询 DLsite"
            >
              <RefreshCw size={15} />
              <span>同步元数据</span>
            </button>

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              disabled={fetchingSubs}
              onClick={() => { closeManagement(); void handleFetchOnlineSubtitles(); }}
              title="按作品编号匹配字幕，优先官中和人工汉化，缺少时再用 AI 字幕"
            >
              <RefreshCw size={15} />
              <span>{fetchingSubs ? "正在抓取字幕…" : "多来源抓取"}</span>
            </button>

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => { closeManagement(); setEditingOverrides(true); }}
            >
              <Edit3 size={15} />
              <span>编辑元数据</span>
            </button>

            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => {
                closeManagement();
                setShowAssocPanel(true);
                void handleLoadAssocHistory();
              }}
            >
              <Link2 size={15} />
              <span>关联与撤销</span>
            </button>
          </div>}
        </div>
      </div>

      {(fetchingSubs || subtitleNotice) && <div role="status" className="settings-field-hint">
        {fetchingSubs ? "正在匹配本地字幕并查询多个字幕来源…" : subtitleNotice}
      </div>}
      <section className="detail-hero-card">
        <div className="detail-hero-layout">
          {detail.coverRef && coverFailed !== detail.coverRef && (
            <div className="detail-cover-wrap">
              <img
                src={detail.coverRef}
                alt={detail.title}
                className="detail-cover-img"
                referrerPolicy="no-referrer"
                onError={() => setCoverFailed(detail.coverRef ?? undefined)}
              />
            </div>
          )}

          <div className="detail-hero-main">
            <div className="detail-title-block">
              <div className="detail-reference">
                {detail.rjCode && <CopyRjBadge key={detail.rjCode} code={detail.rjCode} />}
                <WorkContentBadges nsfw={detail.nsfw} hasSubtitle={detail.hasSubtitle} hasRecognizedSubtitle={detail.hasRecognizedSubtitle} overlay={false} />
              </div>
              <DetailTitle value={detail.title} />
            </div>
            <div className="work-card-meta" ref={voices.ref}>
              {detail.circleName && <span className="detail-circle" title={detail.circleName}>社团 {detail.circleName}</span>}
              {detail.authors && <span className="detail-circle" title={detail.authors}>作者 {detail.authors}</span>}
              {detail.metadataProvider === "dlsite" && <span className="detail-circle">资料来自 DLsite</span>}
              {detail.voiceActors.length > 0 && (
                <span className="cv-list" data-open={voices.expanded}>
                  声优
                  {(voices.expanded ? detail.voiceActors : detail.voiceActors.slice(0, 3)).map((va) => (
                    <button
                      key={va}
                      type="button"
                      className="cv-pill cv-pill-btn"
                      onClick={() => onSearchKeyword?.(va)}
                      aria-label={`搜索声优 ${va}`}
                      title={`点击寻找声优「${va}」的相关作品`}
                    ><span className="ui-tag-label">{va}</span></button>
                  ))}
                  {detail.voiceActors.length > 3 && <button type="button" className="link-btn"
                    aria-expanded={voices.expanded} aria-label={voices.expanded ? "收起声优" : "展开全部声优"}
                    onClick={voices.toggle}>
                    {voices.expanded ? "收起" : `+${detail.voiceActors.length - 3}`}
                  </button>}
                </span>
              )}
            </div>

            {detail.tags.length > 0 && <div ref={tags.ref}>
              {!tags.expanded ? <WorkCardTags tags={detail.tags} inline onTag={tag => onSearchKeyword?.(tag)}
                onExpand={tags.toggle} /> : (
                <div className="work-tags detail-full-tags">
                  {detail.tags.map((tag) => (
                    <button
                      key={tag}
                      type="button"
                      className="tag-pill tag-pill-btn"
                      onClick={() => onSearchKeyword?.(tag)}
                      aria-label={`搜索标签 ${tag}`}
                      title={`点击寻找包含标签「${tag}」的作品`}
                    ><span className="ui-tag-label">{tag}</span></button>
                  ))}
                  <button type="button" className="link-btn" onClick={tags.toggle}>收起标签</button>
                </div>
              )}
            </div>}
          </div>
            <div className="detail-hero-buttons">
              {(detail.lastVersionId || detail.directoryGroups.length > 0) && (
                <ListenButton variant="detail" positionMs={canResume ? positionMs : undefined} durationMs={durationMs}
                  disabled={startingPlayback} onClick={() => void handlePlayWork(false)} />
              )}

              {detail.directoryGroups.length > 0 && <button type="button" className="btn btn-secondary detail-restart"
                disabled={startingPlayback} title="从所选目录或播放顺序的第一首开始"
                aria-label="从头播放" onClick={() => void handlePlayWork(true)}><RotateCcw size={18} /></button>}

              <i className="detail-action-divider" aria-hidden="true" />
              <button
                type="button"
                aria-label={detail.isFavorite ? "已喜欢" : "喜欢"}
                className={
                  detail.isFavorite
                    ? "btn btn-tonal favorite-action"
                    : "btn btn-secondary favorite-action"
                }
                onClick={() => void handleToggleFavorite()}
                aria-pressed={detail.isFavorite}
                title={
                  detail.isFavorite
                    ? "取消喜欢"
                    : "加入「我的喜欢」"
                }
              >
                <Heart
                  size={20}
                  fill={detail.isFavorite ? "currentColor" : "none"}
                />
              </button>
              {!isLocalWork && <button type="button" className="btn detail-collect"
                aria-label={detail.isCollected ? "已收藏" : "收藏"} aria-pressed={detail.isCollected}
                title={detail.isCollected ? "移出我的音频库（保留已下载文件）" : "移到我的音频库"}
                onClick={() => void handleToggleCollected()}>
                <Bookmark size={19} fill={detail.isCollected ? "currentColor" : "none"} />
              </button>}
              <button type="button" className="btn btn-secondary" onClick={()=>requestPlaylist({workId, directory:activeGroup?.groupPath,format:activeGroup?.formats.length===1 ? activeGroup.formats[0] : undefined})}><Plus size={17}/>加入作品集</button>

              {canDownloadOnline && (
                <button
                  type="button"
                  className="btn btn-secondary"
                  disabled={preparingDownload}
                  title="选择要下载的音频、封面、字幕和文档"
                  onClick={() => void handleOpenDownloadPreview()}
                >
                  <Download size={16} />
                  <span>下载</span>
                </button>
              )}
            </div>
        </div>
      </section>

      {editingOverrides && (
        <ContentDialog size="wide" label="编辑作品元数据" onClose={() => setEditingOverrides(false)}>
          <div className="modal-header">
            <h3>编辑作品元数据</h3>
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => setEditingOverrides(false)}
              aria-label="关闭元数据编辑"
              title="关闭元数据编辑"
            >
              <X size={16} aria-hidden="true" />
            </button>
          </div>
<div className="dialog-body">
          <div className="override-grid">
            <WorkRatingSelect key={detail.id} detail={detail} onSaved={setDetail} onError={onError} />
            <div className="override-row">
              <label>标题</label>
              <input
                type="text"
                className="input-text"
                value={ovTitle}
                onChange={(e) => setOvTitle(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() => void handleSaveOverrideField("title", "set", ovTitle)}
              >
                保存
              </button>
              <button type="button" className="btn btn-secondary btn-sm" onClick={() => void handleSaveOverrideField("title", "cleared", null)}>清空</button>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => void handleResetOverrideField("title")}
              >
                重置
              </button>
            </div>

            <div className="override-row">
              <label>社团名</label>
              <input
                type="text"
                className="input-text"
                value={ovCircle}
                onChange={(e) => setOvCircle(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() =>
                  void handleSaveOverrideField("circle_name", "set", ovCircle)
                }
              >
                保存
              </button>
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() =>
                  void handleSaveOverrideField("circle_name", "cleared", null)
                }
              >
                清空
              </button>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => void handleResetOverrideField("circle_name")}
              >
                重置
              </button>
            </div>

            <div className="override-row">
              <label>简介</label>
              <input
                type="text"
                className="input-text"
                value={ovDesc}
                onChange={(e) => setOvDesc(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() =>
                  void handleSaveOverrideField("description", "set", ovDesc)
                }
              >
                保存
              </button>
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() =>
                  void handleSaveOverrideField("description", "cleared", null)
                }
              >
                清空
              </button>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => void handleResetOverrideField("description")}
              >
                重置
              </button>
            </div>

            <div className="override-row">
              <label>声优 CV</label>
              <input
                type="text"
                className="input-text"
                value={ovVas}
                onChange={(e) => setOvVas(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() => {
                  const arr = ovVas
                    .split(",")
                    .map((s) => s.trim())
                    .filter(Boolean);
                  void handleSaveOverrideField(
                    "voice_actors",
                    "set",
                    JSON.stringify(arr)
                  );
                }}
              >
                保存
              </button>
              <button type="button" className="btn btn-secondary btn-sm" onClick={() => void handleSaveOverrideField("voice_actors", "cleared", null)}>清空</button>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => void handleResetOverrideField("voice_actors")}
              >
                重置
              </button>
            </div>

            <div className="override-row">
              <label>标签</label>
              <input
                type="text"
                className="input-text"
                value={ovTags}
                onChange={(e) => setOvTags(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() => {
                  const arr = ovTags
                    .split(",")
                    .map((s) => s.trim())
                    .filter(Boolean);
                  void handleSaveOverrideField(
                    "tags",
                    "set",
                    JSON.stringify(arr)
                  );
                }}
              >
                保存
              </button>
              <button type="button" className="btn btn-secondary btn-sm" onClick={() => void handleSaveOverrideField("tags", "cleared", null)}>清空</button>
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => void handleResetOverrideField("tags")}
              >
                重置
              </button>
            </div>
          </div>
        </div>
</ContentDialog>
      )}

      {showAssocPanel && (
        <ContentDialog size="wide" label="作品与音轨版本关联" onClose={() => setShowAssocPanel(false)}>
          <div className="modal-header">
            <h3>作品与音轨版本关联</h3>
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => setShowAssocPanel(false)}
              aria-label="关闭关联与撤销"
              title="关闭关联与撤销"
            >
              <X size={16} aria-hidden="true" />
            </button>
          </div>
<div className="dialog-body">

          <div className="override-grid">
            <div className="override-row">
              <label htmlFor="associate-online-work-code">关联在线作品</label>
              <input
                id="associate-online-work-code"
                type="text"
                className="input-text"
                placeholder="作品编号或站内 ID"
                value={assocOnlineInput}
                onChange={(e) => setAssocOnlineInput(e.target.value)}
              />
              <button
                type="button"
                className="btn btn-primary btn-sm"
                onClick={() => void handleAssociateOnlineByInput()}
              >
                确认关联
              </button>
            </div>

            <div className="override-row">
              <label>合并同版本音轨</label>
              <Select
                aria-label="保留的目标版本"
                value={mergeTargetVer}
                onValueChange={setMergeTargetVer}
                options={[{ value: "", label: "选择保留的目标版本..." }, ...allVersionsFlat.map(v => ({ value: v.versionId, label: v.label }))]}
              />
              <Select
                aria-label="合并入目标的源版本"
                value={mergeSourceVer}
                onValueChange={setMergeSourceVer}
                options={[{ value: "", label: "选择合并入目标的源版本..." }, ...allVersionsFlat.map(v => ({ value: v.versionId, label: v.label }))]}
              />
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={() => void handleMergeVersions()}
              >
                确认合并
              </button>
            </div>
          </div>

          {assocHistory.length > 0 && (
            <div className="assoc-history-box">
              <h4>关联记录</h4>
              <ul className="bookmark-list">
                {assocHistory.map((h) => (
                  <li key={h.id} className="bookmark-item">
                    <span>
                      [{h.entityType === "work" ? "作品关联" : "版本合并"}]{" "}
                      {h.conflictNote ?? ""} ({h.createdAt})
                    </span>
                    {!h.undone ? (
                      <button
                        type="button"
                        className="btn btn-secondary btn-sm"
                        onClick={() => void handleUndoAssociation(h.id)}
                      >
                        <RotateCcw size={13} />
                        <span>撤销</span>
                      </button>
                    ) : (
                      <span className="text-muted">已撤销</span>
                    )}
                  </li>
                ))}
              </ul>
            </div>
          )}
        </div>
</ContentDialog>
      )}

      {dlPreview && (
        <DownloadTaskModal
          preview={dlPreview}
          selectedIds={dlSelectedIds}
          onChangeSelectedIds={setDlSelectedIds}
          onConfirm={() => void handleConfirmDownload()}
          onClose={() => setDlPreview(null)}
        />
      )}

      <WorkTrackList key={detail.id} work={detail} group={activeGroup}
        groups={groups}
        playback={playback} focusVersionId={focusVersionId} visibleLimit={visibleTrackLimit}
        onShowMore={() => setVisibleTrackLimit(n => n + 100)}
        onOrderSaved={() => { explicitDirectory.current = false; }}
        onSelectGroup={path => { explicitDirectory.current = true; setSelectedGroupPath(path); }} onPlay={handlePlayGroup}
        onPlaySource={handlePlayVersion} onQueue={handleAppendQueue}
        onFavorite={handleFavoriteTrack} favoritePending={favoritePending !== null}
      />
    </div>
  );
};

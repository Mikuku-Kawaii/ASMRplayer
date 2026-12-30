import { Select } from "../../components/Select";
import { PlaylistMenuItem } from "../player/PlaylistPicker";
import { WorkCardBody, useGridDensity, CardSkeletons } from "../../components/WorkCard";
import { ListenButton } from "./ListenButton";
import { ErrorNotice } from "../../components/ErrorNotice";
import { subscribeDownloadsUpdated, subscribeLibraryAffinity, subscribeSettingsUpdated } from "../../lib/api";
import React, { useState, useEffect, useCallback, useRef } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import {
  Search,
  RefreshCw,
  Heart,
  Bookmark,
  Play,
  CheckCheck,
  Circle,
  Headphones,
  Globe,
  Download,
  Trash2,
  FolderTree,
  MoreHorizontal,
  X,
} from "lucide-react";
import {
  WorkSummary,
  ImportPreviewDto,
  ScanReportDto,
  PlaybackSnapshot,
  WorkDetailDto,
  DownloadPreviewDto,
  DownloadTaskDto,
  callCommand,
  formatDurationMs,
  normalizeAppError,
  AppError,
  CollectionFilters,
} from "../../lib/api";
import { DownloadTaskModal } from "../../components/DownloadTaskModal";
import { addLibraryTag, LibraryFilters, LibraryFilterSummary } from "./LibraryFilters";
import { listLibraryWorks, type LibraryEntry, type LibraryQuery } from "./libraryQuery";
import { RemoveWorkDialog, skipsLibraryRemovalConfirmation } from "./RemoveWorkDialog";
import { BulkOrganizer } from "./BulkOrganizer";
import { ImportButton } from "./ImportButton";
import { ImportDialog } from "./ImportDialog";
import { LibraryCollectionState, libraryCollectionDefaults } from "./SmartCollections";

interface LibraryViewProps {
  filterMode: LibraryQuery["filterMode"];
  initialEntry?: LibraryEntry;
  refreshTick?: number;
  savedVisibleCount?: number;
  onVisibleCountChange?: React.Dispatch<React.SetStateAction<number>>;
  searchQuery?: string;
  onSearchQueryChange?: (value: string) => void;
  selectedTags?: string[];
  onSelectedTagsChange?: (value: string[]) => void;
  collectionState?: LibraryCollectionState;
  onCollectionStateChange?: (value: LibraryCollectionState) => void;
  canReturnToDetail?: boolean;
  onReturnToDetail?: () => void;
  onSelectWork: (workId: string, online?: boolean) => void;
  onSnapshotChange: (snap: PlaybackSnapshot) => void;
  onOpenDownloads?: () => void;
  onError: (err: AppError) => void;
}

const PAGE_SIZE = 24;

interface ContextMenuState {
  work: WorkSummary | null;
  x: number;
  y: number;
}

export const LibraryView: React.FC<LibraryViewProps> = ({
  filterMode,
  initialEntry,
  refreshTick,
  savedVisibleCount,
  onVisibleCountChange,
  searchQuery: savedSearchQuery,
  onSearchQueryChange,
  selectedTags: savedSelectedTags,
  onSelectedTagsChange,
  collectionState: savedCollectionState,
  onCollectionStateChange,
  canReturnToDetail,
  onReturnToDetail,
  onSelectWork,
  onSnapshotChange,
  onOpenDownloads,
  onError,
}) => {
  const [results, setResults] = useState<WorkSummary[] | undefined>(initialEntry?.results);
  // Keep the same animation on the wrapper after its first result, even during a refresh.
  const [hasShownResults, setHasShownResults] = useState(initialEntry?.results !== undefined);
  const [sort, setSort] = useState("default");
  const works = React.useMemo(() => {
    if (!results) return [];
    if (sort === "default") return results;
    if (sort === "title") {
      const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
      return [...results].sort((a, b) => collator.compare(a.title, b.title));
    }
    const timestamp = (item: WorkSummary) => Date.parse((sort === "played" ? item.lastPlayedAt : item.updatedAt) ?? "") || 0;
    return [...results].sort((a, b) => timestamp(b) - timestamp(a));
  }, [results, sort]);
  const [loading, setLoading] = useState(initialEntry?.results === undefined);
  const awaitingResults = loading && results === undefined;
  const { density, control } = useGridDensity();
  const [queryError, setQueryError] = useState("");
  const [localSearchQuery, setLocalSearchQuery] = useState("");
  const searchQuery = savedSearchQuery ?? localSearchQuery;
  const setSearchQuery = onSearchQueryChange ?? setLocalSearchQuery;
  const [localSelectedTags, setLocalSelectedTags] = useState<string[]>([]);
  const selectedTags = savedSelectedTags ?? localSelectedTags;
  const setSelectedTags = onSelectedTagsChange ?? setLocalSelectedTags;
  const tagsActive = selectedTags.length > 0;
  const [localCollectionState, setLocalCollectionState] = useState<LibraryCollectionState>({ filters: null, selectedId: "" });
  const collectionState = savedCollectionState ?? localCollectionState;
  const setCollectionState = onCollectionStateChange ?? setLocalCollectionState;
  const canFilterCardDetails = filterMode === "all" || filterMode === "favorites";
  const collectionFilters = canFilterCardDetails ? collectionState.filters : null;
  const addCardCondition = (change: Partial<CollectionFilters>) => setCollectionState({
    filters: { ...(collectionFilters ?? libraryCollectionDefaults), keyword: searchQuery, tags: selectedTags, ...change },
    selectedId: collectionState.selectedId,
  });
  const addCardVoice = (voice: string) => {
    const voices = collectionFilters?.voiceActors ?? [];
    if (voices.length < 16 && !voices.some(name => name.trim().toLocaleLowerCase() === voice.trim().toLocaleLowerCase())) {
      addCardCondition({ voiceActors: [...voices, voice.trim()] });
    }
  };
  const [selecting, setSelecting] = useState(false);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [bulkBusy, setBulkBusy] = useState(false);
  const toggleSelected = (id: string) => setSelectedIds(previous => {
    const next = new Set(previous);
    if (next.has(id)) next.delete(id); else if (next.size < 500) next.add(id);
    return next;
  });
  const [localVisibleCount, setLocalVisibleCount] = useState(PAGE_SIZE);
  const visibleCount = savedVisibleCount ?? localVisibleCount;
  const setVisibleCount = onVisibleCountChange ?? setLocalVisibleCount;
  const pageElement = useRef<HTMLDivElement>(null);
  const resetListScroll = () => {
    const main = pageElement.current?.closest(".main-content");
    if (main && pageElement.current?.offsetWidth) main.scrollTop = 0;
  };
  const previousListQuery = useRef(JSON.stringify([filterMode, searchQuery, selectedTags, collectionFilters]));
  const [playingAllFavorites, setPlayingAllFavorites] = useState(false);
  const [clearingRecent, setClearingRecent] = useState(false);
  const clearRecentPending = useRef(false);

  // Import modal state (Smart Work Root Resolution)
  const [importMode, setImportMode] = useState<
    "single_work" | "library_root" | null
  >(null);
  const [importPath, setImportPath] = useState("");
  const [smartLevelOffset, setSmartLevelOffset] = useState<number>(0);
  const [preview, setPreview] = useState<ImportPreviewDto | null>(null);
  const [customTitles, setCustomTitles] = useState<Record<string, string>>({});
  const [selectedRels, setSelectedRels] = useState<Record<string, boolean>>({});
  const [previewing, setPreviewing] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [importError, setImportError] = useState("");
  const importEpoch = useRef(0);
  const closeImport = () => {
    importEpoch.current++;
    setImportMode(null); setPreview(null); setPreviewing(false); setImportError("");
  };

  // Quick open online work by ID/RJ
  const quickCode = filterMode === "all" && /^(?:rj|vj|bj)?\d+$/i.test(searchQuery.trim());
  const hasQuery = !!searchQuery.trim() || tagsActive || !!collectionFilters;
  const resetSearch = () => {
    setSearchQuery("");
    setSelectedTags([]);
    setCollectionState({ filters: null, selectedId: "" });
  };

  // Right-click context menu state
  const [contextMenu, setContextMenu] = useState<ContextMenuState | null>(null);
  const contextWork = contextMenu?.work;

  // Download preview modal from context menu
  const [dlPreview, setDlPreview] = useState<DownloadPreviewDto | null>(null);
  const [dlSelectedIds, setDlSelectedIds] = useState<Record<string, boolean>>(
    {}
  );
  const [, setBusyWorkId] = useState<string | null>(null);

  // Remove/Delete confirmation modal state
  const [deleteTargetWork, setDeleteTargetWork] = useState<WorkSummary | null>(
    null
  );
  const removingWork = useRef(false);

  const requestSeq = useRef(0);
  const loadWorks = useCallback(async (pending?: Promise<WorkSummary[]>) => {
    const seq = ++requestSeq.current;
    setLoading(true);
    try {
      const list = await (pending ?? listLibraryWorks({ filterMode, searchQuery, selectedTags, collectionFilters }));
      if (seq === requestSeq.current) {
        setResults(list);
        setHasShownResults(true);
        setQueryError("");
      }
    } catch (e) {
      if (seq === requestSeq.current) {
        const error = normalizeAppError(e);
        setResults(undefined); setQueryError(error.message);
        onError(error);
      }
    } finally {
      if (seq === requestSeq.current) setLoading(false);
    }
  }, [filterMode, searchQuery, onError, selectedTags, collectionFilters]);

  useEffect(() => {
    const query = JSON.stringify([filterMode, searchQuery, selectedTags, collectionFilters]);
    if (previousListQuery.current === query) return;
    setVisibleCount(PAGE_SIZE);
    previousListQuery.current = query;
    resetListScroll();
    setResults(undefined);
    setSelectedIds(new Set());
    setContextMenu(null);
  }, [filterMode, searchQuery, selectedTags, collectionFilters, setVisibleCount]);

  // Replaying mount effects in StrictMode must reuse the navigation read.
  // Clearing the handoff in App should never trigger a refresh on its own.
  const firstEntry = useRef<LibraryEntry>();
  useEffect(() => { firstEntry.current = initialEntry; }, [initialEntry]);
  useEffect(() => {
    const entry = firstEntry.current;
    firstEntry.current = undefined;
    if (entry?.results === undefined) void loadWorks(entry?.request);
    return () => { requestSeq.current += 1; };
  }, [loadWorks, refreshTick]);
  useEffect(() => {
    let disposed = false;
    let stop: (() => void) | undefined;
    let previous: boolean | undefined;
    void subscribeSettingsUpdated(settings => {
      if (disposed || previous === (settings.nsfwEnabled ?? false)) return;
      if (previous !== undefined) setVisibleCount(PAGE_SIZE);
      previous = settings.nsfwEnabled ?? false;
      setResults(undefined); setSelectedIds(new Set()); setContextMenu(null);
      void loadWorks();
    }).then(fn => { if (disposed) fn(); else stop = fn; }).catch(() => {});
    return () => { disposed = true; stop?.(); };
  }, [loadWorks, setVisibleCount]);
  useEffect(() => {
    let disposed = false; let stop: (() => void) | undefined;
    void subscribeLibraryAffinity(() => { if (!disposed) void loadWorks(); }).then(fn => { if (disposed) fn(); else stop = fn; });
    return () => { disposed = true; stop?.(); };
  }, [loadWorks]);
  useEffect(() => {
    if (!collectionFilters) return;
    let disposed = false; let stop: (() => void) | undefined;
    let completed = "";
    void subscribeDownloadsUpdated(tasks => {
      const next = tasks.filter(task => task.status === "completed").map(task => task.id).sort().join("|");
      if (disposed || completed === next) return;
      completed = next;
      void loadWorks();
    }).then(fn => { if (disposed) fn(); else stop = fn; }).catch(() => {});
    return () => { disposed = true; stop?.(); };
  }, [collectionFilters, loadWorks]);

  useEffect(() => {
    if (!contextMenu && !selecting) return;
    const handleKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setContextMenu(null);
        if (!contextMenu && !bulkBusy) { setSelecting(false); setSelectedIds(new Set()); }
      }
    };
    window.addEventListener("keydown", handleKey);
    return () => window.removeEventListener("keydown", handleKey);
  }, [contextMenu, selecting, bulkBusy]);

  const handleChooseFolder = async (
    mode: "single_work" | "library_root"
  ) => {
    const epoch = ++importEpoch.current;
    setImportMode(mode);
    setSmartLevelOffset(0);
    setPreview(null);
    setImportError("");
    try {
      const picked = await open({
        directory: true,
        multiple: false,
        title: mode === "single_work"
          ? "选择作品文件夹导入"
          : "选择作品库根目录导入",
      });
      if (epoch !== importEpoch.current) return;
      if (typeof picked === "string" && picked.trim()) {
        setImportPath(picked);
        await handlePreviewPath(picked, mode, 0);
      }
    } catch {
      // Allow manual path entry in modal if native dialog is canceled or unavailable
    }
  };

  const handlePreviewPath = async (
    pathStr: string,
    mode: "single_work" | "library_root",
    levelOffset = smartLevelOffset
  ) => {
    if (!pathStr.trim()) return;
    const epoch = ++importEpoch.current;
    setPreviewing(true);
    setImportError("");
    try {
      const prev =
        mode === "single_work"
          ? await callCommand<ImportPreviewDto>("preview_smart_import", {
              selectedPath: pathStr.trim(),
              shiftLevel: levelOffset,
            })
          : await callCommand<ImportPreviewDto>("preview_import", {
              rootPath: pathStr.trim(),
              rootMode: mode,
            });
      if (epoch !== importEpoch.current) return;
      setPreview(prev);
      const titles: Record<string, string> = {};
      const sel: Record<string, boolean> = {};
      for (const c of prev.candidates) {
        titles[c.relativeWorkPath] = c.proposedTitle;
        sel[c.relativeWorkPath] = true;
      }
      setCustomTitles(titles);
      setSelectedRels(sel);
    } catch (e) {
      if (epoch === importEpoch.current) setImportError(normalizeAppError(e).message);
    } finally {
      if (epoch === importEpoch.current) setPreviewing(false);
    }
  };

  const handleShiftSmartLevel = async (delta: number) => {
    if (!importPath.trim()) return;
    const nextOffset = smartLevelOffset + delta;
    setSmartLevelOffset(nextOffset);
    await handlePreviewPath(importPath, "single_work", nextOffset);
  };

  const handleExecuteImport = async () => {
    if (!preview || !importMode) return;
    const chosen: Array<[string, string]> = preview.candidates
      .filter((c) => selectedRels[c.relativeWorkPath])
      .map((c) => [
        c.relativeWorkPath,
        (customTitles[c.relativeWorkPath] ?? c.proposedTitle).trim() ||
          c.proposedTitle,
      ]);

    if (chosen.length === 0) return;
    setScanning(true);
    setImportError("");
    try {
      await callCommand<ScanReportDto>("scan_and_import", {
        rootPath: preview.rootPath,
        rootMode: importMode,
        selectedCandidates: chosen,
      });
      setPreview(null);
      setImportMode(null);
      await loadWorks();
    } catch (e) {
      setImportError(normalizeAppError(e).message);
    } finally {
      setScanning(false);
    }
  };

  const handleCancelScan = async () => {
    try {
      await callCommand("cancel_scan");
    } catch (e) {
      setImportError(normalizeAppError(e).message);
    }
  };

  const handleResumeWork = async (work: WorkSummary, e?: React.MouseEvent) => {
    e?.stopPropagation();
    setContextMenu(null);
    if (!work.lastVersionId) {
      onSelectWork(work.id);
      return;
    }
    try {
      const snap = await callCommand<PlaybackSnapshot>("play_work", {
        workId: work.onlineCopy?.resume ? work.onlineCopy.id : work.id,
      });
      onSnapshotChange(snap);
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  const handleToggleFavorite = async (
    work: WorkSummary,
    e?: React.MouseEvent
  ) => {
    e?.stopPropagation();
    setContextMenu(null);
    try {
      const workId = work.onlineCopy?.favorite ? work.onlineCopy.id : work.id;
      await callCommand<boolean>("toggle_favorite", { workId });
      await loadWorks();
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  const handleToggleCollected = async (
    workId: string,
    e?: React.MouseEvent
  ) => {
    e?.stopPropagation();
    setContextMenu(null);
    try {
      await callCommand<boolean>("toggle_collected", { workId });
      await loadWorks();
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  const openContextMenuAt = (
    work: WorkSummary,
    clientX: number,
    clientY: number
  ) => {
    setContextMenu({ work, x: clientX, y: clientY });
  };

  // Context Menu Action: Open unified download tree modal ("创建下载任务")
  const handleOpenDownloadModal = async (work: WorkSummary) => {
    setContextMenu(null);
    setBusyWorkId(work.id);
    try {
      const prev = await callCommand<DownloadPreviewDto>(
        "prepare_work_download",
        {
          workId: work.id,
          rjOrId: work.sourceWorkId ?? work.rjCode ?? null,
        }
      );
      setDlPreview(prev);
      const sel: Record<string, boolean> = {};
      for (const item of prev.items) {
        sel[item.sourceId] = !item.alreadyDownloaded && !item.alreadyQueued;
      }
      setDlSelectedIds(sel);
      await loadWorks();
    } catch (err) {
      onError(normalizeAppError(err));
    } finally {
      setBusyWorkId(null);
    }
  };

  const handleConfirmDownloadModal = async () => {
    if (!dlPreview) return;
    const chosen = dlPreview.items
      .filter((i) => dlSelectedIds[i.sourceId])
      .map((i) => i.sourceId);
    if (chosen.length === 0) return;
    try {
      await callCommand<DownloadTaskDto[]>("enqueue_downloads", {
        workId: dlPreview.workId,
        sourceIds: chosen,
      });
      setDlPreview(null);
      await loadWorks();
      onOpenDownloads?.();
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  // Local works can also look up DLsite by their store code.
  const handleSyncWorkMeta = async (work: WorkSummary) => {
    setContextMenu(null);
    setBusyWorkId(work.id);
    try {
      await callCommand<WorkDetailDto>("sync_work_from_asmr_one", {
        workId: work.id,
        rjOrId: work.sourceWorkId ?? work.rjCode ?? null,
        preferOnlineCover: true,
      });
      await loadWorks();
    } catch (err) {
      onError(normalizeAppError(err));
    } finally {
      setBusyWorkId(null);
    }
  };

  // Context Menu Action: Delete only downloaded offline files
  const handleDeleteDownloadedOnly = async (work: WorkSummary) => {
    setContextMenu(null);
    setBusyWorkId(work.id);
    try {
      await callCommand<WorkDetailDto>("delete_work_downloaded_files", {
        workId: work.onlineCopy?.downloaded ? work.onlineCopy.id : work.id,
      });
      await loadWorks();
    } catch (err) {
      onError(normalizeAppError(err));
    } finally {
      setBusyWorkId(null);
    }
  };

  const removeWork = async (target: WorkSummary, deleteDownloadedFiles: boolean) => {
    if (removingWork.current) return;
    removingWork.current = true;
    setBusyWorkId(target.id);
    try {
      const snap = await callCommand<PlaybackSnapshot>("delete_work_from_library", { workId: target.id, deleteDownloadedFiles });
      onSnapshotChange(snap);
      await loadWorks();
    } finally { removingWork.current = false; setBusyWorkId(null); }
  };

  const requestRemoveWork = (work: WorkSummary) => {
    if (removingWork.current) return;
    if (skipsLibraryRemovalConfirmation()) {
      void removeWork(work, false).catch(error => onError(normalizeAppError(error)));
    } else setDeleteTargetWork(work);
  };

  // Play all favorite works in order, preferring With-SE + WAV format
  const handlePlayAllFavorites = async () => {
    if (works.length === 0 || playingAllFavorites) return;
    setPlayingAllFavorites(true);
    try {
      const workIds = works.map((w) => w.id);
      const snap = await callCommand<PlaybackSnapshot | null>(
        "play_favorites_queue",
        { workIds }
      );
      if (snap) {
        onSnapshotChange(snap);
      }
    } catch (err) {
      onError(normalizeAppError(err));
    } finally {
      setPlayingAllFavorites(false);
    }
  };

  const viewTitle =
    filterMode === "favorites"
      ? "我的喜欢"
      : filterMode === "recent"
      ? "最近收听"
      : "我的音频库";

  const clearRecent = async () => {
    if (clearRecentPending.current) return;
    clearRecentPending.current = true; setClearingRecent(true);
    try {
      await callCommand("clear_recent_works");
      setSelectedIds(new Set()); setContextMenu(null);
      await loadWorks();
    } catch (error) { onError(normalizeAppError(error)); }
    finally { clearRecentPending.current = false; setClearingRecent(false); }
  };

  const visibleWorks = works.slice(0, visibleCount);
  const selectedImportCount = preview
    ? preview.candidates.filter((c) => selectedRels[c.relativeWorkPath]).length
    : 0;

  return (
    <div ref={pageElement} className="page-container library-page" data-density={density} onContextMenu={e => {
      if ((e.target as HTMLElement).closest('article, input, textarea, button, [role="menu"], [role="dialog"]')) return;
      e.preventDefault(); e.stopPropagation();
      setContextMenu({ work: null, x: e.clientX, y: e.clientY });
    }}>
      {/* M3 Top App Bar */}
      <header className="top-app-bar" aria-label="音频库顶栏">
        <div className="top-bar-primary-row">
          <div className="top-bar-title-group">
            <h2 className="top-bar-title">{viewTitle}</h2>
            <span className="top-bar-count" aria-busy={awaitingResults}>
              {results && <span className="ui-tag-label">{hasQuery ? "匹配" : "共"} {works.length} 部作品</span>}
            </span>
          </div>

          <div className="toolbar-actions">
            {control}
            {canReturnToDetail && onReturnToDetail && (
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={onReturnToDetail}
              >
                <span>返回原作品详情</span>
              </button>
            )}
            {filterMode === "favorites" && (
              <button
                type="button"
                className="btn btn-primary btn-sm"
                aria-busy={awaitingResults || playingAllFavorites}
                disabled={works.length === 0 || playingAllFavorites}
                onClick={() => void handlePlayAllFavorites()}
                aria-label="一键播放全部喜欢作品"
                title="按列表顺序将全部喜欢作品排入播放队列并立即播放（默认优选有音效 + WAV 格式）"
              >
                <Play size={15} />
                <span>
                  {playingAllFavorites ? "正在编排队列…" : "一键播放全部"}
                </span>
              </button>
            )}
            {filterMode === "all" && <ImportButton disabled={scanning || previewing} onChoose={mode => void handleChooseFolder(mode)} />}
            {filterMode === "recent" && <button type="button" className="btn btn-ghost btn-sm"
              aria-busy={loading || clearingRecent}
              disabled={clearingRecent || loading} onClick={() => void clearRecent()}
              title="清空最近收听记录，保留音频文件、收藏与音轨播放进度">
              <Trash2 size={15} aria-hidden="true" /><span className="ui-icon-label">{clearingRecent ? "正在清空…" : "清空收听记录"}</span>
            </button>}
            <button
              type="button"
              className="btn-icon"
              onClick={() => void loadWorks()}
              aria-label="刷新作品库"
              title="刷新作品库"
            >
              <RefreshCw size={15} />
            </button>
          </div>
        </div>

        <div className="top-bar-controls-row">
          <div className="search-input-wrap">
            <Search size={15} className="text-muted" />
            <input
              type="text"
              className="input-text"
              placeholder={filterMode === "all" ? "搜索作品、社团、声优、标签或输入编号" : "搜索作品、编号、社团、声优或标签"}
              aria-label="搜索音频库"
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
            />
            {searchQuery && <button type="button" className="btn-icon clear-keyword" title="清除搜索" aria-label="清除搜索"
              onClick={() => setSearchQuery("")}><X size={16} /></button>}
          </div>

          {quickCode && <button type="button" className="btn btn-secondary btn-sm open-online"
            title="用编号打开在线作品" onClick={() => onSelectWork(searchQuery.trim(), true)}>
            <Globe size={15} aria-hidden="true" />在线打开
          </button>}
          <LibraryFilters key={filterMode} value={selectedTags} onChange={setSelectedTags} scope={filterMode === "all" && collectionFilters && collectionFilters.collected !== true ? "collection" : filterMode}
            keyword={searchQuery} collectionState={collectionState} onCollectionChange={filterMode === "all" ? (filters, selectedId) => {
              setCollectionState({ filters, selectedId });
              if (filters) setSearchQuery(filters.keyword);
            } : undefined} />
          <Select variant="chip" size="compact" aria-label="作品排序" value={sort}
            options={[{ value: "default", label: "默认排序" }, { value: "title", label: "标题顺序" },
              { value: "updated", label: "最近更新" }, { value: "played", label: "最近播放" }]}
            onValueChange={value => { setSort(value); setVisibleCount(PAGE_SIZE); resetListScroll(); }} />
        </div>
      </header>

      <LibraryFilterSummary value={selectedTags} onChange={setSelectedTags} filters={collectionFilters}
        onFiltersChange={filters => setCollectionState({ ...collectionState, filters })}
        onReset={canFilterCardDetails ? () => setCollectionState({ filters: null, selectedId: "" }) : undefined} />

      {/* 本地目录导入预览二级弹窗 */}
      {importMode && (
        <ImportDialog busy={scanning} onClose={closeImport}>
          <div className="modal-header">
            <h3>
              {importMode === "single_work"
                ? "导入作品文件夹"
                : "导入作品库根目录"}
            </h3>
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              disabled={scanning}
              onClick={closeImport}
              aria-label="关闭导入预览"
              title="关闭导入预览"
            >
              <X size={16} />
            </button>
          </div>
<div className="dialog-body">
          <div className="modal-path-row">
            <input
              type="text"
              className="input-text"
              placeholder="输入或粘贴文件夹路径，例如 D:\ASMR\Audio"
              aria-label="导入文件夹路径"
              disabled={scanning}
              value={importPath}
              onChange={event => {
                ++importEpoch.current;
                setImportPath(event.currentTarget.value);
                setPreview(null);
                setPreviewing(false);
                setSmartLevelOffset(0);
                setImportError("");
              }}
            />
            <button
              type="button"
              className="btn btn-secondary btn-sm"
              disabled={scanning || previewing || !importPath.trim()}
              onClick={() => void handlePreviewPath(importPath, importMode, 0)}
            >
              {previewing ? "正在解析目录…" : "预览"}
            </button>
          </div>

          {importError && <ErrorNotice message={importError} />}
          {preview && (
            <div className="preview-section">
              {importMode === "single_work" && (
                <div className="smart-root-banner">
                  <div className="smart-root-info">
                    <span className="badge badge-local">智能目录树定界</span>
                    <span className="smart-root-path" title={preview.rootPath}>
                      作品目录 <strong>{preview.rootPath}</strong>
                    </span>
                    {preview.detectionReason && (
                      <span className="text-muted">
                        ({preview.detectionReason})
                      </span>
                    )}
                  </div>
                  <div className="track-actions">
                    <button
                      type="button"
                      className="btn btn-secondary btn-sm"
                      disabled={scanning || previewing}
                      onClick={() => void handleShiftSmartLevel(1)}
                      title="将作品根目录边界向父目录上移一层"
                    >
                      <span>上一级</span>
                    </button>
                    <button
                      type="button"
                      className="btn btn-ghost btn-sm"
                      disabled={scanning || previewing}
                      onClick={() => void handleShiftSmartLevel(-1)}
                      title="将作品根目录边界向原始选中路径下移一层"
                    >
                      <span>下一级</span>
                    </button>
                  </div>
                </div>
              )}

              {preview.overlappingRoots.length > 0 && (
                <ErrorNotice tone="warning" message={`该路径与已导入根目录存在重叠（${preview.overlappingRoots.join(", ")}），入库时将按唯一路径约束自动去重。`} />
              )}

              {preview.candidates.length === 0 ? (
                <div className="empty-box">
                  该目录下未检测到支持的音频（MP3/FLAC/WAV/M4A/OGG/OPUS）或字幕文件
                </div>
              ) : (
                <div className="preview-table-wrap" role="region" aria-label="导入作品预览" tabIndex={0}>
                  <table className="preview-table">
                    <thead>
                      <tr>
                        <th>选择</th>
                        <th>相对目录</th>
                        <th>作品标题（可修改）</th>
                        <th>作品编号</th>
                        <th>音轨 / 字幕 / 封面</th>
                        <th>状态</th>
                      </tr>
                    </thead>
                    <tbody>
                      {preview.candidates.map((cand) => {
                        const isSel = Boolean(
                          selectedRels[cand.relativeWorkPath]
                        );
                        return (
                          <tr key={cand.relativeWorkPath}>
                            <td>
                              <button
                                type="button"
                                className={`dsp-scope-toggle-btn ${
                                  isSel ? "is-lit" : "is-dim"
                                }`}
                                aria-label={`选择作品 ${cand.proposedTitle}`}
                                aria-pressed={isSel}
                                disabled={scanning}
                                onClick={() =>
                                  setSelectedRels((prev) => ({
                                    ...prev,
                                    [cand.relativeWorkPath]: !isSel,
                                  }))
                                }
                              >
                                <span>{isSel ? "已选中" : "未选中"}</span>
                              </button>
                            </td>
                            <td>{cand.relativeWorkPath}</td>
                            <td>
                              <input
                                type="text"
                                className="input-text input-sm"
                                aria-label={`作品标题：${cand.proposedTitle}`}
                                disabled={scanning}
                                value={
                                  customTitles[cand.relativeWorkPath] ??
                                  cand.proposedTitle
                                }
                                onChange={(e) =>
                                  setCustomTitles((prev) => ({
                                    ...prev,
                                    [cand.relativeWorkPath]: e.target.value,
                                  }))
                                }
                              />
                            </td>
                            <td>{cand.detectedRjCode ?? "—"}</td>
                            <td className="tabular-nums">
                              {cand.audioCount} 音轨 / {cand.subtitleCount} 字幕 /{" "}
                              {cand.coverDetected ? "含封面" : "无封面"}
                            </td>
                            <td>{cand.alreadyIndexed ? "增量更新" : "新入库"}</td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}

            </div>
          )}
          </div>
<div className="modal-footer dialog-actions">
            <button type="button" className="btn btn-ghost" disabled={scanning} onClick={closeImport}>取消</button>
            {scanning ? <button type="button" className="btn btn-secondary btn-sm" onClick={() => void handleCancelScan()}>取消扫描</button>
              : preview && <button type="button" className="btn btn-primary" disabled={previewing || selectedImportCount === 0} onClick={() => void handleExecuteImport()}>导入选中作品 ({selectedImportCount})</button>}
          </div>
        </ImportDialog>
      )}

      {/* 右键菜单触发的统一“创建下载任务”树形二级弹窗 */}
      {dlPreview && (
        <DownloadTaskModal
          preview={dlPreview}
          selectedIds={dlSelectedIds}
          onChangeSelectedIds={setDlSelectedIds}
          onConfirm={() => void handleConfirmDownloadModal()}
          onClose={() => setDlPreview(null)}
        />
      )}

      {deleteTargetWork && <RemoveWorkDialog work={deleteTargetWork}
        onConfirm={deleteFiles => removeWork(deleteTargetWork, deleteFiles)} onClose={() => setDeleteTargetWork(null)} />}

      <div className="library-results" data-page-content={filterMode === "favorites" || hasShownResults}>
        {awaitingResults ? <CardSkeletons /> : queryError ? (
          <ErrorNotice message={queryError}>
            <button className="btn btn-secondary btn-sm" type="button" disabled={loading} onClick={() => void loadWorks()}>重试查询</button>
          </ErrorNotice>
        ) : works.length === 0 ? (
          <div className="empty-state-box">
            <h3>
              {hasQuery ? "没有符合当前条件的作品" : filterMode === "favorites"
                ? "暂无喜欢的作品"
                : filterMode === "recent"
                ? "暂无收听记录"
                : "还没有移入或导入的作品"}
            </h3>
            {hasQuery ? <button type="button" className="btn btn-secondary" onClick={resetSearch}>清除搜索和筛选</button>
              : filterMode === "favorites" ? <p>点击作品上的爱心，就能在这里找到喜欢的作品。</p>
              : filterMode === "recent" ? <p>播放作品后，可以在这里继续收听。</p>
              : <><p>选择本地文件夹开始扫描，原始文件会保留在原处。</p>
                <button type="button" className="btn btn-secondary" disabled={scanning || previewing}
                  onClick={() => void handleChooseFolder("library_root")}>选择音频库根目录</button></>}
          </div>
        ) : (
          <>
            <div className="work-grid" aria-busy={loading}>
              {visibleWorks.map((work) => {
                const listening = work.listeningStatus ?? (work.isListened ? "inProgress" : "unplayed");
                const label = { played: "听过", inProgress: "在听", unplayed: "未听" }[listening];
                const Status = listening === "played" ? CheckCheck : listening === "inProgress" ? Headphones : Circle;
                const resume = !!work.lastVersionId && listening !== "played";
                const hasStatus = work.listeningStatus !== undefined || work.isListened !== undefined;
                const time = formatDurationMs(work.lastPositionMs);
                return <article
                  key={work.id}
                  className={`work-card ${selecting && selectedIds.has(work.id) ? "is-bulk-selected" : ""}`}
                  tabIndex={0}
                  aria-label={selecting ? `${work.title}，${selectedIds.has(work.id) ? "已选中" : "未选中"}` : work.title}
                  onKeyDown={e => {
                    if (e.target !== e.currentTarget) return;
                    if (e.key === "ContextMenu" || (e.shiftKey && e.key === "F10")) {
                      e.preventDefault(); e.stopPropagation();
                      const rect = e.currentTarget.getBoundingClientRect();
                      openContextMenuAt(work, rect.left + 16, rect.top + 16);
                    } else if (e.key === " " || e.key === "Enter") {
                      e.preventDefault(); e.stopPropagation();
                      if (selecting) { if (!bulkBusy) toggleSelected(work.id); } else onSelectWork(work.id);
                    }
                  }}
                  onClickCapture={e => { if (selecting) { e.preventDefault(); e.stopPropagation(); if (!bulkBusy) toggleSelected(work.id); } }}
                  onClick={() => onSelectWork(work.id)}
                  onContextMenu={(e) => {
                    e.preventDefault();
                    e.stopPropagation();
                    e.currentTarget.focus({ preventScroll: true });
                    openContextMenuAt(work, e.clientX, e.clientY);
                  }}
                >
                  <WorkCardBody work={work} onVoice={canFilterCardDetails ? addCardVoice : undefined}
                    onTag={tag => setSelectedTags(addLibraryTag(selectedTags, tag))}
                    footer={<>
                      <div className="jacket-lead">
                        {resume ? <ListenButton variant="card" track={work.lastTrackTitle ?? work.title} time={time}
                          onClick={event => void handleResumeWork(work, event)} /> : hasStatus && (canFilterCardDetails ?
                          <button type="button" title={`筛选收听状态：${label}`} onClick={() => addCardCondition({ listening })}>
                            <Status size={15} />{label}
                          </button> : <span><Status size={15} />{label}</span>)}
                      </div>
                      <div className="jacket-tools">
                        {!(work.hasLocalImported ?? (work.hasLocal && !work.hasDownloaded)) && <button type="button"
                          aria-pressed={work.isCollected} onClick={event => void handleToggleCollected(work.id, event)}
                          aria-label={work.isCollected ? "移出我的音频库" : "移到我的音频库"}
                          title={work.isCollected ? "移出我的音频库（保留已下载文件）" : "移到我的音频库"}>
                          <Bookmark size={17} fill={work.isCollected ? "currentColor" : "none"} />
                        </button>}
                        <button type="button" className="jacket-favorite" aria-pressed={work.isFavorite}
                          onClick={event => void handleToggleFavorite(work, event)}
                          aria-label={work.isFavorite ? "取消喜欢" : "加入我的喜欢"} title={work.isFavorite ? "取消喜欢" : "加入我的喜欢"}>
                          <Heart size={17} fill={work.isFavorite ? "currentColor" : "none"} />
                        </button>
                        <button type="button" onClick={event => {
                          const rect = event.currentTarget.getBoundingClientRect();
                          openContextMenuAt(work, rect.left, rect.bottom);
                        }} aria-label="打开作品操作菜单" title="更多操作" aria-haspopup="menu">
                          <MoreHorizontal size={18} />
                        </button>
                      </div>
                    </>} />
                </article>;
              })}
            </div>

            {works.length > visibleCount && (
              <div className="pagination-row">
                <button
                  type="button"
                  className="btn btn-secondary"
                  onClick={() => setVisibleCount((c) => c + PAGE_SIZE)}
                >
                  加载更多 ({visibleCount} / {works.length})
                </button>
              </div>
            )}
          </>
        )}
      </div>

      {/* 右键浮动菜单 (M3 Surface Container High) */}
      <BulkOrganizer context={contextMenu} onClose={() => setContextMenu(null)} selecting={selecting}
        onSelecting={value => { setSelecting(value); setSelectedIds(new Set(value && contextWork ? [contextWork.id] : [])); }}
        selectedIds={works.filter(work => selectedIds.has(work.id)).map(work => work.id)} onBusy={setBulkBusy} onSnapshotChange={onSnapshotChange}
        onSelectVisible={() => setSelectedIds(previous => new Set([...previous, ...visibleWorks.map(w => w.id)].slice(0, 500)))}
        visibleCount={visibleWorks.length} onChanged={() => { setSelectedIds(new Set()); void loadWorks(); }}>
        {contextWork && <>
            {filterMode === "recent" && contextWork.lastVersionId && <PlaylistMenuItem target={{ versionIds:[contextWork.lastVersionId] }} onClose={()=>setContextMenu(null)}/>}
            <PlaylistMenuItem target={{ workId: contextWork.id }} onClose={() => setContextMenu(null)} />
            <button
              type="button"
              className="m3-menu-item"
              role="menuitem"
              onClick={() => {
                const wid = contextWork.id;
                setContextMenu(null);
                onSelectWork(wid);
              }}
            >
              <FolderTree size={15} />
              <span>{contextWork.onlineCopy ? "打开本地导入版" : "打开作品详情"}</span>
            </button>
            {contextWork.onlineCopy && (
              <button type="button" className="m3-menu-item" role="menuitem" onClick={() => {
                const id = contextWork.onlineCopy?.id;
                setContextMenu(null);
                if (id) onSelectWork(id);
              }}>
                <FolderTree size={15} />
                <span>{contextWork.onlineCopy.downloaded ? "打开已下载版" : "打开在线版"}</span>
              </button>
            )}

            {canFilterCardDetails && contextWork.lastVersionId && contextWork.listeningStatus !== "played" &&
              <button type="button" className="m3-menu-item" role="menuitem" onClick={() => {
                setContextMenu(null);
                addCardCondition({ listening: contextWork.listeningStatus ?? "inProgress" });
              }}><Headphones size={15} />筛选相同收听状态</button>}
            {contextWork.lastVersionId && (
              <button
                type="button"
                className="m3-menu-item"
                role="menuitem"
                onClick={() => void handleResumeWork(contextWork)}
              >
                <Play size={15} />
                <span>继续收听</span>
              </button>
            )}

            {!(contextWork.hasLocalImported ?? (contextWork.hasLocal && !contextWork.hasDownloaded)) && <button
              type="button"
              className="m3-menu-item"
              role="menuitem"
              onClick={() => void handleToggleCollected(contextWork.id)}
            >
              <Bookmark size={15} />
              <span>
                {contextWork.isCollected ? "移出我的音频库" : "移到我的音频库"}
              </span>
            </button>}

            <button
              type="button"
              className="m3-menu-item"
              role="menuitem"
              onClick={() => void handleToggleFavorite(contextWork)}
            >
              <Heart size={15} />
              <span>
                {contextWork.isFavorite ? "取消喜欢" : "加入我的喜欢"}
              </span>
            </button>

            <div className="m3-menu-divider" />

            {!contextWork.hasLocal &&
              (contextWork.hasOnline || Boolean(contextWork.rjCode)) && (
                <button
                  type="button"
                  className="m3-menu-item"
                  role="menuitem"
                  onClick={() => void handleOpenDownloadModal(contextWork)}
                >
                  <Download size={15} />
                  <span>创建下载任务…</span>
                </button>
              )}

            {(contextWork.hasLocal || contextWork.rjCode || contextWork.hasOnline) && (
              <button
                type="button"
                className="m3-menu-item"
                role="menuitem"
                onClick={() => void handleSyncWorkMeta(contextWork)}
              >
                <RefreshCw size={15} />
                <span>同步作品元数据与封面</span>
              </button>
            )}

            <div className="m3-menu-divider" />

            {(contextWork.hasDownloaded || contextWork.onlineCopy?.downloaded) && (
              <button
                type="button"
                className="m3-menu-item danger"
                role="menuitem"
                onClick={() =>
                  void handleDeleteDownloadedOnly(contextWork)
                }
              >
                <Trash2 size={15} />
                <span>删除离线文件</span>
              </button>
            )}

            <button
              type="button"
              className="m3-menu-item danger"
              role="menuitem"
              onClick={() => {
                const target = contextWork;
                setContextMenu(null);
                requestRemoveWork(target);
              }}
            >
              <Trash2 size={15} />
              <span>{contextWork.onlineCopy ? "移除本地导入记录…" : "移除作品记录…"}</span>
            </button>
        </>}
      </BulkOrganizer>
    </div>
  );
};

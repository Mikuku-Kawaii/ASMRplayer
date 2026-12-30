import { TaskCenter } from "../features/tasks/TaskCenter";
import { useDeviceSyncStatus, syncRequest } from "../lib/deviceSync";
import { SubtitleActions } from "../features/player/useSubtitleActions";
import { useActiveSubtitles } from "../features/lyrics/useActiveSubtitles";
import { useSubtitleFollow } from "../features/lyrics/useSubtitleFollow";
import { BrandButton } from "./BrandButton";
import { ContentModeBadge } from "./ContentModeBadge";
import { version as appVersion } from "../../package.json";
import React, { useEffect, useState, useRef, useCallback } from "react";
import {
  ChevronDown, ExternalLink, ListChecks,
  Headphones,
  Globe,
  Heart,
  Clock,
  Download,
  Settings,
  Minus,
  Square,
  Copy,
  X,
  Pin,
  PictureInPicture2,
  CloudDownload,
  FolderOpen,
  Subtitles,
  ListMusic,
  AppWindow,
} from "lucide-react";
import {
  PlaybackSnapshot,
  PlaybackTickDto,
  WorkDetailDto,
  defaultSnapshot,
  callCommand,
  type SubtitleFetchResult,
  formatDurationMs,
  subscribePlaybackSnapshot,
  subscribePlaybackTick,
  subscribeIslandVisibility,
  subscribeWindowMaximized,
  normalizeAppError,
  isTauriRuntime,
  AppError,
} from "../lib/api";
import { ErrorBanner } from "../components/ErrorBanner";
import { PlayerBar } from "../features/player/PlayerBar";
import { Playlists } from "../features/player/PlaylistDrawer";
import { PlaylistPickerHost } from "../features/player/PlaylistPicker";
import { RightDrawer } from "../features/player/RightDrawer";
import { LibraryView } from "../features/library/LibraryView";
import { prepareLibraryEntry, type LibraryEntry } from "../features/library/libraryQuery";
import { WorkDetailView } from "../features/library/WorkDetailView";
import { OnlineView } from "../features/online/OnlineView";
import { usePagePreferences } from "./usePagePreferences";
import { usePageScroll } from "./usePageScroll";
import { DownloadsView } from "../features/downloads/DownloadsView";
import { SettingsView } from "../features/settings/SettingsView";
import { SyncConflictPrompt } from "../features/settings/DeviceSyncSettings";
import { useUpdater } from "../features/settings/useUpdater";
import { ReleaseHistoryHost } from "../features/settings/ReleaseHistory";
import { openUpdateDialog, UpdateDialogHost } from "../features/settings/UpdateDialog";
import { ShortcutProvider, useShortcuts } from "../features/commands/ShortcutProvider";
import { CommandPalette } from "../features/commands/CommandPalette";
import { commands, eventBinding, shortcutTargetBlocked } from "../lib/shortcuts";

type NavPage =
  | "library"
  | "online"
  | "favorites"
  | "recent"
  | "playlists"
  | "tasks"
  | "downloads"
  | "settings";

const navigation = [
  { group: "浏览", items: [["library", "我的音频库", Headphones], ["online", "在线浏览", Globe]] },
  { group: "个人", items: [["favorites", "我的喜欢", Heart], ["recent", "最近收听", Clock], ["playlists", "我的歌单", ListMusic]] },
  { group: "管理", items: [["tasks", "任务中心", ListChecks], ["settings", "设置与诊断", Settings]] },
] as const;

export const App: React.FC = () => <ShortcutProvider><AppShell /></ShortcutProvider>;

const AppShell: React.FC = () => {
  const { bindings, ready: shortcutsReady } = useShortcuts();
  const [commandSearchOpen, setCommandSearchOpen] = useState(false);
  const [releaseHistoryOpen, setReleaseHistoryOpen] = useState(false);
  const commandPending = useRef(false);
  const { snapshot: update, run: runUpdate } = useUpdater();
  const [activeNav, setActiveNav] = useState<NavPage>("library");
  const deviceSync = useDeviceSyncStatus();
  const [syncBusy, setSyncBusy] = useState(false);
  const syncAction = useRef(false);
  const [resumeNotice, setResumeNotice] = useState(false);
  const resumeId = deviceSync.status?.resume?.noticeId ?? deviceSync.status?.resume?.id;
  const resumeProvider = deviceSync.status?.provider;
  useEffect(() => {
    if (!resumeId || !resumeProvider) {
      setResumeNotice(false);
      return;
    }
    // Acknowledging the toast leaves the actual handoff in Task Center.
    const key = `asmr.sync.announced.${resumeProvider}`;
    try {
      if (localStorage.getItem(key) === resumeId) {
        setResumeNotice(false);
        return;
      }
      localStorage.setItem(key, resumeId);
    } catch { /* The effect still runs once per offer when storage is disabled. */ }
    setResumeNotice(true);
    const timer = window.setTimeout(() => setResumeNotice(false), 3000);
    return () => window.clearTimeout(timer);
  }, [resumeProvider, resumeId]);
  async function syncOperation(action: "resume" | "dismissResume" | "sync") {
    if(syncAction.current || !deviceSync.status) return;
    syncAction.current=true;setSyncBusy(true);
    try {
      if(action==="resume") applySnapshot(await callCommand<PlaybackSnapshot>("device_sync_command",{action,input:{id:deviceSync.status.resume?.id},provider:deviceSync.status.provider}));
      else await syncRequest(action,action==="dismissResume"?{id:deviceSync.status.resume?.id}:null,deviceSync.status.provider);
      await deviceSync.refresh();setResumeNotice(false);
    } catch(e) {setGlobalError(normalizeAppError(e));}
    finally {syncAction.current=false;setSyncBusy(false);}
  }

  const [selectedWorkId, setSelectedWorkId] = useState<string | null>(null);
  const [selectedWorkIsOnline, setSelectedWorkIsOnline] = useState(false);
  const [bookmarkVersion, setBookmarkVersion] = useState<string | undefined>();
  const [snapshot, setSnapshot] = useState<PlaybackSnapshot>(defaultSnapshot);
  const [drawerTab, setDrawerTab] = useState<
    "none" | "queue" | "immersion" | "bookmarks" | "subtitles" | "dsp" | "audio"
  >("none");
  const playerToolsTrigger = useRef<HTMLButtonElement>(null);
  const [globalError, setGlobalError] = useState<AppError | null>(null);
  const [isMaximized, setIsMaximized] = useState<boolean>(false);
  useEffect(() => {
    let disposed = false;
    let eventReceived = false;
    let unlisten: (() => void) | undefined;
    void subscribeWindowMaximized(value => {
      eventReceived = true;
      if (!disposed) setIsMaximized(value);
    }).then(fn => {
      if (disposed) { fn(); return; }
      unlisten = fn;
      return callCommand<boolean>("get_window_maximized").then(value => {
        if (!disposed && !eventReceived && typeof value === "boolean") setIsMaximized(value);
      });
    }).catch(() => {});
    return () => { disposed = true; unlisten?.(); };
  }, []);
  const [isAlwaysOnTop, setIsAlwaysOnTop] = useState<boolean>(false);
  const [libraryRefreshTick, setLibraryRefreshTick] = useState<number>(0);
  const [libraryEntry, setLibraryEntry] = useState<LibraryEntry>();
  const navigationSeq = useRef(0);
  React.useLayoutEffect(() => () => { navigationSeq.current++; }, [activeNav, selectedWorkId]);
  // Only the newly mounted list consumes this request. Never reuse it on return.
  useEffect(() => { if (libraryEntry) setLibraryEntry(undefined); }, [libraryEntry]);

  // Mini-Player mode & Desktop Island & Immersive Playback Stage state
  const [isIslandOpen, setIsIslandOpen] = useState<boolean>(false);
  const [miniMode, setMiniMode] = useState<"full" | "compact" | "expanded">("full");
  const isMiniMode = miniMode !== "full";
  const [miniPinned, setMiniPinned] = useState(true);
  const windowChange = useRef(false);
  const miniTrigger = useRef<HTMLButtonElement>(null);
  const [isImmersiveOpen, setIsImmersiveOpen] = useState<boolean>(false);
  const [immersiveCoverUrl, setImmersiveCoverUrl] = useState<string | null>(
    null
  );
  const [stageFetch, setStageFetch] = useState<{ versionId: string; message?: string }>();
  const currentFetch = stageFetch?.versionId === snapshot.currentVersionId ? stageFetch : undefined;
  const isFetchingStageSubtitles = !!snapshot.fetchingSubtitles || (!!currentFetch && !currentFetch.message);
  const [subtitleRefreshTick, setSubtitleRefreshTick] = useState<number>(0);
  const immersiveCues = useActiveSubtitles(snapshot.currentVersionId, subtitleRefreshTick);
  const { onlinePage, setOnlinePage, settingsSection, setSettingsSection, visibleCounts, setVisibleCounts,
    pageSearches, setPageSearches, onlineSearch, setOnlineSearch,
    pageFilters, setPageFilters, onlineFilters, setOnlineFilters, libraryCollection, setLibraryCollection } = usePagePreferences();
  const [settingsField, setSettingsField] = useState<string>();
  const changeVisibleCount = useCallback((page: string, update: React.SetStateAction<number>) => {
    setVisibleCounts(previous => ({ ...previous, [page]: typeof update === "function" ? update(previous[page] ?? 24) : update }));
  }, [setVisibleCounts]);
  const setLibraryVisibleCount = useCallback((update: React.SetStateAction<number>) => changeVisibleCount("library", update), [changeVisibleCount]);
  const setFavoritesVisibleCount = useCallback((update: React.SetStateAction<number>) => changeVisibleCount("favorites", update), [changeVisibleCount]);
  const setRecentVisibleCount = useCallback((update: React.SetStateAction<number>) => changeVisibleCount("recent", update), [changeVisibleCount]);
  const updatePageFilters = (page: keyof typeof pageFilters, value: string[]) => {
    setPageFilters(previous => ({ ...previous, [page]: value }));
  };
  const updatePageSearch = (page: keyof typeof pageSearches, value: string) => {
    setPageSearches(previous => ({ ...previous, [page]: value }));
  };

  // External CV / Tag search payload from WorkDetailView
  const [externalSearch, setExternalSearch] = useState<{
    keyword: string;
    seq: number;
  } | null>(null);

  const searchRequestSeqRef = useRef(0);
  const handleOnlineSearchHandled = useCallback((seq: number) => {
    setExternalSearch(current => current?.seq === seq ? null : current);
  }, []);

  const mainRef = useRef<HTMLElement | null>(null);
  usePageScroll(mainRef, selectedWorkId ? `detail:${selectedWorkId}` : activeNav === "settings" || activeNav === "playlists" ? null : activeNav);
  const detailHistoryRef = useRef<
    Array<{ workId: string | null; online?: boolean; scrollTop: number; nav?: NavPage }>
  >([]);

  // Guard eventSeq so stale out-of-order events never overwrite newer playback state
  const lastEventSeqRef = useRef<number>(0);

  const applySnapshot = useCallback((next: PlaybackSnapshot) => {
    if (next.eventSeq >= lastEventSeqRef.current) {
      lastEventSeqRef.current = next.eventSeq;
      setSnapshot(next);
      if (next.lastError) {
        setGlobalError(next.lastError);
      } else if (next.state === "error") {
        setGlobalError({
          code: "MPV_ENGINE_ERROR",
          message: "播放引擎异常中断，可尝试重启引擎后继续播放",
          retryable: true,
          hint: null,
        });
      }
    }
  }, []);

  // Lightweight tick handler updates position/duration/state without replacing queue or source arrays
  const applyTick = useCallback((tick: PlaybackTickDto) => {
    if (tick.eventSeq >= lastEventSeqRef.current) {
      lastEventSeqRef.current = tick.eventSeq;
      setSnapshot((prev) => {
        if (tick.sessionGeneration < prev.sessionGeneration) {
          return prev;
        }
        return {
          ...prev,
          eventSeq: tick.eventSeq,
          sessionGeneration: tick.sessionGeneration,
          positionMs: tick.positionMs,
          durationMs: tick.durationMs ?? prev.durationMs,
          state: tick.state,
          sleepTimer:
            tick.sleepRemainingSeconds !== undefined
              ? {
                  ...prev.sleepTimer,
                  remainingSeconds: tick.sleepRemainingSeconds,
                }
              : prev.sleepTimer,
        };
      });
    }
  }, []);

  useEffect(() => {
    let disposed = false;
    let unlistenSnap: (() => void) | null = null;
    let unlistenTick: (() => void) | null = null;
    void callCommand<PlaybackSnapshot>("get_playback_snapshot")
      .then((snap) => { if (!disposed) applySnapshot(snap); })
      .catch(() => {
        // Non-Tauri unit test environment fallback
      });

    void subscribePlaybackSnapshot((snap) => {
      if (!disposed) applySnapshot(snap);
    }).then((fn) => {
      if (disposed) fn(); else unlistenSnap = fn;
    });

    void subscribePlaybackTick((tick) => {
      if (!disposed) applyTick(tick);
    }).then((fn) => {
      if (disposed) fn(); else unlistenTick = fn;
    });

    return () => {
      disposed = true;
      if (unlistenSnap) unlistenSnap();
      if (unlistenTick) unlistenTick();
    };
  }, [applySnapshot, applyTick]);

  useEffect(() => {
    let cancelled = false;
    setImmersiveCoverUrl(null);
    if (snapshot.currentWorkId) void callCommand<WorkDetailDto | null>("get_work_detail", { workId: snapshot.currentWorkId })
      .then(detail => { if (!cancelled) setImmersiveCoverUrl(detail?.coverRef ?? null); }).catch(() => {});
    return () => { cancelled = true; };
  }, [snapshot.currentWorkId]);

  const lastMediaSessionPosSyncRef = useRef<number>(0);

  // Desktop transport belongs to the host's HWND-bound SMTC session. The Web
  // MediaSession is only a browser-preview fallback, never a second OS session.
  useEffect(() => {
    if (isTauriRuntime() || typeof navigator === "undefined" || !("mediaSession" in navigator)) {
      return;
    }
    const mode = snapshot.smtcMode ?? "full";
    const ms = navigator.mediaSession;
    try {
      if (mode === "disabled" || !snapshot.currentVersionId) {
        ms.metadata = null;
        ms.playbackState = "none";
        return;
      }
      const isPrivacy = mode === "privacy";
      const rawTitle = snapshot.currentTrackTitle || "ASMR Audio Track";
      const cleanTitle =
        rawTitle
          .trim()
          .replace(/\.(mp3|flac|wav|m4a|ogg|opus|aac|wma|ape|alac|aiff|aif|dsf|dff|wv|mka|weba|mp4|mkv|webm|avi|mov|m4v|ts)+$/i, "")
          .trim() || rawTitle;
      const displayTitle = isPrivacy ? "ASMR Audio Track" : cleanTitle;
      const displayArtist = isPrivacy
        ? "ASMR Player"
        : snapshot.currentWorkTitle || "ASMR Player";

      if (typeof MediaMetadata !== "undefined") {
        ms.metadata = new MediaMetadata({
          title: displayTitle,
          artist: displayArtist,
          album: isPrivacy ? "" : snapshot.currentWorkTitle || "",
          artwork:
            !isPrivacy && immersiveCoverUrl
              ? [{ src: immersiveCoverUrl, sizes: "512x512", type: "image/jpeg" }]
              : [],
        });
      }

      ms.setActionHandler("play", () => {
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "play",
        }).then(applySnapshot);
      });
      ms.setActionHandler("pause", () => {
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "pause",
        }).then(applySnapshot);
      });
      ms.setActionHandler("stop", () => {
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "stop",
        }).then(applySnapshot);
      });
      ms.setActionHandler("previoustrack", () => {
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "previous",
        }).then(applySnapshot);
      });
      ms.setActionHandler("nexttrack", () => {
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "next",
        }).then(applySnapshot);
      });
      ms.setActionHandler("seekto", (details) => {
        if (typeof details.seekTime === "number" && Number.isFinite(details.seekTime)) {
          const targetMs = Math.max(0, Math.round(details.seekTime * 1000));
          lastMediaSessionPosSyncRef.current = 0;
          void callCommand<PlaybackSnapshot>("handle_smtc_action", {
            action: "seek",
            seekMs: targetMs,
          }).then(applySnapshot);
        }
      });
      ms.setActionHandler("seekforward", () => {
        lastMediaSessionPosSyncRef.current = 0;
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "fast_forward",
        }).then(applySnapshot);
      });
      ms.setActionHandler("seekbackward", () => {
        lastMediaSessionPosSyncRef.current = 0;
        void callCommand<PlaybackSnapshot>("handle_smtc_action", {
          action: "rewind",
        }).then(applySnapshot);
      });
    } catch {
      // Ignore unsupported mediaSession environments
    }
  }, [
    snapshot.smtcMode,
    snapshot.currentVersionId,
    snapshot.currentTrackTitle,
    snapshot.currentWorkTitle,
    immersiveCoverUrl,
    applySnapshot,
  ]);

  // Sync MediaSession playbackState and timeline position (throttled to ~1s during playback, immediate on state/duration change, preserving position on pause)
  useEffect(() => {
    if (isTauriRuntime() || typeof navigator === "undefined" || !("mediaSession" in navigator)) {
      return;
    }
    const mode = snapshot.smtcMode ?? "full";
    const ms = navigator.mediaSession;
    try {
      if (mode === "disabled" || !snapshot.currentVersionId) {
        ms.playbackState = "none";
        return;
      }
      const isPlaying =
        snapshot.state === "playing" ||
        snapshot.state === "loading" ||
        snapshot.state === "buffering" ||
        snapshot.state === "resolving";
      ms.playbackState = isPlaying ? "playing" : "paused";

      if (typeof ms.setPositionState === "function") {
        const durMs = snapshot.durationMs ?? 0;
        if (durMs > 0) {
          const now = Date.now();
          // Always sync immediately on pause/resume or when >= 1000ms elapsed
          if (!isPlaying || now - lastMediaSessionPosSyncRef.current >= 1000) {
            lastMediaSessionPosSyncRef.current = now;
            const durSec = durMs / 1000;
            const posSec = Math.min(durSec, Math.max(0, snapshot.positionMs / 1000));
            ms.setPositionState({
              duration: durSec,
              playbackRate: 1,
              position: posSec,
            });
          }
        }
      }
    } catch {
      // Ignore unsupported setPositionState errors
    }
  }, [
    snapshot.smtcMode,
    snapshot.currentVersionId,
    snapshot.state,
    snapshot.positionMs,
    snapshot.durationMs,
  ]);

  const handleToggleDrawer = (
    tab: "queue" | "immersion" | "bookmarks" | "subtitles" | "dsp" | "audio"
  ) => {
    setDrawerTab((cur) => (cur === tab ? "none" : tab));
  };

  const handleOpenWorkDetail = useCallback(
    (workId: string, versionId?: string, online = false) => {
      setBookmarkVersion(versionId);
      setIsImmersiveOpen(false);
      detailHistoryRef.current.push({
        workId: selectedWorkId,
        online: selectedWorkIsOnline,
        scrollTop: mainRef.current?.scrollTop ?? 0,
        nav: activeNav,
      });
      if (mainRef.current) mainRef.current.scrollTop = 0;
      setSelectedWorkId(workId);
      setSelectedWorkIsOnline(online);
    },
    [selectedWorkId, selectedWorkIsOnline, activeNav]
  );

  const handleSelectWork = useCallback((workId: string, online = false) => {
    handleOpenWorkDetail(workId, undefined, online);
  }, [handleOpenWorkDetail]);

  const handleBackFromDetail = useCallback(() => {
    const prev = detailHistoryRef.current.pop();
    if (prev?.nav) {
      setActiveNav(prev.nav);
    }
    setSelectedWorkId(prev?.workId ?? null);
    setSelectedWorkIsOnline(prev?.online ?? false);
    setLibraryRefreshTick((t) => t + 1);
    const targetScroll = prev?.scrollTop ?? 0;
    requestAnimationFrame(() => {
      if (mainRef.current) {
        mainRef.current.scrollTop = targetScroll;
      }
    });
  }, []);

  // Jump from WorkDetailView CV/Tag pill to search while preserving detail history stack
  const handleSearchKeywordFromDetail = useCallback(
    (keyword: string) => {
      const trimmed = keyword.trim();
      if (!trimmed) return;
      setIsImmersiveOpen(false);
      if (selectedWorkId) {
        detailHistoryRef.current.push({
          workId: selectedWorkId,
          online: selectedWorkIsOnline,
          scrollTop: mainRef.current?.scrollTop ?? 0,
          nav: activeNav,
        });
      }
      setSelectedWorkId(null);
      setActiveNav("online");
      setExternalSearch({
        keyword: trimmed,
        seq: ++searchRequestSeqRef.current,
      });
    },
    [selectedWorkId, selectedWorkIsOnline, activeNav]
  );

  const handleSelectNav = useCallback(async (page: NavPage, field?: string) => {
    const seq = ++navigationSeq.current;
    const libraryPage = page === "library" || page === "favorites" || page === "recent";
    if (page !== activeNav && libraryPage) {
      const entry = await prepareLibraryEntry({
        filterMode: page === "library" ? "all" : page,
        searchQuery: pageSearches[page],
        selectedTags: pageFilters[page],
        collectionFilters: page === "library" ? libraryCollection.filters : null,
      });
      if (seq !== navigationSeq.current) return;
      setLibraryEntry(entry);
    }
    // usePageScroll sets the destination offset before paint. Don't scroll the
    // outgoing list or reset the current one when its navigation item is reselected.
    if ((page === "settings" || page === "playlists") && mainRef.current) mainRef.current.scrollTop = 0;
    setSettingsField(field);
    setIsImmersiveOpen(false);
    detailHistoryRef.current = [];
    setSelectedWorkId(null);
    setActiveNav(page);
    setLibraryRefreshTick((t) => t + 1);
  }, [activeNav, pageSearches, pageFilters, libraryCollection.filters]);

  const commandDisabledReason = useCallback((id: string): string | null => {
    if (id === "play_pause" && !snapshot.currentVersionId && snapshot.queue.length === 0) return "队列为空，请先选择音轨";
    if (["seek_back", "seek_forward"].includes(id) && !snapshot.currentVersionId) return "尚未选择音轨";
    if (["previous", "next"].includes(id) && snapshot.queue.length === 0) return "播放队列为空";
    if (isMiniMode && !["play_pause", "seek_back", "seek_forward", "previous", "next", "volume_up", "volume_down"].includes(id)) return "请先展开完整窗口";
    return null;
  }, [snapshot.currentVersionId, snapshot.queue.length, isMiniMode]);

  const executeCommand = useCallback(async (id: string) => {
    if (commandPending.current) throw new Error("上一条命令正在执行，请稍后重试");
    const reason = commandDisabledReason(id); if (reason) throw new Error(reason);
    if (id === "command_search") { setCommandSearchOpen(true); return; }
    if (["library", "online", "favorites", "downloads", "settings"].includes(id)) { handleSelectNav(id as NavPage); return; }
    if (["queue", "bookmarks", "subtitles"].includes(id)) { setDrawerTab(id as "queue" | "bookmarks" | "subtitles"); return; }
    if (id === "immersive") { setIsImmersiveOpen(value => !value); return; }
    commandPending.current = true;
    try {
      let next: PlaybackSnapshot;
      if (id === "play_pause") next = await callCommand<PlaybackSnapshot>("toggle_pause");
      else if (id === "previous" || id === "next") next = await callCommand<PlaybackSnapshot>("step_queue", { delta: id === "next" ? 1 : -1 });
      else if (id === "seek_back" || id === "seek_forward") next = await callCommand<PlaybackSnapshot>("seek_ms", { positionMs: Math.max(0, Math.min(snapshot.durationMs ?? Infinity, snapshot.positionMs + (id === "seek_forward" ? 5000 : -5000))) });
      else if (id === "volume_up" || id === "volume_down") next = await callCommand<PlaybackSnapshot>("set_volume", { volume: Math.max(0, Math.min(200, snapshot.volume + (id === "volume_up" ? 5 : -5))) });
      else throw new Error("命令不存在，请重新打开命令搜索");
      applySnapshot(next);
    } finally { commandPending.current = false; }
  }, [applySnapshot, commandDisabledReason, handleSelectNav, snapshot.durationMs, snapshot.positionMs, snapshot.volume]);

  useEffect(() => {
    const keydown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.repeat || event.isComposing || event.keyCode === 229 || !shortcutsReady || shortcutTargetBlocked(event.target)) return;
      if (event.code === "Escape" && drawerTab !== "none" && event.target instanceof Element
        && event.target.closest("[data-drawer-trigger]")) {
        event.preventDefault();
        setDrawerTab("none");
        return;
      }
      if (event.code === "Escape" && isImmersiveOpen) { event.preventDefault(); setIsImmersiveOpen(false); return; }
      // Native button/link activation must retain Space/Enter and normal navigation.
      if (event.target instanceof Element && event.target.closest('button, a, [role="button"]') && !event.ctrlKey && !event.altKey) return;
      const binding = eventBinding(event); if (!binding) return;
      const command = commands.find(item => bindings[item.id] === binding); if (!command) return;
      event.preventDefault();
      if (!commandPending.current) void executeCommand(command.id).catch(error => setGlobalError(normalizeAppError(error)));
    };
    window.addEventListener("keydown", keydown);
    return () => window.removeEventListener("keydown", keydown);
  }, [bindings, drawerTab, executeCommand, isImmersiveOpen, shortcutsReady]);

  useEffect(() => {
    let disposed = false;
    let unlisten: (() => void) | undefined;
    void subscribeIslandVisibility((isOpen) => {
      if (!disposed) setIsIslandOpen(isOpen);
    }).then((fn) => {
      if (disposed) fn(); else unlisten = fn;
    }).catch(() => {});
    void callCommand<boolean>("is_island_open")
      .then((open) => {
        if (!disposed && typeof open === "boolean") setIsIslandOpen(open);
      })
      .catch(() => {});
    return () => {
      disposed = true;
      unlisten?.();
    };
  }, []);

  const handleToggleIsland = async () => {
    try {
      const next = await callCommand<boolean>("window_toggle_island", {
        open: !isIslandOpen,
      });
      if (typeof next === "boolean") {
        setIsIslandOpen(next);
      } else {
        setIsIslandOpen((prev) => !prev);
      }
    } catch {
      setIsIslandOpen((prev) => !prev);
    }
  };

  const setMiniWindow = async (mode: "full" | "compact" | "expanded") => {
    if (windowChange.current) return;
    const miniMode = mode !== "full";
    const expandedHeight = mode === "expanded";
    const pinned = miniMode ? (!isMiniMode || miniPinned) : isAlwaysOnTop;
    windowChange.current = true;
    try {
      await callCommand<boolean>("window_set_mini_mode", {
        miniMode, expandedHeight, alwaysOnTop: pinned,
      });
      if (miniMode) setMiniPinned(pinned);
      setMiniMode(mode);
      if (!miniMode) requestAnimationFrame(() => miniTrigger.current?.focus({ preventScroll: true }));
    } catch (error) {
      setGlobalError(normalizeAppError(error));
    } finally {
      windowChange.current = false;
    }
  };

  const handleFetchOnlineSubtitlesInStage = async () => {
    if (!snapshot.currentWorkId || !snapshot.currentVersionId) return;
    const request = { versionId: snapshot.currentVersionId };
    setStageFetch(request);
    try {
      const result = await callCommand<SubtitleFetchResult>("fetch_online_subtitles_for_work", {
        workId: snapshot.currentWorkId,
      });
      setStageFetch(prev => prev === request ? { ...request, message: result.message } : prev);
      setSubtitleRefreshTick((t) => t + 1);
    } catch (e) {
      setStageFetch(prev => prev === request ? undefined : prev);
      setGlobalError(normalizeAppError(e));
    }
  };

  const handleMinimizeWindow = async () => {
    try {
      await callCommand("window_minimize");
    } catch {
      // Non-Tauri environment fallback
    }
  };

  const handleToggleMaximizeWindow = async () => {
    setIsMaximized((prev) => !prev);
    try {
      const nextMax = await callCommand<boolean>("window_toggle_maximize");
      setIsMaximized(nextMax);
    } catch {
      // Non-Tauri environment fallback
    }
  };

  const handleToggleAlwaysOnTop = async () => {
    if (windowChange.current) return;
    windowChange.current = true;
    try {
      const pinned = await callCommand<boolean>("window_set_always_on_top", {
        alwaysOnTop: !(isMiniMode ? miniPinned : isAlwaysOnTop),
      });
      if (isMiniMode) setMiniPinned(pinned);
      else setIsAlwaysOnTop(pinned);
    } catch (error) {
      setGlobalError(normalizeAppError(error));
    } finally {
      windowChange.current = false;
    }
  };

  const handleCloseWindow = async () => {
    try {
      await callCommand("window_close");
    } catch {
      // Non-Tauri environment fallback
    }
  };

  const handleRestartEngine = async () => {
    try {
      const next = await callCommand<PlaybackSnapshot>("restart_player_engine");
      if (next.eventSeq < lastEventSeqRef.current) return;
      setGlobalError(null);
      applySnapshot(next);
    } catch (e) {
      setGlobalError(normalizeAppError(e));
    }
  };

  const activeImmersiveCueIdx = immersiveCues.reduce((active, cue, i) => cue.startMs <= snapshot.positionMs ? i : active, -1);
  const subtitleFollow = useSubtitleFollow(activeImmersiveCueIdx, snapshot.currentVersionId, isImmersiveOpen);
  const canReturnToDetail = detailHistoryRef.current.some(
    (entry) => entry.workId !== null
  );

  return (
    <div
      className={`app-shell ${isMiniMode ? "is-mini-mode" : ""} ${
        isImmersiveOpen ? "is-immersive-open" : ""
      }`}
    >
      <UpdateDialogHost update={update} run={runUpdate} enabled={!isMiniMode && !commandSearchOpen && !releaseHistoryOpen} />
      {commandSearchOpen && <CommandPalette onClose={() => setCommandSearchOpen(false)} onExecute={executeCommand} disabledReason={commandDisabledReason} />}
      <ErrorBanner
        error={isMiniMode ? null : globalError}
        onRestartEngine={
          snapshot.state === "error" || globalError?.code?.startsWith("MPV_")
            ? () => void handleRestartEngine()
            : undefined
        }
        onDismiss={() => setGlobalError(null)}
      />

      <header
        className="app-titlebar"
        data-tauri-drag-region
        aria-label="窗口顶栏"
      >
        <div className="titlebar-left" data-tauri-drag-region>
          <span className="titlebar-version tabular-nums" data-tauri-drag-region
            title={`当前版本 v${appVersion}`}>
            v{appVersion}
          </span>
        </div>

        <div className="titlebar-controls">
          <div className="titlebar-control-group titlebar-utilities" role="group" aria-label="辅助窗口功能">
            <button type="button" className="titlebar-btn" ref={miniTrigger}
              onClick={() => void setMiniWindow("compact")} aria-label="切换到迷你播放器" title="切换到迷你播放器">
              <PictureInPicture2 size={16} aria-hidden="true" />
            </button>
            <button
              type="button"
              className={`titlebar-btn ${isIslandOpen ? "active-island" : ""}`}
              onClick={() => void handleToggleIsland()}
              aria-label="切换桌面灵动岛"
              aria-pressed={isIslandOpen}
              title="切换独立桌面灵动岛 (Dynamic Island)"
            >
              <AppWindow size={16} aria-hidden="true" />
            </button>
            <button
              type="button"
              className={`titlebar-btn ${isAlwaysOnTop ? "active-pin" : ""}`}
              onClick={() => void handleToggleAlwaysOnTop()}
              aria-label="窗口置顶"
              aria-pressed={isAlwaysOnTop}
              title={isAlwaysOnTop ? "取消窗口置顶" : "窗口置顶"}
            >
              <Pin size={16} aria-hidden="true" />
            </button>
          </div>
          <div className="titlebar-control-group" role="group" aria-label="窗口控制">
            <button
              type="button"
              className="titlebar-btn"
              onClick={() => void handleMinimizeWindow()}
              aria-label="最小化窗口"
              title="最小化"
            >
              <Minus size={16} aria-hidden="true" />
            </button>
            <button
              type="button"
              className="titlebar-btn"
              onClick={() => void handleToggleMaximizeWindow()}
              aria-label="最大化或还原窗口"
              title={isMaximized ? "向下还原" : "最大化"}
            >
              {isMaximized ? <Copy size={14} className="titlebar-window-outline" aria-hidden="true" /> : <Square size={14} className="titlebar-window-outline" aria-hidden="true" />}
            </button>
            <button
              type="button"
              className="titlebar-btn titlebar-btn-close"
              onClick={() => void handleCloseWindow()}
              aria-label="关闭窗口"
              title="关闭窗口"
            >
              <X size={16} aria-hidden="true" />
            </button>
          </div>
        </div>
      </header>

      <div className="app-upper">
        <nav id="desktop-navigation" className="left-sidebar" aria-label="主导航">
          <div className="brand-header">
            <BrandButton onError={setGlobalError} />
            <div className="brand-identity">
              <div className="brand-title">ASMR Player</div>
              <ContentModeBadge onError={setGlobalError} />
            </div>
          </div>

          {navigation.map(({ group, items }) => <ul className="nav-list" aria-label={group} key={group}>
            {items.map(([page, label, Icon]) => {
              const active = page === activeNav || (page === "tasks" && activeNav === "downloads");
              const caption = page === "tasks" && deviceSync.status?.resume ? "任务中心 · 接续" : label;
              return <li key={page}>
                <button type="button" className={`nav-btn${active ? " active" : ""}`}
                  aria-label={caption} aria-current={active ? (selectedWorkId ? "location" : "page") : undefined}
                  onClick={() => handleSelectNav(page)}>
                  <Icon size={18} aria-hidden="true" /><span>{caption}</span>
                </button>
              </li>;
            })}
          </ul>)}
          <ReleaseHistoryHost enabled={!isMiniMode && !commandSearchOpen} onOpenChange={setReleaseHistoryOpen} />
          {update?.latestVersion && !update.dismissed && ["available", "ready"].includes(update.phase) && (
            <button type="button" className="btn btn-secondary update-nav-notice" onClick={openUpdateDialog}>
              <Download size={16} /><span className="ui-icon-label">{update.phase === "ready" ? "更新已备妥" : `发现新版本 v${update.latestVersion}`}
            </span></button>
          )}
        </nav>

        {/* 全窗口沉浸式播放舞台 (覆盖除顶栏外的整个软件窗口，含左侧导航栏与主内容区，联动底栏变形) */}
        {isImmersiveOpen && (
          <section
            className="immersive-stage-overlay is-full-window"
            role="dialog"
            aria-label="沉浸式播放舞台"
          >
            {immersiveCoverUrl && (
              <div
                className="immersive-backdrop-blur"
                style={{ backgroundImage: `url(${immersiveCoverUrl})` }}
                aria-hidden="true"
              />
            )}
            <div className="immersive-stage-content">
              <header className="immersive-stage-header">
                <div className="immersive-meta-block">
                  <h2 className="immersive-track-title">
                    {snapshot.currentTrackTitle ?? "尚未加载音轨"}
                  </h2>
                  <div className="immersive-work-subtitle">
                    {snapshot.currentWorkTitle ??
                      "选择作品并点击底栏封面进入沉浸式舞台"}
                  </div>
                </div>
                <div className="track-actions">
                  {snapshot.currentWorkId && (
                    <button
                      type="button"
                      className="btn btn-icon" title="查看作品详情" aria-label="查看作品详情"
                      onClick={() =>
                        snapshot.currentWorkId &&
                        handleOpenWorkDetail(snapshot.currentWorkId)
                      }
                    >
                      <ExternalLink size={19} aria-hidden="true" />
                    </button>
                  )}
                  <button
                    type="button"
                    className="btn btn-icon" title="字幕台本" aria-label="字幕台本"
                    data-drawer-trigger="subtitles"
                    onClick={() => handleToggleDrawer("subtitles")}
                  >
                    <Subtitles size={19} aria-hidden="true" />
                  </button>
                  <button
                    type="button"
                    className="btn btn-icon" title="收起舞台" aria-label="收起舞台"
                    onClick={() => setIsImmersiveOpen(false)}
                  >
                    <ChevronDown size={21} aria-hidden="true" />
                  </button>
                </div>
              </header>

              <div className="immersive-lyrics-stage" {...subtitleFollow} tabIndex={0} aria-label="同步字幕">
                {immersiveCues.length === 0 ? (
                  <div className="immersive-empty-lyrics">
                    <p role="status">{isFetchingStageSubtitles
                      ? "正在查找当前音轨的同步字幕…"
                      : "当前音轨暂无已匹配的同步字幕 (.lrc / .srt / .vtt)"}</p>
                    <SubtitleActions tiles versionIds={snapshot.currentVersionId ? [snapshot.currentVersionId] : []}>
                        <button
                          type="button"
                          className="btn btn-primary"
                          title="按作品编号匹配字幕，优先官中和人工汉化，缺少时再用 AI 字幕"
                          disabled={!snapshot.currentWorkId || !snapshot.currentVersionId || isFetchingStageSubtitles}
                          onClick={() =>
                            void handleFetchOnlineSubtitlesInStage()
                          }
                        >
                          <CloudDownload size={30} aria-hidden="true" />
                          <span className="ui-icon-label">
                            {isFetchingStageSubtitles
                              ? "正在抓取字幕…"
                              : "多来源抓取"}
                          </span>
                        </button>
                      <button
                        type="button"
                        className="btn btn-secondary"
                        title="打开字幕抽屉或匹配本地字幕"
                        data-drawer-trigger="subtitles"
                        onClick={() => handleToggleDrawer("subtitles")}
                      >
                        <FolderOpen size={30} aria-hidden="true" />
                        <span className="ui-icon-label">打开字幕台本</span>
                      </button>
                    </SubtitleActions>
                    {!isFetchingStageSubtitles && currentFetch?.message && <p role="status">{currentFetch.message}</p>}
                  </div>
                ) : (
                  <ul className="immersive-lyrics-list">
                    {immersiveCues.map((cue, idx) => {
                      const isActive = idx === activeImmersiveCueIdx;
                      const isNear =
                        activeImmersiveCueIdx >= 0 &&
                        Math.abs(idx - activeImmersiveCueIdx) <= 2;
                      const rawParts = cue.text
                        .split(/\n| \/\/ /)
                        .map((s) => s.trim())
                        .filter(Boolean);
                      const primaryText = rawParts[0] ?? cue.text;
                      const secondaryText =
                        rawParts.length > 1
                          ? rawParts.slice(1).join(" · ")
                          : null;
                      return (
                        <li
                          key={cue.index} data-cue-index={idx}
                          className={`immersive-lyric-line ${
                            isActive
                              ? "is-active"
                              : isNear
                              ? "is-near"
                              : "is-far"
                          }`}
                        >
                          <button
                            type="button"
                            className="immersive-lyric-btn"
                            onClick={() =>
                              void callCommand<PlaybackSnapshot>("seek_ms", {
                                positionMs: cue.startMs,
                              }).then(applySnapshot)
                            }
                          >
                            <span className="immersive-lyric-time tabular-nums">
                              {formatDurationMs(cue.startMs)}
                            </span>
                            <span className="immersive-lyric-text-stack">
                              <span className="immersive-lyric-primary">
                                {primaryText}
                              </span>
                              {secondaryText && (
                                <span className="immersive-lyric-secondary">
                                  {secondaryText}
                                </span>
                              )}
                            </span>
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                )}
              </div>
            </div>
          </section>
        )}

        <main className={`main-content ${!selectedWorkId && activeNav === "settings" ? "is-settings-page" : !selectedWorkId && activeNav === "playlists" ? "is-playlists-page" : ""}`} ref={mainRef}>
          {selectedWorkId && (
            <WorkDetailView
              workId={selectedWorkId}
              playback={snapshot}
              sourceLabel={navigation.flatMap(group => [...group.items]).find(([page]) => page === (activeNav === "downloads" ? "tasks" : activeNav))?.[1]}
              online={selectedWorkIsOnline}
              focusVersionId={bookmarkVersion}
              onBack={handleBackFromDetail}
              onSnapshotChange={applySnapshot}
              onOpenDownloads={() => {
                detailHistoryRef.current = [];
                setSelectedWorkId(null);
                setActiveNav("downloads");
              }}
              onSearchKeyword={handleSearchKeywordFromDetail}
              onError={setGlobalError}
            />
          )}

          <div
            key={activeNav === "downloads" ? "tasks" : activeNav}
            className={`view-switch-stage ${
              selectedWorkId ? "is-backgrounded" : "is-foreground"
            }`}
            style={{ display: selectedWorkId ? "none" : "block" }}
          >
            {activeNav === "library" ? (
              <LibraryView
                initialEntry={libraryEntry}
                collectionState={libraryCollection}
                onCollectionStateChange={setLibraryCollection}
                savedVisibleCount={visibleCounts.library} onVisibleCountChange={setLibraryVisibleCount}
                selectedTags={pageFilters.library}
                onSelectedTagsChange={value => updatePageFilters("library", value)}
                searchQuery={pageSearches.library}
                onSearchQueryChange={value => updatePageSearch("library", value)}
                filterMode="all"
                refreshTick={libraryRefreshTick}
                canReturnToDetail={canReturnToDetail}
                onReturnToDetail={handleBackFromDetail}
                onSelectWork={handleSelectWork}
                onSnapshotChange={applySnapshot}
                onOpenDownloads={() => {
                  detailHistoryRef.current = [];
                  setSelectedWorkId(null);
                  setActiveNav("downloads");
                }}
                onError={setGlobalError}
              />
            ) : activeNav === "favorites" ? (
              <LibraryView
                initialEntry={libraryEntry}
                savedVisibleCount={visibleCounts.favorites} onVisibleCountChange={setFavoritesVisibleCount}
                selectedTags={pageFilters.favorites}
                onSelectedTagsChange={value => updatePageFilters("favorites", value)}
                searchQuery={pageSearches.favorites}
                onSearchQueryChange={value => updatePageSearch("favorites", value)}
                filterMode="favorites"
                refreshTick={libraryRefreshTick}
                canReturnToDetail={canReturnToDetail}
                onReturnToDetail={handleBackFromDetail}
                onSelectWork={handleSelectWork}
                onSnapshotChange={applySnapshot}
                onOpenDownloads={() => {
                  detailHistoryRef.current = [];
                  setSelectedWorkId(null);
                  setActiveNav("downloads");
                }}
                onError={setGlobalError}
              />
            ) : activeNav === "recent" ? (
              <LibraryView
                initialEntry={libraryEntry}
                savedVisibleCount={visibleCounts.recent} onVisibleCountChange={setRecentVisibleCount}
                selectedTags={pageFilters.recent}
                onSelectedTagsChange={value => updatePageFilters("recent", value)}
                searchQuery={pageSearches.recent}
                onSearchQueryChange={value => updatePageSearch("recent", value)}
                filterMode="recent"
                refreshTick={libraryRefreshTick}
                canReturnToDetail={canReturnToDetail}
                onReturnToDetail={handleBackFromDetail}
                onSelectWork={handleSelectWork}
                onSnapshotChange={applySnapshot}
                onOpenDownloads={() => {
                  detailHistoryRef.current = [];
                  setSelectedWorkId(null);
                  setActiveNav("downloads");
                }}
                onError={setGlobalError}
              />
            ) : activeNav === "online" ? (
              <OnlineView
                savedPage={onlinePage} onPageChange={setOnlinePage}
                filterState={onlineFilters}
                onFilterStateChange={setOnlineFilters}
                searchState={onlineSearch}
                onSearchStateChange={setOnlineSearch}
                externalSearch={externalSearch}
                onExternalSearchHandled={handleOnlineSearchHandled}
                onOpenSiteAccount={() => {
                  setOnlinePage(1);
                  updatePageSearch("settings", "");
                  setSettingsSection("network");
                  handleSelectNav("settings", "setting-site-account");
                }}
                canReturnToDetail={canReturnToDetail}
                onReturnToDetail={handleBackFromDetail}
                onOpenWorkDetail={handleSelectWork}
                onOpenDownloads={() => {
                  detailHistoryRef.current = [];
                  setSelectedWorkId(null);
                  setActiveNav("downloads");
                }}
                onError={setGlobalError}
              />
            ) : activeNav === "playlists" ? (
              <Playlists onSettings={() => {setSettingsSection("daily"); updatePageSearch("settings", ""); handleSelectNav("settings");}}
                onLibrary={() => handleSelectNav("library")} onSnapshotChange={applySnapshot} onOpenWork={handleSelectWork} queue={snapshot.queue}
                positionMs={Math.floor(snapshot.positionMs / 1000) * 1000} durationMs={snapshot.durationMs} playbackState={snapshot.state}
                currentVersionId={snapshot.currentVersionId} currentWorkId={snapshot.currentWorkId} playing={snapshot.state === "playing"}/>
            ) : activeNav === "tasks" || activeNav === "downloads" ? (
              <TaskCenter sync={deviceSync.status} syncError={deviceSync.error} syncBusy={syncBusy}
                resume={()=>void syncOperation("resume")} dismissResume={()=>void syncOperation("dismissResume")} runSync={()=>void syncOperation("sync")}
                openDownloads={()=>handleSelectNav("downloads")} openSettings={section=>{setSettingsSection(section);handleSelectNav("settings");}}
                section={activeNav === "downloads" ? "downloads" : "all"}
                onSectionChange={section=>handleSelectNav(section === "downloads" ? "downloads" : "tasks")}
                downloadContent={<DownloadsView embedded
                onSelectWork={handleSelectWork}
                onError={setGlobalError}
                onOpenSettings={() => {
                  updatePageSearch("settings", "");
                  setSettingsSection("download-policy");
                  setSelectedWorkId(null);
                  setActiveNav("settings");
                }}
              />}/>
            ) : (
              <SettingsView currentVersionId={snapshot.currentVersionId} onError={setGlobalError} initialSection={settingsSection} initialField={settingsField} onSectionChange={setSettingsSection}
                searchQuery={pageSearches.settings} onSearchQueryChange={value => updatePageSearch("settings", value)} />
            )}
          </div>
        </main>

        {resumeNotice && deviceSync.status?.resume && <div className="sync-resume-toast" role="status"><span>另一台设备有更新的收听位置</span>
          <button className="btn btn-primary btn-sm" disabled={syncBusy} onClick={()=>void syncOperation("resume")}>继续收听</button>
          <button className="btn btn-ghost btn-sm" onClick={()=>{setResumeNotice(false);handleSelectNav("tasks");}}>查看</button></div>}
        <SyncConflictPrompt key={deviceSync.status?.conflictPrompt} status={deviceSync.status} onManual={() => {
          setDrawerTab("none");
          updatePageSearch("settings", "");
          setSettingsSection("sync");
          handleSelectNav("settings");
        }} />
        <PlaylistPickerHost />
        <RightDrawer
          activeTab={drawerTab}
          playerToolsTrigger={playerToolsTrigger}
          onClose={() => setDrawerTab("none")}
          snapshot={snapshot}
          onSnapshotChange={applySnapshot}
          onOpenWorkDetail={handleOpenWorkDetail}
          onOpenRecognitionSettings={() => { setIsImmersiveOpen(false); updatePageSearch("settings", ""); setSettingsSection("recognition-translation"); setSelectedWorkId(null); setActiveNav("settings"); setDrawerTab("none"); }}
          onSubtitlesChanged={() => setSubtitleRefreshTick((t) => t + 1)}
          onError={setGlobalError}
        />
      </div>

      <PlayerBar
        snapshot={snapshot}
        playerToolsTrigger={playerToolsTrigger}
        onSnapshotChange={applySnapshot}
        activeDrawerTab={drawerTab}
        onToggleDrawer={handleToggleDrawer}
        onOpenWorkDetail={handleOpenWorkDetail}
        isImmersiveOpen={isImmersiveOpen}
        onToggleImmersive={() => setIsImmersiveOpen((v) => !v)}
        onToggleMiniMode={() => void setMiniWindow("compact")}
        miniWindow={isMiniMode ? {
          expanded: miniMode === "expanded",
          pinned: miniPinned,
          cues: immersiveCues,
          cueIndex: activeImmersiveCueIdx,
          error: globalError?.message,
          onExpand: expanded => void setMiniWindow(expanded ? "expanded" : "compact"),
          onRestore: () => void setMiniWindow("full"),
          onPin: () => void handleToggleAlwaysOnTop(),
        } : undefined}
        isIslandOpen={isIslandOpen}
        onToggleIsland={handleToggleIsland}
        onError={setGlobalError}
      />
    </div>
  );
};

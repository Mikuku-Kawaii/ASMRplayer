import { settingsSections, resolveSettingsSection } from "./settingsCategories";
import { notifyTimelineMarksChanged } from "../player/timelineMarks";
import { SettingsNavigation } from "./SettingsNavigation";
import { DailySettings } from "./DailySettings";
import { PreferenceGroup, SettingLabel, SettingChoices } from "./PreferenceGroup";
import { indexSettings, revealSetting, type SettingsSearchEntry } from "./settingsSearch";
import { ErrorNotice } from "../../components/ErrorNotice";
import { SettingsDisclosure } from "./SettingsDisclosure";
import { AsmrOneAccountSettings, asmrOneMirrors } from "./AsmrOneAccountSettings";
import { DownloadPolicyPanel } from "../downloads/DownloadPolicyPanel";
import { HelpHint } from "../../components/HelpHint";
import { DesktopLyricsSettings } from "./DesktopLyricsSettings";
import { ExternalLyricsSettings } from "./ExternalLyricsSettings";
import { usePageScroll } from "../../app/usePageScroll";
import { InterfaceScaleSettings } from "./InterfaceScaleSettings";
import { ThemeSettings } from "./ThemeSettings";
import { FilePreferencesSettings } from "./FilePreferencesSettings";
import { SubtitleFetchSettings } from "./SubtitleFetchSettings";
import { TypographySettings } from "./TypographySettings";
import { EngineMaintenanceSettings } from "./EngineMaintenanceSettings";
import { Select } from "../../components/Select";
import { Toast } from "../../components/Toast";
import { RemoveLibraryRootButton } from "./RemoveLibraryRootButton";
import React, { useEffect, useLayoutEffect, useState, useCallback, useRef } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import {
  CheckCheck,
  ChevronRight,
  FolderOpen,
  RefreshCw,
  Terminal,
  CheckCircle2,
  AlertTriangle,
  Cpu,
  Globe,
  ShieldAlert,
  AppWindow,
} from "lucide-react";
import {
  AppSettingsDto,
  LibraryRootDto,
  ScanReportDto,
  callCommand,
  normalizeAppError,
  AppError,
  subscribeSettingsUpdated,
} from "../../lib/api";
import { UpdateSettings } from "./UpdateSettings";
import { IslandToastSettings } from "./IslandToastSettings";
import { IslandDisplaySettings } from "./IslandDisplaySettings";
import { ShortcutSettings } from "./ShortcutSettings";
import { StorageSettings } from "./StorageSettings";
import { BackupSettings } from "./BackupSettings";
import { DeviceSyncSettings } from "./DeviceSyncSettings";
import { DiagnosticSettings } from "./DiagnosticSettings";
import { RecognitionSettings } from "./RecognitionSettings";

const related: Record<string, { label: string; hint: string; page: string; field?: string }[]> = {
  library: [
    { label: "远程目录", hint: "连接 WebDAV 或 NAS。", page: "network", field: "setting-webdav" },
    { label: "离线下载", hint: "更改保存位置、限速和下载时段。", page: "downloads" },
    { label: "存储与缓存", hint: "查看离线文件和本机缓存。", page: "storage" },
  ],
  downloads: [{ label: "管理离线副本", hint: "查看已下载文件并按需释放空间。", page: "storage" }],
  privacy: [
    { label: "桌面显示", hint: "调整灵动岛、桌面歌词和外部歌词。", page: "desktop" },
    { label: "诊断日志", hint: "查看已脱敏的运行记录。", page: "maintenance", field: "recent-logs" },
  ],
  storage: [{ label: "同步与备份", hint: "清理前可先创建本机备份。", page: "sync" }],
  maintenance: [{ label: "播放引擎", hint: "检查 libmpv 状态和定期重启设置。", page: "playback", field: "engine-maintenance" }],
};

interface SettingsViewProps {
  currentVersionId?: string | null;
  onError: (err: AppError) => void;
  initialSection?: string;
  initialField?: string;
  onSectionChange?: (section: string) => void;
  searchQuery?: string;
  onSearchQueryChange?: (value: string) => void;
}

export const SettingsView: React.FC<SettingsViewProps> = ({ onError, currentVersionId, initialSection = "privacy-window", initialField, onSectionChange, searchQuery, onSearchQueryChange }) => {
  const [localSection, setLocalSection] = useState(initialSection);
  const section = resolveSettingsSection(onSectionChange ? initialSection : localSection);
  const setSection = onSectionChange ?? setLocalSection;
  useEffect(() => { setLocalSection(initialSection); }, [initialSection]);
  const [localSearch, setLocalSearch] = useState("");
  const search = searchQuery ?? localSearch;
  const setSearch = onSearchQueryChange ?? setLocalSearch;
  const query = search.trim().toLowerCase();
  const current = settingsSections.find(item => item.id === section)!;
  const visible = (id: string) => current.members.includes(id);
  const usesGeneralSettings = ["appearance", "privacy", "desktop-island", "audio-engine", "network-online", "storage-library", "download-directory"].some(visible);
  const recognitionVisible = section === "recognition" || section === "translation";
  const [recognitionVisited, setRecognitionVisited] = useState(recognitionVisible);
  const [downloadPolicyVisited, setDownloadPolicyVisited] = useState(section === "downloads");
  useEffect(() => {
    if (section === "downloads" || query) setDownloadPolicyVisited(true);
  }, [section, query]);
  useEffect(() => {
    if (recognitionVisible || query) setRecognitionVisited(true);
  }, [recognitionVisible, query]);
  const contentRef = useRef<HTMLDivElement>(null);
  const panelsRef = useRef<HTMLDivElement>(null);
  // Saved settings and sync events must never replay a user's toggle animation.
  // A click also covers keyboard activation and clicks forwarded by a label.
  const movingSwitch = useRef<HTMLElement | null>(null);
  const stopSwitchMotion = useCallback(() => {
    if (movingSwitch.current) delete movingSwitch.current.dataset.switchMotion;
    movingSwitch.current = null;
  }, []);
  useLayoutEffect(() => stopSwitchMotion, [section, stopSwitchMotion]);
  function startSwitchMotion(event: React.MouseEvent) {
    stopSwitchMotion();
    if (!(event.target instanceof Element)) return;
    const control = event.target.closest<HTMLElement>("button.settings-switch:enabled, input.toggle-switch:enabled");
    if (!control) return;
    control.dataset.switchMotion = "true";
    movingSwitch.current = control;
  }
  function finishSwitchMotion(event: React.TransitionEvent) {
    if (event.propertyName === "transform" && movingSwitch.current?.contains(event.target as Node)) stopSwitchMotion();
  }
  const [located, setLocated] = useState<SettingsSearchEntry | null>(null);
  useEffect(() => {
    const panels = panelsRef.current;
    if (!located || !panels) return;
    let frame = 0;
    let timer = 0;
    let observer: MutationObserver | undefined;
    const focus = document.activeElement;
    const reveal = () => {
      // Subtitle rows may still change the position of the audio controls.
      if (located.element.closest('[data-settings-group="audio-engine"]') && panels.querySelector('[data-loading-track="true"]')) {
        if (!observer) {
          observer = new MutationObserver(reveal);
          observer.observe(panels, { subtree: true, childList: true, attributes: true, attributeFilter: ["data-loading-track"] });
        }
        return;
      }
      observer?.disconnect();
      if (document.activeElement !== focus && document.activeElement !== document.body) return;
      located.element.classList.add("settings-search-hit");
      frame = revealSetting(located);
      timer = window.setTimeout(() => located.element.classList.remove("settings-search-hit"), 2100);
    };
    reveal();
    return () => {
      observer?.disconnect();
      clearTimeout(timer);
      cancelAnimationFrame(frame);
      located.element.classList.remove("settings-search-hit");
    };
  }, [located]);
  const [targetField, setTargetField] = useState<string | null>(initialField ?? (initialSection === "download-policy" ? "download-concurrency" : null));
  const navigate = (id: string, field?: string) => { setLocated(null); if (saveState === "saved") setSaveState("idle"); setTargetField(field ?? null); setSection(resolveSettingsSection(id)); setSearch(""); };
  useEffect(() => {
    if (!targetField || !panelsRef.current) return;
    const find = () => {
      const entry = indexSettings(panelsRef.current!, settingsSections).find(item => item.target.id === targetField);
      // Wait for the owning category/form, but let revealSetting open a
      // collapsed disclosure containing the requested field.
      const group = entry?.target.closest("[data-settings-group]");
      if (entry && group && !group.closest("[hidden]")) { setLocated(entry); setTargetField(null); }
    };
    find();
    const observer = new MutationObserver(find);
    observer.observe(panelsRef.current, { childList: true, subtree: true, attributes: true, attributeFilter: ["hidden"] });
    return () => observer.disconnect();
  }, [targetField, section]);
  const [loadError, setLoadError] = useState("");
  const [saveState, setSaveState] = useState<"idle" | "dirty" | "saving" | "saved" | "error">("idle");
  const [saveError, setSaveError] = useState("");
  const saveRevision = useRef(0);
  const failedOverrides = useRef<Record<string, unknown>>({});
  const [settings, setSettings] = useState<AppSettingsDto | null>(null);
  const waitingForSettings = usesGeneralSettings && !settings && !loadError;
  // Measure the actual form before showing its heading at the restored offset.
  usePageScroll(contentRef, located || waitingForSettings ? null : `settings:${section}`);
  const [roots, setRoots] = useState<LibraryRootDto[]>([]);
  const [logs, setLogs] = useState<string[]>([]);

  const [downloadDir, setDownloadDir] = useState("");
  const [apiBaseUrl, setApiBaseUrl] = useState("https://api.asmr-200.com");
  const [proxyUrl, setProxyUrl] = useState("");
  const [closeBehavior, setCloseBehavior] = useState<"minimize_to_tray" | "quit">(
    "minimize_to_tray"
  );
  const [hardwareAcceleration, setHardwareAcceleration] = useState(true);
  const [audioExclusive, setAudioExclusive] = useState(false);
  const [smtcMode, setSmtcMode] = useState<"full" | "privacy" | "disabled">(
    "full"
  );
  const [realtimeWatchEnabled, setRealtimeWatchEnabled] = useState(true);
  const [webdavUrl, setWebdavUrl] = useState("");
  // NSFW switch defaults to OFF (false)
  const [nsfwEnabled, setNsfwEnabled] = useState(false);
  // Desktop Island preferences (T1308)
  const [islandFullscreenAvoidance, setIslandFullscreenAvoidance] = useState(true);
  const [islandEdgeSnap, setIslandEdgeSnap] = useState(true);
  const [islandAlwaysOnTop, setIslandAlwaysOnTop] = useState(true);
  const [islandScrollVolume, setIslandScrollVolume] = useState(true);
  const [islandToastEnabled, setIslandToastEnabled] = useState(true);
  const [islandToastDurationSec, setIslandToastDurationSec] = useState(3.0);
  const [islandPrivacyMode, setIslandPrivacyMode] = useState(false);
  const [authTokenInput, setAuthTokenInput] = useState("");
  const [savedNotice, setSavedNotice] = useState<{ id: number; message: string } | null>(null);
  const noticeId = useRef(0);
  const showNotice = (message: string) => setSavedNotice({ id: ++noticeId.current, message });
  const textAutoSaveTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const pendingTextRef = useRef<Record<string, string | null>>({});
  const saveQueueRef = useRef<Promise<unknown>>(Promise.resolve());

  const [relocatingRootId, setRelocatingRootId] = useState<string | null>(null);
  const [relocatePath, setRelocatePath] = useState("");

  const loadAll = useCallback(async () => {
    setLoadError("");
    try {
      const [s, r, l] = await Promise.all([
        callCommand<AppSettingsDto>("get_app_settings"),
        callCommand<LibraryRootDto[]>("list_library_roots"),
        callCommand<string[]>("get_diagnostic_logs"),
      ]);
      setSettings(s);
      setDownloadDir(s.downloadDir);
      setApiBaseUrl(s.apiBaseUrl);
      setProxyUrl(s.proxyUrl ?? "");
      setCloseBehavior(s.closeBehavior);
      setHardwareAcceleration(s.hardwareAcceleration ?? true);
      setAudioExclusive(s.audioExclusive ?? false);
      setSmtcMode(s.smtcMode ?? "full");
      setRealtimeWatchEnabled(s.realtimeWatchEnabled ?? true);
      setWebdavUrl(s.webdavUrl ?? "");
      setNsfwEnabled(s.nsfwEnabled ?? false);
      setIslandFullscreenAvoidance(s.islandFullscreenAvoidance ?? true);
      setIslandEdgeSnap(s.islandEdgeSnap ?? true);
      setIslandAlwaysOnTop(s.islandAlwaysOnTop ?? true);
      setIslandScrollVolume(s.islandScrollVolume ?? true);
      setIslandToastEnabled(s.islandToastEnabled ?? true);
      setIslandToastDurationSec(s.islandToastDurationSec ?? 3.0);
      setIslandPrivacyMode(s.islandPrivacyMode ?? false);
      setRoots(r);
      setLogs(l);
    } catch (e) {
      setLoadError(normalizeAppError(e).message);
      onError(normalizeAppError(e));
    }
  }, [onError]);

  const reloadRestoredData = useCallback(() => {
    notifyTimelineMarksChanged();
    return loadAll();
  }, [loadAll]);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  useEffect(() => {
    let disposed = false;
    let unlisten: (() => void) | undefined;
    void subscribeSettingsUpdated(next => {
      if (disposed) return;
      setNsfwEnabled(next.nsfwEnabled ?? false);
      setIslandPrivacyMode(next.islandPrivacyMode ?? false);
      setIslandAlwaysOnTop(next.islandAlwaysOnTop ?? true);
    }).then(fn => { if (disposed) fn(); else unlisten = fn; });
    return () => { disposed = true; unlisten?.(); };
  }, []);

  const persistSettings = useCallback(
    async (
      overrides?: Partial<{
        downloadDir: string;
        apiBaseUrl: string;
        proxyUrl: string;
        closeBehavior: "minimize_to_tray" | "quit";
        hardwareAcceleration: boolean;
        audioExclusive: boolean;
        smtcMode: "full" | "privacy" | "disabled";
        realtimeWatchEnabled: boolean;
        webdavUrl: string;
        nsfwEnabled: boolean;
        islandFullscreenAvoidance: boolean;
        islandEdgeSnap: boolean;
        islandAlwaysOnTop: boolean;
        islandScrollVolume: boolean;
        islandToastEnabled: boolean;
        islandToastDurationSec: number;
        islandPrivacyMode: boolean;
        authToken: string | null;
      }>
    ) => {
      if (!settings) return;
      if (textAutoSaveTimerRef.current) {
        clearTimeout(textAutoSaveTimerRef.current);
        textAutoSaveTimerRef.current = null;
      }
      const revision = ++saveRevision.current;
      setSaveState("saving"); setSaveError("");
      overrides = { ...failedOverrides.current, ...pendingTextRef.current, ...overrides };
      pendingTextRef.current = {};
      const nextDownloadDir = (overrides?.downloadDir ?? downloadDir).trim();
      const nextApiBaseUrl = (overrides?.apiBaseUrl ?? apiBaseUrl).trim();
      const nextProxyUrl = (overrides?.proxyUrl ?? proxyUrl).trim() || null;
      const nextCloseBehavior = overrides?.closeBehavior ?? closeBehavior;
      const nextHardwareAcceleration =
        overrides?.hardwareAcceleration ?? hardwareAcceleration;
      const nextAudioExclusive = overrides?.audioExclusive ?? audioExclusive;
      const nextSmtcMode = overrides?.smtcMode ?? smtcMode;
      const nextRealtimeWatchEnabled =
        overrides?.realtimeWatchEnabled ?? realtimeWatchEnabled;
      const nextWebdavUrl = (overrides?.webdavUrl ?? webdavUrl).trim();
      const nextNsfwEnabled = overrides?.nsfwEnabled ?? nsfwEnabled;
      const nextIslandFullscreenAvoidance =
        overrides?.islandFullscreenAvoidance ?? islandFullscreenAvoidance;
      const nextIslandEdgeSnap = overrides?.islandEdgeSnap ?? islandEdgeSnap;
      const nextIslandAlwaysOnTop =
        overrides?.islandAlwaysOnTop ?? islandAlwaysOnTop;
      const nextIslandScrollVolume =
        overrides?.islandScrollVolume ?? islandScrollVolume;
      const nextIslandToastEnabled =
        overrides?.islandToastEnabled ?? islandToastEnabled;
      const nextIslandToastDurationSec =
        overrides?.islandToastDurationSec ?? islandToastDurationSec;
      const nextIslandPrivacyMode =
        overrides?.islandPrivacyMode ?? islandPrivacyMode;
      // A pending/failed token edit belongs only to the address it was typed for.
      const nextAuthToken = nextApiBaseUrl.replace(/\/+$/, "") === settings.apiBaseUrl
        ? (overrides.authToken !== undefined ? overrides.authToken : authTokenInput.trim() || null)
        : null;

      try {
        const save = saveQueueRef.current.then(() => callCommand<AppSettingsDto>("update_app_settings", {
          downloadDir: nextDownloadDir,
          apiBaseUrl: nextApiBaseUrl,
          proxyUrl: nextProxyUrl,
          closeBehavior: nextCloseBehavior,
          hardwareAcceleration: nextHardwareAcceleration,
          ...(overrides?.audioExclusive !== undefined ? { audioExclusive: nextAudioExclusive } : {}),
          smtcMode: nextSmtcMode,
          realtimeWatchEnabled: nextRealtimeWatchEnabled,
          webdavUrl: nextWebdavUrl,
          nsfwEnabled: nextNsfwEnabled,
          islandFullscreenAvoidance: nextIslandFullscreenAvoidance,
          islandEdgeSnap: nextIslandEdgeSnap,
          islandAlwaysOnTop: nextIslandAlwaysOnTop,
          islandScrollVolume: nextIslandScrollVolume,
          islandToastEnabled: nextIslandToastEnabled,
          islandToastDurationSec: nextIslandToastDurationSec,
          islandPrivacyMode: nextIslandPrivacyMode,
          authToken: nextAuthToken,
        }));
        saveQueueRef.current = save.catch(() => {});
        const updated = await save;
        if (revision === saveRevision.current) {
          failedOverrides.current = {}; setSaveState("saved");
        }
        if (updated) {
          setSettings(updated);
          if (revision === saveRevision.current) setAudioExclusive(updated.audioExclusive ?? false);
        }
        if (nextAuthToken && nextAuthToken !== "__CLEAR__") {
          setAuthTokenInput(current => current.trim() === nextAuthToken ? "" : current);
        }
      } catch (err) {
        if (revision === saveRevision.current) {
          failedOverrides.current = { ...overrides };
          setSaveState("error"); setSaveError(normalizeAppError(err).message);
        }
        onError(normalizeAppError(err));
        if (overrides?.audioExclusive !== undefined && revision === saveRevision.current) {
          void callCommand<AppSettingsDto>("get_app_settings").then(s => {
            if (revision === saveRevision.current) setAudioExclusive(s.audioExclusive ?? false);
          }).catch(() => {});
        }
      }
    },
    [
      downloadDir,
      apiBaseUrl,
      proxyUrl,
      closeBehavior,
      hardwareAcceleration,
      audioExclusive,
      smtcMode,
      realtimeWatchEnabled,
      webdavUrl,
      nsfwEnabled,
      islandFullscreenAvoidance,
      islandEdgeSnap,
      islandAlwaysOnTop,
      islandScrollVolume,
      islandToastEnabled,
      islandToastDurationSec,
      islandPrivacyMode,
      authTokenInput,
      onError,
      settings,
    ]
  );

  const persistSettingsRef = useRef(persistSettings);
  persistSettingsRef.current = persistSettings;

  useEffect(() => () => {
    if (textAutoSaveTimerRef.current) {
      clearTimeout(textAutoSaveTimerRef.current);
      // Flush the latest field values on navigation; never run an old render's closure.
      void persistSettingsRef.current();
    }
  }, []);

  const scheduleTextAutoSave = useCallback(
    (
      overrides: Partial<{
        downloadDir: string;
        apiBaseUrl: string;
        proxyUrl: string;
        webdavUrl: string;
        authToken: string | null;
      }>
    ) => {
      if (textAutoSaveTimerRef.current) {
        clearTimeout(textAutoSaveTimerRef.current);
      }
      ++saveRevision.current; setSaveState("dirty");
      pendingTextRef.current = { ...pendingTextRef.current, ...overrides };
      textAutoSaveTimerRef.current = setTimeout(() => {
        void persistSettingsRef.current();
      }, 450);
    },
    []
  );

  const handleSyncWatchedRootsNow = async () => {
    try {
      const reports = await callCommand<ScanReportDto[]>("sync_watched_roots_now");
      const added = reports.reduce((acc, r) => acc + r.worksAdded, 0);
      await loadAll();
      showNotice(
        reports.length === 0
          ? "所有监听目录指纹未变化，无需重扫"
          : `已完成变化目录增量同步（新增作品 ${added} 部）`
      );
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  const handleClearAuthToken = () => persistSettings({ authToken: "__CLEAR__" });

  const handlePickDownloadDir = async () => {
    try {
      const picked = await open({
        directory: true,
        multiple: false,
        title: "选择离线下载保存根目录",
      });
      if (typeof picked === "string" && picked.trim()) {
        setDownloadDir(picked);
        void persistSettings({ downloadDir: picked });
      }
    } catch {
      // ignore cancel
    }
  };

  const handleRelocateRoot = async (rootId: string) => {
    if (!relocatePath.trim()) return;
    try {
      await callCommand<LibraryRootDto>("relocate_library_root", {
        rootId,
        newPath: relocatePath.trim(),
      });
      setRelocatingRootId(null);
      setRelocatePath("");
      await loadAll();
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  const handleRescanRoot = async (root: LibraryRootDto) => {
    try {
      await callCommand<ScanReportDto>("scan_and_import", {
        rootPath: root.absolutePath,
        rootMode: root.rootMode,
        selectedCandidates: null,
      });
      await loadAll();
      showNotice(`已完成根目录增量复查: ${root.displayName}`);
    } catch (err) {
      onError(normalizeAppError(err));
    }
  };

  return (
    <div className="settings-page-container">
      <div className="settings-workspace">
        <SettingsNavigation section={section} search={search} setSearch={setSearch} navigate={navigate} panels={panelsRef}
          onResult={entry => { navigate(entry.category); setLocated(entry); }} />
        <div className="settings-content" ref={contentRef} role="region" aria-label="设置内容" tabIndex={0}
          onClickCapture={startSwitchMotion} onTransitionEnd={finishSwitchMotion}>
          {waitingForSettings ? <div role="status">正在读取通用设置…</div> : <div className="settings-section-title">
            <h2>{current.title}</h2>
            {(current.note || saveState !== "idle") && <span className="settings-save-indicator" role="status" data-save={saveState}>
              {saveState === "dirty" ? "等待保存…" : saveState === "saving" ? "正在保存…" : saveState === "error" ? "保存失败" :
                <><CheckCheck size={16} aria-hidden="true" />{saveState === "saved" ? "已保存" : current.note}</>}
            </span>}
          </div>}
          {savedNotice && <Toast key={savedNotice.id} message={savedNotice.message} onClose={() => setSavedNotice(null)} />}
          {saveState === "error" && <ErrorNotice message={saveError}><button type="button" className="btn btn-secondary btn-sm" onClick={() => void persistSettings()}>重试保存</button></ErrorNotice>}
      <div className="settings-panels" ref={panelsRef} hidden={waitingForSettings}>
      {loadError && <ErrorNotice message={loadError}><button type="button" className="btn btn-secondary" onClick={() => void loadAll()}>重新读取通用设置</button></ErrorNotice>}

      {/* Load on first visit, then retain drafts and disclosure state across categories. */}
      <div hidden={!recognitionVisible}>{(recognitionVisible || recognitionVisited) && <RecognitionSettings page={section === "translation" ? "translation" : "recognition"} onOpenGlossary={() => navigate("recognition", "subtitle-glossary")} />}</div>

      <div className="settings-stack" data-settings-group="daily" hidden={!visible("daily")}>
        <DailySettings active={visible("daily")} />
      </div>
      <div className="settings-stack" data-settings-group="file-preferences" hidden={!visible("file-preferences")}>
        <FilePreferencesSettings />
        <SubtitleFetchSettings active={visible("file-preferences")} versionId={currentVersionId ?? null} />
      </div>

      {settings && <section className="settings-card settings-group-card" data-settings-group="asmr-one-account"
        hidden={!visible("asmr-one-account")} aria-label="asmr.one 账号">
        <AsmrOneAccountSettings key={settings.apiBaseUrl} settings={settings} onChange={setSettings}
          chooseMirror={() => navigate("network", "setting-api-base")} />
      </section>}

      {/* 模块化设置表单 — 功能相近聚合为同一分组卡片，功能相异拆分为独立分组卡片 */}
      <form
        id="app-settings-form"
        onSubmit={(e) => {
          e.preventDefault();
          void persistSettings();
        }}
        className="settings-modular-stack"
        hidden={!settings || !usesGeneralSettings}
      >
        <div className="settings-stack" data-settings-group="appearance" hidden={!visible("appearance")}>
          <ThemeSettings />
          <PreferenceGroup title="字体与缩放">
            <TypographySettings />
            <InterfaceScaleSettings />
          </PreferenceGroup>
          <PreferenceGroup title="窗口行为">
            <div className="settings-row">
              <SettingLabel htmlFor="setting-close" title="点击关闭按钮时" hint="选择是否在后台继续播放。" keywords="关闭窗口 托盘 退出" />
              <Select
                id="setting-close"
                className="settings-control-wide"
                value={closeBehavior}
                onValueChange={(value) => {
                  const nextVal = value as "minimize_to_tray" | "quit";
                  setCloseBehavior(nextVal);
                  void persistSettings({ closeBehavior: nextVal });
                }}
                options={[
                  { value: "minimize_to_tray", label: "隐藏到系统托盘" },
                  { value: "quit", label: "保存播放状态并退出" },
                ]}
              />
            </div>
          </PreferenceGroup>
        </div>

        <section className="settings-card settings-group-card" data-settings-group="privacy" hidden={!visible("privacy")} aria-label="内容与隐私">
          <div className="settings-group-header">
            <div className="settings-group-title-wrap">
              <span className="settings-group-icon"><ShieldAlert size={16} aria-hidden="true" /></span>
              <div className="setting-label-help"><h3>内容显示</h3><HelpHint label="内容与隐私" text="管理成人向内容显示、系统媒体信息与灵动岛封面和标题隐私" /></div>
            </div>
          </div>
          <div className="settings-group-body">
            <div className="settings-row">
              <SettingLabel title="成人向内容" hint="开启后，在线浏览和搜索结果会显示成人向作品。" htmlFor="switch-nsfwEnabled" />
              <div>
                <button id="switch-nsfwEnabled" type="button" className="settings-switch" role="switch" aria-checked={nsfwEnabled}
                  onClick={() => {
                    const nextVal = !nsfwEnabled;
                    setNsfwEnabled(nextVal);
                    void persistSettings({ nsfwEnabled: nextVal });
                  }}><span /></button>
              </div>
            </div>
          </div>
        </section>
        <div data-settings-group="privacy" hidden={!visible("privacy")}>
          <PreferenceGroup title="系统媒体信息">
            <SettingChoices<typeof smtcMode> id="smtc-mode" title="Windows 媒体浮层" keywords="SMTC 多媒体键 隐私脱敏"
              hint="隐私模式会隐藏作品信息，关闭后系统媒体键将不可用。"
              options={[["full", "完整展示"], ["privacy", "隐私模式"], ["disabled", "关闭"]]}
              value={smtcMode} onChange={mode => {
                setSmtcMode(mode);
                void callCommand("set_smtc_mode", { mode }).catch(() => {});
                void persistSettings({ smtcMode: mode });
              }} />
            <div className="settings-row">
              <SettingLabel title="灵动岛隐藏封面与标题" hint="不影响主窗口的作品信息。" htmlFor="island-privacy-toggle" />
              <div>
                <button id="island-privacy-toggle" type="button" className="settings-switch" role="switch" aria-checked={islandPrivacyMode}
                  onClick={() => {
                    const nextVal = !islandPrivacyMode;
                    setIslandPrivacyMode(nextVal);
                    void callCommand("island_set_privacy_mode", { enabled: nextVal }).catch(() => {});
                    void persistSettings({ islandPrivacyMode: nextVal });
                  }}><span /></button>
              </div>
            </div>
          </PreferenceGroup>
        </div>
        {/* 桌面组件 */}
        <section
          className="settings-card settings-group-card"
          data-settings-group="desktop-island" hidden={!visible("desktop-island")}
          aria-label="桌面灵动岛偏好设置"
        >
          <div className="settings-group-header">
            <div className="settings-group-title-wrap">
              <span className="settings-group-icon">
                <AppWindow size={16} />
              </span>
              <div className="setting-label-help"><h3>桌面灵动岛</h3><HelpHint label={"桌面灵动岛偏好设置"} text={<>
                  调整显示屏幕、大小与播放交互
                </>} /></div>
            </div>
          </div>

          <div className="settings-group-body">

            <IslandDisplaySettings />
            <div className="settings-row">
              <SettingLabel title="全屏时自动隐藏" hint="看视频和玩游戏时避让全屏窗口。" htmlFor="switch-islandFullscreenAvoidance" />
              <div>
                <button id="switch-islandFullscreenAvoidance" type="button" className="settings-switch" role="switch" aria-checked={islandFullscreenAvoidance}
                  onClick={() => {
                    const nextVal = !islandFullscreenAvoidance;
                    setIslandFullscreenAvoidance(nextVal);
                    void persistSettings({ islandFullscreenAvoidance: nextVal });
                  }}><span /></button>
              </div>
            </div>

            <SettingsDisclosure title="位置、音量与通知" description="吸附、置顶、滚轮和提示">
            <div className="settings-row">
              <SettingLabel title="贴近屏幕顶部时吸附" hint="拖到距屏幕顶部 30 像素以内时自动吸附。" htmlFor="switch-islandEdgeSnap" />
              <div>
                <button id="switch-islandEdgeSnap" type="button" className="settings-switch" role="switch" aria-checked={islandEdgeSnap}
                  onClick={() => {
                    const nextVal = !islandEdgeSnap;
                    setIslandEdgeSnap(nextVal);
                    void persistSettings({ islandEdgeSnap: nextVal });
                  }}><span /></button>
              </div>
            </div>

            {/* 3. 灵动岛默认置顶开关 */}
            <div className="settings-row">
              <SettingLabel title="窗口置顶" hint="让灵动岛显示在其他窗口上方。" htmlFor="switch-islandAlwaysOnTop" />
              <div>
                <button id="switch-islandAlwaysOnTop" type="button" className="settings-switch" role="switch" aria-checked={islandAlwaysOnTop}
                  onClick={() => {
                    const nextVal = !islandAlwaysOnTop;
                    setIslandAlwaysOnTop(nextVal);
                    void callCommand("island_set_always_on_top", { alwaysOnTop: nextVal }).catch(() => {});
                    void persistSettings({ islandAlwaysOnTop: nextVal });
                  }}><span /></button>
              </div>
            </div>

            {/* 4. 紧凑态滚轮调音开关 */}
            <div className="settings-row">
              <SettingLabel title="滚轮调节音量" hint="在灵动岛上滚动鼠标滚轮即可调节音量。" htmlFor="switch-islandScrollVolume" />
              <div>
                <button id="switch-islandScrollVolume" type="button" className="settings-switch" role="switch" aria-checked={islandScrollVolume}
                  onClick={() => {
                    const nextVal = !islandScrollVolume;
                    setIslandScrollVolume(nextVal);
                    void persistSettings({ islandScrollVolume: nextVal });
                  }}><span /></button>
              </div>
            </div>

            <IslandToastSettings enabled={islandToastEnabled} duration={islandToastDurationSec}
              onToggle={enabled => { setIslandToastEnabled(enabled); void persistSettings({ islandToastEnabled: enabled }); }}
              onDurationCommit={seconds => { setIslandToastDurationSec(seconds); void persistSettings({ islandToastDurationSec: seconds }); }} />
            </SettingsDisclosure>
            <button type="button" className="btn btn-ghost settings-related-link" onClick={() => navigate("privacy", "island-privacy-toggle")}>设置封面与标题隐私</button>

          </div>
        </section>

          <div data-settings-group="desktop-lyrics" hidden={!visible("desktop-lyrics")}><DesktopLyricsSettings /></div>
        <div data-settings-group="external-lyrics" hidden={!visible("external-lyrics")}><ExternalLyricsSettings /></div>
        <section
          className="settings-card settings-group-card"
          data-settings-group="audio-engine" hidden={!visible("audio-engine")}
          aria-label="音频输出"
        >
          <div className="settings-group-header">
            <div className="settings-group-title-wrap">
              <span className="settings-group-icon">
                <Cpu size={16} />
              </span>
              <div className="setting-label-help"><h3>音频输出</h3><HelpHint label={"音频输出"} text={<>
                  查看播放引擎状态，配置独占输出与媒体解码选项
                </>} /></div>
            </div>
          </div>
          <div className="settings-group-body">

            <div className="settings-row">
              <SettingLabel title="WASAPI 独占输出" hint="开启后，其他应用可能暂时无法使用该设备。" htmlFor="switch-audioExclusive" />
              <div>
                <button id="switch-audioExclusive" type="button" className="settings-switch" role="switch" aria-checked={audioExclusive}
                  onClick={() => {
                    const nextVal = !audioExclusive;
                    setAudioExclusive(nextVal);
                    void persistSettings({ audioExclusive: nextVal });
                  }}><span /></button>
              </div>
            </div>

            <div className="settings-row">
              <SettingLabel title="硬件加速" hint="下次启动播放引擎时生效。" htmlFor="switch-hardwareAcceleration" />
              <div>
                <button id="switch-hardwareAcceleration" type="button" className="settings-switch" role="switch" aria-checked={hardwareAcceleration}
                  onClick={() => {
                    const nextVal = !hardwareAcceleration;
                    setHardwareAcceleration(nextVal);
                    void persistSettings({ hardwareAcceleration: nextVal });
                  }}><span /></button>
              </div>
            </div>

            <SettingsDisclosure id="engine-maintenance" title="播放引擎" description="libmpv · 定期重启需单独保存" summary={settings?.mpvAvailable ? "引擎就绪" : "引擎不可用"}>
              <div className="settings-row">
                <span className="setting-label-help"><label>libmpv 进程内引擎状态 (mpv-2.dll)</label><HelpHint label={"libmpv 进程内引擎状态 (mpv-2.dll)"} text={<>
                    通过主进程内 FFI 原生调用 libmpv C-API 驱动无损解码、200% 音量上限与 8 级 lavfi 音效链路（无独立子进程）
                  </>} /></span>
                <div>
                  {settings?.mpvAvailable ? (
                    <span className="badge badge-downloaded">
                      <CheckCircle2 size={12} />
                      <span>引擎就绪 ({settings.mpvPath})</span>
                    </span>
                  ) : (
                    <span className="badge badge-warn">
                      <AlertTriangle size={12} />
                      <span>未检测到 libmpv 动态库 (mpv-2.dll)</span>
                    </span>
                  )}
                </div>
              </div>
              <h4>定期重启引擎</h4><EngineMaintenanceSettings />
            </SettingsDisclosure>
          </div>
        </section>

          <section
          className="settings-card settings-group-card"
          data-settings-group="network-online" hidden={!visible("network-online")}
          aria-label="网络与账号"
        >
          <div className="settings-group-header">
            <div className="settings-group-title-wrap">
              <span className="settings-group-icon">
                <Globe size={16} />
              </span>
              <div className="setting-label-help"><h3>网络连接</h3><HelpHint label={"网络与账号"} text={<>
                  独立配置 asmr.one 镜像节点、HTTP/SOCKS5 网络代理、站点访问凭据及局域网 WebDAV/NAS 流式地址
                </>} /></div>
            </div>
          </div>

          <div className="settings-group-body">
            <div className="settings-row">
              <span className="setting-label-help"><label htmlFor="setting-api-base">asmr.one API 基址</label><HelpHint label={"asmr.one API 基址"} text={<>
                  用于在线浏览、元数据同步和查询 ASMR.one 字幕，支持一键切换官方镜像
                </>} /></span>
              <div className="input-with-btn">
                <input
                  id="setting-api-base"
                  type="text"
                  className="input-text"
                  value={apiBaseUrl}
                  onChange={(e) => {
                    const nextVal = e.target.value;
                    setApiBaseUrl(nextVal);
                    setAuthTokenInput("");
                    scheduleTextAutoSave({ apiBaseUrl: nextVal, authToken: null });
                  }}
                  onBlur={() => void persistSettings({ apiBaseUrl })}
                />
                <Select
                  size="compact"
                  aria-label="镜像预设"
                  value=""
                  onValueChange={(value) => {
                    if (value) {
                      const nextVal = value;
                      setApiBaseUrl(nextVal);
                      setAuthTokenInput("");
                      void persistSettings({ apiBaseUrl: nextVal, authToken: null });
                    }
                  }}
                  options={[
                    { value: "", label: "镜像预设..." },
                    ...asmrOneMirrors.map(host => ({ value: `https://${host}`, label: host })),
                  ]}
                />
              </div>
            </div>

            <div className="settings-row">
              <span className="setting-label-help"><label htmlFor="setting-proxy">
                  网络代理
                </label><HelpHint label={"HTTP / SOCKS5 代理 (同时作用于 API 与 mpv)"} text={<>
                  留空则直接连接；配置后将同步作用于在线接口请求、离线下载与 mpv 流式播放
                </>} /></span>
              <input
                id="setting-proxy"
                type="text"
                className="input-text settings-control-wide"
                placeholder="留空直连，或填写如 http://127.0.0.1:7890"
                value={proxyUrl}
                onChange={(e) => {
                  const nextVal = e.target.value;
                  setProxyUrl(nextVal);
                  scheduleTextAutoSave({ proxyUrl: nextVal });
                }}
                onBlur={() => void persistSettings({ proxyUrl })}
              />
            </div>

            <SettingsDisclosure title="访问凭据与远程目录" description="站点令牌、WebDAV 与 NAS 地址">
            <div className="settings-row">
              <span className="setting-label-help"><label htmlFor="setting-token">
                  站点访问令牌
                </label><HelpHint label={"站点 Bearer 凭据 (存于 Windows 系统凭据管理器)"} text={<>
                  令牌保存在 Windows 凭据管理器中。官方镜像共用新保存的令牌，自定义地址单独保存。
                </>} /></span>
              <div className="input-with-btn">
                <input
                  id="setting-token"
                  type="password"
                  disabled={apiBaseUrl.trim().replace(/\/+$/, "") !== settings?.apiBaseUrl}
                  className="input-text"
                  placeholder={
                    settings?.hasAuthToken
                      ? "已保存系统凭据（输入新值可覆盖）"
                      : "输入 asmr.one 账号的 Bearer Token"
                  }
                  value={authTokenInput}
                  onChange={(e) => {
                    const nextVal = e.target.value;
                    setAuthTokenInput(nextVal);
                    if (nextVal.trim()) {
                      scheduleTextAutoSave({ authToken: nextVal.trim() });
                    }
                  }}
                  onBlur={() => {
                    if (authTokenInput.trim()) {
                      void persistSettings({ authToken: authTokenInput.trim() });
                    }
                  }}
                />
                {settings?.hasAuthToken && (
                  <button
                    type="button"
                    className="btn btn-ghost btn-sm"
                    onClick={() => void handleClearAuthToken()}
                    disabled={apiBaseUrl.trim().replace(/\/+$/, "") !== settings?.apiBaseUrl}
                  >
                    清除已存凭据
                  </button>
                )}
              </div>
            </div>

            <div className="settings-row">
              <span className="setting-label-help"><label htmlFor="setting-webdav">
                  WebDAV / NAS 地址
                </label><HelpHint label={"局域网 WebDAV / NAS 挂载流式地址"} text={<>
                  可选挂载家庭 NAS 或 WebDAV 共享目录，支持跨局域网直接流式收听大容量无损作品
                </>} /></span>
              <input
                id="setting-webdav"
                type="text"
                className="input-text settings-control-wide"
                placeholder="可选：如 http://192.168.1.10:5005/asmr 或 \\NAS\ASMR"
                value={webdavUrl}
                onChange={(e) => {
                  const nextVal = e.target.value;
                  setWebdavUrl(nextVal);
                  scheduleTextAutoSave({ webdavUrl: nextVal });
                }}
                onBlur={() => void persistSettings({ webdavUrl })}
              />
            </div>
            </SettingsDisclosure>
          </div>
        </section>

        <div data-settings-group="download-directory" hidden={!visible("download-directory")}>
          <PreferenceGroup title="保存位置">
            <div className="settings-row">
              <span className="setting-label-help"><label htmlFor="setting-dl-dir">离线下载根目录</label><HelpHint label={"离线下载根目录"} text={<>
                  在线作品下载完成后的本地存放根目录（下载中自动隔离为 .part 临时文件）
                </>} /></span>
              <div className="input-with-btn">
                <input
                  id="setting-dl-dir"
                  type="text"
                  className="input-text"
                  value={downloadDir}
                  onChange={(e) => {
                    const nextVal = e.target.value;
                    setDownloadDir(nextVal);
                    scheduleTextAutoSave({ downloadDir: nextVal });
                  }}
                  onBlur={() => void persistSettings({ downloadDir })}
                />
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  onClick={() => void handlePickDownloadDir()}
                >
                  <FolderOpen size={14} />
                  <span>浏览...</span>
                </button>
              </div>
            </div>
          </PreferenceGroup>
        </div>
        <section className="settings-card settings-group-card" data-settings-group="storage-library"
          hidden={!visible("storage-library")} aria-label="音频库目录与同步">
          <div className="settings-group-header"><h3>目录同步</h3><small>{roots.length} 个目录</small></div>
          <div className="settings-group-body">
            <div className="settings-row">
              <SettingLabel title="自动同步音频库" hint="监听已导入目录的变化，只扫描有变动的文件。" htmlFor="switch-realtimeWatchEnabled" />
              <div className="track-actions">
                <button id="switch-realtimeWatchEnabled" type="button" className="settings-switch" role="switch" aria-checked={realtimeWatchEnabled}
                  onClick={() => {
                    const nextVal = !realtimeWatchEnabled;
                    setRealtimeWatchEnabled(nextVal);
                    void persistSettings({ realtimeWatchEnabled: nextVal });
                  }}><span /></button>
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  onClick={() => void handleSyncWatchedRootsNow()}
                >
                  <RefreshCw size={13} />
                  <span>立即同步</span>
                </button>
              </div>
            </div>

            <SettingsDisclosure title="音频库目录" description="查看已导入目录、增量扫描与路径重定位" summary={`${roots.length} 个目录`}>
              <div className="settings-table-scroll" role="region" aria-label="音频库目录列表" tabIndex={0}>
              {roots.length === 0 ? (
                <div className="empty-box">尚未导入任何本地根目录</div>
              ) : (
                <table className="preview-table">
                  <thead>
                    <tr>
                      <th>名称</th>
                      <th>模式</th>
                      <th>当前路径</th>
                      <th>状态</th>
                      <th>作品数</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {roots.map((r) => (
                      <React.Fragment key={r.id}>
                        <tr>
                          <td>{r.displayName}</td>
                          <td>
                            {r.rootMode === "single_work"
                              ? "单作品目录"
                              : "作品库根目录"}
                          </td>
                          <td>
                            <code className="code-inline">{r.absolutePath}</code>
                          </td>
                          <td>
                            <span
                              className={`badge ${
                                r.availability === "available"
                                  ? "badge-local"
                                  : "badge-warn"
                              }`}
                            >
                              {r.availability === "available"
                                ? "在线可用"
                                : "磁盘离线"}
                            </span>
                          </td>
                          <td>{r.workCount}</td>
                          <td>
                            <div className="track-actions">
                              <button
                                type="button"
                                className="btn btn-secondary btn-sm"
                                onClick={() => void handleRescanRoot(r)}
                              >
                                <RefreshCw size={13} />
                                <span>增量扫描</span>
                              </button>
                              <button
                                type="button"
                                className="btn btn-ghost btn-sm"
                                onClick={() => {
                                  setRelocatingRootId(r.id);
                                  setRelocatePath(r.absolutePath);
                                }}
                              >
                                重新定位路径
                              </button>
                              <RemoveLibraryRootButton root={r} onError={onError} onRemoved={removed => {
                                setRoots(current => current.filter(root => root.id !== removed.id));
                                if (relocatingRootId === removed.id) { setRelocatingRootId(null); setRelocatePath(""); }
                                showNotice(`已移除目录引用：${removed.displayName}`);
                              }} />
                            </div>
                          </td>
                        </tr>
                        {relocatingRootId === r.id && (
                          <tr>
                            <td colSpan={6}>
                              <div className="input-with-btn">
                                <input
                                  type="text"
                                  className="input-text"
                                  placeholder="输入移动硬盘的新盘符或新目录绝对路径..."
                                  value={relocatePath}
                                  onChange={(e) =>
                                    setRelocatePath(e.target.value)
                                  }
                                />
                                <button
                                  type="button"
                                  className="btn btn-secondary btn-sm"
                                  onClick={() => void handleRelocateRoot(r.id)}
                                >
                                  确认重定位并复查文件
                                </button>
                                <button
                                  type="button"
                                  className="btn btn-ghost btn-sm"
                                  onClick={() => setRelocatingRootId(null)}
                                >
                                  取消
                                </button>
                              </div>
                            </td>
                          </tr>
                        )}
                      </React.Fragment>
                    ))}
                  </tbody>
                </table>
              )}
              </div>
            </SettingsDisclosure>
          </div>
        </section>
      </form>
      <div data-settings-group="download-policy" hidden={!visible("download-policy")}>
        {(downloadPolicyVisited || section === "downloads") && <DownloadPolicyPanel />}
      </div>

      <div className="settings-stack" hidden={section !== "storage"}><StorageSettings /></div>
      <div data-settings-group="updates" hidden={!visible("updates")}><UpdateSettings onError={onError} /></div>
      <div data-settings-group="device-sync" hidden={!visible("device-sync")}><DeviceSyncSettings active={visible("device-sync")} onSynced={notifyTimelineMarksChanged} /></div>
      <div data-settings-group="backup-sync" hidden={!visible("backup-sync")}><BackupSettings onRestored={reloadRestoredData} /></div>
      <div data-settings-group="cache-diagnostics" hidden={!visible("cache-diagnostics")}><DiagnosticSettings /></div>

      <section
        className="settings-card settings-group-card"
        data-settings-group="cache-diagnostics" hidden={!visible("cache-diagnostics")}
        aria-label="脱敏诊断日志"
      >
        <div className="settings-group-header">
          <div className="settings-group-title-wrap">
            <span className="settings-group-icon">
              <Terminal size={16} />
            </span>
            <div className="setting-label-help"><h3>脱敏诊断日志</h3><HelpHint label={"脱敏诊断日志"} text={<>
                查看已自动脱敏令牌的宿主运行日志
              </>} /></div>
          </div>
          <div className="track-actions">
            <button
              type="button"
              className="btn btn-ghost btn-sm"
              onClick={() => void loadAll()}
            >
              <RefreshCw size={14} />
              <span>刷新日志</span>
            </button>
          </div>
        </div>
        <div className="settings-group-body"><SettingsDisclosure id="recent-logs" title="最近运行日志" description="查看已脱敏的日志内容" summary={`${logs.length} 条记录`}>
        <div className="log-box">
          <div className="log-header">
            <Terminal size={14} />
            <span>最近运行日志（已自动脱敏令牌与敏感参数）</span>
          </div>
          <pre className="log-pre">
            {logs.length === 0 ? "暂无日志记录" : logs.join("\n")}
          </pre>
        </div>
        </SettingsDisclosure></div>
      </section>

      <div data-settings-group="shortcuts" hidden={!visible("shortcuts")}><ShortcutSettings smtcMode={settings?.smtcMode} /></div>
      {related[section] && <PreferenceGroup title="相关设置">
        {related[section].map(({ label, hint, page, field }) => <button key={label} type="button" className="settings-jump"
          onClick={() => navigate(page, field)}>
          <span className="preference-label">{label}<small className="settings-field-hint">{hint}</small></span>
          <ChevronRight size={18} aria-hidden="true" />
        </button>)}
      </PreferenceGroup>}
        </div>
        </div>
      </div>
    </div>
  );
};

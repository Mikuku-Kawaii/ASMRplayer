import { SettingsSaveNote } from "./SettingsSaveNote";
import { ErrorNotice } from "../../components/ErrorNotice";
import { ContentDialog } from "../../components/ContentDialog";
import { useCallback, useEffect, useRef, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import { RefreshCw } from "lucide-react";
import { SettingChoices } from "./PreferenceGroup";
import { HelpHint, SettingLabel } from "../../components/HelpHint";
import { Select } from "../../components/Select";
import { callCommand, formatBytes, normalizeAppError } from "../../lib/api";
import type { AutoRecognitionMode, AvailableModelDto, ModelJobDto, RecognitionSettingsDto, RecognitionSnapshotDto } from "../../lib/recognition";
import { defaultSubtitlePreferences, defaultTranslationOptions } from "../../lib/recognition";
import { TranslationParameters, parameterErrors, usesTemperature } from "./TranslationParameters";
import { SettingsDisclosure } from "./SettingsDisclosure";
import { SubtitlePreferencesSettings } from "./SubtitlePreferencesSettings";

const active = (job: ModelJobDto) => job.state === "running" || job.state === "cancelling";
// V4.1 Flash is a display name; the official request ID remains deepseek-flash.
const deepseekPresets = [
  { value: "deepseek-flash", label: "DeepSeek V4.1 Flash（deepseek-flash）" },
  { value: "deepseek-v4-pro", label: "DeepSeek V4 Pro（deepseek-v4-pro）" },
];
const cloudProviders = [
  { id: "deepseek", name: "DeepSeek", host: "api.deepseek.com", model: "deepseekModel", saved: "hasDeepseekKey" },
  { id: "gemini", name: "Gemini", host: "generativelanguage.googleapis.com", model: "geminiModel", saved: "hasGeminiKey" },
  { id: "openai", name: "OpenAI", host: "api.openai.com", model: "openaiModel", saved: "hasOpenaiKey" },
] as const;
type CloudProvider = typeof cloudProviders[number]["id"];
function providerPanelsFor(provider: RecognitionSettingsDto["translationProvider"]) {
  return { ollama: provider === "ollama", deepseek: provider === "deepseek", gemini: provider === "gemini", openai: provider === "openai" };
}
function cloudOptions(provider: CloudProvider, models: AvailableModelDto[], selected: string) {
  const options = provider === "deepseek" ? [...deepseekPresets] : [];
  const seen = new Set(options.map(option => option.value));
  const keepSaved = provider === "deepseek" || !models.length;
  for (const name of [...models.map(model => model.name), keepSaved ? selected : ""]) {
    if (name && !seen.has(name)) { options.push({ value: name, label: name }); seen.add(name); }
  }
  return options;
}
const modelCacheKey = (base: string) => `asmr-player:ollama-models:${base.trim().replace(/\/+$/, "")}`;
function cachedModels(base: string): AvailableModelDto[] | null {
  try {
    const value: unknown = JSON.parse(localStorage.getItem(modelCacheKey(base)) ?? "null");
    return Array.isArray(value) && value.every(model => typeof model?.name === "string" && (model.size === null || typeof model.size === "number")) ? value : null;
  } catch { return null; }
}
function ModelProgress({ job, name, cancel, disabled, cancelLabel = "取消下载" }: { job: ModelJobDto; name: string; cancel: () => void; disabled: boolean; cancelLabel?: string }) {
  if (!job.state) return null;
  return <div className="recognition-progress">
    <ErrorNotice message={job.error} />
    {!job.error && <p role="status">{job.label}</p>}
    {active(job) && <>
      <progress aria-label={`${name}下载进度`} max={job.total ?? 1} value={job.total ? Math.min(job.completed, job.total) : undefined} />
      <div className="recognition-progress-detail"><span>{formatBytes(job.completed)}{job.total ? ` / ${formatBytes(job.total)}` : ""}</span>
        <button type="button" className="btn btn-ghost btn-sm" disabled={disabled || job.state === "cancelling"} onClick={cancel}>{job.state === "cancelling" ? "正在取消…" : cancelLabel}</button></div>
    </>}
  </div>;
}

export function RecognitionSettings({ page = "all", onOpenGlossary }: { page?: "all" | "recognition" | "translation"; onOpenGlossary?: () => void }) {
  const [snapshot, setSnapshot] = useState<RecognitionSnapshotDto | null>(null);
  const [draft, setDraft] = useState<RecognitionSettingsDto | null>(null);
  const [keys, setKeys] = useState({ deepseek: "", gemini: "", openai: "" });
  const [expandedProviders, setExpandedProviders] = useState<ReturnType<typeof providerPanelsFor> | null>(null);
  const [ollamaModels, setOllamaModels] = useState<AvailableModelDto[] | null>(null);
  const [cloudModels, setCloudModels] = useState<Record<CloudProvider, AvailableModelDto[]>>({ deepseek: [], gemini: [], openai: [] });
  const [checking, setChecking] = useState<CloudProvider | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [pendingDelete, setPendingDelete] = useState<{engine: string; name: string; path: string; base?: string} | null>(null);
  const [pendingSave, setPendingSave] = useState<CloudProvider | "settings" | null>(null);
  const mounted = useRef(false), locked = useRef(false), request = useRef(0);
  const lastImportedModel = useRef<string | null>(null);
  const observedTranslationJob = useRef(false);
  const rememberModels = useCallback((base: string, models: AvailableModelDto[]) => {
    try { localStorage.setItem(modelCacheKey(base), JSON.stringify(models)); } catch { /* Current session can still show the result. */ }
    setOllamaModels(models);
  }, []);
  const ollamaBase = draft?.ollamaUrl;
  useEffect(() => {
    setOllamaModels(ollamaBase ? cachedModels(ollamaBase) : null);
  }, [ollamaBase]);
  const invalidate = useCallback(() => { ++request.current; }, []);
  const refresh = useCallback(async () => {
    const id = ++request.current;
    const next = await callCommand<RecognitionSnapshotDto>("get_recognition_snapshot");
    if (mounted.current && id === request.current) { setSnapshot(next); setDraft(previous => previous ?? next.settings); }
  }, []);
  useEffect(() => {
    mounted.current = true;
    void refresh().catch(e => { if (mounted.current) setError(normalizeAppError(e).message); });
    return () => { mounted.current = false; invalidate(); };
  }, [refresh, invalidate]);
  const installing = !!snapshot?.ollamaInstallJob && active(snapshot.ollamaInstallJob);
  const downloading = !!snapshot && (active(snapshot.recognitionJob) || active(snapshot.translationJob) || installing);
  useEffect(() => {
    if (!downloading || busy) return;
    let pending = false;
    const timer = window.setInterval(() => {
      if (pending || locked.current) return;
      pending = true;
      void refresh().catch(e => { if (mounted.current) setError(normalizeAppError(e).message); }).finally(() => { pending = false; });
    }, 1000);
    return () => window.clearInterval(timer);
  }, [downloading, busy, refresh]);

  useEffect(() => {
    if (snapshot && active(snapshot.translationJob)) {
      observedTranslationJob.current = true;
      lastImportedModel.current = null;
      return;
    }
    const model = snapshot?.translationJob.installedModel;
    if (snapshot?.translationJob.state !== "completed" || !model || lastImportedModel.current === model) return;
    lastImportedModel.current = model;
    const cached = cachedModels(snapshot.settings.ollamaUrl);
    const models = cached ?? [];
    // A new completed task updates the cache; reopening must not undo a manual refresh.
    if (cached === null || observedTranslationJob.current) {
      rememberModels(snapshot.settings.ollamaUrl, models.some(item => item.name === model) ? models : [...models, { name: model, size: null }]);
    }
    observedTranslationJob.current = false;
    if (snapshot.settings.ollamaModel === model) {
      setDraft(previous => previous ? { ...previous, ollamaModel: model } : previous);
      setNotice("模型已就绪，并已选为本地翻译模型。");
    } else {
      setNotice("模型已就绪，可从已安装的本地模型中选择使用。");
    }
    window.dispatchEvent(new Event("subtitle-models-changed"));
  }, [snapshot, rememberModels]);

  async function run(action: () => Promise<void>) {
    if (locked.current) return;
    locked.current = true; ++request.current; setBusy(true); setError(""); setNotice("");
    try { await action(); await refresh(); window.dispatchEvent(new Event("subtitle-models-changed")); }
    catch (e) { if (mounted.current) setError(normalizeAppError(e).message); }
    finally { locked.current = false; if (mounted.current) setBusy(false); }
  }
  async function saveSettings() {
    if (!draft) return;
    const saved = await callCommand<RecognitionSettingsDto>("save_recognition_settings", { settings: draft });
    if (mounted.current) setDraft(saved);
  }
  async function saveLocalModelSelection() {
    if (!snapshot || !draft) return;
    // Download/import selects a local model, but must not silently save API or parameter drafts.
    await callCommand("save_recognition_settings", { settings: { ...snapshot.settings, ollamaUrl: draft.ollamaUrl, ollamaModel: draft.ollamaModel } });
  }
  async function checkOllama() {
    if (!draft) return;
    const models = await callCommand<AvailableModelDto[]>("check_ollama_connection", { base: draft.ollamaUrl });
    if (mounted.current) { rememberModels(draft.ollamaUrl, models); setNotice(`Ollama 已连接，已安装 ${models.length} 个模型。`); }
  }
  const cancel = (kind: string) => void run(async () => { await callCommand("cancel_model_download", { kind }); });
  const change = (patch: Partial<RecognitionSettingsDto>) => {
    setDraft(value => {
      if (!value) return value;
      const next = { ...value, ...patch };
      // Never let an unfinished number in a now hidden field block another provider.
      if (next.translationOptions && !usesTemperature(next) && parameterErrors(next.translationOptions).temperature) {
        next.translationOptions = { ...next.translationOptions, temperature: snapshot?.settings.translationOptions?.temperature ?? defaultTranslationOptions.temperature };
      }
      return next;
    });
    setNotice("");
  };
  if (!snapshot || !draft) return <section className="settings-card settings-group-card" aria-label="识别与翻译">
    {error ? <><ErrorNotice message={error} /><button type="button" className="btn btn-secondary" disabled={busy} onClick={() => void run(refresh)}>重新加载</button></> : <p role="status">正在读取识别与翻译设置…</p>}
  </section>;
  const playbackSettings = snapshot.settings;
  const savePlayback = (patch: Partial<RecognitionSettingsDto>) => void run(async () => {
    await callCommand("save_recognition_settings", { settings: { ...playbackSettings, ...patch } });
    setDraft(previous => previous && ({ ...previous, ...patch }));
  });
  const nextEnabled = playbackSettings.recognizeNext ?? true;
  const providerPanels = expandedProviders ?? providerPanelsFor(draft.translationProvider);
  const savingProvider = pendingSave === "settings" ? draft.translationProvider : pendingSave;
  const activeCloud = cloudProviders.find(item => item.id === draft.translationProvider);
  const incomplete = activeCloud && activeCloud.id !== "deepseek" &&
    (!snapshot[activeCloud.saved] || !!keys[activeCloud.id].trim() || !draft[activeCloud.model] ||
      (cloudModels[activeCloud.id].length > 0 && !cloudModels[activeCloud.id].some(item => item.name === draft[activeCloud.model])));
  const savedCloud = cloudProviders.find(item => item.id === snapshot.settings.translationProvider);
  function clearCloudDraft(provider: CloudProvider) {
    setKeys(previous => ({ ...previous, [provider]: "" }));
    setCloudModels(previous => ({ ...previous, [provider]: [] }));
  }
  const recognitionBusy = active(snapshot.recognitionJob);
  const translationBusy = active(snapshot.translationJob) || installing;
  const dirty = JSON.stringify(draft) !== JSON.stringify(snapshot.settings);
  const canAlternative = ["qwen3:4b", "qwen3:4b-q4_k_m"].includes(draft.ollamaModel.trim().toLowerCase());
  const selectedModel = ollamaModels?.find(model => model.name === draft.ollamaModel.trim() || model.name === `${draft.ollamaModel.trim()}:latest`);
  const translationInstalled = ollamaModels !== null
    ? !!selectedModel
    : snapshot.translationJob.state === "completed" && snapshot.translationJob.installedModel === draft.ollamaModel;
  const options = draft.translationOptions ?? defaultTranslationOptions;
  const invalid = parameterErrors(options);
  const deleteButton = (engine: string, name: string, installed: boolean) => <button type="button" className="btn btn-ghost" disabled={busy || recognitionBusy || !installed} onClick={() => setPendingDelete({engine, name, path: snapshot.modelDirectories?.[engine] ?? "应用模型目录"})}>删除模型</button>;
  const modelLocation = (engine: string) => <div className="settings-row"><label htmlFor={`model-path-${engine}`}>模型路径</label><input id={`model-path-${engine}`} className="input-text" readOnly value={snapshot.modelDirectories?.[engine] ?? "读取中…"} /></div>;
  return <div className="recognition-settings" data-settings-group={page === "translation" ? "translation" : "recognition"} aria-busy={busy}>
    {pendingDelete && <ContentDialog size="compact" label="删除模型" busy={busy} onClose={() => setPendingDelete(null)}>
      <h3>删除 {pendingDelete.name}？</h3>
<div className="dialog-body">
      <p>{pendingDelete.engine === "ollama" ? "将通过 Ollama 删除此模型，其他使用它的应用也会受影响；原始 GGUF 文件保留。" : "删除此识别模型及其专用运行库，字幕和音频会保留。再次使用时需要重新下载。"}</p>
      <p className="model-path-detail">{pendingDelete.path}</p><ErrorNotice message={error} />
      </div>
<div className="dialog-actions"><button type="button" className="btn btn-ghost" disabled={busy} onClick={() => setPendingDelete(null)}>取消</button>
      <button type="button" className="btn btn-danger btn-danger-solid" disabled={busy} onClick={() => void run(async () => {
        if (pendingDelete.engine === "ollama") {
          await callCommand("delete_ollama_model", {base: pendingDelete.base, model: pendingDelete.name});
          rememberModels(pendingDelete.base!, (ollamaModels ?? []).filter(model => model.name !== pendingDelete.name));
        } else { await callCommand("delete_recognition_model", {engine: pendingDelete.engine}); }
        setPendingDelete(null); setNotice("模型已删除，已有字幕保留。");
      })}>删除模型</button></div>
    </ContentDialog>}
    {pendingSave && <ContentDialog label="保存翻译配置" busy={busy} onClose={() => setPendingSave(null)}>
      <h3>保存前请确认</h3>
<div className="dialog-body">
      <ErrorNotice message={error} />
      {savingProvider === "openai" ? <>
        <p>{pendingSave === "openai" ? "仅将 OpenAI 密钥保存到 Windows 凭据库，不切换翻译服务。" : "保存后将使用 OpenAI 翻译字幕。"}检测连接只获取模型列表。</p>
        <p>翻译时会向 OpenAI 发送字幕文字、上下文、匹配词条和翻译提示词，不上传音频。校对时还会发送整轨或分段原文及中文参考。API 调用可能产生费用。</p>
        <p>部分内容可能被拒译。私密字幕建议使用本地 Ollama。</p>
        {snapshot.settings.autoTranslation && (pendingSave === "settings" || snapshot.settings.translationProvider === "openai") &&
          <p><strong>自动翻译已开启，播放时可能立即发送字幕。</strong></p>}
      </> : savingProvider === "gemini" ? <>
        <p>{pendingSave === "gemini" ? "仅将 Gemini 密钥保存到 Windows 凭据库，不切换翻译服务。" : "保存后将使用 Gemini 翻译字幕。"}检测连接只获取模型列表。</p>
        <p>翻译会向 Google 发送字幕、上下文、匹配的词条与翻译提示词，不上传音频。全文校对还会发送整轨或分段原文及中文参考。调用可能计费，免费服务中的内容可能用于产品改进或人工审核。</p>
        <p>露骨内容可能被拒译。请遵守 Google 使用政策，私密字幕建议使用本地 Ollama。</p>
        {snapshot.settings.autoTranslation && (pendingSave === "settings" || snapshot.settings.translationProvider === "gemini") &&
          <p><strong>自动翻译已开启，播放时可能立即发送字幕。</strong></p>}
      </> : savingProvider === "deepseek" ? <p>使用 DeepSeek 翻译时，会将字幕原文、上下文、相关词库及翻译提示词发送至 DeepSeek，并按 API 使用量计费。手动校对还会发送整轨或分段原文及中文参考。校对和思考可能增加耗时和费用。开启自动翻译后，播放时可能立即发送字幕。</p> : <p>本地翻译使用本机 Ollama，不产生云端 API 费用。校对原文和开启思考可能增加耗时和内存占用。保存配置不会下载模型或开始翻译。</p>}
      </div>
<div className="dialog-actions"><button type="button" className="btn btn-ghost" disabled={busy} onClick={() => setPendingSave(null)}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void run(async () => {
        if (pendingSave !== "settings") {
          await callCommand(`save_${pendingSave}_key`, { key: keys[pendingSave] });
          if (mounted.current) { clearCloudDraft(pendingSave); setNotice(pendingSave === "deepseek" ? "API Key 已保存。" : `${pendingSave === "openai" ? "OpenAI" : "Gemini"} 密钥已保存，可检测连接。`); }
        } else { await saveSettings(); if (mounted.current) setNotice("翻译设置已保存。"); }
        if (mounted.current) setPendingSave(null);
      })}>{busy ? "正在保存…" : "保存配置"}</button></div>
    </ContentDialog>}
    {!pendingSave && error && <ErrorNotice message={error} />}
    {notice && <p role="status">{notice}</p>}
    <section className="settings-card settings-group-card" data-settings-group="translation" hidden={page === "recognition"} aria-labelledby="automatic-translation-heading">
      <div className="settings-group-header"><h3 id="automatic-translation-heading">播放时翻译</h3><small>自动保存</small></div>
      <div className="settings-group-body">
      {savedCloud && <p className="settings-field-hint">开启后会自动向 {savedCloud.id === "gemini" ? "Google" : savedCloud.name} 发送整首的字幕文字，可能产生费用。</p>}
      <div className="settings-row automatic-subtitle-row">
        <SettingLabel htmlFor="automatic-translation" label="自动翻译" help="开启自动抓取后，会先查找中文字幕。找不到时才使用已保存的服务翻译原文，优先处理播放位置附近的台词。识别和翻译可同时进行。" />
        <input id="automatic-translation" className="toggle-switch" type="checkbox" role="switch" checked={playbackSettings.autoTranslation} disabled={busy}
          onChange={e => savePlayback({ autoTranslation: e.target.checked })} />
      </div>
      <SettingChoices<NonNullable<RecognitionSettingsDto["nextTranslation"]>> id="next-translation" title="提前翻译下一首"
        hint="需同时开启自动翻译和下一首预识别。云端会提前收到字幕，即使跳过这首也可能计费。"
        value={playbackSettings.nextTranslation ?? "off"} options={[["off", "关闭"], ["opening", "前 60 秒"], ["all", "全部已识别"]]}
        disabled={busy || !playbackSettings.autoTranslation || !nextEnabled || playbackSettings.autoRecognition === "off"}
        onChange={nextTranslation => savePlayback({ nextTranslation })} />
      <SettingChoices<number> id="cloud-concurrency" title="云端并发请求数" hint="适用于普通翻译。遇到限流时可调低，下次任务生效。"
        value={playbackSettings.cloudConcurrency ?? 2} options={[[1,"1"], [2,"2"], [3,"3"], [4,"4"]]} disabled={busy}
        onChange={cloudConcurrency => savePlayback({ cloudConcurrency })} />
      <SettingChoices<number> id="local-concurrency" title="Ollama 并发请求数" hint="若本地翻译影响识别速度，建议选 1。"
        value={playbackSettings.localConcurrency ?? 1} options={[[1,"1"], [2,"2"]]} disabled={busy}
        onChange={localConcurrency => savePlayback({ localConcurrency })} />
      </div>
    </section>
    <section className="settings-card settings-group-card" data-settings-group="translation" hidden={page === "recognition"} aria-labelledby="translation-heading">
      <div className="settings-group-header"><h3 id="translation-heading">字幕翻译</h3></div>
      <div className="settings-group-body">
      <SettingsSaveNote dirty={dirty} busy={busy} error={error}>手动保存 · 下次翻译使用。密钥单独保存。</SettingsSaveNote>
      <SettingChoices<RecognitionSettingsDto["translationProvider"]> id="translation-provider" title="翻译服务"
        hint="使用云端服务时会发送字幕，可能产生费用。" keywords="服务提供方 OpenAI GPT Gemini Google 谷歌 DeepSeek API Ollama 本地 云端"
        disabled={busy || translationBusy} value={draft.translationProvider}
        options={[["ollama", "本地 Ollama"], ["deepseek", "DeepSeek"], ["gemini", "Gemini"], ["openai", "OpenAI"]]}
        onChange={translationProvider => {
          change({ translationProvider });
          setExpandedProviders(providerPanelsFor(translationProvider));
        }} />
      <SettingsDisclosure title="本地 Ollama" description="连接、模型下载与 GGUF 导入" summary={translationBusy ? "任务进行中" : draft.ollamaModel !== snapshot.settings.ollamaModel || draft.ollamaUrl !== snapshot.settings.ollamaUrl ? "未保存" : undefined} expanded={providerPanels.ollama} onExpandedChange={ollama => setExpandedProviders({ ...providerPanels, ollama })}>
      <div className="settings-row"><label htmlFor="ollama-url">Ollama 地址</label><input id="ollama-url" className="input-text" disabled={busy || translationBusy} value={draft.ollamaUrl} onChange={e => { change({ ollamaUrl: e.target.value }); setOllamaModels(null); }} spellCheck={false} /></div>
      <div className="settings-row"><div className="setting-label-help"><SettingLabel htmlFor="ollama-model" label="本地翻译模型" help={`点击「安装 Ollama」自动下载安装、启动并检测本地服务；已有安装会直接启动服务。就绪后可下载翻译模型，初始候选为 qwen3:4b。
已检测的模型信息会保留，点击刷新图标更新；重新进入设置不会自动连接服务。取消后保留 Ollama 已下载的分层，再次下载会继续。`} /><button type="button" className="btn-icon" aria-label="刷新本地模型信息" title="刷新本地模型信息" disabled={busy || translationBusy} onClick={() => void run(checkOllama)}><RefreshCw size={16} aria-hidden="true" /></button></div><input id="ollama-model" className="input-text" disabled={busy || translationBusy} value={draft.ollamaModel} onChange={e => change({ ollamaModel: e.target.value })} spellCheck={false} /></div>
      <div className="ollama-model-overview">
      <section className="ollama-model-info" aria-label="本地模型信息">
        <span className="ollama-model-info-label">当前模型</span>
        <strong>{draft.ollamaModel.trim() || "未选择模型"}</strong>
        <div className="ollama-model-info-meta">
          <span className="badge">{translationInstalled ? "已安装" : ollamaModels === null ? "尚未检测" : "未安装"}</span>
          <span>{selectedModel?.size ? formatBytes(selectedModel.size) : "大小未知"}</span>
        </div>
      </section>
      <div className="ollama-model-actions">
      <div className="recognition-actions">
        <button type="button" className="btn btn-secondary" disabled={busy || translationBusy} onClick={() => void run(async () => { await callCommand("install_ollama", { base: draft.ollamaUrl }); })}>{installing ? "正在安装 Ollama…" : "安装 Ollama"}</button>
        <button type="button" className="btn btn-secondary" disabled={busy || translationBusy} onClick={() => void run(checkOllama)}>检测本地服务</button>
        <button type="button" className="btn btn-secondary" disabled={busy || translationBusy || translationInstalled || !draft.ollamaModel.trim()} onClick={() => void run(async () => { await saveLocalModelSelection(); await callCommand("download_translation_model"); })}>{active(snapshot.translationJob) ? "正在准备模型…" : translationInstalled ? "模型已安装" : snapshot.translationJob.state === "failed" ? "重试下载翻译模型" : "下载翻译模型"}</button>
      </div>
      <div className="recognition-actions">
        <button type="button" className="btn btn-secondary" disabled={busy || translationBusy} onClick={() => void run(async () => {
          const path = await open({ multiple: false, directory: false, title: "选择单文件 GGUF 翻译模型", filters: [{ name: "GGUF 模型", extensions: ["gguf"] }] });
          if (typeof path !== "string") return;
          await saveLocalModelSelection();
          lastImportedModel.current = null;

          await callCommand("import_translation_gguf", { path });
        })}>导入本地 GGUF</button>
        <HelpHint label="导入本地 GGUF" text="选择 Ollama 支持的单文件对话模型。程序校验文件并导入本机 Ollama，成功后自动选用，保留原始文件且不覆盖已有模型。需额外模型存储空间；分片模型请先合并。取消后已导入的文件可能仍保留在 Ollama 中。" />
      </div>
      </div>
      </div>
      {snapshot.ollamaInstallJob?.state && <div className="recognition-progress">
        <ErrorNotice message={snapshot.ollamaInstallJob.error} />
        {!snapshot.ollamaInstallJob.error && <p role="status">{snapshot.ollamaInstallJob.label}</p>}
        {installing && <progress aria-label="Ollama 安装进度" max={snapshot.ollamaInstallJob.total ?? 1} value={snapshot.ollamaInstallJob.total ? snapshot.ollamaInstallJob.completed : undefined} />}
      </div>}
      {ollamaModels && <div className="settings-row"><label htmlFor="installed-translation-model">已安装的本地模型</label><Select id="installed-translation-model" value={draft.ollamaModel} disabled={busy || translationBusy || !ollamaModels.length} placeholder={ollamaModels.length ? "选择已安装模型" : "尚未安装模型"} options={ollamaModels.map(model => ({ value: model.name, label: `${model.name}${model.size ? ` · ${formatBytes(model.size)}` : ""}` }))} onValueChange={ollamaModel => change({ ollamaModel })} /></div>}
      {snapshot.translationJob.alternativeAvailable && <div className="recognition-progress">
        <p>替代下载使用 Qwen 官方 Qwen3 4B · Q4_K_M（约 2.5 GB），校验后导入 Ollama。支持断点续传，成功后自动选用；无需调整 Clash。</p>
        {!canAlternative && <p className="settings-field-hint">当前模型不在替代下载范围内。可改选 qwen3:4b，或导入对应的本地 GGUF。</p>}
        <button type="button" className="btn btn-secondary" disabled={busy || translationBusy || !canAlternative} onClick={() => void run(async () => {
          await saveLocalModelSelection();
          lastImportedModel.current = null;

          await callCommand("download_translation_model_alternative");
        })}>替代下载并导入</button>
      </div>}
      <ModelProgress job={snapshot.translationJob} name="翻译模型" disabled={busy} cancel={() => cancel("translation")} cancelLabel="取消任务" />
      <div className="settings-row"><SettingLabel htmlFor="ollama-model-path" label="模型路径" help="这是当前播放器环境推定的本机路径；Ollama 服务可能使用不同环境，暂不支持修改。删除交由 Ollama API 处理。" /><input id="ollama-model-path" className="input-text" readOnly value={snapshot.ollamaDirectoryHint ?? "由 Ollama 服务管理"} /></div>
      <div className="recognition-actions"><button type="button" className="btn btn-ghost" disabled={busy || translationBusy || !translationInstalled} onClick={() => setPendingDelete({engine:"ollama",name:selectedModel?.name ?? draft.ollamaModel,path:snapshot.ollamaDirectoryHint ?? "由 Ollama 服务管理",base:draft.ollamaUrl})}>删除本地翻译模型</button></div>
      </SettingsDisclosure>
      {cloudProviders.map(({ id, name, host, model, saved }) => {
        const key = keys[id];
        const selected = draft[model] ?? "";
        const hasKey = snapshot[saved];
        const needsDetection = id !== "deepseek" && !cloudModels[id].length;
        const unsaved = key.trim() || selected !== (snapshot.settings[model] ?? "");
        return <SettingsDisclosure key={id} title={name} description="API 密钥、连接检测与翻译模型"
          summary={unsaved ? "未保存" : hasKey ? "密钥已保存" : "未设置密钥"} expanded={providerPanels[id]}
          onExpandedChange={expanded => setExpandedProviders({ ...providerPanels, [id]: expanded })}>
          {id === "openai" && <p className="settings-field-hint">使用 OpenAI API，按用量计费。检测连接只获取模型列表，请选择支持结构化输出的文本模型。</p>}
          {id === "gemini" && <p className="settings-field-hint">翻译时会向 Google 发送字幕文字，不上传音频。露骨内容可能被拒译，私密字幕建议使用本地 Ollama。</p>}
          <div className="settings-row">
            <SettingLabel htmlFor={`${id}-key`} label={id === "deepseek" ? "API Key" : `${name} API Key`} help={`官方接口 ${host} · API Key 仅保存到 Windows 凭据库，不写入普通设置或备份。`} />
            <input id={`${id}-key`} className="input-text" type="password" autoComplete="off" spellCheck={false}
              disabled={busy} value={key} placeholder={hasKey ? "已保存，输入新密钥可替换" : `输入 ${name} API Key`}
              onChange={e => setKeys({ ...keys, [id]: e.target.value })} />
          </div>
          <div className="recognition-actions">
            <button type="button" className="btn btn-secondary" disabled={busy || !key.trim()} onClick={() => setPendingSave(id)}>保存密钥</button>
            <button type="button" className="btn btn-secondary" disabled={busy || !hasKey || !!key.trim()} onClick={() => void run(async () => {
              setChecking(id);
              try {
                const models = await callCommand<AvailableModelDto[]>(`check_${id}_connection`);
                if (!mounted.current) return;
                setCloudModels(previous => ({ ...previous, [id]: models }));
                if (id === "deepseek") setDraft(value => value && ({ ...value, deepseekModel: value.deepseekModel || models[0]?.name || "" }));
                setNotice(`${name} 已连接，请选择模型并保存翻译设置。`);
              } finally { if (mounted.current) setChecking(null); }
            })}>{checking === id ? "正在检测…" : `检测 ${name} 连接`}</button>
            <button type="button" className="btn btn-ghost" disabled={busy || !hasKey} onClick={() => void run(async () => {
              await callCommand(`clear_${id}_key`);
              if (mounted.current) { clearCloudDraft(id); setNotice(id === "deepseek" ? "已移除保存的 API Key。" : `已移除 ${name} 密钥。`); }
            })}>移除密钥</button>
          </div>
          <div className="settings-row">
            <label htmlFor={`${id}-model`}>{name} 模型</label>
            <Select id={`${id}-model`} disabled={busy || needsDetection}
              value={selected} placeholder={needsDetection ? "先保存密钥并检测连接" : `选择 ${name} 模型`}
              options={cloudOptions(id, cloudModels[id], selected)} onValueChange={value => change({ [model]: value })} />
          </div>
        </SettingsDisclosure>;
      })}
      <TranslationParameters draft={draft} change={change} disabled={busy || translationBusy} />
      <div className="recognition-actions settings-save-actions"><button type="button" className="btn btn-primary" disabled={busy || !dirty || translationBusy || !!incomplete || invalid.temperature || invalid.maxTokens} onClick={() => setPendingSave("settings")}>保存翻译设置</button>
        {incomplete ? <span className="settings-field-hint">请保存 {activeCloud.name} 密钥，检测连接并选择模型</span> : (invalid.temperature || invalid.maxTokens) ? <span className="settings-field-hint">请检查翻译参数中的数值</span> : dirty && <span className="settings-field-hint">有未保存的修改</span>}
      </div>
      </div>
    </section>
    <section className="settings-card settings-group-card" data-settings-group="recognition" hidden={page === "translation"} aria-labelledby="automatic-subtitle-heading">
      <div className="settings-group-header"><h3 id="automatic-subtitle-heading">播放时识别</h3><small>自动保存</small></div>
      <div className="settings-group-body">
      <div className="settings-row"><SettingLabel htmlFor="automatic-recognition" label="自动识别" help="开启自动抓取后，两种自动识别模式都会先查找字幕，找不到可用字幕时才识别。关闭自动抓取后，选择「全自动识别」可在已有字幕时补齐识别原文。缺少识别模型或运行库时跳过，不自动下载。" /><Select id="automatic-recognition" value={snapshot.settings.autoRecognition ?? "off"} disabled={busy} options={[{ value: "off", label: "不自动识别" }, { value: "missing", label: "仅无字幕时自动识别" }, { value: "all", label: "全自动识别" }]} onValueChange={value => {
        const autoRecognition = value as AutoRecognitionMode;
        void run(async () => { await callCommand("save_recognition_settings", { settings: { ...snapshot.settings, autoRecognition } }); setDraft(value => value ? { ...value, autoRecognition } : value); });
      }} /></div>
      <p className="settings-field-hint">从播放位置连续识别到曲末，再补齐跳过的片段。翻译会同时进行，翻译出错也不影响识别。</p>
      <div className="settings-row">
        <SettingLabel htmlFor="recognize-next" label="提前识别下一首" help="自动识别开启时生效。从下一首的续播位置开始，已听完的音轨从头开始。单曲循环、AB 循环或本曲结束后停止时跳过。" />
        <input id="recognize-next" className="toggle-switch" type="checkbox" role="switch" checked={nextEnabled} disabled={busy}
          onChange={e => savePlayback({ recognizeNext: e.target.checked })} />
      </div>
      {nextEnabled && <SettingChoices<number> id="next-recognition-seconds" title="下一首预识别范围"
        hint="优先处理当前音轨，已完成的片段会保留。" keywords="预读 下一首 自动识别"
        value={playbackSettings.nextRecognitionSeconds ?? 0} options={[[60, "前 60 秒"], [0, "整首"]]} disabled={busy}
        onChange={nextRecognitionSeconds => savePlayback({ nextRecognitionSeconds })} />}
      <div className="settings-row">
        <SettingLabel htmlFor="recognize-while-paused" label="暂停播放时继续识别" help="暂停时继续已启动的自动任务。关闭后暂停会停止自动处理，恢复播放后从已保存的进度继续。" />
        <input id="recognize-while-paused" className="toggle-switch" type="checkbox" role="switch" checked={playbackSettings.recognizeWhilePaused ?? true}
          disabled={busy} onChange={e => savePlayback({ recognizeWhilePaused: e.target.checked })} />
      </div>
      <div className="settings-row">
        <SettingLabel htmlFor="asr-idle" label="空闲后释放识别模型" help="连续识别时复用同一个模型进程。保留时间越长，切歌时重新加载的机会越少，也会占用更多内存。" />
        <Select id="asr-idle" disabled={busy} value={String(playbackSettings.modelIdleMinutes ?? 5)}
          options={[0, 1, 5, 10, 30].map(n => ({ value: String(n), label: n ? n + " 分钟" : "立即释放" }))}
          onValueChange={value => savePlayback({ modelIdleMinutes: Number(value) })} />
      </div>
      <div className="settings-row"><SettingLabel htmlFor="chinese-reference" label="按中文字幕时间段识别" help="开关立即保存，手动点击识别后生效。使用当前所选或匹配的带时间戳中文字幕，逐段识别日语并保留现有中文，以双语显示；参考模式只处理字幕覆盖的时间段。没有可用中文字幕时自动按普通方式识别整轨。新流程或更换参考字幕请选择重新识别。中文字幕不是日语识别提示词，也不会反译冒充原音。无时间戳台本需要另行音频对齐。" /><input id="chinese-reference" type="checkbox" className="toggle-switch" role="switch" checked={snapshot.settings.chineseReference ?? false} disabled={busy || recognitionBusy} onChange={e => {
        const chineseReference = e.target.checked;
        void run(async () => {
          await callCommand("save_recognition_settings", { settings: { ...snapshot.settings, chineseReference } });
          setDraft(value => value ? { ...value, chineseReference } : value);
        });
      }} /></div>
      </div>
    </section>
    <SubtitlePreferencesSettings page={page} onOpenGlossary={onOpenGlossary} initial={snapshot.settings.preferences ?? defaultSubtitlePreferences} busy={busy} run={run} onSaved={preferences => { setDraft(value => value ? { ...value, preferences } : value); }} />
    <section className="settings-card settings-group-card" data-settings-group="recognition" hidden={page === "translation"} aria-labelledby="recognition-model-heading">
      <div className="settings-group-header">
        <h3 id="recognition-model-heading"><span className="ui-icon-label">语音识别模型</span><HelpHint label="语音识别模型" text="模型需手动下载。安装后，在「识别参数」中选择引擎并保存字幕偏好。识别结果按短句显示，切换模型会保留已有字幕。" /></h3>
      </div>
      <div className="settings-group-body">
      <SettingsDisclosure title="识别模型管理" description="下载、删除模型与安装运行库" summary={recognitionBusy ? "任务进行中" : undefined}>
      {([
        { engine: "haas_ja", title: "Haas-ja-v1.5 · INT8 · CPU", installed: snapshot.haasJaInstalled, bytes: snapshot.haasJaBytes },
        { engine: "kotoba_whisper", title: "Kotoba-Whisper v2.0", installed: snapshot.kotobaWhisperInstalled, bytes: snapshot.kotobaWhisperBytes },
      ] as const).map(model => <div className="settings-nested-group" key={model.engine}>
        <div className="recognition-model-summary">
          <span className="setting-label-help"><strong>{model.title}</strong>
            <HelpHint label={`${model.title} 模型`} text={model.engine === "haas_ja"
              ? "日语逐字识别。使用本机 CPU 和 ONNX Runtime，按解码时间分句。"
              : "日语识别，支持词库提示。默认使用 CPU INT8，检测到可用的 CUDA 运行库时可使用 GPU。"} />
          </span>
          <span className="badge">{model.installed ? "已安装" : "未安装"}</span>
        </div>
        <p className="settings-field-hint">{model.engine === "haas_ja" ? "日语专用 · 无需显卡" : "日语 · 支持词库提示"} · 下载约 {formatBytes(model.bytes ?? 0)}</p>
        <div className="recognition-actions">
          <button type="button" className={`btn ${model.installed ? "btn-secondary" : "btn-primary"}`} disabled={busy || recognitionBusy || model.installed} onClick={() => void run(async () => { await callCommand("download_ct2_model", { engine: model.engine }); })}>{model.installed ? "模型已安装" : "下载模型与运行库"}</button>
          <button type="button" className="btn btn-secondary" disabled={busy || recognitionBusy || !model.installed} onClick={() => void run(async () => { setNotice(await callCommand<string>("check_ct2_model", { engine: model.engine })); })}>检测模型</button>
          {deleteButton(model.engine, model.title, !!model.installed)}
        </div>
        {modelLocation(model.engine)}
      </div>)}
      <ModelProgress job={snapshot.recognitionJob} name="识别模型" disabled={busy} cancel={() => cancel("recognition")} />
      </SettingsDisclosure>
      </div>
    </section>



  </div>;
}

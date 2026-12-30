import { useCallback, useEffect, useId, useRef, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import { ChevronDown, ExternalLink } from "lucide-react";
import { Select } from "../../components/Select";
import { callCommand, normalizeAppError, subscribeActiveSubtitles } from "../../lib/api";
import { PreferenceGroup, SettingLabel } from "./PreferenceGroup";

type PackStatus = {
  enabled: boolean;
  code: string | null;
  choices: { id: string; title: string }[];
  selected: string;
  message: string | null;
};

type Request = { action: "status" } | { action: "enable"; enabled: boolean }
  | { action: "import"; path: string } | { action: "select"; id: string };

type Props = { versionId: string | null; active?: boolean };

export function SubtitleFetchSettings(props: Props) {
  return <FetchControls key={props.versionId} {...props} />;
}

function FetchControls({ versionId, active = true }: Props) {
  const [status, setStatus] = useState<PackStatus>();
  const [switchReady, setSwitchReady] = useState(false);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const [showSources, setShowSources] = useState(false);
  const sourcesId = useId();
  const activeRequest = useRef<symbol | null>(null);

  const run = useCallback(async (request: Request | "pick") => {
    if (activeRequest.current) return;
    const token = Symbol();
    activeRequest.current = token;
    setBusy(true);
    setError("");
    try {
      if (request === "pick") {
        const path = await open({ title: "导入当前作品的字幕包", multiple: false, directory: false,
          filters: [{ name: "ZIP 字幕包", extensions: ["zip"] }] });
        if (typeof path !== "string" || token !== activeRequest.current) return;
        request = { action: "import", path };
      }
      const next = await callCommand<PackStatus>("subtitle_packs", { versionId, request });
      if (typeof next?.enabled !== "boolean") throw new Error("无法读取字幕偏好");
      if (token === activeRequest.current) setStatus(next);
    } catch (e) {
      if (token === activeRequest.current) setError(normalizeAppError(e).message);
    } finally {
      if (token === activeRequest.current) {
        activeRequest.current = null;
        setSwitchReady(true);
        setBusy(false);
      }
    }
  }, [versionId]);

  useEffect(() => {
    // Preserve the track rows, but don't show the previous visit's switch
    // value while the next read is pending.
    if (!active) { setSwitchReady(false); return; }
    void run({ action: "status" });
    let disposed = false;
    let stop: (() => void) | undefined;
    if (versionId) {
      void subscribeActiveSubtitles(event => {
        if (!disposed && event.versionId === versionId && event.cues.length) void run({ action: "status" });
      }).then(unlisten => {
        if (disposed) unlisten();
        else stop = unlisten;
      }).catch(() => {});
    }
    return () => {
      disposed = true;
      stop?.();
      activeRequest.current = null;
    };
  }, [active, run, versionId]);

  return <PreferenceGroup title="字幕" hint={busy ? (status ? "正在处理…" : "正在读取…") : undefined}>
    <div className="settings-row" aria-busy={busy} data-loading-track={!!versionId && !status && busy}>
      <SettingLabel htmlFor="auto-fetch-subtitles" title="自动抓取字幕" keywords="多来源抓取 官中 来春屋 ASMR.one YAAS GitHub LRCLIB 熊猫字幕 人工 AI 字幕包 ZIP"
        hint="先按作品编号查询 ASMR.one、YAAS、来春屋、LRCLIB 和 GitHub，优先官中和人工汉化。找不到中文时才自动翻译，连原文也没有时才自动识别。翻译和识别需分别开启。" />
      <input id="auto-fetch-subtitles" className="toggle-switch" type="checkbox" role="switch"
        data-ready={switchReady && !!status} checked={status?.enabled ?? false} disabled={!switchReady || !status || busy}
        onChange={e => void run({ action: "enable", enabled: e.target.checked })} />
    </div>
    {status?.code && <>
      <div className="settings-row">
        <SettingLabel title="当前作品字幕包" hint={status.code} />
        <button type="button" className="btn btn-secondary btn-sm" disabled={busy}
          onClick={() => void run("pick")}>导入 ZIP 字幕包</button>
      </div>
      {status.code.startsWith("RJ") && <div className="settings-row subtitle-lookup">
        <SettingLabel title="手动查找" hint="遇到网站验证时，可在浏览器中下载字幕，再导入 ZIP 或绑定字幕文件。" />
        <button type="button" className="btn btn-sm subtitle-lookup-toggle" aria-expanded={showSources}
          aria-controls={sourcesId} onClick={() => setShowSources(value => !value)}>
          <span>{showSources ? "收起来源" : "查看来源"}</span>
          <ChevronDown size={16} aria-hidden="true" />
        </button>
        <div id={sourcesId} className="subtitle-source-links" role="group" aria-label="手动查找字幕来源" hidden={!showSources}>
          {[
            ["YAAS", "https://alist-public.imoutoheaven.org/" + encodeURIComponent("SP后端1[音声分区]") + "/LRCs"],
            ["来春屋", "https://t.me/s/kuruHaruga?q=" + status.code],
            ["熊猫字幕", "https://www.pdsub.com/subtitle?query=" + status.code],
          ].map(([label, url]) => <button key={label} type="button" className="btn btn-secondary btn-sm"
            onClick={() => void callCommand("open_update_link", { url }).catch(e => setError(normalizeAppError(e).message))}>
            <span>{label}</span>
            <ExternalLink size={14} aria-hidden="true" />
          </button>)}
        </div>
      </div>}
      {(status.choices.length > 0 || status.selected) && <div className="settings-row">
        <SettingLabel title="当前音轨字幕来源" hint="只对当前音轨版本生效。" />
        <Select aria-label="当前音轨字幕来源" value={status.selected} disabled={busy}
          onValueChange={id => void run({ action: "select", id })}
          options={[{ value: "", label: "自动匹配，优先已有字幕" }, { value: "original", label: "仅使用已有字幕" },
            ...status.choices.map(item => ({ value: item.id, label: item.title }))]} />
      </div>}
    </>}
    {status?.message && !error && <p role="status" className="settings-field-hint">{status.message}</p>}
    {error && <div className="settings-row">
      <span role="alert">{error}</span>
      {!status && <button type="button" className="btn btn-secondary btn-sm" disabled={busy}
        onClick={() => void run({ action: "status" })}>重新读取</button>}
    </div>}
  </PreferenceGroup>;
}

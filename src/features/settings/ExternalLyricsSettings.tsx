import { useCallback, useEffect, useRef, useState } from "react";
import { Share2 } from "lucide-react";
import { ErrorNotice } from "../../components/ErrorNotice";
import { callCommand, normalizeAppError, subscribeLyricsSync, type LyricsSyncStatus } from "../../lib/api";
import { SettingsDisclosure } from "./SettingsDisclosure";

const messages: Record<LyricsSyncStatus["state"], string> = {
  idle: "播放带字幕的音轨后开始同步。",
  published: "正在共享当前字幕，语言跟随「桌面歌词 → 字幕语言」。",
  noSubtitles: "当前音轨没有字幕，已清空上一首的歌词。",
  private: "同步已暂停。请在「内容与隐私」中将系统媒体信息设为「完整展示」。",
  error: "无法更新歌词文件，文件夹中可能留有旧字幕。请检查磁盘权限或文件占用后重试。",
};

function Output({ id, label, hint, value, url = false }: {
  id: string; label: string; hint: string; value: string; url?: boolean;
}) {
  const field = useRef<HTMLInputElement>(null);
  const [feedback, setFeedback] = useState<"copied" | "manual">();
  useEffect(() => {
    if (!feedback) return;
    const timer = setTimeout(() => setFeedback(undefined), 3000);
    return () => clearTimeout(timer);
  }, [feedback]);

  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setFeedback("copied");
    } catch {
      field.current?.focus();
      field.current?.select();
      setFeedback("manual");
    }
  }

  return <div className="settings-row">
    <div className="settings-label-block">
      <label htmlFor={id}>{label}</label>
      <span id={id + "-hint"} className="settings-field-hint">{hint}</span>
      {feedback === "manual" && <span className="settings-field-hint" role="status">已选中内容，请按 Ctrl+C 复制。</span>}
    </div>
    <div className="input-with-btn">
      <input id={id} ref={field} className="input-text" value={value} aria-describedby={id + "-hint"}
        readOnly title={value} onFocus={event => event.currentTarget.select()} />
      <button className="btn btn-secondary btn-sm" type="button" onClick={() => void copy()} aria-label={"复制" + label}>
        <span aria-live="polite">{feedback === "copied" ? "已复制" : url ? "复制地址" : "复制路径"}</span>
      </button>
    </div>
  </div>;
}

export function ExternalLyricsSettings() {
  const [sync, setSync] = useState<LyricsSyncStatus>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [added, setAdded] = useState(false);
  const accept = useCallback((next: LyricsSyncStatus) => {
    if (next?.directory) setSync(previous => !previous || previous.revision <= next.revision ? next : previous);
  }, []);

  useEffect(() => {
    let closed = false;
    let unlisten: (() => void) | undefined;
    void subscribeLyricsSync(next => { if (!closed) accept(next); }).then(async stop => {
      if (closed) { stop(); return; }
      unlisten = stop;
      const next = await callCommand<LyricsSyncStatus>("get_lyrics_sync_status");
      if (!closed) accept(next);
    }).catch(e => { if (!closed) setError(normalizeAppError(e).message); });
    return () => { closed = true; unlisten?.(); };
  }, [accept]);

  async function change(action: "toggle" | "add" | "retry") {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      if (action === "add") {
        accept(await callCommand<LyricsSyncStatus>("add_lyrics_to_brim_deck"));
        setAdded(true);
      } else {
        accept(await callCommand<LyricsSyncStatus>("set_lyrics_sync", {
          enabled: action === "toggle" ? !sync?.enabled : !!sync?.enabled,
        }));
      }
    } catch (e) { setError(normalizeAppError(e).message); }
    finally { setBusy(false); }
  }

  const base = sync?.localUrl;
  return <section className="settings-card settings-group-card" aria-label="外部歌词设置">
    <div className="settings-group-header"><div className="settings-group-title-wrap">
      <span className="settings-group-icon"><Share2 size={18} /></span><h3>外部歌词</h3>
    </div></div>
    <div className="settings-group-body">
      <div className="settings-row">
        <div className="settings-label-block">
          <label htmlFor="lyrics-external">同步到其他歌词应用</label>
          <span id="lyrics-external-hint" className="settings-field-hint" role="status">
            {sync?.enabled || sync?.state === "error" ? messages[sync.state] :
              "让本机应用通过文件或本机接口读取当前音轨与字幕。无需开启桌面歌词。"}
          </span>
        </div>
        <input id="lyrics-external" type="checkbox" role="switch" className="toggle-switch" data-ready={!!sync}
          aria-describedby="lyrics-external-hint" disabled={busy || !sync} checked={sync?.enabled ?? false}
          onChange={() => void change("toggle")} />
      </div>
      {sync?.enabled && <>
        <Output id="lyrics-directory" label="LRC 歌词文件夹" value={sync.directory}
          hint="添加到本地歌词库，按曲名和艺人匹配。播放进度由 Windows 提供。" />
        <Output id="lyrics-current-file" label="当前句文本文件" value={sync.textFile}
          hint="在桌面组件或 OBS 文本来源中读取 current.txt，换句时自动更新。" />
        {base ? <>
          <Output id="lyrics-overlay" label="透明字幕网页" value={base + "/overlay"} url
            hint="将地址粘贴到浏览器或 OBS 浏览器来源，直接显示当前句。" />
          <SettingsDisclosure title="本机接口" description="LRCLIB 歌词源、HTTP 和 WebSocket 接口">
            <Output id="lyrics-lrclib" label="LRCLIB 服务地址" value={base} url
              hint="供支持更换 LRCLIB 服务的应用查询。只匹配当前音轨，不向外部网站发送歌词。" />
            <Output id="lyrics-now" label="播放状态 JSON" value={base + "/now.json"} url hint="曲名、艺人、进度、播放状态和当前句。" />
            <Output id="lyrics-text" label="当前句 TXT" value={base + "/current.txt"} url hint="仅返回纯文本，无字幕时为空。" />
            <Output id="lyrics-lrc" label="整轨 LRC" value={base + "/lyrics.lrc"} url hint="带时间戳的完整歌词。" />
            <Output id="lyrics-ttml" label="整轨 TTML" value={base + "/lyrics.ttml"} url hint="带起止时间的 XML 字幕。" />
            <Output id="lyrics-ws" label="WebSocket 推送" value={base.replace(/^http:/, "ws:") + "/ws"} url
              hint="以 JSON 推送曲目、歌词和播放进度，供支持本项目消息格式的插件使用。" />
          </SettingsDisclosure>
        </> : <div className="settings-row">
          <span className="settings-field-hint" role="status">本机端口不可用，网页和接口暂时无法连接。可继续使用文件同步。</span>
          <button className="btn btn-secondary btn-sm" type="button" disabled={busy} onClick={() => void change("retry")}>重试连接</button>
        </div>}
        {(sync.canAddToBrimDeck || added) && <SettingsDisclosure title="BrimDeck 快捷设置" description="可选，仅用于首次建立本地歌词库">
          {sync.canAddToBrimDeck ? <div className="settings-row">
            <span className="settings-field-hint" id="lyrics-add-hint">将新建 BrimDeck 本地歌词索引。重启 BrimDeck 后生效。</span>
            <button className="btn btn-secondary btn-sm" type="button" disabled={busy}
              aria-describedby="lyrics-add-hint" onClick={() => void change("add")}>添加到 BrimDeck</button>
          </div> : <p className="settings-field-hint" role="status">已添加歌词文件夹。请重启 BrimDeck，并在音乐页选择 ASMR Player。</p>}
        </SettingsDisclosure>}
      </>}
      {sync?.state === "error" && <button className="btn btn-secondary btn-sm" type="button" disabled={busy}
        onClick={() => void change("retry")}>重试更新歌词文件</button>}
      {error && <ErrorNotice message={error} />}
    </div>
  </section>;
}

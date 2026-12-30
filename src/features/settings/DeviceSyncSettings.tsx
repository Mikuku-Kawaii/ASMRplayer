import { SyncResultDetails } from "./SyncResultDetails";
import { useState } from "react";
import { syncRequest as request, useDeviceSyncStatus, type ConflictMode, type DeviceSyncStatus as Status } from "../../lib/deviceSync";
import { notifyTimelineMarksChanged } from "../player/timelineMarks";
import { Cloud } from "lucide-react";
import { callCommand, normalizeAppError } from "../../lib/api";
import { ContentDialog } from "../../components/ContentDialog";
import { ErrorNotice } from "../../components/ErrorNotice";
import { Select } from "../../components/Select";
import { SettingsDisclosure } from "./SettingsDisclosure";

const stores = { github: "GitHub Gist", onedrive: "OneDrive", webdav: "WebDAV", supabase: "Supabase" } as const;
const intervals = [
  { key: "positionIntervalMinutes", id: "drive-sync-playback", label: "播放同步间隔", values: [1, 2, 5, 10, 15, 30] },
  { key: "peerIntervalSeconds", id: "drive-sync-check", label: "云端检查间隔", values: [8, 15, 30, 60, 120, 300] },
  { key: "intervalMinutes", id: "drive-sync-interval", label: "空闲同步间隔", values: [15, 30, 60, 180, 360] },
] as const;
const webDavFields = [
  { field: "url", type: "url", label: "HTTPS 文件夹地址", hint: "自动在此地址下创建或复用 ASMRplayer 文件夹。若地址已指向该文件夹，则直接使用。" },
  { field: "username", type: "text", label: "用户名", hint: "填写服务商提供的 WebDAV 用户名，可能是账号或邮箱。请勿填写应用名称。" },
  { field: "password", type: "password", label: "密码或应用密码", hint: "填写 WebDAV 密码。若服务商要求应用密码，请在账号安全设置中生成。" },
] as const;

function choiceText(value: unknown) {
  if (value === null) return "已删除";
  if (typeof value === "boolean") return value ? "已收藏" : "未收藏";
  if (typeof value === "object" && value && "name" in value && "items" in value) return `${String(value.name)} · ${Array.isArray(value.items) ? value.items.length : 0} 首`;
  const record = value as {positionMs: number; completed?: boolean; note?: string};
  const seconds = Math.floor(record.positionMs / 1000);
  return [`${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`, record.completed && "已听完", record.note].filter(Boolean).join(" · ");
}

export function SyncConflictPrompt({status, onManual}: {status?: Status; onManual: () => void}) {
  const [remember, setRemember] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  if (!status?.connected || !status.conflictPrompt || status.conflictMode !== "ask" || !status.conflicts.length) return null;
  const {provider, conflictPrompt: prompt} = status;
  const disabled = busy || !!status.phase;
  async function decide(mode: ConflictMode) {
    if (disabled) return;
    setBusy(true);
    setError("");
    try {
      await request("conflictDecision", {mode, prompt, remember: mode !== "ask" && remember}, provider);
      if (mode === "manual") onManual();
      if (mode === "automatic") notifyTimelineMarksChanged();
    } catch (e) { setError(normalizeAppError(e).message); }
    finally { setBusy(false); }
  }
  return <ContentDialog label="处理同步冲突" busy={disabled} onClose={() => void decide("ask")}>
      <h3>有 {status.conflicts.length.toLocaleString("zh-CN")} 项修改需要选择</h3>
      <div className="dialog-body">
        <p>其余内容已合并。手动处理可逐项选择保留哪个版本。</p>
        <p>自动处理会一次解决全部冲突，优先保留收藏、喜欢和未删除的内容。歌单合并去重，顺序、名称和备注沿用当前有效版本。</p>
        <label className="settings-row">
          <span className="settings-label-block">记住我的选择
            <span className="settings-field-hint" id="conflict-mode-hint">仅对本机的 {stores[provider]} 生效，可在自动同步中恢复询问。</span>
          </span>
          <input type="checkbox" aria-label="记住我的选择" aria-describedby="conflict-mode-hint"
            checked={remember} disabled={disabled} onChange={e => setRemember(e.target.checked)}/>
        </label>
        {error && <ErrorNotice message={error}/>}
      </div>
      <div className="dialog-actions">
        <button type="button" className="btn btn-ghost" disabled={disabled} onClick={() => void decide("ask")}>稍后处理</button>
        <button type="button" className="btn btn-secondary" disabled={disabled} onClick={() => void decide("manual")}>手动处理</button>
        <button type="button" className="btn btn-primary" disabled={disabled} onClick={() => void decide("automatic")}>自动处理</button>
      </div>
    </ContentDialog>;
}

function ConflictActions({conflicts, disabled, run}: {
  conflicts: Status["conflicts"]; disabled: boolean;
  run: (action: string, input?: unknown) => Promise<void>;
}) {
  const [manual, setManual] = useState(true);
  return <SettingsDisclosure title="待处理的冲突" summary={`${conflicts.length.toLocaleString("zh-CN")} 项`}
      expanded={manual} onExpandedChange={setManual}>
    {manual && conflicts.map(c => <div className="settings-row" key={c.key}>
      <span>{c.label}</span>
      <div className="track-actions drive-sync-choices">{c.choices.map(v =>
        <button type="button" key={v.device + ":" + v.seq} className="btn btn-secondary btn-sm" disabled={disabled}
          onClick={() => void run("resolve", {key: c.key, device: v.device, seq: v.seq})}>
          {typeof v.value === "object" && v.value && "deviceName" in v.value ? String(v.value.deviceName) : `设备 ${v.device.slice(0, 8)}`} · 采用 {choiceText(v.value)}
        </button>
      )}</div>
    </div>)}
  </SettingsDisclosure>;
}

export function DeviceSyncSettings({active, onSynced}: {active: boolean; onSynced: () => void}) {
  const {status, error: readError, ready} = useDeviceSyncStatus(active);
  const [githubCode,setGithubCode] = useState("");
  const [useToken,setUseToken] = useState(false);
  async function startGithub(){
    setBusy("githubStart");setError("");setMessage("");
    try {setGithubCode(await callCommand<string>("device_sync_command",{action:"githubStart",provider:"github"}));}
    catch(e){setError(normalizeAppError(e).message);}
    finally{setBusy("");}
  }
  async function cancelGithub(){
    await callCommand("device_sync_command",{action:"githubCancel",provider:"github"}).catch(e=>setError(normalizeAppError(e).message));
    setGithubCode("");
  }
  const [dav, setDav] = useState({url:"",username:"",password:""});
  const [token, setToken] = useState("");
  const [email,setEmail] = useState("");
  const [password,setPassword] = useState("");
  const [busy, setBusy] = useState("");
  const [message, setMessage] = useState("");
  const [error, setError] = useState("");
  async function run(action: string, input?: unknown) {
    if (busy || status?.phase) return;
    setBusy(action); setError(""); setMessage("");
    try {
      const s = await request(action,input,status?.provider);
      if (action === "select" || action === "login") {setGithubCode("");setUseToken(false);setToken("");setPassword("");setDav(v=>({...v,password:""}));}
      if (action === "login" || action === "sync") {
        let result = s;
        if (action === "login") {
          setBusy("sync");
          result = await request("sync", null, s.provider);
        }
        setMessage(`同步完成，共 ${result.records} 条记录，${result.pending} 条待匹配。`);
        onSynced();
      } else if (action === "resolve") {
        onSynced();
      }
    } catch(e) {setError(normalizeAppError(e).message);} finally {if(action==="login")setGithubCode("");setBusy("");}
  }
  const selected = status?.provider ?? "github";
  const store = stores[selected];
  const needsConfig = status?.configured === false;
  return <section className="settings-card settings-group-card" aria-label="跨设备同步" aria-busy={!!busy}>
    <div className="settings-group-header">
      <div className="settings-group-title-wrap">
        <span className="settings-group-icon"><Cloud size={18} aria-hidden="true" /></span>
        <div>
          <h3>跨设备同步</h3>
          <p className="settings-group-desc">两端选择相同的存储方式并绑定同一账号，可同步音频库、喜欢、收藏、歌单、收听进度、时间标记，以及每日推荐的实际收听时长和反馈。</p>
        </div>
      </div>
    </div>
    <div className="settings-group-body">
      <div className="settings-row">
        <label htmlFor="sync-store">存储方式</label>
        <Select id="sync-store" value={selected} disabled={!!busy || !!status?.phase || !status}
          options={Object.entries(stores).map(([value,label]) => ({value,label}))}
          onValueChange={value => void run("select", value)}/>
      </div>
      {selected === "supabase" && !status?.connected && <>
        <div className="settings-row"><label htmlFor="sync-mail">邮箱</label>
          <input className="input-text" id="sync-mail" type="email" autoComplete="username" disabled={!!busy || !!status?.phase} value={email} onChange={e=>setEmail(e.target.value)}/></div>
        <div className="settings-row"><label htmlFor="sync-password">密码</label>
          <input className="input-text" id="sync-password" type="password" autoComplete="current-password" disabled={!!busy || !!status?.phase} value={password} onChange={e=>setPassword(e.target.value)}/></div>
      </>}
      {selected === "webdav" && !status?.connected && webDavFields.map(({field, label, type, hint}) =>
        <div className="settings-row" key={field}>
          <div className="settings-label-block">
            <label htmlFor={`dav-${field}`}>{label}</label>
            <span className="settings-field-hint" id={`dav-${field}-hint`}>{hint}</span>
          </div>
          <input id={`dav-${field}`} className="input-text" type={type} autoComplete="off"
            aria-describedby={`dav-${field}-hint`}
            disabled={!!busy || !!status?.phase} value={dav[field]} onChange={e=>setDav({...dav,[field]:e.target.value})}/>
        </div>)}
      {selected === "github" && useToken && !status?.connected && <div className="settings-row">
        <div className="settings-label-block">
          <label htmlFor="gist-token">GitHub 访问令牌</label>
          <span className="settings-field-hint" id="gist-token-hint">使用有 Gist 读写权限的令牌。</span>
        </div>
        <input id="gist-token" type="password" autoComplete="off" className="input-text"
          aria-describedby="gist-token-hint" disabled={!!busy || !!status?.phase} value={token} onChange={e => setToken(e.target.value)}/>
      </div>}
      {needsConfig && !status.connected && <div className="settings-row">
        <span>{store} 账号</span>
        <span className="settings-field-hint">此版本暂未启用 {store} 登录。</span>
      </div>}
      {(!needsConfig || status?.connected) && <div className="settings-row">
        <div className="settings-label-block">
          <span>{store} 账号</span>
          <span className="settings-field-hint">{status ? (status.connected ? (needsConfig ? "已登录，此版本暂未启用同步" : "已登录") : "未登录") : (error ? "无法读取登录状态" : "正在读取登录状态…")}</span>
        </div>
        {status && <div className="track-actions">
          {status.connected ? <>
            <button type="button" className="btn btn-primary btn-sm" disabled={!!busy || !!status?.phase || needsConfig} onClick={() => void run("sync")}>
              {busy === "sync" ? "正在同步…" : "立即同步"}
            </button>
            <button type="button" className="btn btn-ghost btn-sm" disabled={!!busy || !!status?.phase} onClick={() => void run("logout")}>退出此设备</button>
          </> : selected==="supabase" ? <>
            <button type="button" className="btn btn-primary btn-sm" disabled={!!busy || !!status?.phase || !email.trim() || !password} onClick={()=>void run("login",{email,password})}>{busy==="login" ? "正在连接…" : "登录并同步"}</button>
            <button type="button" className="btn btn-ghost btn-sm" disabled={!!busy || !!status?.phase || !email.trim() || !password} onClick={()=>void run("login",{email,password,signup:true})}>注册账号</button>
          </> : selected==="github" && !useToken ? <>
            {githubCode ? <>
              <span>GitHub 授权码 <strong>{githubCode}</strong></span>
              <button type="button" className="btn btn-primary btn-sm" disabled={!!busy || !!status?.phase} onClick={()=>{
                void navigator.clipboard?.writeText(githubCode).catch(()=>{});
                void run("login",{device:true});
              }}>{busy==="login" ? "等待 GitHub 授权…" : "打开 GitHub 完成授权"}</button>
              <button type="button" className="btn btn-ghost btn-sm" onClick={()=>void cancelGithub()}>取消登录</button>
            </> : <button type="button" className="btn btn-primary btn-sm" disabled={!!busy || !!status?.phase} onClick={()=>void startGithub()}>登录 GitHub 并同步</button>}
          </> : <button type="button" className="btn btn-primary btn-sm" disabled={!!busy || !!status?.phase || (selected === "github" && !token.trim()) || (selected === "webdav" && !(dav.url.trim() && dav.username.trim() && dav.password))} onClick={() => void run("login", selected === "github" ? {token} : selected==="webdav" ? dav : null)}>
            {busy === "login" ? (selected === "github" || selected === "webdav" ? "正在连接…" : "等待浏览器授权…") : selected === "github" ? "绑定 GitHub 并同步" : selected==="webdav" ? "连接 WebDAV 并同步" : `登录 ${store} 并同步`}
          </button>}
        </div>}
      </div>}
      {selected==="github" && !status?.connected && !githubCode && <div className="settings-row">
        <span className="settings-field-hint">知道秘密 Gist 链接的人可以读取同步内容。</span>
        <button type="button" className="btn btn-ghost btn-sm" disabled={!!busy || !!status?.phase} onClick={()=>{setUseToken(!useToken);setToken("");}}>
          {useToken ? "使用浏览器登录" : "使用访问令牌"}</button>
      </div>}
      {status?.lastSync && <div className="settings-row">
        <span>上次同步</span>
        <span className="settings-field-hint tabular-nums">{new Date(status.lastSync).toLocaleString()} · {status.pending} 条待匹配</span>
      </div>}
      {status?.phase && <p role="status" className="settings-save-note">{status.phase}</p>}
      {status && <SyncResultDetails status={status} />}
      {message && <p className="settings-save-note" role="status">{message}</p>}
      {!!status?.metadataPending && <p className="settings-save-note" role="status">
        {status.metadataPending} 部作品的来源信息待补全。{status.metadataError} 下次同步时将重试。
      </p>}
      {(error || readError || status?.autoError) && <ErrorNotice message={error || readError || status?.autoError || ""}/>}
      {!!status?.conflicts.length && !status.conflictPrompt && <ConflictActions key={selected} conflicts={status.conflicts}
        disabled={!!busy || !!status.phase} run={run} />}
      {status?.connected && <SettingsDisclosure title="自动同步">
        {status.conflictMode && status.conflictMode !== "ask" && <div className="settings-row">
          <span>遇到冲突时 · {status.conflictMode === "automatic" ? "自动处理" : "手动处理"}</span>
          <button type="button" className="btn btn-ghost btn-sm" disabled={!!busy || !!status.phase}
            onClick={() => void run("conflictDecision", {mode:"ask", remember:false, prompt:null})}>恢复询问</button>
        </div>}
        {(["foreground", "periodic"] as const).map(key => <label className="settings-row" key={key}>
          <span>{key === "foreground" ? "回到应用时同步" : "后台自动同步"}</span>
          <input type="checkbox" className="toggle-switch" data-ready={ready} checked={status.autoPolicy[key]} disabled={!ready || !!busy || !!status?.phase}
            aria-describedby={key === "periodic" ? "sync-background-hint" : undefined}
            onChange={e => void run("autoPolicy", {...status.autoPolicy, [key]: e.target.checked})}/>
        </label>)}
        <p className="settings-save-note" id="sync-background-hint">
          开启后，收藏、喜欢、歌单、时间标记和推荐反馈有变动时立即同步。播放进度和实际收听时长按播放同步间隔发送。间隔越长，流量消耗越少。
          {selected === "supabase" && "电脑运行播放器时会检查其他设备的更新时间，有变化才下载。"}
        </p>
        {status.autoPolicy.periodic && intervals.map(({key, id, label, values}) => {
          const seconds = key === "peerIntervalSeconds";
          if (seconds && selected !== "supabase") return null;
          return <div className="settings-row" key={key}>
            <label htmlFor={id}>{label}</label>
            <Select id={id} value={String(status.autoPolicy[key])} disabled={!!busy || !!status.phase}
              options={values.map(n => ({ value: String(n), label: seconds && n < 60 ? `${n} 秒` : `${seconds ? n / 60 : n} 分钟` }))}
              onValueChange={v => void run("autoPolicy", {...status.autoPolicy, [key]: Number(v)})}/>
          </div>;
        })}
      </SettingsDisclosure>}
    </div>
  </section>;
}

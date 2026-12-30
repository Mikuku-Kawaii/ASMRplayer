import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { listen } from "@tauri-apps/api/event";
import { ContentDialog } from "../../components/ContentDialog";
import { isTauriRuntime, normalizeAppError } from "../../lib/api";
import { daily, type DailyOptions, type DailyPreferences } from "../player/daily";
import { PreferenceGroup, SettingChoices, SettingLabel } from "./PreferenceGroup";

function useOptionsState() {
  const [options, setOptions] = useState<DailyOptions>();
  const savedVersion = useRef(0);
  return { options, setOptions, savedVersion };
}

const OptionsContext = createContext<ReturnType<typeof useOptionsState> | null>(null);

// Keep only the four local options for the lifetime of the main window.
// Tags and feedback depend on the current library and content mode.
export function DailyOptionsProvider({ children }: { children: ReactNode }) {
  const state = useOptionsState();
  const { setOptions } = state;
  useEffect(() => {
    let live = true;
    void daily<DailyOptions>("options").then(saved => {
      if (live) setOptions(current => current ?? saved);
    }).catch(() => { /* The settings page also reads the options and reports errors. */ });
    return () => { live = false; };
  }, [setOptions]);
  return <OptionsContext.Provider value={state}>{children}</OptionsContext.Provider>;
}

export function DailySettings({ active }: { active: boolean }) {
  const localOptions = useOptionsState();
  const { options: opt, setOptions, savedVersion } = useContext(OptionsContext) ?? localOptions;
  const [data, setData] = useState<DailyPreferences>();
  const revision = useRef(0);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState(false);
  useEffect(() => {
    if (!active) return;
    let live = true;
    const refresh = () => {
      if (!live) return;
      const request = ++revision.current;
      const version = savedVersion.current;
      void daily<DailyPreferences>("settings").then(result => {
        if (!live || revision.current !== request) return;
        setData(result);
        // The profile can still be useful after a newer choice was saved.
        if (version === savedVersion.current) setOptions(result.options);
        setError("");
      }).catch(e => {
        if (!live || revision.current !== request) return;
        setError(normalizeAppError(e).message);
      });
    };
    const stop = isTauriRuntime() ? listen("daily:synced", refresh) : null;
    refresh();
    return () => { live = false; void stop?.then(fn => fn()).catch(() => {}); };
  }, [active, setOptions, savedVersion]);
  async function update(action: string, input?: object) {
    setError(""); setBusy(true);
    try {
      if (action === "configure") {
        const saved = await daily<DailyOptions>("configure", input);
        ++savedVersion.current;
        setOptions(saved);
        return;
      }
      await daily(action, input);
      setConfirm(false);
      const request = ++revision.current;
      const next = await daily<DailyPreferences>("settings");
      if (request === revision.current) setData(next);
    } catch (e) { setError(normalizeAppError(e).message); }
    finally { setBusy(false); }
  }
  const set = (partial: Partial<DailyOptions>) => void update("configure", { ...opt, ...partial });
  function toggle(key: string, title: string, hint: string, checked: boolean, change: () => void) {
    const id = "daily-" + key;
    return <div className="settings-row" key={key}>
      <SettingLabel title={title} hint={hint} htmlFor={id}/>
      <button id={id} type="button" disabled={busy || !opt} data-ready={!!opt} className="settings-switch" role="switch" aria-checked={checked}
        onClick={change}><span/></button>
    </div>;
  }
  return <>
    {!opt && !error && <div role="status">正在读取每日推荐设置…</div>}
    <div className="settings-stack" hidden={!opt} aria-busy={busy}>
      <PreferenceGroup title="每日推荐">
        {toggle("enabled", "启用每日推荐", "在作品集首位显示。启用后会向 ASMR.one 发送兴趣标签。开启跨设备同步后，会合并实际收听时长和「不喜欢」等反馈。每日列表由本机生成。", !!opt?.enabled, () => set({ enabled: !opt?.enabled }))}
        <SettingChoices<number> title="每日数量" id="daily-count" hint="每天 06:00 更新，调整后从下一期生效。"
          disabled={busy || !opt} options={[[6,"6 部"],[12,"12 部"],[18,"18 部"]]} value={opt?.count} onChange={count => set({count})}/>
        <SettingChoices<number> title="探索新内容" id="daily-explore" hint="调整下一期中不常听的标签所占的比例。"
          disabled={busy || !opt} options={[[0,"保守"],[1,"适中"],[2,"更多"]]} value={opt?.explore} onChange={explore => set({explore})}/>
        {toggle("offline", "离线时从音频库补充", "断网时优先保留本机可播放的作品，再从已导入和已下载的作品中补充。", !!opt?.offline, () => set({ offline: !opt?.offline }))}
      </PreferenceGroup>
      <PreferenceGroup title="推荐偏好">
        <div className="settings-row"><SettingLabel title="常听标签" hint={data ? data.tags.join("、") || "收听一段时间后会显示在这里。" : error ? "暂时无法读取" : "正在读取…"}/></div>
        <details><summary className="settings-row">不喜欢与已听过{data && `（${data.feedback.length}）`}</summary>
          {data?.feedback?.map(({ item, kind, value }) => <div className="settings-row" key={item.key}>
            <SettingLabel title={item.title} hint={kind === "heard" ? "已经听过" : value ? "少推荐 " + value : "不喜欢"}/>
            <button className="btn btn-secondary" disabled={busy} onClick={() => void update("restore", {key:item.key})}>恢复</button>
          </div>)}
        </details>
        <div className="settings-row">
          <SettingLabel title="重置推荐偏好" hint="同步时也会重置其他设备的推荐偏好。保留收听进度、喜欢和歌单。"/>
          <button className="btn btn-secondary" disabled={busy || !data} onClick={() => setConfirm(true)}>重置</button>
        </div>
      </PreferenceGroup>
    </div>
    {error && <p role="alert">{error}</p>}
    {confirm && <ContentDialog size="compact" label="重置推荐偏好" busy={busy} onClose={() => setConfirm(false)}>
      <header className="modal-header"><h3>重置推荐偏好？</h3></header>
      <div className="dialog-body">清除推荐统计、排除记录和今日推荐。其他设备下次同步时也会重置。保留收听进度、喜欢、歌单和播放队列。此操作无法撤销。{error && <p role="alert">{error}</p>}</div>
      <footer className="modal-actions">
        <button className="btn btn-ghost" disabled={busy} onClick={() => setConfirm(false)}>取消</button>
        <button className="btn btn-primary" disabled={busy} onClick={() => void update("reset")}>确认重置</button>
      </footer>
    </ContentDialog>}
  </>;
}

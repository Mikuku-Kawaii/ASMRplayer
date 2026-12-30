import { useEffect, useRef, useState } from "react";
import { callCommand, normalizeAppError } from "../../lib/api";
import { ErrorNotice } from "../../components/ErrorNotice";
import { PreferenceGroup, SettingChoices, SettingLabel } from "./PreferenceGroup";
import { continuationLabels, normalizeFilePreferences, type Continuation, type FilePreferences } from "../library/filePreferences";

export function FilePreferencesSettings() {
  const [value, setValue] = useState<FilePreferences | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [attempt, setAttempt] = useState(0);
  const gate = useRef(false);
  useEffect(() => {
    let disposed = false;
    void callCommand<FilePreferences>("get_file_preferences").then(next => {
      if (!disposed) { setValue(normalizeFilePreferences(next)); setError(""); }
    }).catch(reason => { if (!disposed) setError(normalizeAppError(reason).message); });
    return () => { disposed = true; };
  }, [attempt]);
  async function change(next: FilePreferences) {
    if (gate.current) return;
    gate.current = true; setBusy(true); setError("");
    try { setValue(await callCommand<FilePreferences>("set_file_preferences", { preferences: next })); }
    catch (reason) { setError(normalizeAppError(reason).message); }
    finally { gate.current = false; setBusy(false); }
  }
  const disabled = !value || busy;
  return <div className="settings-stack">
    <PreferenceGroup title="版本优先级" hint={busy ? "正在保存…" : undefined}>
      <SettingChoices<FilePreferences["effects"]> id="file-effects" title="效果音版本" keywords="文件偏好 SE" disabled={disabled}
        hint="按目录名匹配，不改变音频本身。" options={[["any", "不指定"], ["with", "有效果音"], ["without", "无效果音"]]}
        value={value?.effects} onChange={effects => value && void change({ ...value, effects })} />
      <SettingChoices<FilePreferences["format"]> id="file-format" title="音频格式" keywords="文件偏好" disabled={disabled}
        hint="优先正片。没有首选格式时，仍可播放其他版本。" options={[["any", "不指定"], ["mp3", "MP3"], ["wav", "WAV"]]}
        value={value?.format} onChange={format => value && void change({ ...value, format })} />
    </PreferenceGroup>
    <PreferenceGroup title="连续播放" hint="单个作品可在「播放顺序」中更改">
      <SettingChoices<Continuation> id="file-continuation" title="跨文件夹持续播放" keywords="文件偏好 连播 顺序" disabled={disabled}
        hint="按偏好持续时跳过重复版本、试听和花絮。" options={Object.entries(continuationLabels) as [Continuation, string][]}
        value={value ? value.continuation ?? "off" : undefined} onChange={continuation => value && void change({ ...value, continuation })} />
      <div className="settings-row">
        <SettingLabel htmlFor="include-bonus" title="包含特典" hint="仅在按偏好持续播放时生效。" keywords="附赠 额外内容" />
        <input id="include-bonus" type="checkbox" role="switch" className="toggle-switch"
          data-ready={!!value} checked={!!value?.includeBonus} disabled={disabled || value?.continuation !== "preferred"}
          onChange={event => value && void change({ ...value, includeBonus: event.target.checked })} />
      </div>
    </PreferenceGroup>
    {error && <ErrorNotice message={error} />}
    {!value && error && <button type="button" className="btn btn-secondary" onClick={() => setAttempt(previous => previous + 1)}>重新读取</button>}
  </div>;
}

import { Check } from "lucide-react";
import { useTheme, type ThemePreset } from "../../app/ThemeProvider";
import { ErrorNotice } from "../../components/ErrorNotice";
import { SettingChoices } from "./PreferenceGroup";

const palettes = [
  ["wisteria", "藤紫"], ["ink_blue", "墨蓝"], ["berry", "莓粉"], ["amber", "琥珀烛光"],
] as const;
const modes = [["ink_blue", "深色"], ["ink_blue_light", "浅色"], ["ink_blue_system", "跟随系统"]] as const;

export function ThemeSettings() {
  const { preset, ready, pending, error, save } = useTheme();
  const ink = preset.startsWith("ink_blue");
  const selected = ink ? "ink_blue" : preset;
  return <section className="theme-presets" aria-labelledby="theme-heading">
    <div className="settings-group-header">
      <h3 id="theme-heading" data-keywords="主题 配色 色卡 墨蓝 深色 浅色 跟随系统 藤紫 莓粉 琥珀 烛光 深夜">主题预设</h3>
      <small role="status">{pending ? "正在保存主题…" : "应用于所有窗口"}</small>
    </div>
    <div className="theme-preset-grid" role="radiogroup" aria-labelledby="theme-heading" id="theme-preset">
      {palettes.map(([id, name]) =>
        <label className="theme-choice" data-preset={id} key={id}>
          <input type="radio" name="appearance-theme" value={id} checked={selected === id}
            disabled={!ready || pending} onChange={() => void save(id)} />
          <span className="theme-choice-title">{name}<i aria-hidden="true"><Check size={14} strokeWidth={3} /></i></span>
          <span className="theme-colors" aria-hidden="true"><i /><i /><i /><i /><i /></span>
        </label>)}
    </div>
    {ink && <div className="settings-group-body">
      <SettingChoices<ThemePreset> id="ink-blue-mode" title="明暗模式" hint="仅墨蓝支持浅色和跟随系统。"
        options={modes} value={preset} disabled={!ready || pending} onChange={mode => void save(mode)} />
    </div>}
    {error && <ErrorNotice message={error} />}
  </section>;
}

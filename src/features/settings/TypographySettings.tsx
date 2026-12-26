import { useEffect, useState } from "react";
import { fontPresets, useTypography } from "../../app/TypographyProvider";
import { Select } from "../../components/Select";
import { SettingChoices, SettingLabel } from "./PreferenceGroup";
import { ErrorNotice } from "../../components/ErrorNotice";

export function TypographySettings() {
  const { value, save, error } = useTypography();
  const [available, setAvailable] = useState<boolean | null>(null);
  useEffect(() => {
    let disposed = false;
    setAvailable(null);
    if (value.font === "noto" && document.fonts) {
      void document.fonts.load('500 14px "ASMR Noto Sans SC"').then(
        faces => { if (!disposed) setAvailable(faces.length > 0); },
        () => { if (!disposed) setAvailable(false); },
      );
    } else if (value.font !== "noto" && typeof FontFace !== "undefined") {
      const preset = fontPresets.find(item => item.value === value.font)!;
      void Promise.all(preset.localNames.map(name => new FontFace("availability-probe", `local("${name}")`).load()
        .then(() => true, () => false))).then(results => { if (!disposed) setAvailable(results.some(Boolean)); });
    }
    return () => { disposed = true; };
  }, [value.font]);
  return <>
    <div className="settings-row">
      <SettingLabel htmlFor="interface-font" title="界面字体" hint="用于主窗口和灵动岛。" />
      <Select id="interface-font" value={value.font} options={fontPresets} onValueChange={font => {
        const preset = fontPresets.find(item => item.value === font);
        if (preset) save({ ...value, font: preset.value });
      }} />
    </div>
    <SettingChoices<400 | 500 | 600> id="interface-font-weight" title="正文粗细" hint="标题保持较粗的字重。"
      options={[[400, "标准"], [500, "中等"], [600, "加粗"]]} value={value.weight} onChange={weight => save({ ...value, weight })} />
    {available === false && <p className="text-secondary" role="status">{value.font === "noto" ? "内置字体加载失败，当前使用系统备用字体。" : "此字体未安装，当前使用备用简中字体。"}</p>}
    {error && <ErrorNotice message={error} />}
  </>;
}

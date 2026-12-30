import { Sparkles, AppWindow, AudioLines, Download, FolderOpen, Globe, HardDrive, Keyboard, Languages, Mic, Palette, RefreshCw, ShieldCheck, Wrench } from "lucide-react";

export const settingsSections = [
  { id: "appearance", members: ["appearance"], title: "外观与窗口", group: "界面与操作", icon: Palette, note: "自动保存" },
  { id: "desktop", members: ["desktop-island", "desktop-lyrics", "external-lyrics"], title: "桌面显示", group: "界面与操作", icon: AppWindow },
  { id: "shortcuts", members: ["shortcuts"], title: "快捷键", group: "界面与操作", icon: Keyboard },
  { id: "playback", members: ["file-preferences", "audio-engine"], title: "播放偏好", group: "收听与字幕", icon: AudioLines, note: "自动保存" },
  { id: "daily", members: ["daily"], title: "每日推荐", group: "收听与字幕", icon: Sparkles, note: "自动保存" },
  { id: "recognition", members: ["recognition"], title: "字幕识别", group: "收听与字幕", icon: Mic },
  { id: "translation", members: ["translation"], title: "字幕翻译", group: "收听与字幕", icon: Languages },
  { id: "library", members: ["storage-library"], title: "音频库", group: "媒体与连接", icon: FolderOpen },
  { id: "downloads", members: ["download-directory", "download-policy"], title: "离线下载", group: "媒体与连接", icon: Download },
  { id: "network", members: ["asmr-one-account", "network-online"], title: "网络与账号", group: "媒体与连接", icon: Globe },
  { id: "sync", members: ["device-sync", "backup-sync"], title: "同步与备份", group: "数据与系统", icon: RefreshCw },
  { id: "privacy", members: ["privacy"], title: "内容与隐私", group: "数据与系统", icon: ShieldCheck, note: "自动保存" },
  { id: "storage", members: ["storage-media", "storage-cache"], title: "存储与缓存", group: "数据与系统", icon: HardDrive },
  { id: "maintenance", members: ["updates", "cache-diagnostics"], title: "更新与诊断", group: "数据与系统", icon: Wrench },
];
export const settingsGroups = [...new Set(settingsSections.map(section => section.group))];

export function resolveSettingsSection(id: string) {
  if (id === "recognition-translation") return "recognition";
  return settingsSections.find(item => item.id === id || item.members.includes(id))?.id ?? "appearance";
}

export interface SettingsCategory { id: string; title: string; members: string[] }
export interface SettingsSearchEntry {
  key: string; label: string; path: string; category: string; keywords: string;
  element: HTMLElement; target: HTMLElement;
}

const aliases: Record<string, string> = {
  "lyrics-external": "外部歌词 本地歌词 歌词文件夹 字幕同步 OBS 文本 TXT 浏览器 透明网页 LRC LRCLIB HTTP JSON TTML WebSocket AMLL BrimDeck",
  "theme-preset": "主题 配色 色卡 墨蓝 深色 浅色 跟随系统 藤紫 莓粉 琥珀 烛光 深夜",
  "interface-font": "字体 简中 字形 黑体 Noto 微软雅黑 等线",
  "interface-font-weight": "字重 粗细 标准 中等 加粗",
  "subtitle-engine": "ASR Haas Kotoba Whisper 日语 模型 CPU",
  "recognition-model-heading": "模型管理 模型下载 模型安装 模型删除 运行库 CUDA",
  "subtitle-context": "initial_prompt 识别提示",
  "subtitle-glossary": "人名 词汇 术语 候选错词",
  "deepseek-prompt": "全局 prompt 附加翻译要求 提示词 风格 语气 称呼",
  "full-text-review": "全文校对并翻译 纠错",
  "translation-max-tokens": "输出长度上限 token",
  "ollama-thinking": "本地模型思考 Ollama",
  "deepseek-thinking": "DeepSeek 思考",
  "translation-provider": "OpenAI GPT Gemini Google 谷歌 DeepSeek Ollama 云端 本地 翻译",
  "openai-key": "OpenAI GPT API Key 密钥",
  "openai-model": "OpenAI GPT 模型",
  "gemini-key": "Google 谷歌 AI Studio 密钥",
  "setting-api": "镜像 网络 API",
  "setting-site-account": "asmrone asmr.one 账号登录 个人推荐",
  "setting-site-library-import": "asmrone asmr.one 同步收藏与播放列表 歌单 加入音频库",
};
const text = (node: Element | null) => node?.textContent?.replace(/\s+/g, " ").trim() ?? "";

/** Index labels and section names, never input values, keys, paths or user content. */
export function indexSettings(root: HTMLElement, categories: readonly SettingsCategory[]): SettingsSearchEntry[] {
  const entries: SettingsSearchEntry[] = [];
  const seen = new Set<HTMLElement>();
  root.querySelectorAll<HTMLElement>("label, .setting-label-help > span:first-child, .settings-row > span:first-child, h3, .settings-disclosure-title, [data-settings-search]").forEach(label => {
    if (label.closest("dialog, [role=dialog], .preference-choices, .theme-preset-grid, .storage-files")) return;
    const group = label.closest<HTMLElement>("[data-settings-group]")?.dataset.settingsGroup;
    const category = categories.find(item => item.members.includes(group ?? ""));
    if (!category) return;
    const row = label.closest<HTMLElement>(".settings-row, .shortcut-row, .theme-presets, .subtitle-preference-field, .settings-disclosure, .settings-group-card") ?? label;
    const forId = label.getAttribute("for");
    const control = forId ? document.getElementById(forId) : null;
    const heading = label.matches("h3, .settings-disclosure-title");
    const selected = row.matches(".preference-choice-row, .theme-presets") ? row.querySelector<HTMLElement>("input:checked") : null;
    const target = control ?? selected ?? (heading ? label.closest<HTMLElement>("button") ?? label
      : row.querySelector<HTMLElement>("input, textarea, button:not(.setting-help-button), [tabindex]")) ?? label;
    if (seen.has(target)) return;
    // A wrapping label can contain a text area: exclude its current text/value.
    const clone = label.cloneNode(true) as HTMLElement;
    clone.querySelectorAll("input, textarea, button, select").forEach(node => node.remove());
    const title = label.dataset.settingsSearch ?? text(clone);
    if (!title || title.length > 100) return;
    seen.add(target);
    const groups: string[] = [];
    let parent = label.parentElement;
    while (parent && parent !== root) {
      if (parent.matches(".settings-nested-group")) {
        const name = text(parent.querySelector(".recognition-model-summary strong"));
        if (name) groups.unshift(name);
      } else if (parent.matches(".settings-disclosure")) {
        const name = text(parent.querySelector(":scope > .settings-disclosure-trigger .settings-disclosure-title"));
        if (name && name !== title) groups.unshift(name);
      } else if (parent.matches(".settings-group-card")) {
        const name = text(parent.querySelector("h3"));
        if (name && name !== title) groups.unshift(name);
      }
      parent = parent.parentElement;
    }
    const path = [category.title, ...groups.filter(name => name !== category.title)].join(" › ");
    entries.push({ key: `${category.id}:${target.id || title}:${entries.length}`, label: title, path,
      category: category.id, keywords: `${title} ${path} ${label.dataset.keywords ?? ""} ${target.id} ${aliases[target.id] ?? ""}`.toLowerCase(),
      element: heading && !selected ? target : row, target });
  });
  return entries;
}

export function matchSettings(entries: SettingsSearchEntry[], query: string) {
  const terms = query.toLowerCase().trim().split(/\s+/).filter(Boolean);
  return terms.length ? entries.filter(entry => terms.every(term => entry.keywords.includes(term) || entry.keywords.replace(/\s+/g, "").includes(term)))
    .sort((a, b) => Number(a.target.matches("h3, .settings-disclosure-trigger")) - Number(b.target.matches("h3, .settings-disclosure-trigger"))) : [];
}

export function revealSetting(entry: SettingsSearchEntry) {
  if (entry.target.matches(".settings-disclosure-trigger[aria-expanded=false]")) entry.target.click();
  const parents: HTMLElement[] = [];
  for (let node = entry.target.parentElement; node; node = node.parentElement) {
    if (node.matches(".settings-disclosure")) parents.unshift(node);
  }
  for (const parent of parents) {
    parent.querySelector<HTMLButtonElement>(":scope > button[aria-expanded=false]")?.click();
  }
  return requestAnimationFrame(() => {
    entry.element.scrollIntoView?.({ block: "center", behavior: "auto" });
    const target = entry.target.matches(":disabled") ? entry.element : entry.target;
    if (!target.matches("input, textarea, button, a, [tabindex]")) target.tabIndex = -1;
    target.focus({ preventScroll: true });
  });
}

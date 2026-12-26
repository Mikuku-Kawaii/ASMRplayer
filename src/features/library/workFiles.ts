import type { DirectoryGroupOption } from "../../lib/api";

export const fileTypes = { image: "图片", text: "文本", video: "视频", other: "其他文件" } as const;
export type FileKind = keyof typeof fileTypes;
export interface WorkFile {
  id: string;
  path: string;
  kind: FileKind;
  size: number | null;
  local: boolean;
}
export interface WorkFiles {
  folders: string[];
  files: WorkFile[];
  partial: boolean;
}
export interface WorkFolder {
  name: string;
  path: string;
  audio?: DirectoryGroupOption;
  files: WorkFile[];
  children: WorkFolder[];
}

export const pathParts = (path: string) => path.split(/[\\/]/).filter(p => p && p !== ".");
export const fileName = (path: string) => pathParts(path).at(-1) || "根目录";
export const folderPath = (path: string) => pathParts(path).join("/");
const natural = new Intl.Collator("zh-CN", { numeric: true, sensitivity: "base" });

// Audio selection always keeps its original backend groupPath. The tree adds
// ancestors and non-audio leaves without manufacturing playback groups.
export function buildFolders(groups: DirectoryGroupOption[], data: WorkFiles) {
  const folders = new Map<string, WorkFolder>();
  const root: WorkFolder = { name: "根目录", path: "", children: [], files: [] };
  folders.set("", root);
  function ensure(parts: string[]) {
    let parent = root;
    for (const name of parts) {
      const path = parent.path ? parent.path + "/" + name : name;
      let item = folders.get(path);
      if (!item) {
        item = { name, path, children: [], files: [] };
        parent.children.push(item);
        folders.set(path, item);
      }
      parent = item;
    }
    return parent;
  }
  for (const group of groups) ensure(pathParts(group.groupPath)).audio = group;
  for (const path of data.folders) ensure(pathParts(path));
  for (const file of data.files) ensure(pathParts(file.path).slice(0, -1)).files.push(file);
  for (const item of folders.values()) {
    item.files.sort((a, b) => natural.compare(a.path, b.path));
    item.children.sort((a, b) => natural.compare(a.name, b.name));
  }
  return { folders, roots: root.files.length || root.audio ? [root] : root.children };
}

// Only present shortcuts between directories that differ in one explicit
// format component. Never merge unrelated folders or hide the real paths.
export function formatSiblings(groups: DirectoryGroupOption[], group?: DirectoryGroupOption) {
  if (!group || group.formats.length !== 1) return [];
  const parts = pathParts(group.groupPath);
  const at = parts.findIndex(part => part.toLowerCase() === group.formats[0]?.toLowerCase());
  if (at < 0) return [];
  const siblings = groups.filter(candidate => {
    const path = pathParts(candidate.groupPath);
    return candidate.formats.length === 1 && path.length === parts.length &&
      path.every((part, index) => index === at
        ? part.toLowerCase() === candidate.formats[0]?.toLowerCase()
        : part === parts[index]);
  });
  return siblings.length > 1 ? siblings : [];
}

export function decodeText(buffer: ArrayBuffer, encoding = "auto") {
  const data = new Uint8Array(buffer);
  if (encoding !== "auto") return new TextDecoder(encoding).decode(data);
  if (data[0] === 0xff && data[1] === 0xfe) return new TextDecoder("utf-16le").decode(data);
  if (data[0] === 0xfe && data[1] === 0xff) return new TextDecoder("utf-16be").decode(data);
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(data);
  } catch {
    try {
      return new TextDecoder("shift_jis", { fatal: true }).decode(data);
    } catch {
      return new TextDecoder("gb18030").decode(data);
    }
  }
}

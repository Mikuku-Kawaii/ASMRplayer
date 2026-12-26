import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import {
  ArrowLeft, ChevronRight, FileText, Film, Folder, FolderOpen, Images,
  ListTree, PanelLeftClose, PanelLeftOpen, RefreshCw, Search,
} from "lucide-react";
import { usePanelMotion, useSelectionMotion } from "../../components/useSurfaceMotion";
import { callCommand, normalizeAppError, type DirectoryGroupOption } from "../../lib/api";
import { WorkFileGrid } from "./WorkFileViewer";
import { buildFolders, fileName, fileTypes, folderPath, formatSiblings, pathParts, type WorkFiles, type WorkFolder } from "./workFiles";

const filters = { image: Images, text: FileText, video: Film };
type Category = keyof typeof filters;
type View = { kind: Category } | { path: string } | null;
const empty: WorkFiles = { folders: [], files: [], partial: false };

interface Props {
  workId: string;
  group?: DirectoryGroupOption;
  groups: DirectoryGroupOption[];
  focusVersionId?: string;
  onSelectGroup: (path: string) => void;
  children: (lead: ReactNode) => ReactNode;
}

function useWorkFiles(workId: string) {
  const [data, setData] = useState(empty);
  const [error, setError] = useState("");
  const [version, setVersion] = useState(0);
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    let active = true;
    setLoading(true);
    setError("");
    callCommand<WorkFiles>("list_work_files", { workId }).then(result => {
      if (active && Array.isArray(result?.files) && Array.isArray(result.folders)) setData(result);
    }).catch(reason => {
      if (active) setError(normalizeAppError(reason).message);
    }).finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [workId, version]);
  return { data, error, loading, refresh: () => setVersion(n => n + 1) };
}

function matches(folder: WorkFolder, query: string): boolean {
  return !query || (folder.path || folder.name).toLowerCase().includes(query)
    || folder.files.some(f => f.path.toLowerCase().includes(query))
    || folder.children.some(child => matches(child, query));
}

export function WorkFileBrowser({ workId, groups, group, focusVersionId, onSelectGroup, children }: Props) {
  const { data, loading, error, refresh } = useWorkFiles(workId);
  const { roots, folders } = useMemo(() => buildFolders(groups, data), [groups, data]);
  const [collapsed, setCollapsed] = useState(false);
  const [closed, setClosed] = useState<Set<string>>(() => new Set());
  const [search, setSearch] = useState("");
  const [view, setView] = useState<View>(null);
  const openButton = useRef<HTMLButtonElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const query = search.trim().toLowerCase();
  const audioPath = folderPath(group?.groupPath || "");
  const category = view && "kind" in view ? view.kind : undefined;
  const path = view && "path" in view ? view.path : audioPath;
  const folder = folders.get(path);
  const formats = useMemo(() => formatSiblings(groups, group), [groups, group]);
  const audioLabel = pathParts(audioPath)
    .filter(part => !group?.formats.some(format => format.toLowerCase() === part.toLowerCase()))
    .join(" / ") || (!audioPath ? "根目录" : "");
  const byKind = useMemo(() => ({
    image: data.files.filter(f => f.kind === "image"),
    text: data.files.filter(f => f.kind === "text"),
    video: data.files.filter(f => f.kind === "video"),
  }), [data]);
  const files = category ? byKind[category] : folder?.files ?? [];
  const showFiles = !!view || !groups.length;
  const visible = roots.filter(item => matches(item, query));
  const body = useRef<HTMLDivElement>(null);
  const section = showFiles ? (category ? "kind:" + category : "files:" + path) : "audio:" + audioPath;
  usePanelMotion(body, section);
  const formatMarker = useSelectionMotion(group?.groupPath);

  useEffect(() => { if (focusVersionId) setView(null); }, [focusVersionId]);
  function togglePanel() {
    const target = collapsed ? closeButton : openButton;
    setCollapsed(!collapsed);
    requestAnimationFrame(() => target.current?.focus({ preventScroll: true }));
  }
  function toggleBranch(key: string) {
    setClosed(old => {
      const next = new Set(old);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }
  function selectAudio(option: DirectoryGroupOption) {
    setView(null);
    onSelectGroup(option.groupPath);
    const next = folderPath(option.groupPath);
    setClosed(old => new Set([...old].filter(p => p && !next.startsWith(p + "/"))));
  }
  function selectFolder(item: WorkFolder) {
    if (item.audio) selectAudio(item.audio);
    else setView({ path: item.path });
  }
  function renderFolder(item: WorkFolder, depth: number): ReactNode {
    const branch = item.children.length > 0;
    const expanded = branch && (!!query || !closed.has(item.path));
    const containsSelection = !item.path || path.startsWith(item.path + "/");
    const active = !category && (item.path === path || (branch && !expanded && containsSelection));
    const count = item.audio?.trackCount || item.files.length;
    const Icon = active || expanded ? FolderOpen : Folder;
    const label = item.path || item.name;
    return <li key={item.path}>
      <div className="work-folder-row" data-current={active} style={{ paddingInlineStart: Math.min(depth, 4) * 16 + 6 }}>
        <button type="button" className="work-folder" title={label} aria-label={label}
          aria-pressed={active} onClick={() => selectFolder(item)}>
          <Icon size={17} aria-hidden="true" /><span>{item.name}</span>
          {count > 0 && <small>{count}</small>}
        </button>
        {branch && !query && <button type="button" className="work-branch"
          aria-label={(expanded ? "收起 " : "展开 ") + label} aria-expanded={expanded}
          onClick={() => toggleBranch(item.path)}>
          <ChevronRight size={15} />
        </button>}
      </div>
      {expanded && <ul>{item.children.filter(child => matches(child, query)).map(child => renderFolder(child, depth + 1))}</ul>}
    </li>;
  }

  const reveal = collapsed && <button type="button" ref={openButton} className="work-panel-toggle"
    aria-label="展开目录" title="展开目录" aria-expanded={false} aria-controls="work-directories"
    onClick={togglePanel}><PanelLeftOpen size={18} /></button>;
  const lead = <>
    {reveal}
    {collapsed && group && audioLabel && <strong className="work-current-path" title={audioPath}>{audioLabel}</strong>}
    {formats.length > 0 ? <div className="work-format-options" role="group" aria-label="音频格式">
      {formats.map(option => <button key={option.groupPath} type="button" title={option.groupPath}
        aria-pressed={option.groupPath === group?.groupPath}
        onClick={() => selectAudio(option)}>
        {option.groupPath === group?.groupPath && <i ref={formatMarker} aria-hidden="true" />}
        {option.formats[0]?.toUpperCase()}
      </button>)}
    </div> : !!group?.formats.length && <strong className="work-format">{group.formats.join(" / ").toUpperCase()}</strong>}
    {!!folder?.files.length && <button type="button" className="work-folder-files"
      onClick={() => setView({ path })}>文件 {folder.files.length}</button>}
  </>;

  return <section className="tracks-section work-browser" aria-label="作品音轨列表">
    <aside id="work-directories" role="group" aria-label="选择目录" hidden={collapsed} className="work-directories">
      <div className="work-directory-content">
        <div className="work-directory-header">
          <ListTree size={18} aria-hidden="true" /><strong>目录</strong><small>{folders.size - (roots[0]?.path === "" ? 0 : 1)}</small>
          <button type="button" className="work-panel-toggle" ref={closeButton} aria-label="收起目录"
            title="收起目录" aria-controls="work-directories" aria-expanded onClick={togglePanel}><PanelLeftClose size={18} /></button>
        </div>
        <label className="work-directory-search">
          <Search size={16} aria-hidden="true" /><input type="search" value={search} placeholder="搜索目录"
            aria-label="搜索目录或文件" onChange={e => setSearch(e.target.value)} />
        </label>
        <div className="work-categories">
          {(Object.keys(filters) as Category[]).map(kind => {
            const Icon = filters[kind];
            return <button type="button" key={kind} aria-pressed={kind === category}
              title={fileTypes[kind] + " · " + byKind[kind].length} disabled={!byKind[kind].length}
              onClick={() => setView({ kind })}><Icon size={15} aria-hidden="true" />{fileTypes[kind]}</button>;
          })}
        </div>
        {(error || data.partial) && <button className="work-retry" type="button" onClick={refresh}
          disabled={loading} title={error || "部分文件夹无法读取"}><RefreshCw size={14} />{error ? "文件未加载" : "部分文件缺失"}，重试</button>}
        {visible.length ? <ul className="work-tree">{visible.map(item => renderFolder(item, 0))}</ul>
          : <p className="work-folder-empty">{loading ? "正在读取目录…" : query ? "未找到匹配的目录" : "暂无目录"}</p>}
      </div>
    </aside>
    <div className="work-browser-body" ref={body}>
      {showFiles ? <>
        <div className="work-track-toolbar work-file-heading">
          {reveal}
          <strong title={category ? undefined : path}>{category ? fileTypes[category] : fileName(path)}</strong>
          <span>{files.length} 个文件</span>
          {group && <button type="button" onClick={() => setView(null)}><ArrowLeft size={16} />返回音轨</button>}
        </div>
        {!category && !!folder?.children.length && <div className="work-subfolders">
          {folder.children.map(item => <button type="button" key={item.path} title={item.path}
            onClick={() => selectFolder(item)}><Folder size={17} /><span>{item.name}</span></button>)}
        </div>}
        {files.length ? <WorkFileGrid files={files} key={category || path} />
          : (!folder?.children.length || category) && <p className="work-folder-empty">{loading ? "正在读取文件…" : "此处没有文件"}</p>}
      </> : children(lead)}
    </div>
  </section>;
}

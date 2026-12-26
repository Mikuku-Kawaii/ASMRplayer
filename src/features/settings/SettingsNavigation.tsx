import { useEffect, useRef, useState, type RefObject } from "react";
import { Search, X } from "lucide-react";
import { Select } from "../../components/Select";
import { useSelectionMotion } from "../../components/useSurfaceMotion";
import { settingsGroups, settingsSections } from "./settingsCategories";
import { SettingsSearchResults } from "./SettingsSearchResults";
import type { SettingsSearchEntry } from "./settingsSearch";

interface NavigationProps {
  section: string;
  search: string;
  setSearch: (query: string) => void;
  navigate: (id: string) => void;
  onResult: (item: SettingsSearchEntry) => void;
  panels: RefObject<HTMLDivElement>;
}

export function SettingsNavigation({ section, search, setSearch, navigate, onResult, panels }: NavigationProps) {
  const field = useRef<HTMLInputElement>(null);
  const box = useRef<HTMLDivElement>(null);
  const nav = useRef<HTMLElement>(null);
  const marker = useSelectionMotion(section);
  const [expanded, setExpanded] = useState(true);
  const open = expanded && !!search.trim();

  useEffect(() => {
    const current = nav.current?.querySelector<HTMLElement>("[aria-current]");
    current?.scrollIntoView?.({ block: "nearest" });
  }, [section]);

  useEffect(() => {
    const keyboard = (e: KeyboardEvent) => {
      if (e.defaultPrevented || e.isComposing || e.ctrlKey || e.metaKey || e.altKey || e.key !== "/") return;
      if (document.querySelector('dialog[open], [aria-modal=true]') ||
          (e.target instanceof Element && e.target.closest('input, textarea, select, [contenteditable=true], [role=listbox], [data-shortcut-editor]'))) return;
      e.preventDefault();
      field.current?.focus();
      field.current?.select();
      setExpanded(true);
    };
    document.addEventListener("keydown", keyboard);
    return () => document.removeEventListener("keydown", keyboard);
  }, []);

  useEffect(() => {
    if (!open) return;
    const outside = (e: Event) => {
      if (e.target instanceof Node && !box.current?.contains(e.target)) setExpanded(false);
    };
    document.addEventListener("pointerdown", outside);
    document.addEventListener("focusin", outside);
    return () => {
      document.removeEventListener("pointerdown", outside);
      document.removeEventListener("focusin", outside);
    };
  }, [open]);

  const clear = () => { setSearch(""); field.current?.focus(); };
  return <div className="settings-sidebar">
    <header className="settings-page-header">
      <h2>设置</h2>
      <div className="settings-finder" ref={box} onKeyDown={event => {
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (event.key === "Escape") {
          event.preventDefault(); event.stopPropagation(); clear();
          return;
        }
        const first = box.current?.querySelector<HTMLButtonElement>(".settings-search-result");
        if (event.target === first && event.key === "ArrowUp") { event.preventDefault(); field.current?.focus(); }
        if (event.target !== field.current || !open || !["Enter", "ArrowDown"].includes(event.key)) return;
        event.preventDefault();
        if (event.key === "Enter") first?.click(); else first?.focus();
      }}>
        <div className="settings-search">
          <Search size={16} aria-hidden="true" />
          <input ref={field} type="search" aria-label="搜索设置" aria-keyshortcuts="/" placeholder="搜索设置" value={search}
            aria-controls={open ? "settings-results" : undefined}
            onChange={e => { setSearch(e.target.value); setExpanded(true); }}
            onClick={() => setExpanded(true)} onFocus={() => setExpanded(true)} />
          {search ? <button type="button" aria-label="清除设置搜索" onClick={clear}><X size={15} /></button> : <kbd aria-hidden="true">/</kbd>}
        </div>
        {open && <SettingsSearchResults root={panels} categories={settingsSections} query={search} onSelect={onResult} />}
      </div>
      <div className="settings-category-compact">
        <label htmlFor="settings-category">设置分类</label>
        <Select id="settings-category" value={section} options={settingsSections.map(item => ({ value: item.id, label: item.title }))} onValueChange={navigate} />
      </div>
    </header>
    <nav ref={nav} className="settings-category-nav" aria-label="设置分类">
      {settingsGroups.map(group => <div className="settings-nav-group" key={group}>
        <p className="settings-nav-group-label">{group}</p>
        {settingsSections.filter(item => item.group === group).map(({id, title, icon: Icon}) =>
          <button key={id} type="button" aria-current={section === id ? "page" : undefined} onClick={() => navigate(id)}>
            {section === id && <i ref={marker} className="settings-nav-mark" aria-hidden="true" />}
            <Icon size={17} aria-hidden="true" />{title}
          </button>)}
      </div>)}
    </nav>
  </div>;
}

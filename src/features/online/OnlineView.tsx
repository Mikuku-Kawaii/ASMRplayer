import { PlaylistMenuItem } from "../player/PlaylistPicker";
import { WorkCardBody, useGridDensity, CardSkeletons } from "../../components/WorkCard";
import { ErrorNotice } from "../../components/ErrorNotice";
import { Select } from "../../components/Select";
import { ContextMenu } from "../../components/ContextMenu";
import { Toast } from "../../components/Toast";
import React, { useEffect, useRef, useState, useCallback } from "react";
import {
  Search,
  ChevronRight,
  ChevronLeft,
  ChevronsLeft,
  ChevronsRight,
  RefreshCw,
  Download,
  FolderTree,
  Bookmark,
  Heart,
  Eye,
  EyeOff,
} from "lucide-react";
import {
  ProviderWork,
  OnlineWorksPage,
  RecommendationIdentity,
  WorkDetailDto,
  DownloadPreviewDto,
  DownloadTaskDto,
  callCommand,
  normalizeAppError,
  AppError,
  OnlineFilter,
} from "../../lib/api";
import { DownloadTaskModal } from "../../components/DownloadTaskModal";
import { OnlineFilters, OnlineFilterSummary } from "./OnlineFilters";
import { useNsfwSetting } from "../settings/useNsfwSetting";

interface OnlineSearchState {
  keyword: string;
  committedKeyword: string;
}

export interface OnlineFilterState {
  order: string;
  sort: string;
  subtitleOnly: boolean;
  filters: OnlineFilter[];
}

interface OnlineViewProps {
  savedPage?: number;
  onPageChange?: (page: number) => void;
  filterState?: OnlineFilterState;
  onFilterStateChange?: React.Dispatch<React.SetStateAction<OnlineFilterState>>;
  searchState?: OnlineSearchState;
  onSearchStateChange?: React.Dispatch<React.SetStateAction<OnlineSearchState>>;
  externalSearch?: { keyword: string; seq: number } | null;
  onExternalSearchHandled?: (seq: number) => void;
  canReturnToDetail?: boolean;
  onReturnToDetail?: () => void;
  onOpenWorkDetail: (workId: string, online?: boolean) => void;
  onOpenDownloads?: () => void;
  onOpenSiteAccount?: () => void;
  onError: (err: AppError) => void;
}

interface OnlineContextMenuState {
  work: ProviderWork;
  x: number;
  y: number;
}

export const OnlineView: React.FC<OnlineViewProps> = ({
  savedPage,
  onPageChange,
  filterState,
  onFilterStateChange,
  searchState,
  onSearchStateChange,
  externalSearch,
  onExternalSearchHandled,
  canReturnToDetail,
  onReturnToDetail,
  onOpenWorkDetail,
  onOpenDownloads,
  onOpenSiteAccount,
  onError,
}) => {
  const [localSearch, setLocalSearch] = useState<OnlineSearchState>({ keyword: "", committedKeyword: "" });
  const { keyword, committedKeyword } = searchState ?? localSearch;
  const setSearch = onSearchStateChange ?? setLocalSearch;
  const setKeyword = (value: string) => setSearch(previous => ({ ...previous, keyword: value,
    // Clearing the input also clears the applied query, so navigating cannot revive it.
    committedKeyword: value.trim() ? previous.committedKeyword : "" }));
  const setCommittedKeyword = (value: string) => setSearch(previous => ({ ...previous, committedKeyword: value }));
  // Default to "popular" so asmr.one popular works load immediately
  const [localFilters, setLocalFilters] = useState<OnlineFilterState>({ order: "popular", sort: "desc", subtitleOnly: false, filters: [] });
  const { order, sort, subtitleOnly, filters } = filterState ?? localFilters;
  const setFilterState = onFilterStateChange ?? setLocalFilters;
  const setOrder = (value: string) => setFilterState(previous => ({ ...previous, order: value }));
  const setSort = (value: string) => setFilterState(previous => ({ ...previous, sort: value }));
  const setSubtitleOnly = (value: boolean) => setFilterState(previous => ({ ...previous, subtitleOnly: value }));
  const setFilters: React.Dispatch<React.SetStateAction<OnlineFilter[]>> = update => setFilterState(previous => ({
    ...previous, filters: typeof update === "function" ? update(previous.filters) : update,
  }));
  const [nsfwSetting, setNsfwEnabled, filterReady] = useNsfwSetting();
  const nsfwEnabled = nsfwSetting ?? false;
  const [nsfwSaving, setNsfwSaving] = useState(false);
  const [localPage, setLocalPage] = useState(1);
  const page = savedPage ?? localPage;
  const setPage = onPageChange ?? setLocalPage;
  const pageRef = useRef(page);
  pageRef.current = page;
  const [jumpPage, setJumpPage] = useState("");

  const [works, setWorks] = useState<ProviderWork[]>([]);
  const [recommendationIdentity, setRecommendationIdentity] = useState<RecommendationIdentity | null>(null);
  const [totalCount, setTotalCount] = useState(0);
  const [loading, setLoading] = useState(true);
  const [hasShownResults, setHasShownResults] = useState(false);
  const { density, control } = useGridDensity();
  const [queryError, setQueryError] = useState<AppError | null>(null);

  const [downloadingId, setDownloadingId] = useState<string | null>(null);
  const affinityPending = useRef(false);
  const [addingTo, setAddingTo] = useState<"collected" | "favorite" | null>(null);
  const [affinityNotice, setAffinityNotice] = useState<string | null>(null);
  const [dlPreview, setDlPreview] = useState<DownloadPreviewDto | null>(null);
  const [dlSelectedIds, setDlSelectedIds] = useState<Record<string, boolean>>(
    {}
  );
  const [pageSize, setPageSize] = useState(12);
  const [contextMenu, setContextMenu] = useState<OnlineContextMenuState | null>(
    null
  );

  // Sync external CV / Tag search keyword when triggered from WorkDetailView
  useEffect(() => {
    if (externalSearch && externalSearch.seq > 0) {
      setSearch({ keyword: externalSearch.keyword, committedKeyword: externalSearch.keyword });
      setPage(1);
      onExternalSearchHandled?.(externalSearch.seq);
    }
  }, [externalSearch, onExternalSearchHandled, setSearch, setPage]);

  // Request sequence guard so late responses from older queries/pages never overwrite newer pages
  const reqSeqRef = useRef(0);
  const pageElement = useRef<HTMLDivElement>(null);

  const fetchPage = useCallback(
    async (targetPage: number, resetScroll = true) => {
      const mySeq = ++reqSeqRef.current;
      const main = pageElement.current?.closest(".main-content");
      if (resetScroll && main && pageElement.current?.offsetWidth) main.scrollTop = 0;
      setLoading(true);
      setQueryError(null);
      setPage(targetPage);
      setWorks([]);
      setRecommendationIdentity(null);
      setTotalCount(0);
      setContextMenu(null);
      try {
        const query = async (requestedPage: number) => committedKeyword.trim() || filters.length > 0
          ? await callCommand<OnlineWorksPage>("search_online_works", {
              keyword: committedKeyword.trim(),
              page: requestedPage,
              order,
              sort,
              subtitleOnly,
              filters,
            })
          : await callCommand<OnlineWorksPage>("browse_online_works", {
              page: requestedPage,
              order,
              sort,
              subtitleOnly,
            });
        let res = await query(targetPage);
        if (reqSeqRef.current !== mySeq) return;
        const lastPage = Math.max(1, Math.ceil(res.totalCount / Math.max(1, res.pageSize)));
        if (targetPage > lastPage) res = await query(lastPage);

        // Ignore stale response if a newer query/page was triggered
        if (reqSeqRef.current !== mySeq) {
          return;
        }

        setTotalCount(res.totalCount);
        setPage(res.page);
        setJumpPage("");
        if (res.pageSize > 0) {
          setPageSize(res.pageSize);
        }
        setWorks(res.items);
        setHasShownResults(true);
        setRecommendationIdentity(res.recommendationIdentity ?? null);
      } catch (e) {
        if (reqSeqRef.current === mySeq) {
          setQueryError(normalizeAppError(e));
        }
      } finally {
        if (reqSeqRef.current === mySeq) {
          setLoading(false);
        }
      }
    },
    [committedKeyword, order, sort, subtitleOnly, filters, setPage]
  );

  const previousQuery = useRef<string | null>(null);
  const previousNsfw = useRef<boolean | null>(null);
  const lastRequest = useRef<string | null>(null);
  useEffect(() => () => { ++reqSeqRef.current; lastRequest.current = null; }, []);
  useEffect(() => {
    // Wait for the initial filter instead of fetching twice when the saved mode is on.
    if (!filterReady) return;
    if (nsfwSaving) { lastRequest.current = null; ++reqSeqRef.current; return; }
    const query = JSON.stringify([committedKeyword, order, sort, subtitleOnly, filters]);
    const request = JSON.stringify([query, nsfwEnabled]);
    if (lastRequest.current === request) { previousNsfw.current = nsfwSetting; return; }
    lastRequest.current = request;
    const changed = (previousQuery.current !== null && previousQuery.current !== query)
      || (previousNsfw.current !== null && previousNsfw.current !== nsfwEnabled);
    previousQuery.current = query;
    previousNsfw.current = nsfwSetting;
    // On entry usePageScroll has already restored the last reading position.
    void fetchPage(changed ? 1 : pageRef.current, changed);
  }, [fetchPage, filterReady, nsfwSaving, nsfwEnabled, nsfwSetting, committedKeyword, order, sort, subtitleOnly, filters]);

  const handleSearchSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    if (keyword.trim() !== committedKeyword) setCommittedKeyword(keyword.trim());
    else if (filterReady && !nsfwSaving) void fetchPage(1);
  };

  const addFilter = (kind: OnlineFilter["kind"], value: string) => {
    setFilters(current => current.length >= 12 || (kind === "tag" && current.filter(f => f.kind === "tag").length >= 5) || current.some(f => f.kind === kind && f.value === value && !f.exclude)
      ? current : [...current, { kind, value, exclude: false }]);
  };

  const clearKeyword = () => { setKeyword(""); setCommittedKeyword(""); };

  const handleSelectCategory = (nextOrder: string) => {
    setOrder(nextOrder);
    setSort("desc");
  };

  const handleToggleNsfwMode = async () => {
    if (nsfwSaving) return;
    const nextVal = !nsfwEnabled;
    setNsfwSaving(true);
    setLoading(true);
    ++reqSeqRef.current;
    setWorks([]);
    setTotalCount(0);
    try {
      setNsfwEnabled(await callCommand<boolean>("set_nsfw_enabled", { enabled: nextVal }));
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setNsfwSaving(false);
    }
  };

  const handleOpenOnlineWork = (idOrRj: string) => {
    if (!idOrRj.trim()) return;
    setContextMenu(null);
    onOpenWorkDetail(idOrRj.trim(), true);
  };

  const handleAddWork = async (work: ProviderWork, destination: "collected" | "favorite") => {
    if (affinityPending.current) return;
    affinityPending.current = true;
    setAddingTo(destination);
    setAffinityNotice(null);
    try {
      // Resolve the host identity and read saved state before using the existing toggle API.
      const detail = await callCommand<WorkDetailDto>("open_online_work", { workIdOrRj: work.sourceWorkId });
      const alreadyAdded = destination === "collected" ? detail.isCollected : detail.isFavorite;
      if (!alreadyAdded) {
        const added = await callCommand<boolean>(destination === "collected" ? "toggle_collected" : "toggle_favorite", { workId: detail.id });
        if (!added) throw new Error("作品状态已变化，请重新尝试加入");
      }
      const target = destination === "collected" ? "音频库" : "我的喜欢";
      setAffinityNotice(`${alreadyAdded ? "已在" : "已加入"}${target}：${work.title}`);
      setContextMenu(current => current?.work.sourceWorkId === work.sourceWorkId ? null : current);
    } catch (error) {
      onError(normalizeAppError(error));
    } finally {
      affinityPending.current = false;
      setAddingTo(null);
    }
  };

  const handleOpenDownloadModal = async (w: ProviderWork) => {
    if (downloadingId) return;
    setContextMenu(null);
    setDownloadingId(w.sourceWorkId);
    try {
      const detail = await callCommand<WorkDetailDto>("open_online_work", {
        workIdOrRj: w.sourceWorkId,
      });
      const prev = await callCommand<DownloadPreviewDto>(
        "prepare_work_download",
        {
          workId: detail.id,
          rjOrId: w.sourceWorkId,
        }
      );
      setDlPreview(prev);
      const nextSel: Record<string, boolean> = {};
      for (const item of prev.items) {
        if (!item.alreadyDownloaded && !item.alreadyQueued) {
          nextSel[item.sourceId] = true;
        }
      }
      setDlSelectedIds(nextSel);
    } catch (e) {
      onError(normalizeAppError(e));
    } finally {
      setDownloadingId(null);
    }
  };

  const handleConfirmDownloadModal = async () => {
    if (!dlPreview) return;
    const sourceIds = Object.entries(dlSelectedIds)
      .filter(([, checked]) => checked)
      .map(([id]) => id);
    if (sourceIds.length === 0) return;
    try {
      await callCommand<DownloadTaskDto[]>("enqueue_downloads", {
        workId: dlPreview.workId,
        sourceIds,
      });
      setDlPreview(null);
      onOpenDownloads?.();
    } catch (e) {
      onError(normalizeAppError(e));
    }
  };

  const categories = [
    { key: "popular", label: "热门作品" },
    { key: "recommend", label: "推荐作品" },
    { key: "dl_count", label: "销量榜" },
    { key: "rate_average_2dp", label: "好评榜" },
    { key: "create_date", label: "最新收录" },
    { key: "release", label: "最新发售" },
    { key: "review_count", label: "热议榜" },
  ];

  const totalPages = Math.max(1, Math.ceil(totalCount / Math.max(1, pageSize)));
  const targetPage = Number(jumpPage);
  const canJump = /^\d+$/.test(jumpPage) && Number.isSafeInteger(targetPage)
    && targetPage >= 1 && targetPage <= totalPages && targetPage !== page;
  const fixedOrder = order === "recommend" || (order === "popular" && !committedKeyword.trim() && filters.length === 0);
  const sortHint = fixedOrder ? "当前作品按来源提供的顺序展示" : undefined;

  return (
    <div ref={pageElement} className="page-container online-page" data-density={density}>
      {/* M3 Top App Bar */}
      <header className="top-app-bar" aria-label="在线浏览顶栏">
        <div className="top-bar-primary-row">
          <div className="top-bar-title-group">
            <h2 className="top-bar-title">在线浏览</h2>
            <span className="top-bar-count" aria-busy={loading}>
              {!loading && !queryError && <span className="ui-tag-label">共 {totalCount} 部作品</span>}
            </span>
          </div>

          <div className="toolbar-actions">
            {control}
            {canReturnToDetail && onReturnToDetail && (
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                onClick={onReturnToDetail}
              >
                <span>返回原作品详情</span>
              </button>
            )}
            {committedKeyword && (
              <button
                type="button"
                className="btn btn-ghost btn-sm"
                onClick={() => {
                  setKeyword("");
                  setCommittedKeyword("");
                }}
              >
                清除搜索
              </button>
            )}
            <button
              type="button"
              className="btn-icon"
              onClick={() => void fetchPage(page)}
              disabled={loading || nsfwSaving} aria-busy={loading}
              aria-label="刷新在线作品列表"
              title="刷新"
            >
              <RefreshCw size={15} />
            </button>
          </div>
        </div>

        <div className="top-bar-controls-row">
          <form onSubmit={handleSearchSubmit} className="search-input-wrap online-search-form">
            <Search size={15} className="text-muted" />
            <input
              type="text"
              className="input-text"
              placeholder="搜索关键词、作品编号、声优或标签"
              aria-label="搜索在线作品"
              maxLength={200}
              pattern="[^$\u0000-\u001f\u007f]*"
              title="输入关键词；声优、社团和标签组合请使用筛选面板"
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
            />
            <button type="submit" className="btn btn-sm online-search-submit" aria-label="搜索" title="搜索" disabled={nsfwSaving}>
              <ChevronRight size={22} aria-hidden="true" />
            </button>
          </form>
          <div className="filter-controls-group">
            <OnlineFilters filters={filters} onChange={setFilters} subtitleOnly={subtitleOnly} onSubtitleChange={setSubtitleOnly} />
            <button
              type="button"
              className={`btn-chip ${nsfwEnabled ? "active btn-chip-nsfw" : ""}`}
              aria-label="切换全年龄或NSFW模式"
              aria-pressed={nsfwEnabled ?? false}
              disabled={!filterReady || nsfwSaving}
              onClick={() => void handleToggleNsfwMode()}
              title={
                nsfwEnabled
                  ? "当前已开启 NSFW 模式（展示包含 R18 在内的全部作品，点击切换为全年龄过滤）"
                  : "当前为全年龄模式，点击开启 NSFW 完整展示"
              }
            >
              {nsfwEnabled ? <Eye size={13} /> : <EyeOff size={13} />}
              <span>{nsfwEnabled ? "NSFW 已开启" : "全年龄过滤"}</span>
            </button>

            <span title={sortHint}>
              <Select
                size="compact"
                variant="chip"
                aria-label="排序方向"
                disabled={fixedOrder}
                aria-description={sortHint}
                value={fixedOrder ? "default" : sort}
                onValueChange={setSort}
                options={fixedOrder ? [{ value: "default", label: "默认排序" }] : [{ value: "desc", label: "降序" }, { value: "asc", label: "升序" }]}
              />
            </span>
          </div>
        </div>
      </header>

      <div className="online-category-bar">
        <div className="category-chips-group" role="tablist" aria-label="在线作品榜单分类">
          {categories.map((cat, i) => <button key={cat.key} type="button" role="tab" aria-selected={order === cat.key}
            className={i >= 3 ? "rank-extra" : ""} onClick={() => handleSelectCategory(cat.key)}>
            {cat.label}
          </button>)}
        </div>
        <div className="more-rankings">
          <Select size="compact" variant="chip" aria-label="更多榜单" placeholder="更多"
            value={order} onValueChange={handleSelectCategory}
            options={categories.slice(3).map(cat => ({ value: cat.key, label: cat.label }))} />
        </div>
      </div>

      <OnlineFilterSummary filters={filters} onChange={setFilters} keyword={committedKeyword}
        subtitleOnly={subtitleOnly} onClearKeyword={clearKeyword} onClearSubtitle={() => setSubtitleOnly(false)}
        onReset={() => { clearKeyword(); setFilters([]); setSubtitleOnly(false); }} />

      {order === "recommend" && <div className="online-recommendation-account">
        {recommendationIdentity && <span>{recommendationIdentity.kind === "guest"
          ? "访客推荐"
          : recommendationIdentity.name ? `账号推荐 · ${recommendationIdentity.name}` : "账号推荐"}</span>}
        {onOpenSiteAccount && <button type="button" className="btn btn-ghost btn-sm" onClick={onOpenSiteAccount}>
          {recommendationIdentity?.kind === "account" ? "管理站点账号" : "登录 asmr.one"}</button>}
      </div>}

      <div className="online-results" data-page-content={hasShownResults}>
        {queryError && <ErrorNotice message={[queryError.message, queryError.hint].filter(Boolean).join(" ")}>
          <button type="button" className="btn btn-secondary btn-sm" disabled={loading || nsfwSaving}
            onClick={() => void fetchPage(page)}>重试查询</button>
        </ErrorNotice>}

        {loading && !works.length ? <CardSkeletons online /> : works.length === 0 && !queryError ? (
          <div className="empty-state-box">
            <h3>未找到匹配的在线作品</h3>
            <p>尝试移除部分条件，或更换关键词后重新搜索。</p>
            {committedKeyword || filters.length || subtitleOnly
              ? <button type="button" className="btn btn-secondary" onClick={() => { clearKeyword(); setFilters([]); setSubtitleOnly(false); }}>清除搜索和筛选</button>
              : <button type="button" className="btn btn-secondary" onClick={() => void fetchPage(1)}>重新加载</button>}
          </div>
        ) : (
          <>
            <div className="work-grid online-work-grid" aria-busy={loading} aria-label="在线作品结果">
              {works.slice(0, 12).map((w) => (
                <article
                  key={w.sourceWorkId}
                  className="work-card"
                  tabIndex={0}
                  onKeyDown={(e) => {
                    if (e.target !== e.currentTarget) return;
                    if (e.key === "ContextMenu" || (e.shiftKey && e.key === "F10")) {
                      e.preventDefault();
                      const rect = e.currentTarget.getBoundingClientRect();
                      setContextMenu({ work: w, x: rect.left + 16, y: rect.top + 16 });
                    } else if (e.key === "Enter" || e.key === " ") {
                      e.preventDefault();
                      void handleOpenOnlineWork(w.sourceWorkId);
                    }
                  }}
                  onClick={() => void handleOpenOnlineWork(w.sourceWorkId)}
                  onContextMenu={(e) => {
                    e.preventDefault();
                    e.stopPropagation();
                    setContextMenu({ work: w, x: e.clientX, y: e.clientY });
                  }}
                >
                  <WorkCardBody work={w} onVoice={name => addFilter("voiceActor", name)}
                    onTag={tag => addFilter("tag", tag)} />
                </article>
              ))}
            </div>

            {totalCount > 0 && (
              <nav className="pagination-row online-pagination" aria-label="在线作品分页">
                <button type="button" className="btn btn-secondary btn-sm" disabled={loading || page <= 1}
                  onClick={() => void fetchPage(1)}><ChevronsLeft size={14} aria-hidden="true" /><span className="ui-icon-label">首页</span></button>
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  disabled={loading || page <= 1}
                  onClick={() => void fetchPage(page - 1)}
                >
                  <ChevronLeft size={14} aria-hidden="true" /><span className="ui-icon-label">上一页</span>
                </button>
                <span className="tabular-nums text-muted" style={{ padding: "0 12px" }}>
                  第 {page} / {totalPages} 页
                </span>
                <button
                  type="button"
                  className="btn btn-secondary btn-sm"
                  disabled={loading || page >= totalPages}
                  onClick={() => void fetchPage(page + 1)}
                >
                  <span className="ui-icon-label">下一页</span><ChevronRight size={14} aria-hidden="true" />
                </button>
                <button type="button" className="btn btn-secondary btn-sm" disabled={loading || page >= totalPages}
                  onClick={() => void fetchPage(totalPages)}><span className="ui-icon-label">尾页</span><ChevronsRight size={14} aria-hidden="true" /></button>
                <form className="online-page-jump" onSubmit={event => { event.preventDefault(); if (!loading && canJump) void fetchPage(targetPage); }}>
                  <label htmlFor="online-jump-page">跳至</label>
                  <input id="online-jump-page" className="input-text tabular-nums" type="text" inputMode="numeric" pattern="[0-9]+"
                    aria-label="跳转页码" title={`输入 1 至 ${totalPages} 的整数页码`} placeholder="页码" value={jumpPage}
                    disabled={loading} onChange={event => setJumpPage(event.target.value)} />
                  <span>页</span>
                  <button type="submit" className="btn btn-secondary btn-sm" disabled={loading || !canJump}>跳转</button>
                </form>
              </nav>
            )}
          </>
        )}
      </div>

      {/* 在线作品卡片右键菜单 */}
      {affinityNotice && <Toast message={affinityNotice} onClose={() => setAffinityNotice(null)} />}
      {contextMenu && (
        <ContextMenu x={contextMenu.x} y={contextMenu.y} label="在线作品操作菜单" onClose={() => setContextMenu(null)}>
            <div className="m3-context-menu-header">
              <div className="m3-context-menu-title">
                {contextMenu.work.title}
              </div>
              <div className="m3-context-menu-sub">
                {contextMenu.work.rjCode ?? `ID: ${contextMenu.work.sourceWorkId}`}
              </div>
            </div>

            <button
              type="button"
              className="m3-menu-item"
              role="menuitem"
              onClick={() =>
                void handleOpenOnlineWork(contextMenu.work.sourceWorkId)
              }
            >
              <FolderTree size={15} />
              <span>打开作品详情</span>
            </button>

            <PlaylistMenuItem target={{ sourceWorkId: contextMenu.work.sourceWorkId }} onClose={() => setContextMenu(null)} />

            <button type="button" className="m3-menu-item" role="menuitem" disabled={addingTo !== null}
              onClick={() => void handleAddWork(contextMenu.work, "collected")}>
              <Bookmark size={15} aria-hidden="true" />
              <span>{addingTo === "collected" ? "正在加入音频库…" : "加入音频库"}</span>
            </button>
            <button type="button" className="m3-menu-item" role="menuitem" disabled={addingTo !== null}
              onClick={() => void handleAddWork(contextMenu.work, "favorite")}>
              <Heart size={15} aria-hidden="true" />
              <span>{addingTo === "favorite" ? "正在加入我的喜欢…" : "加入我的喜欢"}</span>
            </button>

            <button
              type="button"
              className="m3-menu-item"
              role="menuitem"
              onClick={() =>
                void handleOpenDownloadModal(contextMenu.work)
              }
            >
              <Download size={15} />
              <span>创建下载任务…</span>
            </button>
        </ContextMenu>
      )}

      {dlPreview && (
        <DownloadTaskModal
          preview={dlPreview}
          selectedIds={dlSelectedIds}
          onChangeSelectedIds={setDlSelectedIds}
          onConfirm={() => void handleConfirmDownloadModal()}
          onClose={() => setDlPreview(null)}
        />
      )}
    </div>
  );
};

import { callCommand, type CollectionFilters, type WorkSummary } from "../../lib/api";
import { matchesLibraryTags } from "./LibraryFilters";

export interface LibraryQuery {
  filterMode: "all" | "local" | "favorites" | "recent";
  searchQuery: string;
  selectedTags: string[];
  collectionFilters: CollectionFilters | null;
}

export async function listLibraryWorks({ filterMode, searchQuery, selectedTags, collectionFilters }: LibraryQuery) {
  const list = collectionFilters ? await callCommand<WorkSummary[]>("query_smart_collection", {
    filters: { ...collectionFilters, keyword: searchQuery.trim(), tags: selectedTags,
      ...(filterMode === "favorites" ? { collected: null, favorite: true } : {}) },
  }) : await callCommand<WorkSummary[]>("list_works", {
    filter: filterMode,
    search: searchQuery.trim() || null,
  });
  return selectedTags.length ? list.filter(work => matchesLibraryTags(work, selectedTags)) : list;
}

export interface LibraryEntry {
  request: Promise<WorkSummary[]>;
  results?: WorkSummary[];
}

// Keep the previous frame for a quick local read. A slow read continues in
// the destination with its normal loading UI, using the very same request.
export async function prepareLibraryEntry(query: LibraryQuery): Promise<LibraryEntry> {
  const request = listLibraryWorks(query);
  let timer: number | undefined;
  try {
    const results = await Promise.race([
      request,
      new Promise<undefined>(resolve => { timer = window.setTimeout(resolve, 100); }),
    ]);
    return { request, results };
  } catch {
    // LibraryView handles errors and retry, including for a fast rejection.
    return { request };
  } finally {
    window.clearTimeout(timer);
  }
}

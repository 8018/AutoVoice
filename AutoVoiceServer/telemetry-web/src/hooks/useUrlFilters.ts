import { useCallback, useMemo, useSyncExternalStore } from "react";
import {
  DEFAULT_FILTERS,
  applyFilterPatch,
  filtersToSearch,
  parseUrlFilters,
  type UrlFilters,
} from "../lib/filters";

const listeners = new Set<() => void>();

function emit(): void {
  for (const listener of [...listeners]) listener();
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  const onPop = () => listener();
  window.addEventListener("popstate", onPop);
  return () => {
    listeners.delete(listener);
    window.removeEventListener("popstate", onPop);
  };
}

function getSnapshot(): string {
  return window.location.search;
}

function getServerSnapshot(): string {
  return "";
}

function urlFor(search: string): string {
  return `${window.location.pathname}${search ? `?${search}` : ""}${window.location.hash}`;
}

function writeUrl(search: string, mode: "push" | "replace"): void {
  const target = urlFor(search);
  const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
  if (target === current) return;
  if (mode === "replace") window.history.replaceState(null, "", target);
  else window.history.pushState(null, "", target);
  emit();
}

export interface SetFiltersOptions {
  replace?: boolean;
}

export interface UrlFilterActions {
  /** Applies a partial patch; pushes a history entry so browser back/forward works. */
  setFilters: (patch: Partial<UrlFilters>, options?: SetFiltersOptions) => void;
  /** Clears the exploration scope while keeping the current tab and compare slices. */
  resetScope: () => void;
  /** Canonical absolute URL for the current filters (never contains an access token). */
  shareUrl: () => string;
  filters: UrlFilters;
}

export function readShareUrl(): string {
  const search = filtersToSearch(parseUrlFilters(window.location.search));
  return `${window.location.origin}${urlFor(search)}`;
}

/**
 * URL query is the single source of truth for all workstation filters.
 * Uses useSyncExternalStore so every hook instance and browser history stay in lock-step.
 */
export function useUrlFilters(): UrlFilterActions {
  const search = useSyncExternalStore(subscribe, getSnapshot, getServerSnapshot);
  const filters = useMemo(() => parseUrlFilters(search), [search]);

  const setFilters = useCallback((patch: Partial<UrlFilters>, options?: SetFiltersOptions) => {
    const current = parseUrlFilters(window.location.search);
    const next = applyFilterPatch(current, patch);
    const nextSearch = filtersToSearch(next);
    writeUrl(nextSearch, options?.replace ? "replace" : "push");
  }, []);

  const resetScope = useCallback(() => {
    const current = parseUrlFilters(window.location.search);
    const next = applyFilterPatch(current, {
      tab: current.tab,
      range: DEFAULT_FILTERS.range,
      from: null,
      to: null,
      flavor: "",
      version: "",
      entry: "",
      device: "",
      domain: "",
      turn: "",
      q: "",
      quick: "all",
      failure: "",
      route: "",
      operation: "",
      minTtfr: "",
      maxTtfr: "",
      minTtfa: "",
      maxTtfa: "",
      cursor: "",
    });
    writeUrl(filtersToSearch(next), "push");
  }, []);

  const shareUrl = useCallback(() => readShareUrl(), []);

  return { filters, setFilters, resetScope, shareUrl };
}

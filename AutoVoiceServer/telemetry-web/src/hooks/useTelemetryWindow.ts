import { useCallback, useMemo, useState } from "react";
import { resolveWindow, type TimeWindow, type UrlFilters } from "../lib/filters";

export interface TelemetryWindow extends TimeWindow {
  /** Wall-clock anchor used for rolling preset windows; also included in query keys. */
  anchor: number;
  signature: string;
  /** Re-anchor a rolling window to "now" without changing the URL. */
  reanchor: () => void;
}

/**
 * Resolves the query window. Preset ranges roll from an anchor that is refreshed when the
 * range/custom values change or the user explicitly refreshes; this keeps query keys stable
 * while auto-refresh polls in the background.
 */
export function useTelemetryWindow(
  filters: Pick<UrlFilters, "range" | "from" | "to">,
): TelemetryWindow {
  const signature = `${filters.range}:${filters.from ?? ""}:${filters.to ?? ""}`;
  const [state, setState] = useState(() => ({ signature, anchor: Date.now() }));

  let active = state;
  if (state.signature !== signature) {
    active = { signature, anchor: Date.now() };
    setState(active);
  }

  const resolved = useMemo(
    () => resolveWindow(filters, active.anchor),
    [filters.range, filters.from, filters.to, active.anchor],
  );

  const reanchor = useCallback(() => setState((prev) => ({ ...prev, anchor: Date.now() })), []);

  return { ...resolved, anchor: active.anchor, signature, reanchor };
}

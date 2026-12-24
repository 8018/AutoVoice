import { useCallback, useMemo, useRef, useState } from "react";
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
 *
 * Uses a ref instead of render-phase setState so sibling useSyncExternalStore hooks (URL
 * filters) always commit their updated snapshot cleanly in React 18.
 */
export function useTelemetryWindow(
  filters: Pick<UrlFilters, "range" | "from" | "to">,
): TelemetryWindow {
  const signature = `${filters.range}:${filters.from ?? ""}:${filters.to ?? ""}`;
  const [nonce, setNonce] = useState(0);
  const anchorRef = useRef<{ signature: string; nonce: number; anchor: number }>({
    signature,
    nonce,
    anchor: Date.now(),
  });

  if (anchorRef.current.signature !== signature || anchorRef.current.nonce !== nonce) {
    anchorRef.current = { signature, nonce, anchor: Date.now() };
  }

  const anchor = anchorRef.current.anchor;
  const resolved = useMemo(
    () => resolveWindow(filters, anchor),
    [filters.range, filters.from, filters.to, anchor],
  );

  const reanchor = useCallback(() => setNonce((value) => value + 1), []);

  return { ...resolved, anchor, signature, reanchor };
}

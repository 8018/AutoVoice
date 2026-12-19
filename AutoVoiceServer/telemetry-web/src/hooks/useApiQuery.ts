import { useCallback, useEffect, useRef, useState } from "react";
import { isAbortError, toApiError, type ApiError } from "../lib/fetchJson";

export interface QueryState<T> {
  data: T | undefined;
  error: ApiError | undefined;
  loading: boolean;
  /** The key the state (including its data) belongs to. */
  key: string;
  reload: () => void;
}

function subscribePolling(reload: () => void, pollMs: number): () => void {
  const timer = window.setInterval(reload, pollMs);
  return () => window.clearInterval(timer);
}

/**
 * AbortController + monotonic sequence guard.
 * A stale response (either aborted or from an earlier sequence) can never overwrite newer state.
 * Changing `key` clears the previous key's data immediately so screens never mix windows.
 */
export function useApiQuery<T>(
  key: string,
  load: (signal: AbortSignal) => Promise<T>,
  options: { enabled?: boolean; pollMs?: number } = {},
): QueryState<T> {
  const { enabled = true, pollMs } = options;
  const [reloadNonce, setReloadNonce] = useState(0);
  const [state, setState] = useState<{
    key: string;
    data: T | undefined;
    error: ApiError | undefined;
    loading: boolean;
  }>({ key: "", data: undefined, error: undefined, loading: false });
  const sequence = useRef(0);
  const loadRef = useRef(load);
  loadRef.current = load;

  useEffect(() => {
    if (!enabled) {
      sequence.current += 1;
      setState((prev) => (prev.key === key ? { ...prev, loading: false } : prev));
      return;
    }
    const controller = new AbortController();
    const id = ++sequence.current;
    setState((prev) => ({
      key,
      data: prev.key === key ? prev.data : undefined,
      error: undefined,
      loading: true,
    }));
    loadRef.current(controller.signal).then(
      (data) => {
        if (id !== sequence.current || controller.signal.aborted) return;
        setState({ key, data, error: undefined, loading: false });
      },
      (error: unknown) => {
        if (id !== sequence.current || controller.signal.aborted || isAbortError(error)) return;
        setState((prev) => ({
          key,
          data: prev.key === key ? prev.data : undefined,
          error: toApiError(error),
          loading: false,
        }));
      },
    );
    return () => controller.abort();
  }, [key, enabled, reloadNonce]);

  useEffect(() => {
    if (!enabled || !pollMs) return;
    return subscribePolling(() => setReloadNonce((value) => value + 1), pollMs);
  }, [enabled, pollMs, key]);

  const reload = useCallback(() => setReloadNonce((value) => value + 1), []);

  return { ...state, key, reload };
}

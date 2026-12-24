import { act, renderHook, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { ApiError } from "../lib/fetchJson";
import { useApiQuery } from "./useApiQuery";

describe("useApiQuery", () => {
  it("aborts the old request and ignores a stale response that resolves after the new key", async () => {
    const pending = new Map<string, { resolve: (value: string) => void; signal: AbortSignal }>();
    const { result, rerender } = renderHook(
      ({ key }: { key: string }) =>
        useApiQuery<string>(key, (signal) => {
          return new Promise<string>((resolve) => {
            pending.set(key, { resolve, signal });
          });
        }),
      { initialProps: { key: "a" } },
    );
    const firstSignal = pending.get("a")?.signal;
    expect(firstSignal?.aborted).toBe(false);

    rerender({ key: "b" });
    await waitFor(() => expect(pending.has("b")).toBe(true));
    expect(firstSignal?.aborted).toBe(true);

    await act(async () => {
      pending.get("b")?.resolve("fresh");
    });
    await waitFor(() => expect(result.current.data).toBe("fresh"));
    expect(result.current.key).toBe("b");
    expect(result.current.loading).toBe(false);

    // Even though this loader ignores AbortSignal, the sequence guard rejects the stale value.
    await act(async () => {
      pending.get("a")?.resolve("stale");
    });
    expect(result.current.data).toBe("fresh");
  });

  it("surfaces ApiError and can recover through reload", async () => {
    let attempt = 0;
    const loader = vi.fn(async () => {
      attempt += 1;
      if (attempt === 1) throw new ApiError("http", 503, "busy");
      return "ok";
    });
    const { result } = renderHook(() => useApiQuery<string>("reload-key", loader));
    await waitFor(() => expect(result.current.error?.status).toBe(503));
    expect(result.current.data).toBeUndefined();
    act(() => result.current.reload());
    await waitFor(() => expect(result.current.data).toBe("ok"));
    expect(result.current.error).toBeUndefined();
    expect(loader).toHaveBeenCalledTimes(2);
  });

  it("does not call the loader while disabled", async () => {
    const loader = vi.fn(async () => "never");
    const { result } = renderHook(() => useApiQuery<string>("off", loader, { enabled: false }));
    await act(async () => {
      await Promise.resolve();
    });
    expect(loader).not.toHaveBeenCalled();
    expect(result.current.data).toBeUndefined();
    expect(result.current.loading).toBe(false);
  });

  it("never pairs the new key with stale data from the previous key", async () => {
    let resolveSecond!: (value: string) => void;
    const { result, rerender } = renderHook(
      ({ key }: { key: string }) =>
        useApiQuery<string>(key, () =>
          key === "first"
            ? Promise.resolve("v1")
            : new Promise<string>((resolve) => {
                resolveSecond = resolve;
              }),
        ),
      { initialProps: { key: "first" } },
    );
    await waitFor(() => expect(result.current.data).toBe("v1"));
    expect(result.current.key).toBe("first");

    rerender({ key: "second" });
    expect(result.current.data).toBeUndefined();
    expect(result.current.key).toBe("second");
    expect(result.current.loading).toBe(true);

    await act(async () => {
      resolveSecond("v2");
    });
    await waitFor(() => expect(result.current.data).toBe("v2"));
    expect(result.current.key).toBe("second");
  });
});

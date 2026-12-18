import type { TelemetryEvent } from "./types";
export type WindowSpec = { device: string; from: number; to: number };
export type Counts = Record<string, number>;
export type Summary = WindowSpec & {
  snapshot: string; devices: string[]; asOfMs: number; metricVersion: string;
  total: number; abnormal: number; missingStart: number; conflictRounds: number; badPayloadRounds: number;
  arbiter: Counts; execution: Counts; playback: Counts; cache: Counts; route: Counts; primary: Counts;
  span: { valid: number; missing: number; invalid: number; meanMs: number|null;
    p50Ms: number|null; p95Ms: number|null; p99Ms: number|null };
};
export type Fact = {
  asrCloud?: string | null; asrLocal?: string | null;
  utteranceId: string; deviceId: string; startMs: number; endMs:number|null; spanMs: number|null;
  arbiter: string; execution: string; playback: string; primary: string;
};
export type Page = { total: number; items: Fact[]; page: number };
export type Detail = { fact: Fact; events: (TelemetryEvent & { id: number; matched: boolean })[] };
export type Filters = Record<string,string>;

export async function query<T>(w: WindowSpec, path: string, extra: Filters, signal: AbortSignal): Promise<T> {
  const params = new URLSearchParams({from:String(w.from), to:String(w.to), ...extra});
  if (w.device) params.set("device", w.device);
  const response = await fetch("/api/telemetry/quality/"+path+"?"+params, {signal,cache:"no-store"});
  if (!response.ok) throw response.status;
  return response.json();
}

export function formatCount(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return "—";
  const rounded = Math.round(value);
  const sign = rounded < 0 ? "-" : "";
  return sign + String(Math.abs(rounded)).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

export function formatMs(value: number | null | undefined, digits = 0): string {
  if (value == null || !Number.isFinite(value)) return "—";
  const fixed = digits > 0 ? value.toFixed(digits) : String(Math.round(value));
  const [whole, fraction] = fixed.split(".");
  const pretty = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  return `${pretty}${fraction ? `.${fraction}` : ""} ms`;
}

/** Formats a 0..1 rate as percent. */
export function formatPercent(rate: number | null | undefined, digits = 1): string {
  if (rate == null || !Number.isFinite(rate)) return "—";
  return `${(rate * 100).toFixed(digits)}%`;
}

export function formatShare(part: number, whole: number, digits = 1): string {
  if (!Number.isFinite(part) || !Number.isFinite(whole) || whole <= 0) return "—";
  return formatPercent(part / whole, digits);
}

export function formatSignedPercentPoints(delta: number | null | undefined): string {
  if (delta == null || !Number.isFinite(delta)) return "—";
  const pp = delta * 100;
  const sign = pp > 0 ? "+" : "";
  return `${sign}${pp.toFixed(1)} pp`;
}

export function formatSignedMs(delta: number | null | undefined): string {
  if (delta == null || !Number.isFinite(delta)) return "—";
  const sign = delta > 0 ? "+" : "";
  return `${sign}${formatMs(delta)}`;
}

export function formatSignedCount(delta: number | null | undefined): string {
  if (delta == null || !Number.isFinite(delta)) return "—";
  return `${delta > 0 ? "+" : ""}${formatCount(delta)}`;
}

const pad2 = (value: number) => String(value).padStart(2, "0");

export function formatClock(ms: number | null | undefined, seconds = true): string {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return "—";
  const date = new Date(ms);
  const base = `${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
  return seconds ? `${base}:${pad2(date.getSeconds())}` : base;
}

export function formatDateTime(ms: number | null | undefined, seconds = true): string {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return "—";
  const date = new Date(ms);
  const base = `${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ${pad2(date.getHours())}:${pad2(
    date.getMinutes(),
  )}`;
  return seconds ? `${base}:${pad2(date.getSeconds())}` : base;
}

export function formatBucketLabel(ms: number, spanMs: number): string {
  const date = new Date(ms);
  if (spanMs > 2 * 24 * 60 * 60 * 1000) {
    return `${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
  }
  return `${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
}

export function formatIso(ms: number | null | undefined): string {
  if (ms == null || !Number.isFinite(ms)) return "—";
  try {
    return new Date(ms).toISOString();
  } catch {
    return String(ms);
  }
}

/** Value for <input type="datetime-local"> in the viewer's local timezone. */
export function toDatetimeLocal(ms: number): string {
  const date = new Date(ms);
  const base = `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())}`;
  return `${base}T${pad2(date.getHours())}:${pad2(date.getMinutes())}:${pad2(date.getSeconds())}`;
}

export function fromDatetimeLocal(value: string): number {
  if (!value) return Number.NaN;
  const parsed = new Date(value).getTime();
  return Number.isFinite(parsed) ? parsed : Number.NaN;
}

export function formatTimeAxis(ms: number): string {
  const rounded = Math.round(ms);
  const prefix = rounded > 0 ? "+" : "";
  return `${prefix}${rounded.toLocaleString("en-US")} ms`;
}

export function formatDurationSeconds(ms: number): string {
  const total = Math.max(0, Math.ceil(ms / 1000));
  return `${pad2(Math.floor(total / 60))}:${pad2(total % 60)}`;
}

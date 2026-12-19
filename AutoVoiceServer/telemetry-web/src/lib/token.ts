const TOKEN_KEY = "autovoice.telemetry.token";
const ADMIN_KEY = "autovoice.telemetry.adminMode";

function storage(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

export function loadToken(): string {
  try {
    return storage()?.getItem(TOKEN_KEY) ?? "";
  } catch {
    return "";
  }
}

export function saveToken(token: string): void {
  try {
    const trimmed = token.trim();
    if (trimmed) storage()?.setItem(TOKEN_KEY, trimmed);
    else storage()?.removeItem(TOKEN_KEY);
  } catch {
    // sessionStorage may be unavailable (private mode / embedded webview); keep in-memory state.
  }
}

export function loadAdminMode(): boolean {
  try {
    return storage()?.getItem(ADMIN_KEY) === "1";
  } catch {
    return false;
  }
}

export function saveAdminMode(enabled: boolean): void {
  try {
    if (enabled) storage()?.setItem(ADMIN_KEY, "1");
    else storage()?.removeItem(ADMIN_KEY);
  } catch {
    // Ignore storage failures; this toggle only reveals admin-only UI.
  }
}

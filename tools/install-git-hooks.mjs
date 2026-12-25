#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const hookPath = path.join(root, ".githooks", "pre-commit");
if (!fs.existsSync(hookPath)) {
  console.error("Missing .githooks/pre-commit");
  process.exit(1);
}

try {
  fs.chmodSync(hookPath, 0o755);
} catch {
  // chmod is a no-op on Windows filesystems.
}

execFileSync("git", ["config", "core.hooksPath", ".githooks"], {
  cwd: root,
  stdio: "inherit",
});
console.log("Configured git core.hooksPath=.githooks (inherited by all worktrees).");

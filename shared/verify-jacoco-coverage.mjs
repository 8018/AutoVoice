// Keep the established CLI. The Python standard library parses XML structurally, including JaCoCo's DOCTYPE.
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const parser = fileURLToPath(new URL("./verify-jacoco-coverage.py", import.meta.url));
const result = spawnSync(process.platform === "win32" ? "python" : "python3",
  ["-I", "-B", parser, ...process.argv.slice(2)], { stdio: "inherit" });
if (result.error) console.error(result.error);
process.exitCode = result.status ?? 2;

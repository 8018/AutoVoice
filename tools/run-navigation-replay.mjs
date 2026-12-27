import { execFileSync } from "node:child_process";
import { cpSync, mkdirSync } from "node:fs";
import { basename, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

// A separate, previously nonexistent tree prevents a skipped task from reusing another APK's effects.
export function replay(input, output, commit, execute = execFileSync) {
  if (!input || !output || !commit) throw Error("Required replay inputs, evidence directory or commit missing");
  mkdirSync(output);
  for (const variant of ["IflytekDebug", "OpenDebug", "IflytekRelease", "OpenRelease"]) {
    const dir = resolve(output, variant);
    cpSync(input, dir, {recursive: true, filter(source) {
      if (basename(source) === "effects.jsonl") throw Error("stale device evidence in gateway input");
      return true;
    }});
    const env = {...process.env, NAV_REPLAY_DIR: dir, NAV_REPLAY_COMMIT: commit};
    console.log("Navigation replay", variant, commit);
    const windows = process.platform === "win32";
    execute(windows ? "gradlew.bat" : "./gradlew", [":app:test" + variant + "UnitTest",
      "--tests", "*NavigationWireReplayTest", "--rerun", "-PuseIflytekStub=true", "--no-build-cache"],
      {cwd: join(process.cwd(), "AutoVoice"), env, stdio: "inherit", shell: windows});
    execute(process.execPath, ["shared/verify-navigation-replay.mjs", dir], {env, stdio: "inherit"});
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  replay(process.env.NAV_REPLAY_DIR, process.argv[2], process.env.NAV_REPLAY_COMMIT);
}

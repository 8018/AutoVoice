import assert from "node:assert/strict";
import { existsSync, mkdtempSync, readFileSync, writeFileSync, rmSync, mkdirSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import test from "node:test";
import { replay } from "./run-navigation-replay.mjs";

test("each APK variant consumes fresh frames and must pass its own verifier", t => {
  const root = mkdtempSync(join(tmpdir(), "replay-suite-"));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  const input = join(root, "input");
  const output = join(root, "evidence");
  mkdirSync(input);
  writeFileSync(join(input, "frames.jsonl"), "frame");
  const variants = ["IflytekDebug", "OpenDebug", "IflytekRelease", "OpenRelease"];
  const calls = [];
  const execute = (cmd, args, {env}) => {
    const dir = env.NAV_REPLAY_DIR;
    assert.equal(env.NAV_REPLAY_COMMIT, "commit");
    assert.equal(readFileSync(join(dir, "frames.jsonl"), "utf8"), "frame");
    const effects = join(dir, "effects.jsonl");
    if (cmd === process.execPath) {
      assert.deepEqual(args, ["shared/verify-navigation-replay.mjs", dir]);
      assert.equal(readFileSync(effects, "utf8"), dir);
      calls.push("verified");
    } else {
      assert.equal(existsSync(effects), false);
      assert.ok(args.includes("--rerun") && args.includes("*NavigationWireReplayTest"));
      writeFileSync(effects, dir);
      calls.push(args[0]);
    }
  };
  replay(input, output, "commit", execute);
  assert.deepEqual(calls, variants.flatMap(v => [":app:test" + v + "UnitTest", "verified"]));
  assert.throws(() => replay(input, output, "commit", execute), /exist/i);
  assert.throws(() => replay(input, output + "2", "commit", (cmd, args, options) => {
    if (cmd === process.execPath && args[1].endsWith("OpenRelease")) throw Error("missing evidence");
    execute(cmd, args, options);
  }), /missing evidence/);
  writeFileSync(join(input, "effects.jsonl"), "stale");
  assert.throws(() => replay(input, output + "3", "commit", execute), /stale/);
});

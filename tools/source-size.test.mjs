import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import { checkSizeRatchet } from "./source-size.mjs";

test("size limits cover shared, split collaborators and renamed or new production sources", t => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "av-size-"));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  function file(relative, content) {
    fs.mkdirSync(path.dirname(path.join(root, relative)), { recursive: true });
    fs.writeFileSync(path.join(root, relative), content);
  }
  file("shared/architecture/size-ratchet.json", JSON.stringify({ defaultMaxLines: 800 }));
  const cases = new Map([
    ["AutoVoiceServer/telemetry-web/src/index.css", 800],
    ["AutoVoiceServer/skill-manager-web/src/panels.scss", 800],
    ["AutoVoice/engine/audio-frontend-legacy/src/main/cpp/vec_avx.h", 800],
    ["AutoVoice/engine/audio-frontend-legacy/src/main/cpp/rnnoise_data.c", 800],
    ["AutoVoice/app/src/main/cpp/adapter.c", 800],
    ["tools/qa/source.mjs", 800],
    ["new-application/src/main/script.ts", 800],
    ["new-application/src/main/NamedTest.java", 800],
    ["shared/content-safety/src/main/java/ContentRules.java", 800],
    ["shared/other/src/main/java/Unrelated.java", 800],
    ["AutoVoiceServer/skill-mcp/src/main/java/RequestToolProjector.java", 600],
    ["AutoVoiceServer/skill-mcp/src/main/java/RenamedProjection.java", 600],
    ["AutoVoiceServer/telemetry/src/main/java/NewMapper.java", 600],
    ["AutoVoiceServer/gateway/src/main/java/TurnSweeper.java", 600],
    ["AutoVoiceServer/skill-manager/src/main/java/PublishPolicy.java", 600],
    ["AutoVoiceServer/capability-navigation/src/main/java/Ranker.java", 600],
  ]);
  const scan = () => {
    const violations = [];
    checkSizeRatchet(root, (code, message) => violations.push([code, message]));
    return violations;
  };
  for (const [relative, limit] of cases) file(relative, "// x\n".repeat(limit - 1));
  assert.deepEqual(scan(), []);
  for (const [relative, limit] of cases) file(relative, "// x\n".repeat(limit));
  const errors = scan();
  assert.equal(errors.length, cases.size);
  for (const [relative, limit] of cases) {
    assert.ok(errors.some(([code, message]) => code === "ARCH-GUARD-R01"
      && message === `${relative} has ${limit + 1} lines (limit ${limit}).`), relative);
  }
});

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
  file("example/build.gradle.kts", "");
  file("example/build/generated/java/Foo.java", "// generated\n".repeat(1000));
  file("example/src/test/java/ExampleTest.java", "// tests\n".repeat(1000));
  file("another/package.json", "{}");
  file("another/coverage/html/index.html", "<!-- coverage -->\n".repeat(1000));
  const cases = new Map([
    ["shared/navigation-wire/src/main/java/com/autovoice/build/C.java", 800],
    ["shared/navigation-wire/src/main/java/com/autovoice/model/D.java", 800],
    ["example/src/open/kotlin/com/autovoice/build/ReleaseTest.kt", 800],
    ["AutoVoiceServer/gateway/src/main/java/com/autovoice/build/BuildInfo.java", 600],
    ["another/src/coverage/index.ts", 800],
    ["example/src/open/script.spec.ts", 800],
    ["tools/build/task.mjs", 800],
    ["shared/architecture/ownership.gradle", 800],
    ["example/src/main/java/com/foo/src/test/Example.java", 800],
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
  for (const eol of ["\n", "\r\n", "\r"]) {
    for (const terminated of [false, true]) {
      for (const delta of [-1, 0, 1]) {
        for (const [relative, limit] of cases) {
          const lines = limit + delta;
          file(relative, ("// x" + eol).repeat(lines - 1) + "// x" + (terminated ? eol : ""));
        }
        const errors = scan();
        if (delta <= 0) {
          assert.deepEqual(errors, []);
          continue;
        }
        assert.equal(errors.length, cases.size);
        for (const [relative, limit] of cases) {
          assert.ok(errors.some(([code, message]) => code === "ARCH-GUARD-R01"
            && message === `${relative} has ${limit + 1} lines (limit ${limit}).`), relative);
        }
      }
    }
  }
});

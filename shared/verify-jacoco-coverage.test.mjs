import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const cli = fileURLToPath(new URL("./verify-jacoco-coverage.mjs", import.meta.url));
const good = '<report><counter type="LINE" missed="10" covered="90"/></report>';

function fixture(t) {
  const cwd = mkdtempSync(join(tmpdir(), "jacoco-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const write = (file, xml) => {
    mkdirSync(dirname(join(cwd, file)), {recursive: true});
    writeFileSync(join(cwd, file), xml);
  };
  write("good.xml", good);
  return { write, check(status, ...files) {
    const result = spawnSync(process.execPath, [cli, "75", ...files], {cwd, encoding: "utf8"});
    assert.equal(result.status, status, files.join(", ") + result.stdout + result.stderr);
  }};
}

test("explicit reports must all exist, be distinct and contain a single non-empty root LINE counter", t => {
  const {write, check} = fixture(t);
  check(0, "good.xml");
  write("low.xml", '<report><counter type="LINE" missed="100" covered="0"/></report>');
  check(1, "good.xml", "low.xml");
  check(2, "good.xml", "missing.xml");
  check(2, "good.xml", "./good.xml");
  for (const xml of [
    '<report><counter type="LINE" missed="0" covered="0"/></report>',
    '<report><package><counter type="LINE" missed="0" covered="90"/></package></report>',
    good.replace("</report>", '<counter type="LINE" missed="0" covered="90"/></report>'),
    good.replace('covered="90"', 'covered="-1"'), good.slice(0, -2)
  ]) {
    write("bad.xml", xml);
    check(2, "good.xml", "bad.xml");
  }
});

test("server coverage requires the exact project set, including independent applications", t => {
  const {write, check} = fixture(t);
  const graph = JSON.parse(readFileSync(new URL("./architecture/module-graph.json", import.meta.url)));
  const path = key => key.slice(1).replaceAll(":", "/") + "/build/reports/jacoco/test/jacocoTestReport.xml";
  for (const key of Object.keys(graph.server.modules)) if (key !== ":tts-server") write(path(key), good);
  check(2, ".");
  write(path(":tts-server"), good);
  check(0, ".");
  write(path(":stale"), good);
  check(2, ".");
});

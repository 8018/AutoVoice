// Mutate disposable copies of real successful evidence, never the source.
import { mkdtempSync, cpSync, rmSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import assert from 'node:assert/strict';

const [sha, classic, omni] = process.argv.slice(2);
const gate = fileURLToPath(new URL('./gate.mjs',import.meta.url));
const run = dir=>spawnSync(process.execPath,[gate,'ledger',sha,dir,omni],{encoding:'utf8'});
const control = run(classic);
assert.equal(control.status,0,control.stderr);
console.log(control.stdout.trim());
const wire = 'BASE-01-enabled.frames.json';
const observed = 'BASE-01-enabled.observed.json';
for (const [reason,file,change] of [
  ['requestHash',wire,f=>{f.find(x=>x.type==='reply').requestHash='r99'}],
  ['final',wire,f=>f.splice(f.findIndex(x=>x.isFinal),1)],
  ['terminal count',wire,f=>f.push(f.find(x=>x.type==='reply'))],
  ['cross epoch PCM',wire,f=>{f.find(x=>x.type==='pcm').epoch++}],
  ['unreleased',observed,o=>o.writer.pop()],
  ['order',observed,o=>o.orders.s1++],
  ['matrix','snapshots.json',rows=>rows.pop()],
  ['matrix','snapshots.json',rows=>rows.push(rows[0])],
  ['matrix','run.json',r=>{r.server='0'.repeat(40)}],
  ['BASE-01-enabled','snapshots.json',rows=>{rows[0].skipped=true}],
]) {
  const dir = mkdtempSync(join(tmpdir(),'turnfix-injection-'));
  try {
    cpSync(classic,dir,{recursive:true});
    const path = join(dir,file);
    const data = JSON.parse(readFileSync(path,'utf8'));
    change(data);
    writeFileSync(path,JSON.stringify(data));
    const result = run(dir);
    assert.equal(result.status,1);
    assert.ok(result.stderr.includes(reason),result.stderr);
    console.log('REJECT',file,reason,'exit='+result.status);
  } finally {
    rmSync(dir,{recursive:true});
  }
}

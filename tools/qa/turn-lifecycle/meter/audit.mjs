import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const events = ['PROVIDER','RESULT','STOP','NLU','DEVICE','TIMEOUT','CANCELLED',
  'SUPERSEDED','CONNECTION_CLOSED','CONSUMER'];
const backends = ['classic','hybrid'];
const exclusive = new Set(['NLU','DEVICE','TIMEOUT','CANCELLED','SUPERSEDED','CONNECTION_CLOSED']);
const read = (dir, name) => readFileSync(join(dir,name),'utf8').trim();
const json = (dir, name) => JSON.parse(read(dir,name + '.json'));
const ms = ns => ns / 1e6;

export function cost(r) {
  if (r.rejected || r.usedByConsumer || !r.lost || !exclusive.has(r.event)) return 0;
  return Math.max(0, r.workerReleased - Math.max(r.started, r.lost));
}

export function account(rows) {
  assert.ok(rows.length && new Set(rows.map(r => r.id)).size === rows.length, 'empty or duplicate');
  let rejected = 0, removed = 0, natural = 0, aborted = 0;
  for (const r of rows) {
    assert.ok(r.submitted > 0 && r.modelDone >= r.submitted, r.id);
    if (r.rejected) {
      assert.ok(!r.removed && !r.usedByConsumer);
      assert.deepEqual([r.started,r.workerReleased,r.upstreamStopped,r.http],[0,0,0,null]);
      rejected++;
    } else if (r.removed) {
      assert.ok(r.submitted <= r.cancelRequested && r.cancelRequested <= r.removed, r.id);
      assert.deepEqual([r.started,r.workerReleased,r.upstreamStopped,r.http], [0,0,0,null]);
      removed++;
    } else {
      assert.ok(r.started >= r.submitted && r.workerReleased >= r.started
        && r.upstreamStopped >= r.started, r.id);
      if (r.http === 'end') natural++;
      else {
        assert.equal(r.http, 'failed');
        aborted++;
      }
    }
  }
  assert.equal(rows.length, rejected + removed + natural + aborted);
  return {arrivals:rows.length, rejected, removed, natural, aborted};
}

function p95(ns) {
  return ms(ns.sort((a,b) => a-b)[Math.ceil(0.95 * ns.length)-1]);
}

function checkDiagnostics(r) {
  const expected = {
    nlu_won:'WON/nlu-traditional/priority', llm_reply:'WON/llm/priority',
    online_failed:'WON/llm/llm_failed', safety_timeout:'WON/llm/llm_timeout'
  };
  assert.deepEqual(r.diagnostics.filter(d => d.startsWith('WON/')), [expected[r.reason]]);
  assert.equal(r.diagnostics.includes('LOST/llm/command_already_won'), r.hit && !r.rejected);
  assert.equal(r.diagnostics.includes('RECEIVED/llm/-'), !r.rejected && r.reason !== 'online_failed');
}

function cell(rows, rate, hits) {
  assert.equal(rows.length, rate * 360);
  account(rows);
  for (const [i,r] of rows.entries()) {
    assert.equal(r.id, 'u'+i);
    assert.equal(r.due-rows[0].due, Math.floor(i*1e9/rate));
    assert.equal(r.warm, i < rate*60);
    assert.ok(r.arrival >= r.due && r.returned >= r.arrival && r.submitted >= r.arrival);
    assert.equal(r.http, r.rejected ? null : 'end');
    assert.equal(r.reason, r.hit ? 'nlu_won' : r.rejected ? 'online_failed' : 'llm_reply');
    assert.equal(r.output, r.hit ? 'command' : r.rejected ? 'fallback' : 'fixture');
    assert.equal(r.usedByConsumer > 0, !r.hit && !r.rejected);
    checkDiagnostics(r);
    assert.equal(r.lost > 0, r.hit);
  }
  const sample = rows.filter(r => !r.warm);
  const demand = sample.filter(r => !r.hit);
  assert.equal(demand.length, rate * 3 * (100-hits));
  assert.deepEqual([200,1000,4000].map(d => sample.filter(r => r.delay === d).length),
    [180*rate,90*rate,30*rate]);
  const started = demand.filter(r => !r.rejected);
  const usable = started.filter(r => r.returned - r.arrival <= 15e9);
  const wasted = sample.reduce((sum,r) => sum + cost({...r, event:r.hit ? 'NLU' : null}),0);
  return {...account(sample), superseded:sample.filter(r => r.event === 'SUPERSEDED').length,
    demanded:demand.length, usable:usable.length,
    completion:usable.length / demand.length, arrivalSlipP95Ms:p95(sample.map(r => r.arrival-r.due)),
    queueP95Ms:p95(started.map(r => r.started-r.submitted)),
    threadMsPer1000:ms(wasted)*1000/sample.length};
}

function audit(eventDir, classic, hybrid) {
  const sha = read(eventDir,'sha.txt');
  assert.match(sha,/^[a-f0-9]{40}$/);
  const rows = json(eventDir,'events');
  assert.deepEqual(rows.map(r => r.id).sort(),backends.flatMap(b => events.map(e => b+'-'+e)).sort());
  const queue = json(eventDir,'queue');
  const tool = json(eventDir,'tool');
  assert.ok(tool.toolStarted > 0 && tool.toolStarted <= tool.cancelRequested &&
    tool.cancelRequested <= tool.workerReleased && tool.workerReleased <= tool.toolExited);
  const saturation = json(eventDir,'saturation');
  const balance = account([...rows,...queue,tool,...saturation]);
  assert.deepEqual(balance,{arrivals:63,rejected:1,removed:1,natural:55,aborted:6});
  const report = {sha,balance,events:rows.map(r => {
    assert.ok(r.id.endsWith('-'+r.event) && r.reason && r.output && r.future);
    checkDiagnostics(r);
    const use = r.usedByConsumer ? 'consumed' :
      exclusive.has(r.event) && r.lost ? 'exclusive' : 'unknown';
    return {id:r.id, reason:r.reason, output:r.output, permit:r.outputAllowed,
      result:r.future, http:r.http, use, queueMs:ms(r.started-r.submitted), postLossMs:ms(cost(r))};
  }), toolTailMs:ms(tool.toolExited-tool.workerReleased)};
  if (!classic && !hybrid) return report;
  const schedule = new Map();
  report.cells = [];
  for (const [i,dir] of [classic,hybrid].entries()) {
    assert.equal(read(dir,'sha.txt'),sha);
    const backend = backends[i];
    for (const rate of [1,3,5]) for (const hits of [0,50,90]) for (const repeat of [1,2,3]) {
      const data = json(dir,[backend,rate,hits,repeat].join('-'));
      const key = rate+'-'+hits;
      const pattern = data.map(r => [r.delay,r.hit]);
      if (!schedule.has(key)) schedule.set(key,pattern);
      assert.deepEqual(pattern,schedule.get(key));
      report.cells.push({backend,rate,hits,repeat,...cell(data,rate,hits)});
    }
  }
  return report;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  assert.ok([3,5].includes(process.argv.length),'audit.mjs eventsDir [classicDir hybridDir]');
  console.log(JSON.stringify(audit(...process.argv.slice(2)),null,2));
}

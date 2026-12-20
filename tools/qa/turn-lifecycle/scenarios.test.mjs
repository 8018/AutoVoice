import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { matrix, compare, verifyPerf, verifyCompat, baseline } from './gate.mjs';
import { reconcile } from './reconcile.mjs';

const traces = JSON.parse(readFileSync(new URL('./scenarios.json', import.meta.url), 'utf8'));

for (const [name, code, index, epoch, turnHash, event] of [
  ['duplicate', 'DOUBLE_TERMINAL', 2, 1, 'u1', 'terminal'],
  ['negative', 'NEGATIVE_BALANCE', 3, 1, 'u2', 'release'],
  ['crossEpoch', 'CROSS_EPOCH', 3, 2, 'u1', 'deliver'],
]) {
  test(`BASE-01 rejects ${name} at ${turnHash}[${index}] ${event}`, () => {
    assert.throws(() => reconcile(traces[name]), { code, index, epoch, turnHash, event });
  });
}

test('BASE-01 settles both requests and returns slot and frame bytes', () => {
  assert.deepEqual(reconcile(traces.normal), { terminals: 2, objects: 0, bytes: 0 });
});

test('a reconnected listener can deliver its own frame with reused IDs', () => {
  const events = structuredClone(traces.crossEpoch);
  events[3].sourceEpoch = 2;
  assert.equal(reconcile(events).terminals, 2);
});

for (const [index, patch, code] of [
  [0, { requestHash: undefined }, 'INVALID_TRACE'],
  [1, { requestHash: 'r8' }, 'UNKNOWN_REQUEST'],
  [2, { monoNs: 0 }, 'CLOCK_REVERSED'],
  [3, { order: 2 }, 'ORDER_MISMATCH'],
  [5, { order: 1 }, 'ORDER_MISMATCH'],
  [8, { bytes: 127 }, 'BYTE_MISMATCH'],
  [8, { object: 2 }, 'NEGATIVE_BALANCE'],
]) {
  test(`rejects ${code} at index ${index}`, () => {
    const events = structuredClone(traces.normal);
    Object.assign(events[index], patch);
    assert.throws(() => reconcile(events), { code, index });
  });
}

test('reports the original open or acquisition for unfinished work', () => {
  assert.throws(() => reconcile(traces.normal.slice(0, 1)), { code: 'NO_TERMINAL', index: 0 });
  assert.throws(() => reconcile(traces.normal.slice(0, -1)), { code: 'UNRELEASED', index: 6 });
});

const candidate = '1'.repeat(40);
test('candidate profiles are pinned and duplicate-free', () => {
  for (const [profile,size] of Object.entries({ledger:16,compat:52,load:8,lab:133,full:293})) {
    const expected = matrix(candidate,profile);
    assert.equal(expected.length,size);
    assert.equal(new Set(expected).size,size);
    compare(expected,expected.toReversed());
    assert.throws(()=>compare(expected,expected.slice(1)),/matrix/);
    assert.throws(()=>compare(expected,[...expected,expected[0]]),/matrix/);
    assert.throws(()=>compare(expected,matrix('2'.repeat(40),profile)),/matrix/);
  }
  for (const sha of ['HEAD',baseline,'abc']) assert.throws(()=>matrix(sha,'full'));
});

test('compatibility checks wire identifiers and negotiated control permission', () => {
  const frames = [
    {type:'hello',terminal:true},{type:'ready',terminal:false},
    {type:'text_request',epoch:1,segmentHash:'s1',requestHash:'r1',turnHash:'u1'},
    {type:'reply',epoch:1,segmentHash:'s1',requestHash:'r1'},
    {type:'audio_start',epoch:1,segmentHash:'s2'},
    {type:'reply',epoch:1,segmentHash:'s2'}
  ];
  const check = () => verifyCompat(frames,'TURN-02-control',baseline,candidate,[]);
  check();
  delete frames[3].requestHash;
  assert.throws(check,/wire requestId/);
  frames[3].requestHash = 'r1';
  frames.push({type:'turn_terminal'});
  assert.throws(check,/controls/);
});

test('IO-07 replays raw grace times and rejects missing, repeated or slow samples', () => {
  const header = 'seq,device,lagNs,endNs,dueNs,firedNs';
  function sample(lag) {
    return [header,...Array.from({length:10020},(_,i)=>
      [120+Math.floor(i/30),i%30,lag,lag+100,10,10+lag].join(','))].join('\n');
  }
  const good = sample(1000);
  const slow = sample(21001000);
  verifyPerf('raw',()=>good);
  assert.throws(()=>verifyPerf('raw',()=>good.slice(0,good.lastIndexOf('\n'))));
  assert.throws(()=>verifyPerf('raw',()=>good.replace('120,1,','120,0,')));
  assert.throws(()=>verifyPerf('raw',path=>path.endsWith('B.csv')?slow:good),/IO-07/);
});

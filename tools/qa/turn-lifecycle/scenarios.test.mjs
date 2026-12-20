import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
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

import assert from 'node:assert/strict';
import test from 'node:test';
import { gateErrors } from './ci-architecture-gate.mjs';

const flags = ['shared_or_ci', 'android', 'server', 'telemetry_web', 'skill_manager_web'];
const guard = 'architecture-guard';
const protocol = 'gateway-protocol-conformance';
const replay = 'android-navigation-replay';
const android = ['android-test-and-apk', 'android-lint-and-manifest'];
const all = [guard, protocol, replay, ...android];

for (const [label, changed, required] of [
  ['documentation', [], []],
  ['client', ['android'], all],
  ['server', ['server'], [guard, protocol, replay]],
  ['manager', ['skill_manager_web'], [guard]],
  ['telemetry', ['telemetry_web'], [guard]],
  ['combined', ['android', 'server'], all],
  ['shared', ['shared_or_ci'], all],
  ['dispatch', flags, all],
]) {
  test(label + ' requires exactly the applicable checks', () => {
    const outputs = Object.fromEntries(flags.map(k => [k, String(changed.includes(k))]));
    const needs = { changes: { result: 'success', outputs } };
    for (const key of all) needs[key] = { result: required.includes(key) ? 'success' : 'skipped' };
    assert.deepEqual(gateErrors(needs), []);
    if (!required.includes(android[0])) {
      assert.ok(gateErrors({ ...needs, [android[0]]: { result: 'success' } }).length);
    }
    for (const key of all) {
      for (const result of ['failure', 'cancelled', undefined, ...(required.includes(key) ? ['skipped'] : [])]) {
        assert.ok(gateErrors({ ...needs, [key]: { result } }).length, key + ' ' + result);
      }
    }
    for (const result of ['skipped', 'failure', 'cancelled', undefined]) {
      assert.ok(gateErrors({ ...needs, changes: { result, outputs } }).length);
    }
    for (const key of flags) {
      for (const invalid of [undefined, '', true, 'unknown']) {
        const changes = { result: 'success', outputs: { ...outputs, [key]: invalid } };
        assert.ok(gateErrors({ ...needs, changes }).length);
      }
    }
  });
}

test('rejectsMissingGuardRun even when the job reports success', async () => {
  const { proofErrors } = await import('./ci-architecture-gate.mjs');
  const required = ['A23', 'A24', 'A25', 'A26', 'S28'];
  const proof = Object.fromEntries(required.map(k => [k, 'head']));
  for (const key of required) {
    for (const value of [undefined, '', 'failure', 'skipped', 'cancelled', 'old']) {
      assert.ok(proofErrors({ result: 'success', outputs: { ...proof, [key]: value } }, 'head').length);
    }
  }
  assert.deepEqual(proofErrors({ result: 'success', outputs: proof }, 'head'), []);
  assert.deepEqual(proofErrors({ result: 'skipped' }, 'head'), []);
});

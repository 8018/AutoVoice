import test from 'node:test';
import assert from 'node:assert/strict';
import { account, cost } from './audit.mjs';

const row = {id:'a', submitted:1, started:6, workerReleased:20, modelDone:18,
  upstreamStopped:22, http:'failed', lost:10, usedByConsumer:0, event:'CANCELLED'};

test('HTTP may outlive its model worker, both must exit', () => {
  assert.equal(account([row]).aborted, 1);
  for (const field of ['started', 'modelDone', 'workerReleased', 'upstreamStopped']) {
    assert.throws(() => account([{...row, [field]:0}]));
  }
  assert.throws(() => account([row,row]));
});

test('post-loss cost excludes queue time, unknown purpose and consumed work', () => {
  assert.equal(cost(row), 10);
  assert.equal(cost({...row, lost:2}), 14);
  assert.equal(cost({...row, lost:21}), 0);
  assert.equal(cost({...row, event:'STOP'}), 0);
  assert.equal(cost({...row, event:'other'}), 0);
  assert.equal(cost({...row, usedByConsumer:19}), 0);
});

test('a removed task cannot also own a worker or an HTTP exit', () => {
  const queued = {id:'q', submitted:1, cancelRequested:5, removed:7, modelDone:6,
    started:0, workerReleased:0, upstreamStopped:0, http:null};
  assert.equal(account([queued]).removed, 1);
  assert.throws(() => account([{...queued, started:4}]));
  assert.throws(() => account([{...queued, upstreamStopped:6}]));
});

test('a rejected request stays in arrivals but has no measured work', () => {
  const rejected = {...row, rejected:true, started:0, workerReleased:0, upstreamStopped:0, http:null};
  assert.deepEqual(account([row,{...rejected,id:'b'}]),{arrivals:2,rejected:1,removed:0,natural:0,aborted:1});
  assert.equal(cost(rejected),0);
  assert.throws(() => account([{...rejected, started:2}]));
});

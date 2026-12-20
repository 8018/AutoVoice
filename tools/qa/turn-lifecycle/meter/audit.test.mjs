import test from 'node:test';
import assert from 'node:assert/strict';
import { account, checkControls, checkEvent, cost } from './audit.mjs';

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

const shared = {
  id:'classic-CONSUMER', event:'CONSUMER', registered:0, hit:true, rejected:false,
  submitted:4, started:5, lost:1, returned:3, cancelRequested:0, removed:0,
  upstreamStopped:6, usedByConsumer:7, modelDone:8, workerReleased:9,
  reason:'nlu_won', output:'command', outputAllowed:true, future:'ok', http:'end',
  diagnostics:['RECEIVED/nlu-traditional/-','WON/nlu-traditional/priority','RECEIVED/llm/-','LOST/llm/command_already_won']
};

test('early NLU can precede submission but CONSUMER must actually read the reply', () => {
  checkEvent(shared);
  for (const usedByConsumer of [0,3,10]) {
    assert.throws(() => checkEvent({...shared,usedByConsumer}), /classic-CONSUMER.*usedByConsumer/);
  }
  const nlu = {...shared,id:'classic-NLU',event:'NLU'};
  assert.throws(() => checkEvent(nlu), /classic-NLU.*usedByConsumer/);
  checkEvent({...nlu,usedByConsumer:0});
});

const cancelled = {
  ...shared, id:'hybrid-CANCELLED', event:'CANCELLED', registered:1, hit:false,
  lost:6, cancelRequested:6, returned:7, usedByConsumer:0, upstreamStopped:10,
  reason:'online_failed', output:'none', outputAllowed:false, future:'cancelled',
  http:'failed', diagnostics:['WON/llm/llm_failed']
};

test('revocation blocks output even when Classic HTTP completes normally', () => {
  checkEvent(cancelled);
  assert.throws(() => checkEvent({...cancelled,outputAllowed:true,future:'ok',output:'command'}),
    /hybrid-CANCELLED.*output=.*outputAllowed=.*future=/);
  for (const [field,value] of Object.entries({outputAllowed:true,future:'ok',output:'command',
    http:'end',registered:0,reason:'llm_reply',lost:5,cancelRequested:8,returned:5,modelDone:4})) {
    assert.throws(() => checkEvent({...cancelled,[field]:value}), new RegExp('hybrid-CANCELLED.*'+field));
  }
  const classic = {...cancelled,id:'classic-CANCELLED',registered:0,upstreamStopped:8};
  assert.throws(() => checkEvent(classic), /classic-CANCELLED.*http/);
  checkEvent({...classic,http:'end'});
});

test('Classic provider cancellation still delivers the fixture to the waiter', () => {
  const provider = {...shared,id:'classic-PROVIDER',event:'PROVIDER',hit:false,
    cancelRequested:6,lost:0,returned:10,usedByConsumer:10,reason:'llm_reply',output:'fixture',
    diagnostics:['WON/llm/priority','RECEIVED/llm/-']};
  checkEvent(provider);
  assert.throws(() => checkEvent({...provider,usedByConsumer:9}), /classic-PROVIDER.*usedByConsumer/);
  assert.throws(() => checkEvent({...provider,upstreamStopped:5}), /classic-PROVIDER.*upstreamStopped/);
});

test('STOP drains naturally while aborted HTTP and its worker can exit independently', () => {
  const stop = {...cancelled,id:'classic-STOP',event:'STOP',registered:0,cancelRequested:0,
    outputAllowed:true,reason:'llm_reply',future:'ok',http:'end',upstreamStopped:8,
    diagnostics:['WON/llm/priority','RECEIVED/llm/-']};
  checkEvent(stop);
  assert.throws(() => checkEvent({...stop,modelDone:stop.workerReleased+5e9}), /classic-STOP.*modelDone/);
  checkEvent({...cancelled,modelDone:12,upstreamStopped:7});
});

test('diagnostics count each route and reason separately within a turn', () => {
  for (const entry of shared.diagnostics) {
    assert.throws(() => checkEvent({...shared,diagnostics:[...shared.diagnostics,entry]}),
      new RegExp('classic-CONSUMER.*diagnostics.*'+entry));
    assert.throws(() => checkEvent({...shared,diagnostics:shared.diagnostics.filter(d => d !== entry)}),
      /classic-CONSUMER.*diagnostics/);
  }
  const pending = 'PENDING/llm/llm_pending';
  checkEvent({...cancelled,diagnostics:[pending,...cancelled.diagnostics]});
  for (const [r,extra] of [[shared,[pending]],[cancelled,[pending,pending]],
    [cancelled,['RECEIVED/llm/-']],[shared,['LOST/llm/other']]]) {
    assert.throws(() => checkEvent({...r,diagnostics:[...r.diagnostics,...extra]}), /diagnostics/);
  }
});

test('queue and load drain before worker release, tool cancellation races worker exit', () => {
  const normal = {...shared,usedByConsumer:10};
  const queue = Array.from({length:4}, (_,i) => ({...normal,id:'queue-'+(i+1)}));
  queue.push({...normal,id:'queue-5',cancelRequested:5,removed:9,usedByConsumer:0,
    started:0,workerReleased:0,upstreamStopped:0,http:null});
  const load = Array.from({length:36}, (_,i) => ({...normal,id:'load-'+i}));
  load.push({...normal,id:'load-36',rejected:true,usedByConsumer:0,started:0,
    workerReleased:0,upstreamStopped:0,http:null});
  const tool = {...normal,id:'tool',toolStarted:7,cancelRequested:8,toolExited:11,usedByConsumer:0};
  checkControls(queue,load,tool);
  checkControls(queue,load,{...tool,modelDone:10});
  for (const r of [queue[1],queue[4],load[35],tool]) {
    const saved = r.modelDone;
    r.modelDone = r.submitted;
    assert.throws(() => checkControls(queue,load,tool), new RegExp(r.id+'.*modelDone'));
    r.modelDone = saved;
  }
  assert.throws(() => checkControls(queue,load,{...tool,modelDone:12}), /tool.*modelDone/);
});

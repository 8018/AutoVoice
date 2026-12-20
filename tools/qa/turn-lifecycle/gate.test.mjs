import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createHash } from 'node:crypto';
import { baseline, external, externalReports, matrix, verdict } from './gate.mjs';

const sha = '1'.repeat(40), apk = '2'.repeat(64);
const jvm = sha+'/classic/jvm/', a = jvm+'IO-02', b = jvm+'IO-03';
const rel = sha+'/classic/open/REL-01', round = sha+'/classic/open/REL-02/text/1';
const xml = (key,child='')=>'<testcase name="encoding['+key+']">'+child+'</testcase>';
const suite = (body,n=1,attrs='')=>'<testsuite tests="'+n+'" '+attrs+'>'+body+'</testsuite>';
const frames = [
  {type:'text_request',direction:'in',epoch:1,monoNs:1},
  {type:'reply',direction:'out',epoch:1,monoNs:2}
];

function check(keys,body,meta={},artifact='report.xml') {
  const dir = mkdtempSync(join(tmpdir(),'av-gate-'));
  try {
    writeFileSync(join(dir,artifact),body);
    const sha256 = createHash('sha256').update(body).digest('hex');
    const path = join(dir,'manifest.json');
    writeFileSync(path,JSON.stringify(keys.map(key=>({key,artifact,status:'PASS',sha256,
      ...(typeof meta==='function'?meta(key):meta)}))));
    return externalReports([path]);
  } finally {
    rmSync(dir,{recursive:true,force:true});
  }
}
function raw(key,data,meta={}) {
  return check([key],JSON.stringify([{key,exit:0,status:'PASS',...data}]),meta,'raw.json');
}

test('F11 rejects 57 rehashed copies of FAIL 0 tests',()=>{
  const keys = external(sha,'lab');
  assert.equal(keys.length,57);
  assert.throws(()=>check(keys,'FAIL 0 tests',{variants:82},'bad.txt'),SyntaxError);
});

test('shared Gradle-style report binds each executed case separately',()=>{
  const report = suite(xml(a)+xml(b),2);
  assert.deepEqual(check([a,b],report),[a,b]);
  for (const key of [a.replace(sha,baseline),a.replace('classic','omni'),b])
    assert.throws(()=>check([a,key],suite(xml(a))),/JUnit case/);
});

for (const [reason,body] of Object.entries({
  empty:'',archive:Buffer.from('PK\x05\x06'+'\0'.repeat(18)),zero:suite('',0),
  skipped:suite(xml(a,'<skipped/>')),failed:suite(xml(a,'<failure/>')),
  error:suite(xml(a,'<error/>')),counter:suite(xml(a),1,'failures="1"'),
  malformed:suite(xml(a)).slice(0,-1),comment:suite('<!--'+xml(a)+'-->'),
  count:suite(xml(a),2),disabled:suite('<testcase status="notrun" name="'+a+'"/>')
})) test('JUnit rejects '+reason,()=>assert.throws(()=>check([a],body)));

test('frame traces and baseline pool samples need real observations',()=>{
  const base = baseline+'/classic/jvm/BASE-02', pool = baseline+'/classic/jvm/ML-01';
  assert.deepEqual(raw(base,{frames}),[base]);
  for (const patch of [{skipped:true},{exit:1},{status:'FAIL'}])
    assert.throws(()=>raw(base,{frames,...patch}));
  for (const trace of [[],frames.slice(0,1),frames.toReversed()])
    assert.throws(()=>raw(base,{frames:trace}));
  const data = {busy:4,queued:1,completed:5,samples:Array.from({length:5},(_,i)=>({
    id:'u'+(i+1),submitNs:i,startNs:i+1,releasedByNs:i+2
  }))};
  assert.deepEqual(raw(pool,data),[pool]);
  assert.throws(()=>raw(pool,{...data,samples:[]}));
  data.samples[0].startNs=4;
  assert.throws(()=>raw(pool,data),/timing/);
});

test('REL-01 requires 82 distinct successful variants in the right channel',()=>{
  const variants = Array.from({length:82},(_,i)=>({id:String(i),status:'PASS'}));
  const meta = {variants:82};
  assert.deepEqual(raw(rel,{variants},meta),[rel]);
  assert.throws(()=>raw(rel,{variants,key:rel.replace('open','iflytek')},meta),/identity/);
  assert.throws(()=>raw(rel,{variants:[]},meta));
  variants[0].status='SKIP';
  assert.throws(()=>raw(rel,{variants},meta));
  variants[0]=variants[1];
  assert.throws(()=>raw(rel,{variants},meta));
});

test('REL-02 checks observed receiver executions independently of messages',()=>{
  const event = {id:'cmd1',type:'executed',monoNs:3};
  const data = {apk,frames,receiver:[event]}, meta = {apk,actions:1,expectedActions:1};
  assert.deepEqual(raw(round,data,meta),[round]);
  for (const receiver of [undefined,[],[{...event,type:'message'}],[event,event]])
    assert.throws(()=>raw(round,{...data,receiver},meta));
  assert.throws(()=>raw(round,{...data,receiver:[]},{apk,actions:0,expectedActions:0}),/no receiver/);
  assert.throws(()=>raw(round,data,{...meta,expectedActions:2}));
  assert.throws(()=>raw(round,{...data,apk:'3'.repeat(64)},meta));
  assert.throws(()=>raw(round.replace('text','voice'),data,meta));
});

for (const profile of ['ledger','load','compat','lab','full']) test(profile+' verdict and hard failures',()=>{
  const extras = external(sha,profile);
  const actual = matrix(sha,profile).filter(k=>!extras.includes(k));
  const {message,code} = verdict(profile,sha,actual,extras);
  assert.equal(code,extras.length?2:0);
  if (extras.length) {
    assert.match(message,/^PENDING_MANUAL/);
    assert.doesNotMatch(message,/PASS/);
    assert.deepEqual(message.split('\n').slice(3),extras);
    assert.throws(()=>verdict(profile,sha,actual,extras.slice(1)),/matrix/);
  } else assert.match(message,/^PASS/);
  assert.throws(()=>verdict(profile,sha,actual.slice(1),extras),/matrix/);
  assert.throws(()=>verdict(profile,sha,actual.concat(actual[0]),extras),/matrix/);
});

test('full shared raw report permits zero-action rounds, never automatic sign-off',()=>{
  const keys = external(sha,'full');
  const meta = key=>key.endsWith('/REL-01') ? {variants:82} :
    key.includes('/REL-02/') ? {apk,actions:+key.endsWith('/1'),expectedActions:+key.endsWith('/1')} : {};
  const rows = keys.map(key=>{
    const base = {key,status:'PASS',exit:0};
    if (key.endsWith('/ML-01')) return {...base,busy:4,queued:1,completed:5,
      samples:[1,2,3,4,5].map(i=>({id:'u'+i,submitNs:i,startNs:i+1,releasedByNs:i+2}))};
    if (key.endsWith('/REL-01')) return {...base,
      variants:Array.from({length:82},(_,i)=>({id:'v'+i,status:'PASS'}))};
    if (key.includes('/REL-02/')) return {...base,apk,
      frames:[{...frames[0],type:key.includes('/voice/')?'audio_start':'text_request'},frames[1]],
      receiver:meta(key).actions ? [{type:'executed',id:key,monoNs:3}] : []};
    return {...base,frames};
  });
  const extras = check(keys,JSON.stringify(rows),meta,'raw.json');
  assert.equal(extras.length,217);
  const runs = matrix(sha,'full').filter(k=>!keys.includes(k));
  assert.equal(verdict('full',sha,runs,extras).code,2);
  assert.throws(()=>check(keys,JSON.stringify(rows),{sha256:'0'.repeat(64)},'raw.json'));
  assert.throws(()=>check(keys,JSON.stringify([...rows,rows[0]]),meta,'raw.json'),/identity/);
});

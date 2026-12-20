import assert from 'node:assert/strict';
import { readFileSync, statSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';

export const baseline = 'ea83ea0cfebedd1e3af518d1e9904a66980bd1cd';
const capabilities = ['enabled','serverOff','clientOff'];
const endpoints = ['terminal','tts','navigation','ack','tail'];
const both = ['classic','omni'];
const read = file => readFileSync(file,'utf8').replace(/^\uFEFF/,'').trim();
const json = file => JSON.parse(read(file));
const names = (id, variants) => variants.map(v => id+'-'+v);

export function matrix(sha, profile) {
  assert.match(sha,/^[a-f0-9]{40}$/);
  assert.notEqual(sha, baseline);
  assert.ok(['ledger','compat','load','lab','full'].includes(profile));
  const rows = [];
  for (const backend of both) {
    function add(suite, cases, server=sha, client=sha) {
      if (profile===suite || profile==='full' || profile==='lab')
        for (const name of cases) rows.push([server,client,backend,suite,name].join('/'));
    }
    add('ledger',[...names('BASE-01',capabilities),...names('IO-08',endpoints)]);
    add('load',['IO-04','IO-06','WAIT-07','IO-07'].map(id=>id+'-load'));
    for (const server of [sha,baseline]) for (const client of [sha,baseline])
      add('compat',['WAIT-01-direct',...(client===sha?['WAIT-01-dm']:[]),
        'TURN-02-control','TURN-02-repair',...names('WIRE-05',capabilities)],server,client);
  }
  return rows.concat(external(sha,profile));
}

// T15–T21 and T23 are deferred. Device evidence is mandatory only for full.
export function external(sha,profile) {
  if (!['lab','full'].includes(profile)) return [];
  const rows = [baseline+'/classic/jvm/ML-01'];
  for (const backend of both) {
    rows.push([baseline,backend,'jvm','BASE-02'].join('/'));
    for (const [family,count] of Object.entries({TURN:10,WAIT:9,WIRE:5,IO:8})) {
      for (let i=1;i<=count;i++) {
        const id = family+'-'+String(i).padStart(2,'0');
        if (!['TURN-02','WAIT-01','WIRE-05','IO-04','IO-06','IO-07','IO-08'].includes(id))
          rows.push([sha,backend,'jvm',id].join('/'));
      }
    }
    for (const channel of ['open','iflytek']) {
      rows.push([sha,backend,channel,'REL-01'].join('/'));
      if (profile==='full') for (const input of ['text','voice']) for (let i=1;i<=20;i++)
        rows.push([sha,backend,channel,'REL-02',input,i].join('/'));
    }
  }
  return rows;
}

function reports(path) {
  return json(path).map(({key,status,artifact,sha256,actions,apk,expectedActions,variants})=>{
    assert.equal(status,'PASS',key);
    const bytes = readFileSync(join(dirname(path),artifact));
    assert.ok(bytes.length>0);
    assert.equal(createHash('sha256').update(bytes).digest('hex'),sha256,key);
    if (key.endsWith('/REL-01')) assert.equal(variants,82,key);
    if (key.includes('/REL-02/')) {
      assert.match(apk,/^[0-9a-f]{64}$/);
      assert.ok(Number.isSafeInteger(actions) && actions>=0 && actions===expectedActions,key);
    }
    return key;
  });
}

export function verifyLedger(frames, observed, mode) {
  const {orders,writer,settlements,slots,actions,sourceEpoch} = observed;
  assert.deepEqual(Object.keys(observed.grace).sort(),['text','voice'],'grace samples');
  for (const [due,fired] of Object.values(observed.grace))
    assert.ok(Number.isSafeInteger(due) && Number.isSafeInteger(fired) && fired>=due,'grace expiry');
  const by = type => frames.filter(f=>f.type===type);
  const one = type => {
    assert.equal(by(type).length,1,type);
    return by(type)[0];
  };
  assert.equal(one('hello').terminal, mode!=='clientOff','offer');
  assert.equal(one('ready').terminal, mode==='enabled','negotiation');
  const text = one('text_request'), voice = one('audio_start');
  assert.ok(text.requestHash && text.turnHash && voice.turnHash && text.segmentHash && voice.segmentHash);
  assert.deepEqual(orders,{[text.segmentHash]:1,[voice.segmentHash]:2},'order');
  const pcm = by('pcm');
  assert.equal(pcm.reduce((n,f)=>n+f.bytes,0),3200,'pcm');
  assert.ok(pcm.every(f=>f.epoch===sourceEpoch && f.epoch===voice.epoch),'cross epoch PCM');
  const results = frames.filter(f=>['reply','turn_terminal','error','audio_reply_end'].includes(f.type));
  assert.equal(results.length,2,'terminal count');
  for (const [i, request] of [text,voice].entries()) {
    const result = results[i];
    assert.equal(result.type,'reply');
    assert.equal(result.direction,'out');
    for (const key of ['epoch','segmentHash','requestHash']) assert.equal(result[key],request[key],key);
    if (result.turnHash!==undefined) assert.equal(result.turnHash,request.turnHash,'turnHash');
  }
  const finals = by('asr_partial').filter(f=>f.isFinal===true);
  assert.equal(finals.length,1,'final');
  assert.equal(finals[0].segmentHash,voice.segmentHash);
  assert.ok(finals[0].epoch===voice.epoch && finals[0].monoNs<results[1].monoNs,'late final');
  assert.deepEqual(settlements,['text','voice']);
  assert.equal(actions,0);
  assert.equal(slots,0);
  const held = new Map(), seen = new Set();
  for (const row of writer) {
    const {object,event,bytes,epoch,ns,kind} = row;
    assert.ok(Number.isInteger(object) && bytes>0 && epoch>0 && Number.isSafeInteger(ns));
    const prev = held.get(object);
    if (event==='acquire') {
      assert.ok(!seen.has(object),'duplicate acquisition');
      seen.add(object);
    } else {
      assert.ok(prev && prev.bytes===bytes && prev.epoch===epoch && prev.ns<=ns,'frame owner');
      if (event==='commit') assert.ok(prev.event==='acquire' && prev.kind===kind,'commit');
      else {
        assert.ok(event==='release' && prev.event==='commit' && kind==='WRITTEN','receipt');
        held.delete(object);
        continue;
      }
    }
    held.set(object,row);
  }
  assert.equal(held.size,0,'unreleased');
  assert.equal(seen.size,frames.filter(f=>f.direction==='out').length,'wire writes');
}

export function verifyRun(dir) {
  const {server,client,backend,suite} = json(join(dir,'run.json'));
  assert.equal(read(join(dir,'exit.txt')),'0','run failed');
  const xml = read(join(dir,'junit.xml'));
  assert.ok(xml.includes('name="'+backend+'-'+suite+'"'),'suite identity');
  assert.doesNotMatch(xml,/<(?:failure|error|skipped)\b/);
  const snapshots = json(join(dir,'snapshots.json'));
  compare(snapshots.map(r=>r.case),[...xml.matchAll(/<testcase\b[^>]*\bname="([^"]+)"/g)].map(m=>m[1]));
  return snapshots.map(row=>{
    const name = row.case;
    assert.match(name,/^[A-Z]+-\d\d-[a-zA-Z]+$/);
    assert.equal(row.exit,0,name);
    assert.ok(!row.skipped && !row.observations.some(x=>/SKIP|NOT_RUN|BLOCKED/.test(x)),name);
    const base = join(dir,name);
    if (!name.startsWith('IO-08')) {
      const provider = backend==='classic'?'speechclassic.ClassicOnlineSpeechProvider':
        'speechqwenomni.HybridBusinessChatSpeechProvider';
      assert.ok(row.observations.includes('OBS provider=com.autovoice.server.'+provider),'backend');
      const frames = json(base+'.frames.json');
      assert.ok(Array.isArray(frames));
      if (suite==='compat') verifyCompat(frames,name,server,client,row.observations);
    }
    if (suite==='compat' && name==='WAIT-01-dm')
      assert.ok(row.observations.some(s=>s.includes('errors=0 actions=0 reservations=0 slots=0')),'DM');
    if (suite==='load') {
      for (const suffix of ['.jfr','.idle.txt','.closed.txt','.ttl.txt',
        ...(name==='IO-07-load'?[]:['.live.hprof'])]) assert.ok(statSync(base+suffix).size>0);
      if (name==='IO-07-load') verifyPerf(base);
    }
    if (suite==='ledger' && name.startsWith('BASE-01'))
      verifyLedger(json(base+'.frames.json'),json(base+'.observed.json'),name.slice(8));
    if (suite==='ledger' && name.startsWith('IO-08'))
      assert.deepEqual(row.observations,['control cause=null','full cause=FULL','failure cause=FAILURE']
        .map(v=>'OBS '+name.slice(6)+' '+v));
    return [server,client,backend,suite,name].join('/');
  });
}

export function verifyCompat(frames,name,server,client,observations) {
  const mode = name.startsWith('WIRE-05') ? name.slice(8) : 'enabled';
  const offered = client!==baseline && mode!=='clientOff';
  const negotiated = offered && server!==baseline && mode!=='serverOff';
  for (const type of ['hello','ready']) {
    const list = frames.filter(f=>f.type===type);
    assert.equal(list.length,name.startsWith('WIRE-05')?2:1,type);
    assert.ok(list.every(f=>f.terminal===(type==='hello'?offered:negotiated)),type);
  }
  const known = (client===baseline && (name==='WAIT-01-direct' || name.startsWith('WIRE-05')))
    || (server===baseline && name==='TURN-02-repair');
  assert.equal(observations.some(line=>line.includes('KNOWN')),known,'legacy outcome');
  const expectedReplies = name.startsWith('TURN-02') ? (known?1:2)
    : name.startsWith('WIRE-05') ? (client===baseline?2:1) : client===baseline?1:2;
  const expectedControls = !negotiated ? 0 : name.startsWith('WIRE-05') ? 1
    : name==='WAIT-01-direct' ? 2 : null;
  if (expectedControls!==null)
    assert.equal(frames.filter(f=>f.type==='turn_terminal').length,expectedControls,'controls');
  const replies = frames.filter(f=>f.type==='reply');
  assert.equal(replies.length,expectedReplies,'reply count');
  assert.equal(frames.filter(f=>f.type==='error' || f.type==='audio_reply_end').length,0,'unexpected terminal');
  if (!name.startsWith('WIRE-05') && server!==baseline) {
    const finals = frames.filter(f=>f.type==='asr_partial' && f.isFinal===true);
    assert.equal(finals.length,1,'final');
    assert.equal(finals[0].segmentHash,replies[0].segmentHash);
    assert.ok(finals[0].monoNs<replies[0].monoNs,'late final');
  }
  const closed = new Set();
  for (const frame of frames.filter(f=>['reply','turn_terminal','error','audio_reply_end'].includes(f.type))) {
    assert.ok(frame.type!=='turn_terminal' || negotiated,'unnegotiated control');
    const matches = frames.filter(f=>['text_request','audio_start'].includes(f.type)
      && f.epoch===frame.epoch && f.segmentHash===frame.segmentHash);
    assert.equal(matches.length,1,'unknown response');
    const [request] = matches;
    assert.ok(!closed.has(request),'double terminal');
    closed.add(request);
    assert.equal(frame.requestHash,request.requestHash,'wire requestId');
    if (frame.turnHash!==undefined || frame.type==='turn_terminal')
      assert.equal(frame.turnHash,request.turnHash,'wire utteranceId');
  }
}

export function verifyPerf(base, readCsv=read) {
  for (let pair=0;pair<3;pair++) {
    const [a,b] = ['A','B'].map(group=>{
      const lines = readCsv(base+'.'+pair+group+'.csv').split(/\r?\n/);
      assert.equal(lines.shift(),'seq,device,lagNs,endNs,dueNs,firedNs');
      assert.equal(lines.length,10020);
      const keys = new Set();
      const lags = lines.map(line=>{
        const values = line.split(',').map(Number);
        const [seq,device,lag,end,due,fired] = values;
        assert.ok(values.length===6 && values.every(Number.isSafeInteger));
        assert.ok(seq>=120 && seq<454 && device>=0 && device<30 && end>0);
        assert.ok(lag===fired-due && lag>=0);
        keys.add(seq+'/'+device);
        return lag;
      }).sort((x,y)=>x-y);
      assert.equal(keys.size,10020);
      return [95,99].map(p=>lags[Math.ceil(p*lags.length/100)-1]);
    });
    assert.ok(b[0]-a[0]<=20000000 && b[1]-a[1]<=50000000,'IO-07');
  }
}

export function compare(expected,actual) {
  assert.deepEqual([...actual].sort(),[...expected].sort(),'matrix');
}

if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  const [profile,sha,...dirs] = process.argv.slice(2);
  if (profile==='subset') {
    const rows = verifyRun(sha);
    assert.ok(rows.length);
    console.log('SUBSET',rows.length);
    process.exit(0);
  }
  if (profile==='plan') {
    console.log(JSON.stringify(matrix(sha,dirs[0]),null,2));
    process.exit(0);
  }
  const actual = dirs.filter(dir=>!dir.endsWith('.json')).flatMap(verifyRun);
  const extras = dirs.filter(dir=>dir.endsWith('.json')).flatMap(reports);
  compare(external(sha,profile),extras);
  actual.push(...extras);
  compare(matrix(sha,profile),actual);
  console.log('PASS',profile,sha,actual.length);
}

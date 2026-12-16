import SafetySettings from './SafetySettings'
import { useEffect, useRef, useState } from 'react'
import type { Skill } from './types'
import './studio.css'
import RuntimeStatus from './RuntimeStatus'

type Tool = { source: string; sourceRevision: number; spec: { name: string; description: string; inputSchema: unknown } }
type Binding = Omit<Tool, 'spec'> & { name: string }
type Example = { input: string; expected: string; requiredTool: string; forbiddenTool: string; fixtures: unknown[] }
type Draft = { id: string; revision: number; name: string; instructions: string; bindings: Binding[]; examples: Example[] }
type Workspace = { snapshot: string; state: { drafts: Draft[]; tools: Tool[]; ready: boolean } }
type Timing = {phase: keyof typeof phases; round:number; tool:string; durationMs:number; outcome:string}
type Result = { events: { kind: string; round: number; data: unknown }[]; status: string; reasons: string[]; reply: string; elapsedMs: number; timings?:Timing[]; totalMs:number }
type Suite={suiteHash:string;caseIds:string[]}
type Execution='replay'|'model'|'readonly'
const executions={replay:'固定回放',model:'模型实测',readonly:'只读联调'}
const states:Record<string,string>={active:'已生效',partial:'部分生效',pending:'未生效',unverified:'无法核实'}
function readJson(file:File){
  return new Promise<string>((resolve,reject)=>{
    const reader=new FileReader()
    reader.onload=()=>resolve(String(reader.result))
    reader.onerror=()=>reject(Error('用例文件读取失败'))
    reader.readAsText(file)
  }).then(raw=>JSON.parse(raw))
}
type Evidence = {baselineHash:string;candidateHash:string;suiteHash:string;caseId:string;trial:number;expected:{group:string;replyContains?:string[]}}
function evidence(result:Result){
  return result.events.find(e=>e.kind==='发布评测')?.data as Evidence|undefined
}
function comparable(a?:Evidence,b?:Evidence){
  return !!a && !!b && [a.baselineHash,a.candidateHash,a.suiteHash].every(h=>/^[a-f0-9]{64}$/.test(h)) &&
    a.baselineHash===b.baselineHash && a.candidateHash===b.candidateHash && a.suiteHash===b.suiteHash &&
    !!a.caseId && a.caseId===b.caseId && a.trial===b.trial
}
type Row = { isolated?:boolean; owner: string; example: Example; before?: Result; after: Result; added: boolean }
const newCase = (): Example => ({input:'', expected:'', requiredTool:'', forbiddenTool:'', fixtures:[]})
const blank = (): Draft => ({id:'', revision:0, name:'', instructions:'', bindings:[], examples:[]})
const matches = (t: Tool, b: Binding) => t.source === b.source && t.sourceRevision === b.sourceRevision && t.spec.name === b.name
function validFixtures(raw:string){
  try {return Array.isArray(JSON.parse(raw))} catch {return false}
}
const pretty = (v: unknown) => JSON.stringify(v,null,2)
const tabs = ['技能','MCP 工具','测试','报告','发布','设置']
const paths=['#studio','#tools','#test','#reports','#release','#settings']
function toolPath(result:Result){
  return result.events.filter(e=>e.kind==='调度参数'||e.kind==='source')
    .map(e=>(e.data as {name?:string}).name).filter(Boolean).join(' → ')||'无执行记录'
}
const verdict = (r: Row) => {
  if (!r.before) return r.after.status
  if (![r.before,r.after].every(x=>['通过','失败'].includes(x.status))) return '不可比'
  if (r.isolated&&!comparable(evidence(r.before),evidence(r.after))) return '不可比'
  if (r.added && (!r.isolated||r.before.status==='失败'&&r.after.status==='通过')) return '新增 · '+r.after.status
  if (r.before.status==='通过' && r.after.status==='失败') return '退化'
  if (r.before.status==='失败') return r.after.status==='通过'?'恢复':'持续失败'
  return r.after.status
}

async function request<T>(path='', data?:unknown):Promise<T> {
  const response = await fetch('/api/admin/studio'+path,data===undefined?{}:{
    method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(data),
  })
  if(!response.ok) {
    const message:Record<number,string> = {400:'请检查指令、用例、固定数据和工具绑定，跨服务同名工具需先解决冲突。',
      401:'登录已过期，请返回管理首页重新登录。',409:'配置已变化，请重新加载后核对版本。',
      412:'请核对网关版本、用例覆盖、单技能结果及双方回放与三轮模型报告。',422:'此连接采用密钥引用，暂不支持通过工作台导入。',429:'评测并发已满，请稍后重试。',
      502:'无法发现 MCP 工具，请检查服务连接。',503:'评测服务或模型未就绪。'}
    if(path==='/suites'&&response.status===400){
      const detail=await response.json().catch(()=>null)
      if(detail?.message)throw Error((detail.row?'第 '+detail.row+' 条 · ':'')+detail.message)
    }
    throw new Error(message[response.status] || '请求失败 · '+response.status)
  }
  return response.json()
}

const phases={gateway:'网关文本',queue:'模型排队',model:'模型请求',tool:'工具调用',deadline:'请求超时',firstSignalMs:'首个信号',candidateMs:'最终候选',elapsedMs:'评测用时'}
function Stats({label,results}:{label:string;results:Result[]}){
  const values=results.map(r=>r.totalMs).sort((a,b)=>a-b)
  if(!values.length)return null
  const percentile=(p:number)=>values[Math.ceil(values.length*p)-1]
  return <div className="st-stats">
    <b>{label} · {values.length} 条</b>
    <span>平均 {Math.round(values.reduce((sum,n)=>sum+n,0)/values.length)} ms</span>
    <span>P50 {percentile(.5)} ms</span><span>P95 {percentile(.95)} ms</span>
    <span>最慢 {values[values.length-1]} ms</span>
  </div>
}

function Trace({label,result}:{label:string;result:Result}) {
  const run=result.events.find(e=>e.kind==='发布评测')
  const evidence=run?.data as {model?:string;protocol?:string}|undefined
  const gateway=result.events.some(e=>e.kind==='网关文本 · utteranceId')
  const observed=gateway && result.events.some(e=>e.kind==='候选返回'||e.kind==='最终回复')
  const protocol=observed?'已收到下行':evidence?.protocol==='已核验'?'已核验':
    evidence?.protocol==='证据不足'?'证据不足':'未采集'
  return <article><h3>{label} · {run?'服务端评测 · ':''}{result.status}</h3>
    {(run || gateway) && <section aria-label="证据范围">
      <div className="st-stats">
        <span>模型 · {evidence?.model==='已采集'?'已采集':'未采集'}</span>
        <span>协议 · {protocol}</span><span>设备 · 未采集</span>
      </div>
      <small>缺少设备回执，无法确认地图启动。</small>
    </section>}
    <div className="st-stats"><b>总耗时 {result.totalMs} ms</b><span>服务端评测 {result.elapsedMs} ms</span></div>
    {result.timings?.map((t,i)=><div className="st-phase" key={i}>
      <span>{t.round>0?'第 '+t.round+' 轮 · ':''}{phases[t.phase]||t.phase} {t.tool} {!['ok','通过'].includes(t.outcome)&&t.outcome}</span>
      <meter min={0} max={Math.max(1,result.elapsedMs,t.durationMs)} value={t.durationMs} aria-label={phases[t.phase]||t.phase}/>
      <span>{t.durationMs} ms</span>
    </div>)}
    <p>{(run||gateway) && result.reply && <b>回复原文 · </b>}{result.reply || '未返回文本'}</p>
    {result.reasons.map((reason,i)=><p key={i} className="err">{reason}</p>)}
    {result.events.map((event,i)=><details key={i}>
      <summary>{event.round ? '第 '+event.round+' 轮':'来源'} {event.kind}</summary>
      <pre>{typeof event.data==='string'?event.data:pretty(event.data)}</pre>
    </details>)}
  </article>
}

type DeviceRound={id:string;start:number;model:string;input:string;intent:string;result:string;offsets:Record<string,number>;spans:Record<string,number>}
type Report={seq:number;created:number;snapshot:string;owner:string;candidate:string;index:number;mode:string;input:string;status:string;elapsedMs:number;suiteHash?:string;caseId?:string;executionMode?:Execution;trial:number;rollback:number}
type Review={seq:number;created:number;snapshot:string;label:string;applied:number;rules:Draft[];status:string;instances:unknown[];suiteHash:string;baselineHash:string;candidateHash:string;reportIds:number[]}
const modeNames:Record<string,string>={before:'草稿 A',after:'草稿 B',baseline:'发布规则 A',candidate:'候选规则 B',single:'单技能',readonly:'真实只读 MCP',navigation:'导航网关',gateway:'当前网关'}
const names:Record<string,string>={utterance_start:'输入开始',vad_start:'语音开始',vad_end:'语音结束',device_arbiter_won:'端侧仲裁',execute:'执行回执',tts_play_start:'开始播放',tts_play_end:'播放结束',candidates_drawn:'候选绘制',candidate_tapped:'点击候选',map_launch_request:'地图请求',map_launch_accepted:'启动请求已受理',map_launch_failed:'启动失败',user_wait:'用户选择',tap_to_launch:'点击至受理'}
const ms=(n?:number)=>n==null?'未采集':n+' ms'
function download(data:unknown,name:string){
  const link=document.createElement('a')
  link.href=URL.createObjectURL(new Blob([pretty(data)],{type:'application/json'}))
  link.download=name+'.json';link.click();setTimeout(()=>URL.revokeObjectURL(link.href),1000)
}
function Devices(){
  const [list,setList]=useState<DeviceRound[]>([])
  const [query,setQuery]=useState('')
  const [status,setStatus]=useState('')
  async function load(id:string){
    setStatus('读取中…')
    try{
      const data=await request<DeviceRound[]>('/devices?id='+encodeURIComponent(id.trim()))
      setList(data);setStatus(data.length?'':'没有匹配的设备回执')
    }catch{setStatus('读取失败，请检查遥测连接')}
  }
  return <article><h2>Android 联测</h2>
    <p>在测试设备提交指令后读取回执。语音从说完起算，文本从提交起算。仅计算同轮设备单调时间，地图受理不代表开始导航。</p>
    <div className="st-toolbar"><label>指令 ID<input value={query} placeholder="留空读取最近 60 轮" onChange={e=>setQuery(e.target.value)}/></label>
      <button onClick={()=>load(query)}>读取设备回执</button>{status}</div>
    {list.map(r=><details key={r.id}><summary>{new Date(r.start).toLocaleString()} · {r.model||'未知设备'} · {r.input==='explicit_text'?'文本':'语音'} · {r.intent} {r.result}</summary>
      <small>{r.id}</small><div className="st-stats">{['execute','tts_play_start','candidates_drawn','user_wait','tap_to_launch','map_launch_accepted','map_launch_failed'].map(k=><span key={k}>{names[k]} {ms(r.spans[k])}</span>)}</div>
      <small>相对输入开始 · 含用户等待</small>
      {Object.entries(r.offsets).sort((a,b)=>a[1]-b[1]).map(([k,t])=><div className="st-phase" key={k}>
        <span>{names[k]}</span><meter min={0} max={Math.max(1,...Object.values(r.offsets))} value={t}/><span>+{ms(t)}</span></div>)}
      {!Object.keys(r.offsets).length&&<p>本轮未采集设备时钟，需使用新版 Android 客户端。</p>}
    </details>)}
  </article>
}

function History({retry}:{retry:(r:Report)=>void}){
  const [list,setList]=useState<Report[]>([])
  const [item,setItem]=useState<{row:Report;result:Result}>()
  const [error,setError]=useState('')
  async function read(before?:number){
    setError('')
    try{
      const data=await request<Report[]>('/reports'+(before?'?before='+before:''))
      setList(before?[...list,...data]:data)
      if(!data.length)setError('没有更多记录')
    }catch{setError('报告读取失败')}
  }
  return <article><div className="st-toolbar"><h2>历史记录</h2><button onClick={()=>read()}>读取历史报告</button>{error}</div>
    <small>按指令保存服务端耗时和脱敏证据。网关耗时从发送文本算到最终回复。</small>
    {item&&<><div className="st-toolbar"><b>{item.row.input}</b><button onClick={()=>download(item,'report-'+item.row.seq)}>导出证据</button>
      {item.row.suiteHash?<small>在发布规则对照中按用例集摘要重跑</small>:<button onClick={()=>retry(item.row)}>按原快照重跑</button>}<button onClick={()=>setItem(undefined)}>关闭</button></div>
      <Trace label={modeNames[item.row.mode]} result={item.result}/></>}
    {list.map(row=><button key={row.seq} className="st-case" onClick={async()=>{
      try{const result=await request<Result>('/reports/'+row.seq);setItem({row,result:{...result,totalMs:result.elapsedMs}})}
      catch{setError('证据读取失败')}
    }}>#{row.seq} {row.executionMode&&executions[row.executionMode]} {row.caseId} {new Date(row.created).toLocaleString()} · {modeNames[row.mode]} · {row.input} · {row.status} · {row.elapsedMs} ms <small>{row.snapshot.slice(0,10)}</small></button>)}
    {list.length>=100&&<button onClick={()=>read(list[list.length-1].seq)}>更早记录</button>}
  </article>
}

export default function Studio({skills,dirty,page,connections,settings,onExit}:{skills:Skill[];dirty:{current:boolean};page?:string;connections?:React.ReactNode;settings?:React.ReactNode;onExit?:()=>void}) {
  const [reviews,setReviews]=useState<Review[]>([])
  const [suite,setSuite]=useState<Suite>()
  const [digest,setDigest]=useState('')
  const [rollback,setRollback]=useState(0)
  const [probe,setProbe]=useState('')
  const [verified,setVerified]=useState(false)
  const [filter,setFilter]=useState('')
  const [mode,setMode]=useState('single')
  const all=mode!=='single'&&mode!=='readonly'
  const [budget,setBudget]=useState(0)
  const [section,setSection]=useState(Math.max(0,paths.indexOf(page||'')))
  const [policyDirty,setPolicyDirty]=useState(false)
  const tab=section
  useEffect(()=>{
    function sync(){setSection(Math.max(0,paths.indexOf(location.hash)))}
    window.addEventListener('popstate',sync)
    return ()=>window.removeEventListener('popstate',sync)
  },[])
  function setTab(n:number){
    setSection(n)
    if(page!==undefined&&location.hash!==paths[n])history.pushState(null,'',paths[n])
  }
  async function review(action:object){
    if(!confirm('approve' in action?'批准将写入配置并通知网关。确认发布？':'请核对候选规则和测试覆盖。确认提交审核？'))return
    const w=await request<Workspace>('/reviews',{snapshot:workspace?.snapshot,...action})
    if(w.snapshot!==workspace?.snapshot)setVerified(false)
    setWorkspace(w)
    setReviews(await request<Review[]>('/reviews'))
    setInfo('已记录操作，请核对发布状态。')
  }
  async function retry(row:Report){
    if(row.snapshot!==workspace?.snapshot)throw Error('配置已变化，无法按原快照重跑。')
    if(!confirm('将重新发送给模型或当前网关，外部数据可能变化。'))return
    const {snapshot,owner,candidate,index,mode}=row
    const result=await request<Result>('/evaluate',{snapshot,owner,candidate,index,mode})
    setRows([{owner:row.owner,example:{...newCase(),input:row.input},added:false,after:{...result,totalMs:result.elapsedMs}}])
    setBatch(modeNames[row.mode]+' · 重跑 · 服务端计时');select(0);setOnlyBad(false)
  }

  const [workspace,setWorkspace]=useState<Workspace>()
  const [draft,setDraft]=useState<Draft>(blank)

  const [index,setIndex]=useState(0)
  const [raw,setRaw]=useState('[]')

  const [busy,setBusy]=useState(false)
  const [error,setError]=useState('')
  const [info,setInfo]=useState('')
  const [rows,setRows]=useState<Row[]>([])
  const [batch,setBatch]=useState('')
  const [selected,select]=useState(-1)
  const [onlyBad,setOnlyBad]=useState(false)
  const [slowFirst,setSlowFirst]=useState(false)
  const stopped=useRef(false)
  const tools=workspace?.state.tools??[]
  const drafts=workspace?.state.drafts??[]
  const example=draft.examples[index]
  const current=rows[selected]
  const invalidRaw=!!example&&!validFixtures(raw)
  const modified=invalidRaw||JSON.stringify(draft)!==JSON.stringify(drafts.find(d=>d.id===draft.id)??blank())
  const missing=draft.bindings.filter(b=>!tools.some(t=>matches(t,b)))
  const owners=all?drafts:[draft]
  const count=mode==='navigation'?4:owners.reduce((n,d)=>n+d.examples.filter(e=>mode!=='gateway'||!e.forbiddenTool).length,0)
  const regressions=rows.filter(r=>verdict(r)==='退化').length
  const ordered=rows.map((row,i)=>({row,i}))
  if(slowFirst)ordered.sort((a,b)=>b.row.after.totalMs-a.row.after.totalMs)

  useEffect(()=>{
    if(tab!==4&&!(tab===2&&mode==='published'))return
    let alive=true
    request<Review[]>('/reviews').then(data=>{if(alive)setReviews(data)}).catch(e=>setError(e.message))
    return ()=>{alive=false}
  },[tab,mode])
  useEffect(()=>{
    let alive=true
    request<Workspace>().then(w=>{
      if(!alive)return
      setWorkspace(w)
      const d=w.state.drafts[0]
      if(d){setDraft(d);setRaw(pretty(d.examples[0]?.fixtures??[]))}
    }).catch(e=>{if(alive)setError(e.message)})
    return ()=>{alive=false;stopped.current=true}
  },[])
  useEffect(()=>{
    dirty.current=modified||busy||policyDirty
    const warn=(e:BeforeUnloadEvent)=>{if(dirty.current)e.preventDefault()}
    window.addEventListener('beforeunload',warn)
    return ()=>{dirty.current=false;window.removeEventListener('beforeunload',warn)}
  },[modified,busy,dirty,policyDirty])

  async function perform(fn:()=>Promise<void>){
    setBusy(true);setError('');setInfo('')
    try{await fn()}catch(e){setInfo('');setError(e instanceof Error?e.message:'操作失败')}
    finally{setBusy(false)}
  }
  function choose(d:Draft){
    if(modified&&!window.confirm('放弃未保存修改？'))return
    setDraft(d);setIndex(0);setRaw(pretty(d.examples[0]?.fixtures??[]));setInfo('');setError('');setTab(0)
  }
  function changeExamples(items:Example[],i:number){
    setDraft({...draft,examples:items});setIndex(i);setRaw(pretty(items[i]?.fixtures??[]))
  }
  function editCase(update:Partial<Example>){
    setDraft({...draft,examples:draft.examples.map((e,i)=>i===index?{...e,...update}:e)})
  }
  async function save(){
    const id=draft.id||'skill-'+Array.from(crypto.getRandomValues(new Uint32Array(3))).join('-')
    const saved=await request<Draft>('/drafts',{...draft,id})
    setDraft(saved)
    setWorkspace(await request<Workspace>())
    setInfo('已保存草稿 v'+saved.revision+'，未修改线上配置。')
  }
  async function run(singleIndex?:number){
    if(!workspace || !window.confirm('测试将发送给 DeepSeek。网关和只读模式会调用真实外部服务，可能产生费用。请确认没有敏感信息。'))return
    stopped.current=false
    const selectedMode=singleIndex===undefined||mode==='readonly'?mode:'single'
    const compare=selectedMode==='drafts'
    const nav=selectedMode==='navigation'
    const live=selectedMode==='gateway'
    const navDraft={...blank(),id:'G',name:'导航',examples:['导航到上海虹桥机场T2航站楼','导航到三亚凤凰国际机场','找北京的星巴克','找北京南站附近的充电站'].map(input=>({...newCase(),input}))}
    const plan=(nav?[navDraft]:compare||live?drafts:[draft]).flatMap(d=>d.examples.map((e,i)=>({d,e,i})))
      .filter(({i,e})=>(singleIndex===undefined||singleIndex===i)&&(!live||!e.forbiddenTool))
    setRows([]);select(-1);setOnlyBad(false);setTab(3)
    setBatch((nav?'导航网关':live?'当前网关':(compare?'全部草稿对照':'单技能隔离')+' · '+draft.name+' v'+draft.revision)+' · '+workspace.snapshot.slice(0,10))
    for(const [n,{d,e,i}] of plan.entries()){
      if(stopped.current)break
      setInfo('执行中 '+(n+1)+' / '+plan.length+' · '+d.name)
      const call=async(mode:string)=>{
        const start=performance.now()
        const result=await request<Omit<Result,'totalMs'>>('/evaluate',{mode,candidate:nav?'G':draft.id,owner:d.id,index:i,snapshot:workspace.snapshot})
        return {...result,totalMs:Math.round(performance.now()-start)}
      }
      const before=compare?await call('before'):undefined
      if(stopped.current)break
      const after=await call(compare?'after':selectedMode)
      setRows(prev=>[...prev,{owner:d.name,example:e,before,after,added:selectedMode==='drafts'&&d.id===draft.id}])
      if(plan.length===1)select(0)
    }
    setInfo(stopped.current?'已停止后续请求，保留完成的指令。':'执行结束 · 仅核对已设置的断言，语义请人工复核。')
  }
  async function loadSuite(file?:File){
    setSuite(undefined)
    const frozen=await (file?request<Suite>('/suites',await readJson(file)):request<Suite>('/suites/'+digest))
    setSuite(frozen);setDigest(frozen.suiteHash);setProbe(frozen.caseIds[0])
  }
  const target=rollback===0?draft.name:rollback===-1?'撤回全部规则':'恢复 #'+rollback
  const eligible=!busy&&!modified&&!!suite&&(rollback!==0||draft.revision>0&&!missing.length)
  async function compareSuite(executionMode:Execution){
    if(!workspace||!suite||!eligible)return
    if(executionMode!=='replay'&&!confirm(executionMode==='readonly'?
      '仅对候选发起一次真实模型与获准只读工具联调。确认用例无敏感信息且已获准外呼？':
      '将对两侧各运行三轮真实模型，工具使用固定数据。确认获准测试并承担模型费用？'))return
    const ids=executionMode==='readonly'?[probe]:suite.caseIds
    const trials=executionMode==='model'?3:1
    stopped.current=false
    setRows([]);select(-1);setOnlyBad(false);setTab(3)
    setBatch(executions[executionMode]+' · '+target+' · '+suite.suiteHash.slice(0,12))
    for(let trial=0;trial<trials;trial++){
      for(const [n,caseId] of ids.entries()){
        if(stopped.current)break
        setInfo('执行中 '+(trial*ids.length+n+1)+' / '+(trials*ids.length)+' · '+caseId)
        const arm=async(mode:string)=>{
          const start=performance.now()
          const result=await request<Omit<Result,'totalMs'>>('/evaluate',{mode,executionMode,trial,caseId,
            snapshot:workspace.snapshot,suiteHash:suite.suiteHash,candidate:rollback?'':draft.id,rollback})
          return {...result,totalMs:Math.round(performance.now()-start)}
        }
        const before=executionMode==='readonly'?undefined:await arm('baseline')
        if(stopped.current)break
        const after=await arm('candidate')
        const expected=evidence(after)?.expected
        const example={...newCase(),input:caseId,expected:expected?.replyContains?.join('、')||''}
        setRows(prev=>[...prev,{owner:executions[executionMode]+' · 第 '+(trial+1)+' 轮',example,before,after,
          isolated:true,added:!rollback&&expected?.group==='target'}])
        if(ids.length*trials===1)select(0)
      }
    }
    setInfo(stopped.current?'已停止后续请求，保留完成的报告。':'执行结束 · '+executions[executionMode]+' · 车机回执未采集')
  }
  const ready=workspace?.state.ready&&!modified&&draft.revision>0&&!missing.length
  return <div className="studio">
    <header><div><b>AutoVoice</b> 技能管理平台 <small>工作区 {workspace?.snapshot.slice(0,10)}</small></div>
      <button onClick={onExit}>退出</button></header>
    <nav>{tabs.map((t,i)=><button key={t} aria-pressed={tab===i} onClick={()=>setTab(i)}>{t}</button>)}</nav>
    {error&&<p className="err" role="alert">{error}</p>}
    {info&&<p role="status">{info}</p>}
    {!workspace&&!error&&<p>加载中…</p>}
    <SafetySettings active={tab===5} onDirty={setPolicyDirty}/>
    {tab===1&&connections}{tab===5&&settings}
    {workspace&&<>
    {[0,2,4].includes(tab)&&<section className="st-toolbar">
      <select aria-label="当前技能" disabled={busy} value={draft.id} onChange={e=>choose(drafts.find(d=>d.id===e.target.value)??blank())}>
        <option value="">新技能</option>{drafts.map(d=><option key={d.id} value={d.id}>{d.name} · v{d.revision}</option>)}
      </select>
      <button disabled={busy} onClick={()=>choose(blank())}>＋ 新建技能</button>
      <small>{modified?'未保存修改':draft.revision?'已保存 v'+draft.revision:'新草稿'}</small>
      <button className="save" disabled={busy||invalidRaw||!modified||!draft.name.trim()||!draft.instructions.trim()||!!missing.length}
        onClick={()=>perform(save)}>保存草稿</button>
    </section>}
    {tab===0&&<article><div className="st-toolbar"><h2>技能列表 · {drafts.length}</h2>
      <input aria-label="搜索技能" placeholder="按名称或 ID 筛选" value={filter} onChange={e=>setFilter(e.target.value)}/></div>
      <div className="st-cards">{drafts.filter(d=>(d.id+d.name).includes(filter)).map(d=><button className="st-case" key={d.id} disabled={busy}
        aria-pressed={d.id===draft.id} onClick={()=>choose(d)}><b>{d.name}</b><br/><small>草稿 v{d.revision} {d.bindings.length} 个工具 {d.examples.length} 条用例</small></button>)}</div>
      <small>导航、车控等内置逻辑仍由代码执行。工具连接与业务技能分别计数。</small></article>}
    {tab===0&&<div className="st-grid">
      <article><h2>技能规则</h2>
        <label>技能名称<input disabled={busy} value={draft.name} placeholder="输入业务名称" onChange={e=>setDraft({...draft,name:e.target.value})}/></label>
        <label>技能指令<textarea disabled={busy} rows={13} value={draft.instructions} onChange={e=>setDraft({...draft,instructions:e.target.value})}
          placeholder="写明触发条件、排除场景、缺参处理、工具使用和回复要求"/></label>
        <small>规则会加入评测系统提示词。纯文本技能无需绑定工具。</small>
      </article>
      <article><h2>工具绑定 · {draft.bindings.length}</h2>
        {missing.map((b,i)=><button key={i} disabled={busy} onClick={()=>setDraft({...draft,bindings:draft.bindings.filter(item=>item!==b)})}>移除失效绑定 {b.name}</button>)}
        {!tools.length&&<p>从已有业务 MCP 连接导入工具后，可在多个技能中复用。</p>}
        {tools.map(t=><label className="st-tool" key={t.source+':'+t.spec.name}>
          <input disabled={busy} type="checkbox" checked={draft.bindings.some(b=>matches(t,b))}
            onChange={e=>setDraft({...draft,bindings:e.target.checked?[...draft.bindings,{source:t.source,sourceRevision:t.sourceRevision,name:t.spec.name}]:draft.bindings.filter(b=>!matches(t,b))})}/>
          {t.spec.name} <small>{t.source}</small><div>{t.spec.description}</div>
        </label>)}
        <button onClick={()=>setTab(1)}>管理工具</button> <button onClick={()=>setTab(2)}>编写用例 →</button>
      </article>
    </div>}
    {tab===1&&<div className="st-grid"><article><h2>业务 MCP 连接</h2>
      <small>仅发现已配置的工具，不执行工具。连接修改后需重新导入。</small>
      {skills.filter(v=>v.scope==='llm').map(v=><div className="st-line" key={v.id}>{v.id} · {drafts.filter(d=>d.bindings.some(b=>b.source===v.id)).map(d=>d.name).join('、')||'未引用'} <small>{v.enabled?'已启用':'已停用'}</small>
        <button disabled={busy||modified} onClick={()=>perform(async()=>{
          const w=await request<Workspace>('/import/'+encodeURIComponent(v.id),{})
          setWorkspace(w);setInfo('已导入 '+w.state.tools.filter(t=>t.source===v.id).length+' 个工具')
        })}>发现并导入</button></div>)}
      <small>编辑或停用前请核对下方工具引用。</small>
    </article><article><h2>工具目录 · {tools.length}</h2>
      {modified&&<p>请先保存草稿再导入。</p>}
      {tools.map(t=><details key={t.source+':'+t.spec.name}><summary>{t.spec.name} · {t.source}</summary>
        <p>{t.spec.description}</p><pre>{pretty(t.spec.inputSchema)}</pre>
        引用技能 {drafts.filter(d=>d.bindings.some(b=>matches(t,b))).map(d=>d.name).join('、')||'暂无'}
      </details>)}
    </article></div>}
    {tab===2&&<>
      <article>
        <div className="st-toolbar">
          {Object.entries({single:'单技能隔离',readonly:'真实只读 MCP',drafts:'全部草稿对照',published:'发布规则对照',gateway:'网关观测',navigation:'导航观测 G01–G04'}).map(([k,label])=>
            <button key={k} disabled={busy} aria-pressed={mode===k} onClick={()=>setMode(k)}>{label}</button>)}
          {mode!=='published'&&<button className="save" disabled={busy||(!ready&&mode!=='navigation')||!count} onClick={()=>perform(()=>run())}>运行 {count} 条用例</button>}
        </div>
        {mode==='published'?<fieldset disabled={busy}>
          <p>以已核实网关规则为 A，候选为 B。回放使用固定响应，模型实测仅固定工具。只读联调单独记账。</p>
          <div className="st-toolbar">
            <label>导入验收用例集<input type="file" accept=".json" onChange={e=>{
              const file=e.target.files?.[0];e.target.value=''
              if(file)void perform(()=>loadSuite(file))
            }}/></label>
            <label>用例集摘要<input value={digest} onChange={e=>{setDigest(e.target.value.trim());setSuite(undefined)}}/></label>
            <button disabled={!/^[a-f0-9]{64}$/.test(digest)} onClick={()=>perform(()=>loadSuite())}>载入已冻结版本</button>
          </div>
          <label>评测目标<select value={rollback} onChange={e=>setRollback(Number(e.target.value))}>
            <option value={0}>当前技能 · {draft.name}</option>
            <option value={-1}>撤回全部规则</option>
            {reviews.filter(r=>r.applied).map(r=><option key={r.seq} value={r.seq}>恢复 #{r.seq} · {r.label}</option>)}
          </select></label>
          {suite&&<>
            <p>已冻结 {suite.caseIds.length} 条 · {suite.caseIds.join('、')}</p>
            <div className="st-toolbar">
              <button className="save" disabled={!eligible} onClick={()=>perform(()=>compareSuite('replay'))}>回放对照 · {suite.caseIds.length} 组</button>
              <button disabled={!eligible} onClick={()=>perform(()=>compareSuite('model'))}>模型对照 · {suite.caseIds.length*3} 组</button>
              <select aria-label="联调用例" value={probe} onChange={e=>setProbe(e.target.value)}>
                {suite.caseIds.map(id=><option key={id}>{id}</option>)}
              </select>
              <button disabled={!eligible} onClick={()=>perform(()=>compareSuite('readonly'))}>只读联调 · 仅候选</button>
            </div>
          </>}
        </fieldset>:mode==='readonly'?<p>真实 DeepSeek 和 MCP · 仅允许已绑定且标记只读的日期、天气、网页搜索。禁调用例在外呼前拦截，固定数据不参与。</p>:mode==='gateway'||mode==='navigation'?<p>真实网关与外部服务 · 只发文本，不连接车端执行器。跳过设置禁调工具的用例，结果需复核。候选耗时仅统计最终候选回复。</p>:<p>真实 DeepSeek · 固定工具数据</p>}
        {mode==='drafts'&&<p>A 排除当前草稿，B 加入当前草稿。共 {drafts.length} 个已保存技能，{count*2} 次执行。范围仅限工作台，不代表线上配置。</p>}
        {mode!=='published'&&all&&owners.some(d=>!d.examples.length)&&<p className="err">未覆盖 {owners.filter(d=>!d.examples.length).map(d=>d.name).join('、')}</p>}
        {mode!=='published'&&!workspace.state.ready&&<p>尚未配置 SKILL_EVAL_DEEPSEEK_API_KEY，可先编辑并保存用例。</p>}
        {modified&&<p>请先保存草稿，再执行测试。</p>}
      </article>
      {mode!=='published'&&<div className="st-grid">
        <article><h2>当前技能用例 · {draft.examples.length}</h2>
          <div className="st-toolbar">
            <button onClick={()=>download(draft.examples,draft.id+'-cases')}>导出用例</button>
            <button disabled={busy||invalidRaw||!example} onClick={()=>changeExamples([...draft.examples,example],draft.examples.length)}>复制</button>
            <label>追加 JSON 用例<input type="file" accept=".json" disabled={busy||invalidRaw} onChange={async e=>{
              const file=e.target.files?.[0];e.target.value=''
              if(!file)return
              await perform(async()=>{
                const data=await readJson(file)
                if(!Array.isArray(data)||!data.length)throw Error('请导入非空 JSON 数组')
                const items=data.map((v,i)=>{
                  const x={...newCase(),...v}
                  if(!['input','expected','requiredTool','forbiddenTool'].every(k=>typeof x[k]==='string')||!x.input.trim()||!Array.isArray(x.fixtures)
                    ||x.fixtures.some((f:Record<string,unknown>)=>!f?.name||typeof f.arguments!=='object'||!f.arguments||!('result' in f)))throw Error('第 '+(i+1)+' 条用例格式错误')
                  return {input:x.input,expected:x.expected,requiredTool:x.requiredTool,forbiddenTool:x.forbiddenTool,fixtures:x.fixtures}
                })
                changeExamples([...draft.examples,...items],draft.examples.length)
              })
            }}/></label>
          </div>
          {draft.examples.map((e,i)=><button className="st-case" disabled={invalidRaw} key={i} aria-pressed={index===i}
            onClick={()=>changeExamples(draft.examples,i)}>{i+1} {e.input||'未填写指令'}</button>)}
          <button disabled={busy||invalidRaw} onClick={()=>changeExamples([...draft.examples,newCase()],draft.examples.length)}>＋ 添加用例</button>
        </article>
        <article>{example?<fieldset disabled={busy}>
          <label>用户指令<input value={example.input} onChange={e=>editCase({input:e.target.value})}/></label>
          <label>回复需包含<input value={example.expected} placeholder="可选，按原文匹配" onChange={e=>editCase({expected:e.target.value})}/></label>
          <label>必须调用<input value={example.requiredTool} placeholder="可选，工具名称" onChange={e=>editCase({requiredTool:e.target.value.trim()})}/></label>
          <label>禁止调用<input value={example.forbiddenTool} placeholder="可选，工具名称" onChange={e=>editCase({forbiddenTool:e.target.value.trim()})}/></label>
          <label>固定返回 · 按工具名和参数精确匹配<textarea rows={5} value={raw} onChange={e=>{
            setRaw(e.target.value)
            try{
              const parsed=JSON.parse(e.target.value)
              if(!Array.isArray(parsed))throw Error()
              editCase({fixtures:parsed});setError('')
            }catch{setError('固定返回必须是 JSON 数组。')}
          }}/></label>
          <small>格式示例</small><pre>{'[{"name":"lookup","arguments":{"id":1},"result":{"value":"示例"}}]'}</pre>
          <button onClick={()=>{if(window.confirm('从草稿移除此用例？'))changeExamples(draft.examples.filter((_,i)=>i!==index),0)}}>移除用例</button>{' '}
          <button disabled={!ready} onClick={()=>perform(()=>run(index))}>仅运行此条</button>
        </fieldset>:<p>按实际需求添加用例，未设置断言时只记录执行过程。</p>}</article>
      </div>}
    </>}
    {tab===3&&<>
      <article>
        <div className="st-toolbar"><h2>执行报告</h2><small>{batch}</small>
          {busy&&<button onClick={()=>{stopped.current=true}}>停止后续请求</button>}
          <label>总耗时预算 ms<input type="number" min="0" placeholder="不限制" value={budget||''} onChange={e=>setBudget(Math.max(0,Number(e.target.value)))}/></label>
          {budget>0&&<b>超时 {rows.filter(r=>r.after.totalMs>budget).length} 条</b>}
          <button onClick={()=>setTab(2)}>测试中心</button>
        </div>
        <small>完成的指令可在下方历史记录中重新查看。</small>
        {rows.length>0&&<>
          <Stats label="A 总耗时" results={rows.flatMap(r=>r.before?[r.before]:[])}/>
          <Stats label={rows[0].before?'B 总耗时':'总耗时'} results={rows.map(r=>r.after)}/>
          <small>本批实时总耗时含浏览器网络和报告传输，历史报告及重跑按服务端计时，不含语音和车机执行。统计含失败与异常，少于 20 条时 P95 等于最大值。</small>
          <div className="st-line">
          已完成 {rows.length} 条 通过 {rows.filter(r=>r.after.status==='通过').length} 条
          <button aria-pressed={slowFirst} onClick={()=>setSlowFirst(!slowFirst)}>{rows[0].before?'B 组慢优先':'慢优先'}</button>
          {rows[0].before&&<button aria-pressed={onlyBad} onClick={()=>{setOnlyBad(!onlyBad);select(-1)}}>仅看退化 · {regressions}</button>}
          </div>
        </>}
        {ordered.map(({row,i})=>onlyBad&&verdict(row)!=='退化'?null:
          <button className="st-result" aria-pressed={selected===i} key={i} onClick={()=>select(i)}>
            <span>{row.example.input}<small>{row.owner}</small></span>
            {row.before&&<span>A · {row.before.status}<small>{toolPath(row.before)}</small></span>}
            <span>{row.before?'B · ':''}{row.after.reply||row.after.status}<small>{toolPath(row.after)}</small></span>
            <div className="st-ms">
              {row.before&&<small>A {row.before.totalMs} ms</small>}
              {budget>0&&row.after.totalMs>budget&&<strong className="err">超预算</strong>}<b>{row.before?'B ':'总耗时 '}{row.after.totalMs} ms</b>
              {row.before&&<small>B − A {row.after.totalMs>row.before.totalMs?'+':''}{row.after.totalMs-row.before.totalMs} ms</small>}
            </div>
            <strong className={['退化','失败','不可比','持续失败','新增 · 失败','运行异常'].includes(verdict(row))?'err':''}>{verdict(row)} ›</strong>
          </button>)}
      </article>
      {current&&<section key={selected}>
        <h2>{current.example.input}</h2>
        {current.isolated?<details><summary>冻结的业务断言</summary><pre>{pretty(evidence(current.after)?.expected)}</pre></details>:
          <p>预期文本 {current.example.expected||'未设置'} 必调 {current.example.requiredTool||'—'} 禁调 {current.example.forbiddenTool||'—'}</p>}
        <div className={current.before?'st-pair':''}>
          {current.before&&<Trace label="A · 基线" result={current.before}/>}
          <Trace label={current.before?'B · 候选':'执行结果'} result={current.after}/>
        </div>
      </section>}
      <History retry={r=>perform(()=>retry(r))}/>
      <Devices/>
    </>}
    {tab===4&&<article><h2>规则审核与发布</h2>
      <RuntimeStatus key={workspace.snapshot} onVerified={setVerified}/>
      <p>提交前请完成单技能测试、固定回放及三轮模型对照。回滚也需按目标版本重新评测。</p>
      <p>目标 · {target} · 用例集 · {suite?.suiteHash.slice(0,16)||'未载入'}</p>
      <div className="st-toolbar">
        <button disabled={busy} onClick={()=>{setMode('published');setTab(2)}}>选择评测目标与用例集</button>
        <button disabled={!verified||!eligible||(!rollback&&!ready)}
          onClick={()=>perform(()=>review({candidate:rollback?'':draft.id,rollback,suiteHash:suite?.suiteHash}))}>
          {rollback?'提交回滚审核':'提交当前技能审核'}</button>
        <button disabled={busy} onClick={()=>perform(async()=>setReviews(await request<Review[]>('/reviews')))}>刷新审核记录</button>
      </div>
      {reviews.map(r=><details key={r.seq}><summary>#{r.seq} · {r.label} · {new Date(r.created).toLocaleString()} · {r.applied?(states[r.status]||'历史写入，未核实'):r.snapshot===workspace.snapshot?'待审核':'已失效'}</summary>
        <pre>{pretty({用例集:r.suiteHash,基线:r.baselineHash,候选:r.candidateHash,实例:r.instances,报告编号:r.reportIds,规则:r.rules})}</pre>
        {r.applied?<button disabled={busy||modified} onClick={()=>{setRollback(r.seq);setMode('published');setTab(2)}}>评测回滚到此版本</button>:
        <button disabled={!verified||busy||modified||r.snapshot!==workspace.snapshot||!r.suiteHash} onClick={()=>perform(()=>review({approve:r.seq}))}>审核通过并发布</button>}
      </details>)}
    </article>}
    </>}
  </div>
}

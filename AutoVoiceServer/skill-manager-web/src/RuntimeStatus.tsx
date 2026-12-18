import {useEffect, useState} from 'react'

type State = 'active'|'pending'|'partial'|'unverified'
type Receipt = {releaseId?:string;releaseSeq?:number;instanceId:string;state:State;buildSha:string;snapshotVersion:number;contentHash:string;reason:string}
type Runtime = {state:State;instances:Receipt[]}
const label:Record<State,string> = {active:'已生效',partial:'部分生效',pending:'未生效',unverified:'无法核实'}
const reasons:Record<string,string> = {unknown_build_or_version:'缺少构建或版本信息',refresh_incomplete:'刷新未完成，请检查网关加载状态',
  release_sequence_changed:'网关仍在使用其他发布版本',candidate_digest_changed:'内容摘要与期望版本不一致',
  skill_authorization_changed:'技能或工具授权不一致',legacy_manifest:'网关快照协议需要升级',
  prompt_or_digest_changed:'提示词或摘要不一致',sources_changed:'启用的连接已变化',source_revision_changed:'连接版本不一致',
  binding_unavailable:'能力绑定不可用',unreachable:'无法读取实例'}

export default function RuntimeStatus({onVerified}:{onVerified:(ok:boolean)=>void}){
  const [runtime,setRuntime]=useState<Runtime>()
  const [attempt,setAttempt]=useState(0)
  useEffect(()=>{
    const abort = new AbortController()
    onVerified(false)
    setRuntime(undefined)
    fetch('/api/admin/runtime',{signal:abort.signal,cache:'no-store'}).then(async response=>{
      if (!response.ok) throw new Error()
      const data:Runtime=await response.json()
      if (!Array.isArray(data.instances)) throw new Error()
      if (abort.signal.aborted) return
      setRuntime(data)
      onVerified(data.state==='active'&&data.instances.length>0&&data.instances.every(r=>r.state==='active'))
    }).catch(()=>{if(!abort.signal.aborted)setRuntime({state:'unverified',instances:[]})})
    return ()=>abort.abort()
  },[attempt,onVerified])
  return <section aria-label="运行快照">
    <div className="st-toolbar"><h3>网关实例</h3>
      <strong className={runtime&&runtime.state!=='active'?'err':''}>{runtime?label[runtime.state]:'正在核对…'}</strong>
      <button disabled={!runtime} onClick={()=>setAttempt(n=>n+1)}>重新核对</button>
    </div>
    {runtime&&!runtime.instances.length&&<p>暂无可信运行快照，请检查实例配置和连接。</p>}
    {runtime?.instances.map(r=><div key={r.instanceId} className="st-line">
      <b>{r.instanceId} · {label[r.state]}</b>
      <small>{r.releaseId==='initial'?'初始版本 · ':r.releaseSeq!=null?'发布 #'+r.releaseSeq+' · ':''}快照 v{r.snapshotVersion} · 构建 {r.buildSha?.slice(0,12)||'未知'} · 内容 {r.contentHash?.slice(0,12)||'未知'}</small>
      {r.reason&&<span>{reasons[r.reason]||'请核对配置'}</span>}
    </div>)}
  </section>
}

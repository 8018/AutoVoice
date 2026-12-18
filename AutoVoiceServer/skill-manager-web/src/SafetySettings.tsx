import { useEffect, useState } from 'react'

type Mode = 'ENFORCE' | 'AUDIT'
type Policy = { version:number, words:string[], semanticMode:Mode }
type Revision = {version:number, publishedAt:number, restoredFrom:number|null, wordCount:number, semanticMode:Mode}
type Workspace = { policy:Policy, history:Revision[] }
type Decision = { blocked:boolean, source:string, categories:string[] }
const path = '/api/admin/studio/content-safety'
const labels:Record<string,string> = {
  BASELINE:'内置规则', DICTIONARY:'附加词表', SEMANTIC:'语义模型', NONE:'未命中',
  POLITICAL_LEADER:'政治领袖', POLITICAL:'政治', RACE_ETHNICITY:'种族', DISCRIMINATION:'歧视'
}

async function request<T>(suffix = '', method = 'GET', data?:unknown):Promise<T> {
  const response = await fetch(path + suffix, {
    method, headers:{'Content-Type':'application/json'}, body:JSON.stringify(data)
  })
  if (response.status === 401) throw Error('登录已过期，请重新登录。')
  if (response.status === 409) throw Error('版本已变化。请保留草稿副本，重新加载后核对修改。')
  if (response.status === 400) throw Error('请检查词数、词长和重复项。词条不能包含控制字符或命中固定拒答。')
  if (!response.ok) throw Error('请求失败，请检查管理服务。')
  return response.json()
}

export default function SafetySettings({active,onDirty}:{active:boolean,onDirty:(value:boolean)=>void}) {
  const [saved,setSaved] = useState<Workspace>()
  const [raw,setRaw] = useState('')
  const [mode,setMode] = useState<Mode>('ENFORCE')
  const [text,setText] = useState('')
  const [result,setResult] = useState<Decision>()
  const [error,setError] = useState('')
  const [info,setInfo] = useState('')
  const [busy,setBusy] = useState(false)
  const [target,setTarget] = useState(0)
  const [started,setStarted] = useState(false)
  const version = saved?.policy.version ?? 0
  const words = raw.split(/\r?\n/).map(s=>s.trim()).filter(Boolean)
  const policy = {version,words,semanticMode:mode}
  const modified = !!saved && (saved.policy.words.join('\n') !== words.join('\n') || saved.policy.semanticMode !== mode)

  useEffect(()=>{onDirty(modified || busy)},[modified,busy,onDirty])

  function install(workspace:Workspace) {
    setRaw(workspace.policy.words.join('\n'))
    setMode(workspace.policy.semanticMode)
    setSaved(workspace)
    setTarget(Math.max(0,workspace.policy.version-1))
  }

  async function perform(action:()=>Promise<void>) {
    setError(''); setInfo(''); setBusy(true); setResult(undefined)
    try { await action() }
    catch (e) { setError(e instanceof Error ? e.message : '操作失败，请重试。') }
    finally { setBusy(false) }
  }

  function reload() {
    if (modified && !confirm('重新加载会放弃当前词表和审核模式的修改，继续吗？')) return
    perform(async()=>install(await request<Workspace>()))
  }
  useEffect(()=>{
    if (active && !started) { setStarted(true); reload() }
  },[active,started])

  function publish(rollback:boolean) {
    const question = rollback ? '将 v'+target+' 的词表和语义模式发布为新版本，继续吗？'
      : '将发布 '+words.length+' 个附加词，语义审核'+(mode==='AUDIT'?'仅记录命中':'拦截命中')+'。确认发布吗？'
    if (!confirm(question)) return
    perform(async()=>{
      install(rollback ? await request<Workspace>('/rollback','POST',{version,target})
        : await request<Workspace>('','PUT',policy))
      setInfo('策略已保存。已接入的网关和语音合成服务将在下次同步时生效。')
    })
  }

  if (!active) return null
  return <article className="safety">
    <div className="st-toolbar">
      <h2>内容审核</h2>
      {saved && <span className="badge on">当前版本 v{version}</span>}
      {modified && <small>草稿未发布</small>}
      <button disabled={busy} onClick={reload}>重新加载</button>
    </div>
    <p>适用于普通业务网关和独立语音合成。Omni 由供应商审核。命中时统一回复「不支持这个问题，换个别的吧。」</p>
    {error && <p className="err" role="alert">{error}</p>}
    {info && <p role="status">{info}</p>}
    {!saved && busy && <p>正在加载审核策略…</p>}
    {saved && <fieldset disabled={busy}>
      <div className="st-pair">
        <div>
          <label>附加敏感词<textarea rows={8} value={raw} placeholder="每行一个词" onChange={e=>{
            setRaw(e.target.value);setResult(undefined);setInfo('')
          }}/></label>
          <small>{words.length} / 2000 个词。每行一个，忽略标点与空格后须为 2 至 64 个字符。清空仅移除附加词。</small>
        </div>
        <div>
          <label>语义审核<select value={mode} onChange={e=>{
            setMode(e.target.value as Mode);setResult(undefined);setInfo('')
          }}>
            <option value="ENFORCE">命中时拒答</option>
            <option value="AUDIT">仅审计语义命中</option>
          </select></label>
          <small>内置规则和附加词表始终拦截。审核日志仅记录命中信息。</small>
          <label>试判文本<textarea rows={2} maxLength={4096} value={text} placeholder="使用示例句测试当前草稿"
            onChange={e=>{setText(e.target.value);setResult(undefined)}}/></label>
          <div className="st-toolbar">
            <button disabled={!text.trim()} onClick={()=>perform(async()=>{
              setResult(await request<Decision>('/preview','POST',{policy,text}))
            })}>试判草稿</button>
            {result && <output>{[result.blocked?'拒答':'放行',labels[result.source],...result.categories.map(c=>labels[c])].join(' · ')}</output>}
          </div>
        </div>
      </div>
      <div className="st-toolbar">
        <button className="save" disabled={!modified || words.length>2000} onClick={()=>publish(false)}>发布策略</button>
        {version>0 && <>
          <select aria-label="历史版本" value={target} disabled={modified} onChange={e=>setTarget(Number(e.target.value))}>
            {saved.history.filter(h=>h.version<version).map(h=><option key={h.version} value={h.version}>
              v{h.version} · {new Date(h.publishedAt).toLocaleString()} · {h.wordCount} 词 · {h.semanticMode==='AUDIT'?'审计':'拦截'}
              {h.restoredFrom!==null?' · 来自 v'+h.restoredFrom:''}
            </option>)}
            <option value={0}>v0 · 初始策略 · 0 词 · 拦截</option>
          </select>
          <button disabled={modified} onClick={()=>publish(true)}>回滚到 v{target}</button>
        </>}
      </div>
    </fieldset>}
  </article>
}

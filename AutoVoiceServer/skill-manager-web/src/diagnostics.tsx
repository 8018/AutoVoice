import { useState } from 'react'
import { legacyDevices, legacyReport, legacyReports } from './platformApi'

export type ReportResult = {
  events: { kind: string; round: number; data: unknown }[]
  status: string; reasons: string[]; reply: string; elapsedMs: number; totalMs?: number
  timings?: { phase: string; round: number; tool: string; durationMs: number; outcome: string }[]
}
type Report = {
  seq: number; created: number; snapshot: string; owner: string; candidate: string; index: number
  mode: string; input: string; status: string; elapsedMs: number; suiteHash?: string; caseId?: string
  executionMode?: string; trial: number; rollback: number
}
const phases: Record<string, string> = {
  gateway: '网关文本', queue: '模型排队', model: '模型请求', tool: '工具调用', deadline: '请求超时',
  firstSignalMs: '首个信号', candidateMs: '最终候选', elapsedMs: '评测用时',
}
const names: Record<string, string> = {
  utterance_start: '输入开始', vad_start: '语音开始', vad_end: '语音结束', device_arbiter_won: '端侧仲裁',
  execute: '执行回执', tts_play_start: '开始播放', tts_play_end: '播放结束', candidates_drawn: '候选绘制',
  candidate_tapped: '点击候选', map_launch_request: '地图请求', map_launch_accepted: '启动请求已受理',
  map_launch_failed: '启动失败', user_wait: '用户选择', tap_to_launch: '点击至受理',
}
const pretty = (v: unknown) => JSON.stringify(v, null, 2)
const modeNames: Record<string, string> = {
  before: '草稿 A', after: '草稿 B', baseline: '发布规则 A', candidate: '候选规则 B', single: '单技能',
  readonly: '真实只读 MCP', navigation: '导航网关', gateway: '当前网关',
}
const ms = (n?: number) => n == null ? '未采集' : n + ' ms'
function download(data: unknown, name: string) {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([pretty(data)], { type: 'application/json' }))
  link.download = name + '.json'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}

export function Stats({ label, results }: { label: string; results: ReportResult[] }) {
  const values = results.map(r => r.totalMs ?? r.elapsedMs).filter((n): n is number => typeof n === 'number').sort((a, b) => a - b)
  if (!values.length) return null
  const percentile = (p: number) => values[Math.ceil(values.length * p) - 1]
  return <div className="st-stats">
    <b>{label} · {values.length} 条</b>
    <span>平均 {Math.round(values.reduce((sum, n) => sum + n, 0) / values.length)} ms</span>
    <span>P50 {percentile(.5)} ms</span><span>P95 {percentile(.95)} ms</span>
    <span>最慢 {values[values.length - 1]} ms</span>
  </div>
}

export function Trace({ label, result }: { label: string; result: ReportResult }) {
  const run = result.events.find(e => e.kind === '发布评测')
  const evidence = run?.data as { model?: string; protocol?: string } | undefined
  const gateway = result.events.some(e => e.kind === '网关文本 · utteranceId')
  const observed = gateway && result.events.some(e => e.kind === '候选返回' || e.kind === '最终回复')
  const protocol = observed ? '已收到下行' : evidence?.protocol === '已核验' ? '已核验'
    : evidence?.protocol === '证据不足' ? '证据不足' : '未采集'
  return <article>
    <h3>{label} · {run ? '服务端评测 · ' : ''}{result.status}</h3>
    {(run || gateway) && <section aria-label="证据范围">
      <div className="st-stats">
        <span>模型 · {evidence?.model === '已采集' ? '已采集' : '未采集'}</span>
        <span>协议 · {protocol}</span><span>设备 · 未采集</span>
      </div>
      <small>缺少设备回执，无法确认地图启动。</small>
    </section>}
    <div className="st-stats"><b>总耗时 {result.totalMs ?? result.elapsedMs} ms</b><span>服务端评测 {result.elapsedMs} ms</span></div>
    {result.timings?.map((t, i) => <div className="st-phase" key={i}>
      <span>{t.round > 0 ? '第 ' + t.round + ' 轮 · ' : ''}{phases[t.phase] || t.phase} {t.tool} {!['ok', '通过'].includes(t.outcome) && t.outcome}</span>
      <meter min={0} max={Math.max(1, result.elapsedMs, t.durationMs)} value={t.durationMs} aria-label={phases[t.phase] || t.phase} />
      <span>{t.durationMs} ms</span>
    </div>)}
    <p>{(run || gateway) && result.reply && <b>回复原文 · </b>}{result.reply || '未返回文本'}</p>
    {result.reasons.map((reason, i) => <p key={i} className="err">{reason}</p>)}
    {result.events.map((event, i) => <details key={i}>
      <summary>{event.round ? '第 ' + event.round + ' 轮' : '来源'} {event.kind}</summary>
      <pre>{typeof event.data === 'string' ? event.data : pretty(event.data)}</pre>
    </details>)}
  </article>
}

type DeviceRound = {
  id: string; start: number; model: string; input: string; intent: string; result: string
  offsets: Record<string, number>; spans: Record<string, number>
}

export function History({ retry }: { retry?: (r: Report) => void }) {
  const [list, setList] = useState<Report[]>([])
  const [item, setItem] = useState<{ row: Report; result: ReportResult }>()
  const [error, setError] = useState('')
  async function read(before?: number) {
    setError('')
    try {
      const data = await legacyReports(before) as Report[]
      setList(before ? [...list, ...data] : data)
      if (!data.length) setError('没有更多记录')
    } catch { setError('报告读取失败') }
  }
  return <article><div className="st-toolbar"><h2>历史记录</h2><button onClick={() => read()}>读取历史报告</button>{error}</div>
    <small>按指令保存服务端耗时和脱敏证据。网关耗时从发送文本算到最终回复。</small>
    {item && <><div className="st-toolbar"><b>{item.row.input}</b><button onClick={() => download(item, 'report-' + item.row.seq)}>导出证据</button>
      {!item.row.suiteHash && retry && <button onClick={() => retry(item.row)}>按原快照重跑</button>}<button onClick={() => setItem(undefined)}>关闭</button></div>
      <Trace label={modeNames[item.row.mode] || item.row.mode} result={item.result} /></>}
    {list.map(row => <button key={row.seq} className="st-case" onClick={async () => {
      try {
        const result = await legacyReport(row.seq) as ReportResult
        setItem({ row, result: { ...result, totalMs: result.elapsedMs } })
      } catch { setError('证据读取失败') }
    }}>#{row.seq} {row.caseId} {new Date(row.created).toLocaleString()} · {modeNames[row.mode] || row.mode} · {row.input} · {row.status} · {row.elapsedMs} ms <small>{row.snapshot?.slice(0, 10)}</small></button>)}
    {list.length >= 100 && <button onClick={() => read(list[list.length - 1].seq)}>更早记录</button>}
  </article>
}

export function Devices() {
  const [list, setList] = useState<DeviceRound[]>([])
  const [query, setQuery] = useState('')
  const [status, setStatus] = useState('')
  async function load(id: string) {
    setStatus('读取中…')
    try {
      const data = await legacyDevices(id) as DeviceRound[]
      setList(data)
      setStatus(data.length ? '' : '没有匹配的设备回执')
    } catch { setStatus('读取失败，请检查遥测连接') }
  }
  return <article><h2>Android 联测</h2>
    <p>在测试设备提交指令后读取回执。语音从说完起算，文本从提交起算。仅计算同轮设备单调时间，地图受理不代表开始导航。</p>
    <div className="st-toolbar"><label>指令 ID<input value={query} placeholder="留空读取最近 60 轮" onChange={e => setQuery(e.target.value)} /></label>
      <button onClick={() => load(query.trim())}>读取设备回执</button>{status}</div>
    {list.map(r => <details key={r.id}><summary>{new Date(r.start).toLocaleString()} · {r.model || '未知设备'} · {r.input === 'explicit_text' ? '文本' : '语音'} · {r.intent} {r.result}</summary>
      <small>{r.id}</small><div className="st-stats">{['execute', 'tts_play_start', 'candidates_drawn', 'user_wait', 'tap_to_launch', 'map_launch_accepted', 'map_launch_failed'].map(k => <span key={k}>{names[k]} {ms(r.spans?.[k])}</span>)}</div>
      <small>相对输入开始 · 含用户等待</small>
      {Object.entries(r.offsets || {}).sort((a, b) => a[1] - b[1]).map(([k, t]) => <div className="st-phase" key={k}>
        <span>{names[k] || k}</span><meter min={0} max={Math.max(1, ...Object.values(r.offsets))} value={t} /><span>+{ms(t)}</span></div>)}
      {!Object.keys(r.offsets || {}).length && <p>本轮未采集设备时钟，需使用新版 Android 客户端。</p>}
    </details>)}
  </article>
}

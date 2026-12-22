import { useEffect, useState } from 'react'
import { request } from './inviteApi'

const services: Record<string, string> = {
  DEEPSEEK: 'DeepSeek', DEEPSEEK_SEARCH: 'DeepSeek 搜索', XFYUN_ASR: '讯飞语音识别',
  SAMBERT: 'Sambert 语音合成', AMAP: '高德地图', MCP: 'MCP', NEWS: '新闻',
  TRAVEL: '旅行', TRAVEL_SEARCH: '旅行搜索', QWEN_OMNI: 'Qwen Omni',
  CHAT_OPEN: '闲聊开启', CHAT_RENEW: '闲聊续期', CHAT_EXTRA: '闲聊附加',
  CHAT_ASR: '闲聊语音识别', OTHER: '其他',
}

interface Totals {
  settledNanos: number; heldNanos: number; attempts: number
  inputTokens: number; cachedInputTokens?: number; outputTokens: number; audioIn: number; audioOut: number; chars: number; calls: number
}
interface Row { key: string; today: Totals; cumulative: Totals }
interface Invoice { service: string; date: string; nanos: number; estimatedNanos?: number | null }
interface Summary {
  date: string; cycle: number; dailyLimitNanos: number; totalLimitNanos: number
  today: Totals; cumulative: Totals; blocked: boolean; level: number
  services: Row[]; members: Row[]; invoices: Invoice[]; alerts: string[]
}

const scale = 1_000_000_000
const currency = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 9 })
const yuan = (n: number) => '¥' + currency.format(n / scale)
function nanos(amount: string) {
  if (!/^\d{1,7}(\.\d{1,9})?$/.test(amount)) return null
  const [whole, fraction = ''] = amount.split('.')
  const value = Number(whole) * scale + Number(fraction.padEnd(9, '0'))
  return Number.isSafeInteger(value) ? value : null
}

function Budget({ label, totals, limit }: { label: string; totals: Totals; limit: number }) {
  const used = totals.settledNanos + totals.heldNanos
  return <div className="p-card">
    <strong>{label} · {yuan(used)} / {yuan(limit)}</strong>
    <progress aria-label={label} value={used} max={limit} style={{ width: '100%' }} />
    <small>估算 {yuan(totals.settledNanos)} · 预留 {yuan(totals.heldNanos)} · 剩余 {yuan(Math.max(0, limit - used))}</small>
  </div>
}

function Usage({ rows }: { rows: Row[] }) {
  return <details>
    <summary>服务用量明细（今日 / 累计）</summary>
    <div className="p-table-wrap"><table className="p-table">
      <thead><tr><th>服务</th><th>文本输入 Token</th><th>其中命中缓存</th><th>文本输出 Token</th><th>音频输入 Token</th>
        <th>音频输出 Token</th><th>字符</th><th>调用数</th></tr></thead>
      <tbody>{rows.map(row => <tr key={row.key}>
        <td>{services[row.key] || row.key}</td>
        {(['inputTokens', 'cachedInputTokens', 'outputTokens', 'audioIn', 'audioOut', 'chars', 'calls'] as const).map(key =>
          <td key={key}>{row.today[key] ?? 0} / {row.cumulative[key] ?? 0}</td>)}
      </tr>)}</tbody>
    </table></div>
  </details>
}

function Breakdown({ title, rows, names }: { title: string; rows: Row[]; names: Record<string, string> }) {
  return <section className="p-panel">
    <h2>按{title}统计</h2>
    {rows.length === 0 ? <p className="p-empty">暂无记录</p> :
      <div className="p-table-wrap"><table className="p-table">
        <thead><tr><th>{title}</th><th>今日估算</th><th>今日预留</th><th>累计估算</th><th>累计预留</th><th>预留笔数（今日 / 累计）</th></tr></thead>
        <tbody>{rows.map(row => <tr key={row.key}>
          <td>{names[row.key] || row.key.slice(0, 8)}{title === '成员' && names[row.key] && <small>{row.key.slice(0, 8)}</small>}</td>
          <td>{yuan(row.today.settledNanos)}</td><td>{yuan(row.today.heldNanos)}</td>
          <td>{yuan(row.cumulative.settledNanos)}</td><td>{yuan(row.cumulative.heldNanos)}</td>
          <td>{row.today.attempts} / {row.cumulative.attempts}</td>
        </tr>)}</tbody>
      </table></div>}
    {title === '服务' && rows.length > 0 && <Usage rows={rows} />}
  </section>
}

function policy(data: Summary) {
  if (data.blocked) return '已熔断，暂停新付费请求'
  if (data.level >= 90) return '仅开放讯飞语音识别、DeepSeek 和 Sambert'
  if (data.level >= 80) return '暂停开启新闲聊'
  if (data.level >= 50) return '预算已使用过半'
  return '预算正常'
}

export default function InviteCosts({ members }: { members: { memberId: string; note: string }[] }) {
  const [data, setData] = useState<Summary>()
  const [writing, setWriting] = useState(false)
  const [busy, setBusy] = useState(true)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [selectedDay, setDay] = useState<string>()
  const day = selectedDay ?? data?.date ?? ''
  const [service, setService] = useState('DEEPSEEK')
  const [amount, setAmount] = useState('')

  async function refresh(signal?: AbortSignal, write?: { path: string; body: object; success: string }) {
    setBusy(true)
    setNotice('')
    setError('')
    try {
      if (write) {
        setWriting(true)
        await request('costs/' + write.path, write.body)
        setNotice(write.success)
        if (write.path === 'invoice') {
          setAmount('')
          setDay(undefined)
        }
      }
      const summary = await request<Summary>('costs', undefined, signal)
      if (!signal?.aborted) {
        setData(summary)
      }
    } catch (e) {
      if (!signal?.aborted) {
        setData(undefined)
        setError(e === 401 || e === 403 ? '请重新登录管理站点。'
          : e === 409 ? '累计周期已变化，请刷新费用后核对。'
          : e === 400 ? '请核对账单日期、服务、金额或重置参数。'
          : '费用服务不可用，请刷新核对结果后再操作。')
      }
    } finally {
      if (!signal?.aborted) {
        setBusy(false)
        setWriting(false)
      }
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    void refresh(controller.signal)
    return () => controller.abort()
  }, [])

  useEffect(() => {
    if (busy || !data) return
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') void refresh()
    }, 45_000)
    return () => window.clearInterval(timer)
  }, [busy, data])

  function invoice() {
    const value = nanos(amount)
    if (busy || !data || value === null || !day || day > data.date) return
    if (!window.confirm('将 ' + day + ' 的' + services[service] + '账单设为 ' + yuan(value) + '？同日同服务的旧金额会被覆盖，并重新核算预算。')) return
    void refresh(undefined, { path: 'invoice', body: { date: day, service, nanos: value }, success: '账单已保存。' })
  }

  function reset() {
    if (busy || !data) return
    if (!window.confirm('重置第 ' + data.cycle + ' 期累计预算？未结算请求将按预留上限估算，今日用量与账单保留。')) return
    if (!window.confirm('再次确认开启新周期？累计额度将恢复至 ' + yuan(data.totalLimitNanos) + '，今日限额仍生效。此操作不可撤销。')) return
    void refresh(undefined, { path: 'reset', body: { expectedCycle: data.cycle, confirmed: true }, success: '已开启新的累计周期。' })
  }

  return <>
    <section className="p-panel" aria-label="预算概览">
      <div className="p-toolbar"><h2>预算概览</h2>
        <button disabled={busy} onClick={() => void refresh()}>{busy ? '处理中…' : '刷新费用'}</button>
        {data && <small>{data.date} · 北京时间每日零点更新今日额度 · 本页每 45 秒刷新</small>}
      </div>
      {notice && <p role="status">{notice}</p>}
      {error && <p className="p-alert" role="alert">{error}</p>}
      {data && <>
        <p className={data.blocked ? 'p-alert' : data.level ? 'p-warn' : 'p-info'}>
          {policy(data)}{data.level > 0 && ' · 当前预警档位 ' + data.level + '%'}
        </p>
        <div className="p-grid2">
          <Budget label="今日" totals={data.today} limit={data.dailyLimitNanos} />
          <Budget label={'累计 · 第 ' + data.cycle + ' 期'} totals={data.cumulative} limit={data.totalLimitNanos} />
        </div>
        <p className="p-note">按今日或累计占比较高者执行。50% 提醒，80% 暂停新闲聊，90% 仅开放讯飞语音识别、DeepSeek 和 Sambert，100% 或结算超出预留时熔断。</p>
        {!!data.alerts.length && <div className="p-warn">预警记录 · {data.alerts.join(' · ')}</div>}
        <p className="p-note">估算供预算管理使用，扣费以供应商账单为准。账单高于估算时，差额计入总额和服务费用，不分摊给成员。</p>
      </>}
    </section>
    {data && <>
      <Breakdown title="服务" rows={data.services} names={services} />
      <Breakdown title="成员" rows={data.members} names={Object.fromEntries(members.map(m => [m.memberId, m.note]))} />
      <section className="p-panel" aria-label="供应商账单">
        <h2>供应商账单</h2>
        <p className="p-note">录入北京时间当日该服务的完整账单金额。闲聊识别与响应若在同一账单，仅分别录入独立计费项，避免重复。</p>
        <form className="p-toolbar" onSubmit={e => { e.preventDefault(); invoice() }}>
          <input disabled={writing} required type="date" aria-label="账单日期" value={day} min="1970-01-01" max={data.date} onChange={e => setDay(e.target.value)} />
          <select disabled={writing} aria-label="计费服务" value={service} onChange={e => setService(e.target.value)}>
            {Object.entries(services).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
          </select>
          <input disabled={writing} required inputMode="decimal" aria-label="账单金额（元）" value={amount} placeholder="金额（元，最多 9 位小数）" onChange={e => { setDay(day); setAmount(e.target.value) }} />
          <button className="save" disabled={busy || nanos(amount) === null}>保存账单</button>
        </form>
        {!!data.invoices.length && <div className="p-table-wrap"><table className="p-table">
          <thead><tr><th>日期</th><th>服务</th><th>原始估算（不含预留）</th><th>手录账单</th><th>账单减估算</th></tr></thead>
          <tbody>{data.invoices.map(i => <tr key={i.date + i.service}><td>{i.date}</td><td>{services[i.service] || i.service}</td>
            <td>{i.estimatedNanos == null ? '—' : yuan(i.estimatedNanos)}</td><td>{yuan(i.nanos)}</td>
            <td>{i.estimatedNanos == null ? '—' : yuan(i.nanos - i.estimatedNanos)}</td></tr>)}</tbody>
        </table></div>}
      </section>
      <section className="p-panel">
        <h2>累计周期</h2>
        <div className="p-toolbar">
          <button disabled={busy} onClick={reset}>重置累计预算</button>
          <small>未结算请求按预留上限估算，保留今日用量与历史账单。</small>
        </div>
      </section>
    </>}
  </>
}

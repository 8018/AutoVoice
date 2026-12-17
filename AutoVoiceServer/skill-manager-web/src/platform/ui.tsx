import type { ReactNode } from 'react'

export const short = (value?: string | null, length = 12) =>
  value ? (value.length > length ? value.slice(0, length) + '…' : value) : '未提供'

export const pretty = (value: unknown) => JSON.stringify(value, null, 2)

export const time = (value?: number | null) => value ? new Date(value).toLocaleString() : '—'

export const errorText = (error: unknown, fallback = '操作失败，请重试。') =>
  error instanceof Error ? error.message : fallback

export const skillStatusLabel: Record<string, string> = {
  active: '已生效', active_draft: '线上与草稿并存', draft: '草稿', disabled: '已停用',
  deleted: '已删除', readonly: '代码只读', restored: '已恢复',
}

export const releaseStatusLabel: Record<string, string> = {
  active: '已生效', pending: '发布中', confirmed: '已确认待下发', deploying: '发布中',
  partial: '部分生效', unverified: '未知/待核实', recovering: '恢复中', failed: '失败',
  blocked: '已阻塞', none: '尚无发布', pending_test: '待测', ready_to_confirm: '待确认',
}

export const taskStatusLabel: Record<string, string> = {
  queued: '排队中', running: '执行中', completed: '已完成', cancelled: '已取消', failed: '执行异常',
  pending_verification: '外呼待核实',
}

export const caseVerdictRank: Record<string, number> = {
  '退化': 0, '失败': 1, '持续失败': 2, '缺证': 3, '不可比': 4, '修复': 5, '保持': 6, '通过': 7,
}

export function Pill({ tone = 'neutral', children }: { tone?: 'neutral' | 'ok' | 'warn' | 'bad' | 'info'; children: ReactNode }) {
  return <span className={'p-pill p-' + tone}>{children}</span>
}

const blockerLabels: Record<string, string> = {
  chat_behavior_unverified: '尚未验证聊天回复与退出行为，暂不允许发布',
  missing_single: '请完成该技能全部用例的单技能验证',
  single_incomplete: '单技能验证未全部通过',
  case_revision_changed: '用例已更新，请重新冻结并评测',
  missing_regression_evidence: '请运行全量回归',
}
export function Blockers({ blockers, empty }: { blockers?: string[]; empty?: string }) {
  if (!blockers?.length) return empty ? <p className="p-muted">{empty}</p> : null
  return <ul className="p-blockers" aria-label="阻塞原因">{blockers.map((blocker, i) => <li key={i}>{blockerLabels[blocker.split(':')[0]] ? blockerLabels[blocker.split(':')[0]] + ' · ' : ''}{blocker}</li>)}</ul>
}

export function Notice({ error, info }: { error?: string; info?: string }) {
  return <>
    {error && <p className="err p-alert" role="alert">{error}</p>}
    {info && <p className="p-info" role="status">{info}</p>}
  </>
}

export function DataTable({ headers, children }: { headers: string[]; children: ReactNode }) {
  return <div className="p-table-wrap"><table className="p-table">
    <thead><tr>{headers.map(h => <th key={h}>{h}</th>)}</tr></thead>
    <tbody>{children}</tbody>
  </table></div>
}

export function JsonBlock({ label, value }: { label: string; value: unknown }) {
  return <details className="p-json"><summary>{label}</summary><pre>{typeof value === 'string' ? value : pretty(value)}</pre></details>
}

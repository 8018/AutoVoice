import { useEffect, useState } from 'react'

interface Member {
  memberId: string
  note: string
  alias: string
  deviceId: string
  activatedAtMs: number
  status: 'active' | 'pending' | 'revoked' | 'inactive'
  inviteId: string
  expiresAtMs: number
  voiceMillis: number
  modelUnits: number
}

type Issued = { code: string; expiresAtMs: number }
const statuses = { active: '已激活', pending: '待激活', revoked: '已吊销', inactive: '未激活' }
const date = (ms: number) => new Date(ms).toLocaleString('zh-CN')

async function request<T>(path: string, data?: object, signal?: AbortSignal): Promise<T> {
  const response = await fetch('/api/admin/invite/' + path, {
    method: data ? 'POST' : 'GET', credentials: 'same-origin', redirect: 'error', cache: 'no-store', signal,
    headers: data ? { 'Content-Type': 'application/json', 'X-Invite-CSRF': '1' } : {},
    body: JSON.stringify(data),
  })
  if (!response.ok) throw response.status
  return response.json()
}

function message(error: unknown) {
  if (error === 401 || error === 403) return '请从管理站点重新登录，确认当前会话有效。'
  if (error === 409) return '设备或邀请码状态已变化，请刷新后核对。'
  return '邀请服务不可用，请刷新并核对成员状态后再操作。'
}

export default function InvitePage() {
  const [members, setMembers] = useState<Member[]>([])
  const [note, setNote] = useState('')
  const [issued, setIssued] = useState<Issued | null>(null)
  const [busy, setBusy] = useState(true)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  async function refresh(signal?: AbortSignal) {
    setBusy(true)
    setError('')
    try {
      const rows = await request<Member[]>('members', undefined, signal)
      if (!signal?.aborted) setMembers(rows)
    } catch (e) {
      if (!signal?.aborted) {
        setMembers([])
        setError(message(e))
      }
    } finally {
      if (!signal?.aborted) setBusy(false)
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    void refresh(controller.signal)
    const clear = () => setIssued(null)
    window.addEventListener('pagehide', clear)
    return () => {
      controller.abort()
      window.removeEventListener('pagehide', clear)
    }
  }, [])

  async function change(path: string, confirmation?: string) {
    if (confirmation && !window.confirm(confirmation)) return
    setBusy(true)
    setNotice('')
    try {
      const result = await request<Issued | { ok: boolean }>(path, path === 'members' ? { note: note.trim() } : {})
      if ('code' in result) setIssued(result)
      else setNotice(path.endsWith('/cancel') ? '已取消待用码。' : '已吊销设备。')
      if (path === 'members') setNote('')
      await refresh()
    } catch (e) {
      setError(message(e))
      setBusy(false)
    }
  }

  const disabled = busy || !!issued || !!error
  return <div className="p-page">
    <section className="p-panel" aria-label="邀请新成员">
      <h2>邀请新成员</h2>
      <form className="p-toolbar" onSubmit={e => { e.preventDefault(); if (!disabled) void change('members') }}>
        <input aria-label="成员备注" placeholder="成员备注（选填）" maxLength={120} value={note}
          onChange={e => setNote(e.target.value)} />
        <button className="save" disabled={disabled}>生成邀请码</button>
        <small>24 小时内有效，仅限一台设备激活。</small>
      </form>
      {issued && <div className="p-info" role="status">
        <p>邀请码仅显示一次，请私下发送给成员。有效期至 {date(issued.expiresAtMs)}。</p>
        <div className="p-toolbar"><h2><code>{issued.code}</code></h2>
          <button onClick={() => setIssued(null)}>已记录，隐藏邀请码</button>
        </div>
      </div>}
      {error && <p className="err" role="alert">{error}</p>}
      {notice && <p role="status">{notice}</p>}
    </section>
    <section className="p-panel" aria-label="成员与用量">
      <div className="p-toolbar"><h2>成员与用量 · {members.length}</h2>
        <button disabled={busy || !!issued} onClick={() => { setNotice(''); void refresh() }}>
          {busy ? '处理中…' : '刷新'}
        </button>
      </div>
      {!members.length && !busy && !error && <p>暂无成员。生成邀请码后可在这里查看激活状态。</p>}
      {!!members.length && <div className="p-table-wrap"><table className="p-table">
        <thead><tr><th>成员</th><th>状态与设备</th><th>今日用量</th><th>待用码到期</th><th>操作</th></tr></thead>
        <tbody>{members.map(m => {
          const name = m.note || m.memberId.slice(0, 8)
          const active = m.status === 'active'
          return <tr key={m.memberId}>
            <td>{name}<small>{m.memberId}</small></td>
            <td>{statuses[m.status]} {m.alias}<small>{m.deviceId}</small>
              {!!m.activatedAtMs && <small>激活于 {date(m.activatedAtMs)}</small>}</td>
            <td>语音 {m.voiceMillis / 1000} 秒<small>模型 {m.modelUnits} 单位</small></td>
            <td>{m.inviteId ? date(m.expiresAtMs) : '—'}</td>
            <td><div className="p-toolbar">
              <button disabled={disabled} onClick={() => void change('members/' + m.memberId + '/replace',
                '为「' + name + '」生成新码？已有待用码将作废，旧设备在新机激活后失效，今日用量保留。')}>
                {active ? '换机' : '重新发码'}</button>
              {m.inviteId && <button disabled={disabled} onClick={() => void change('invites/' + m.inviteId + '/cancel',
                '取消「' + name + '」的待用码？当前设备不受影响。')}>取消待用码</button>}
              {active && <button disabled={disabled} onClick={() => void change('devices/' + m.deviceId + '/revoke',
                '立即吊销「' + name + '」的设备并作废待用码？')}>吊销设备</button>}
            </div></td>
          </tr>
        })}</tbody>
      </table></div>}
    </section>
  </div>
}

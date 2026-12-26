import { useState } from 'react'
import { confirmBuild, createCandidate, type Candidate, type ReleaseView, type WorkspaceView } from '../platformApi'
import { errorText } from './ui'

interface Action { kind: 'upgrade' | 'recovery'; build: string; seq: number; baseId: string; baseHash: string; targets: string[]; pending?: ReleaseView }

// Never infer permission from a hash mismatch. The manager checks the full live
// projection, including revocations, and repeats the checks at command time.
export function buildAction(row: ReleaseView | null, workspace: WorkspaceView): Action | null {
  const live = row?.liveHealth
  const active = workspace.activeReleaseSeq
  if (!row || !live || !active || workspace.desiredReleaseSeq !== row.seq || workspace.desiredReleaseId !== row.releaseId ||
      workspace.desiredContentHash !== row.contentHash ||
      live.feedBlocker || live.anomalies.length || !!live.availableBuild === !!live.recoveryBuild) return null
  const pending = row.status !== 'active'
  if (pending) {
    if (!live.recoveryBuild || !['confirmed', 'deploying', 'pending', 'partial', 'unverified'].includes(row.status)
        || row.seq <= active || row.parentSeq !== row.seq - 1) return null
    if (row.parentSeq === active) {
      if (row.baseHash !== workspace.activeContentHash) return null
    } else {
      const history = row.events.filter(e => e.type === 'credential_recovery')
      const data = history[0]?.data as Record<string, unknown> | undefined
      if (history.length !== 1 || !data || data.baseSeq !== active || data.originalHash !== workspace.activeContentHash ||
          data.parentSeq !== row.parentSeq || data.parentHash !== row.baseHash || data.newBuild !== live.recoveryBuild) return null
    }
  } else if (row.seq !== active || row.releaseId !== workspace.activeReleaseId ||
      row.contentHash !== workspace.activeContentHash) return null
  const build = live.availableBuild || live.recoveryBuild || ''
  const expected = new Set(row.targets.map(t => t.instanceId))
  if (!/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i.test(build) || !expected.size || expected.has('') ||
      expected.size !== row.targets.length || live.targets.length !== expected.size ||
      live.targets.some(t => t.buildSha !== build || t.observedSeq !== row.seq || !expected.delete(t.instanceId))) return null
  return { kind: live.availableBuild ? 'upgrade' : 'recovery', seq: active, build,
    baseId: workspace.activeReleaseId, baseHash: workspace.activeContentHash,
    targets: row.targets.map(t => t.instanceId).sort(), pending: pending ? row : undefined }
}

export function permitsRecovery(action: Action | null, candidate: Candidate): boolean {
  if (action?.kind !== 'recovery' || action.build !== candidate.changes.recoveryBuild ||
      candidate.baseReleaseSeq !== action.seq) return false
  const parent = action.pending
  const dep = candidate.dependency
  if (dep?.recoveryBaseSeq != null && (dep.recoveryBaseSeq !== action.seq ||
      dep.recoveryBaseId !== action.baseId || candidate.baseHash !== action.baseHash ||
      JSON.stringify(dep.recoveryTargets) !== JSON.stringify(action.targets))) return false
  return parent ? dep?.recoveryParentSeq === parent.seq && dep.recoveryParentHash === parent.contentHash
    && dep.recoveryParentId === parent.releaseId : dep?.recoveryParentSeq == null
}

interface Props {
  action: Action
  workspace: WorkspaceView
  busy: boolean
  setBusy: (busy: boolean) => void
  onDone: (message: string, release?: ReleaseView) => Promise<void>
  onNavigate: (page: string, hash?: string) => void
}

export default function BuildReconciliation({ action, workspace, busy, setBusy, onDone, onNavigate }: Props) {
  const [selected, setSelected] = useState<string[]>([])
  const [approved, setApproved] = useState(false)
  const [error, setError] = useState('')
  const recovery = action.kind === 'recovery'
  const connections = workspace.connections.filter(c => !c.revoked && c.enabled && selected.includes(c.id))
  const affected = new Set(connections.flatMap(c => [...(c.referencedBy ?? []), ...(c.affectedSkills ?? [])]))
  const skills = workspace.skills.filter(s => affected.has(s.id))
  const ready = approved && (!recovery || connections.length > 0 && connections.length === selected.length)

  async function submit() {
    if (busy || !ready) return
    setBusy(true)
    setError('')
    setApproved(false)
    try {
      if (recovery) {
        const candidate = await createCandidate(action.seq, {
          recoveryBuild: action.build, connections: connections.map(c => c.id), skills: skills.map(s => s.id),
        })
        await onDone('已创建恢复候选 ' + candidate.candidate.candidateHash.slice(0, 12) + '。请完成单技能测试和全量回归，再核对证据并确认发布。')
      } else {
        const row = await confirmBuild(action.seq, action.build)
        await onDone('已提交网关构建确认。请刷新并核对全部实例回执。', row)
      }
    } catch (e) {
      setError(errorText(e, '操作未完成，请刷新发布记录后重试。'))
    } finally { setBusy(false) }
  }

  return <section className="p-panel" aria-label="网关构建核对">
    <h3>{recovery ? '撤销后恢复连接' : '确认网关升级'}</h3>
    <p>发布 #{action.seq} · 网关构建 <code>{action.build}</code></p>
    {action.pending && <p>发布 #{action.pending.seq} 尚未激活。恢复将以最近生效版本为基线重新评测，仅保留本次选择的变更，另建新版本并替换待激活发布。</p>}
    {recovery && <>
      <p>先在工具页替换已撤销的凭据，再勾选已保存的新连接修订。原凭据保持撤销。</p>
      <div className="p-actions">
        <button onClick={() => onNavigate('tools', '#tools')}>管理连接凭据</button>
        <button onClick={() => onNavigate('tests', '#tests')}>测试与报告</button>
      </div>
      {workspace.connections.map(c => <label className="p-check" key={c.id}>
        <input type="checkbox" disabled={busy || c.revoked || !c.enabled} checked={selected.includes(c.id)}
          onChange={e => {
            setApproved(false)
            setSelected(e.target.checked ? [...selected, c.id] : selected.filter(id => id !== c.id))
          }} />
        {c.id} · rev {c.revision}{c.revoked ? '（已撤销）' : !c.enabled ? '（未启用）' : ''}
      </label>)}
      <p>随候选评测的技能修订 · {skills.map(s => s.id + ' v' + s.revision).join('、') || '无'}</p>
    </>}
    <label className="p-check">
      <input type="checkbox" checked={approved} disabled={busy} onChange={e => setApproved(e.target.checked)} />
      {recovery ? '我已核对网关构建、连接与技能修订' : '我已核对所有实例的构建和发布内容'}
    </label>
    {error && <p role="alert" className="err">{error}</p>}
    <button className="save" disabled={busy || !ready} onClick={() => void submit()}>
      {recovery ? '创建恢复候选' : '确认构建升级'}
    </button>
  </section>
}

import { useEffect, useMemo, useRef, useState } from 'react'
import {
  confirmCandidate, getRelease, listReleases, recoverRelease, refreshRelease, retryRelease, rollbackCandidate,
  validateChat, type CandidateView, type ReleaseTarget, type ReleaseView, type WorkspaceView,
} from '../platformApi'
import BuildReconciliation, { buildAction, permitsRecovery } from './BuildReconciliation'
import RuntimeStatus from '../RuntimeStatus'
import { Blockers, DataTable, JsonBlock, Notice, Pill, errorText, releaseStatusLabel, short, time } from './ui'

interface Props {
  workspace: WorkspaceView
  targetReleaseSeq?: number
  onSelectRelease: (seq: number | undefined) => void
  onReload: () => Promise<void>
  onNavigate: (page: string, hash?: string) => void
}

const CHANGE_LABELS: Record<string, string> = {
  recoveryBuild: '恢复构建', skills: '技能', prompts: '提示词', connections: '连接', tools: '工具', rollbackTo: '回滚目标',
}

function changeSummary(candidate: CandidateView): string {
  const changes = candidate.candidate.changes as Record<string, unknown>
  const parts: string[] = []
  for (const key of Object.keys(changes || {})) {
    const value = changes[key]
    if (Array.isArray(value) && value.length) {
      const labels = value.map(item => typeof item === 'string' ? item : String((item as any).id || (item as any).name || JSON.stringify(item)))
      parts.push((CHANGE_LABELS[key] || key) + '：' + labels.join('、'))
    } else if (value != null && value !== false && !Array.isArray(value)) {
      parts.push((CHANGE_LABELS[key] || key) + '：' + String(value))
    }
  }
  return parts.join('；') || '无显式变更'
}

function validRelease(row: ReleaseView) {
  const live = row?.liveHealth
  const targets = (items: ReleaseTarget[]) => Array.isArray(items) && items.every(t => typeof t?.instanceId === 'string')
  return Number.isSafeInteger(row?.seq) && row.seq > 0 && typeof row.releaseId === 'string' && !!row.releaseId.trim()
    && typeof row.status === 'string' && targets(row.targets) && Array.isArray(row.events)
    && (live == null || (typeof live.state === 'string' && targets(live.targets)
      && Array.isArray(live.anomalies) && live.anomalies.every(reason => typeof reason === 'string')))
}

// A historical active row can also be returned by a deep link. Only a complete,
// matching observation of the current target set can authorize ordinary actions.
function currentReceipts(row: ReleaseView) {
  const live = row.liveHealth
  if (live?.state !== 'active' || live.anomalies.length || live.feedBlocker || live.availableBuild || live.recoveryBuild
      || !/^[0-9a-f]{64}$/i.test(row.contentHash) || !row.targets.length || live.targets.length !== row.targets.length
      || !/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/i.test(row.targets[0].buildSha)) return false
  const matches = (t: ReleaseTarget) => !!t.instanceId.trim() && t.state === 'active'
    && t.desiredSeq === row.seq && t.desiredReleaseId === row.releaseId && t.desiredHash === row.contentHash
    && t.observedSeq === row.seq && t.observedHash === row.contentHash && t.ackSeq === row.seq && t.ackHash === row.contentHash
    && Number.isSafeInteger(t.lastObservedAt) && t.lastObservedAt > 0 && t.buildSha === row.targets[0].buildSha
  const expected = new Set(row.targets.map(t => t.instanceId))
  return expected.size === row.targets.length && row.targets.every(matches)
    && live.targets.every(t => matches(t) && expected.delete(t.instanceId))
}

export default function ReleasePage({ workspace, targetReleaseSeq, onSelectRelease, onReload, onNavigate }: Props) {
  const [releases, setReleases] = useState<ReleaseView[]>([])
  const [selectedSeq, setSelectedSeq] = useState<number | undefined>(targetReleaseSeq)
  const listRequest = useRef(0)
  const highestSeenSeq = useRef(0)
  const [listing, setListing] = useState(true)
  const [listError, setListError] = useState('')
  const [detailError, setDetailError] = useState('')
  const [error, setError] = useState('')
  const [info, setInfo] = useState('')
  const [busy, setBusy] = useState(false)
  const [checks, setChecks] = useState<Record<string, boolean>>({})
  const [reasons, setReasons] = useState<Record<string, string>>({})
  const [chatChecks, setChatChecks] = useState<Record<string, { passed: boolean; blockers: string[] }>>({})
  const [recoverChecks, setRecoverChecks] = useState<Record<number, boolean>>({})
  const [recoverReasons, setRecoverReasons] = useState<Record<number, string>>({})
  const [rollbackInfo, setRollbackInfo] = useState<{ seq: number; hash: string; blockers: string[] } | null>(null)

  async function loadReleases() {
    const request = ++listRequest.current
    setListing(true)
    setListError('')
    try {
      const loaded = await listReleases()
      if (request !== listRequest.current) return false
      if (!Array.isArray(loaded) || !loaded.every(validRelease)
          || new Set(loaded.map(row => row.seq)).size !== loaded.length) {
        throw new Error('发布记录格式错误')
      }
      // A newer request can still return an older snapshot, including after a deep link.
      const head = loaded.reduce((seq, row) => Math.max(seq, row.seq), 0)
      if (head < highestSeenSeq.current) {
        throw new Error(`发布列表尚未包含已确认的发布 #${highestSeenSeq.current}，请重试。`)
      }
      highestSeenSeq.current = head
      setReleases(loaded)
    } catch (e) {
      if (request !== listRequest.current) return false
      setListError(errorText(e, '发布记录读取失败'))
    } finally {
      if (request === listRequest.current) setListing(false)
    }
    return true
  }
  useEffect(() => {
    void loadReleases()
    return () => { ++listRequest.current }
  }, [workspace.snapshot])
  useEffect(() => { setSelectedSeq(targetReleaseSeq) }, [targetReleaseSeq])

  // A deep link can point outside the list. Only fetch missing rows for the current selection.
  const missing = selectedSeq != null && !releases.some(row => row.seq === selectedSeq)
  useEffect(() => {
    setDetailError('')
    if (listing || listError || !missing || selectedSeq == null) return
    const request = ++listRequest.current
    let cancelled = false
    getRelease(selectedSeq).then(row => {
      if (cancelled || request !== listRequest.current) return
      if (!validRelease(row) || row.seq !== selectedSeq) throw new Error('发布详情与请求序号不符')
      highestSeenSeq.current = Math.max(highestSeenSeq.current, row.seq)
      setReleases(prev => [row, ...prev])
    }).catch(e => {
      if (!cancelled && request === listRequest.current) setDetailError(errorText(e, '发布记录不存在或读取失败'))
    })
    return () => { cancelled = true }
  }, [listing, listError, missing, selectedSeq, releases])

  const candidates = workspace.candidates || []
  const latestRelease = releases.reduce<ReleaseView | null>((latest, row) => !latest || row.seq > latest.seq ? row : latest, null)
  const selectedRelease = selectedSeq == null ? latestRelease : releases.find(r => r.seq === selectedSeq)
  const activeSeq = workspace.activeReleaseSeq ?? 0
  const workspaceSeq = Math.max(activeSeq, workspace.desiredReleaseSeq ?? 0)
  const loading = listing || (missing && !listError && !detailError)
  const loadError = listError || detailError || (!loading && workspaceSeq > (latestRelease?.seq ?? 0)
    ? `发布记录尚未同步到工作区的发布 #${workspaceSeq}，请重试。` : '')
  const blocker = latestRelease?.liveHealth?.feedBlocker
  const drift = latestRelease?.status === 'active' && !currentReceipts(latestRelease)
  const targets = selectedRelease?.liveHealth?.targets ?? selectedRelease?.targets ?? []
  const action = loading || loadError ? null : buildAction(latestRelease, workspace)
  const frozen = loading || !!loadError || !!blocker || !!drift || (!!latestRelease && latestRelease.status !== 'active')
  const frozenReason = loading ? '' : loadError ? '发布证据读取失败，暂停发布和回滚。'
    : blocker ? `已停止下发（${blocker}），请核对发布记录、目标实例与历史确认。`
    : drift
    ? '已生效版本的实例观测异常，暂停普通发布和回滚。请核对实例并刷新回执。'
    : frozen
    ? `当前发布 #${latestRelease?.seq} 状态为${releaseStatusLabel[latestRelease?.status || ''] || latestRelease?.status}，普通发布与正常回滚已冻结。请先刷新/重试回执或执行失败恢复。`
    : ''

  function updateRelease(row: ReleaseView, request: number) {
    // Compare request order, not arrival order. A newly created higher sequence
    // remains authoritative even when an overlapping list predates its commit.
    if (!validRelease(row)) throw new Error('发布记录格式错误')
    if (request !== listRequest.current && row.seq <= highestSeenSeq.current) return false
    ++listRequest.current
    highestSeenSeq.current = Math.max(highestSeenSeq.current, row.seq)
    setListing(false)
    setReleases(prev => {
      const exists = prev.some(r => r.seq === row.seq)
      return exists ? prev.map(r => r.seq === row.seq ? row : r) : [row, ...prev]
    })
    setSelectedSeq(row.seq)
    onSelectRelease(row.seq)
    return true
  }

  async function doConfirm(candidate: CandidateView) {
    const hash = candidate.candidate.candidateHash
    if (!checks[hash]) return
    setBusy(true); setError(''); setInfo('')
    try {
      const request = listRequest.current
      const release = await confirmCandidate(hash, {
        confirmed: true, reason: reasons[hash] || '', idempotencyKey: 'ui-' + candidate.candidate.baseReleaseSeq + '-' + hash,
        targetIds: candidate.candidate.changes.recoveryBuild ? action?.targets : undefined,
      })
      if (!updateRelease(release, request)) return
      setChecks(prev => ({ ...prev, [hash]: false }))
      setInfo(`已确认发布 #${release.seq}（${release.releaseId}）。在收到目标实例全部回执前不会宣布全量生效。`)
      await onReload()
      await loadReleases()
    } catch (e) { setError(errorText(e, '确认发布失败')) }
    finally { setBusy(false) }
  }

  async function doValidateChat(hash: string) {
    setBusy(true); setError(''); setInfo('')
    try {
      const result = await validateChat(hash)
      setChatChecks(prev => ({ ...prev, [hash]: { passed: result.passed, blockers: result.blockers } }))
      setInfo(result.passed ? '聊天装配验证通过：普通回答、退出工具与跨域隔离符合要求。' : '聊天装配验证未通过：' + result.blockers.join('；'))
      await onReload()
    } catch (e) { setError(errorText(e, '聊天验证失败')) }
    finally { setBusy(false) }
  }

  async function doReceipts(release: ReleaseView, retry = false) {
    const request = listRequest.current
    const { seq } = release
    setBusy(true); setError(''); setInfo('')
    try {
      const row = await (retry ? retryRelease(seq) : refreshRelease(seq))
      if (request !== listRequest.current) return
      if (!validRelease(row) || row.seq !== seq || row.releaseId !== release.releaseId || row.contentHash !== release.contentHash) {
        setListError('回执与请求的发布不符，请重新读取发布记录。')
        return
      }
      updateRelease(row, request)
      setInfo(retry ? `已重试同一发布 #${seq}，不会重复创建发布记录。`
        : `已刷新发布 #${seq} 回执：${row.liveHealth?.state ?? releaseStatusLabel[row.status] ?? row.status}`)
      await onReload()
    } catch (e) {
      if (request === listRequest.current) setListError(errorText(e, retry ? '重试发布失败' : '刷新回执失败'))
    } finally { setBusy(false) }
  }

  async function doRecover(seq: number) {
    if (!recoverChecks[seq] || !recoverReasons[seq]?.trim()) return
    setBusy(true); setError(''); setInfo('')
    try {
      const request = listRequest.current
      const row = await recoverRelease(seq, { confirmed: true, reason: recoverReasons[seq].trim() })
      if (!updateRelease(row, request)) return
      setRecoverChecks(prev => ({ ...prev, [seq]: false }))
      setInfo(`已创建失败恢复记录 #${row.seq}，恢复到直接前序内容摘要；需等待全部目标新回执。`)
      await onReload(); await loadReleases()
    } catch (e) { setError(errorText(e, '失败恢复被拒绝')) } finally { setBusy(false) }
  }

  async function doRollback(seq: number) {
    setBusy(true); setError(''); setInfo(''); setRollbackInfo(null)
    try {
      const candidate = await rollbackCandidate(seq)
      setRollbackInfo({ seq, hash: candidate.candidate.candidateHash, blockers: candidate.readiness.blockers })
      setInfo(`已从历史清单 #${seq} 创建正常回滚候选 ${candidate.candidate.candidateHash.slice(0, 12)}…；回滚仍需完整回归、主动确认与实例回执。`)
      await onReload()
    } catch (e) { setError(errorText(e, '创建回滚候选失败')) } finally { setBusy(false) }
  }

  const history = useMemo(() => [...releases].sort((a, b) => b.seq - a.seq), [releases])

  return <div className="p-page">
    <div className="p-toolbar">
      <h2>发布与实例回执</h2>
      <Pill tone={drift ? 'warn' : 'neutral'}>最近确认生效 #{workspace.activeReleaseSeq ?? 0} · {workspace.activeReleaseId || 'initial'}</Pill>
      <span>内容摘要 {short(workspace.activeContentHash)}</span>
      <button onClick={async () => { if (await loadReleases()) await onReload() }}>刷新发布记录</button>
    </div>
    <Notice error={error} info={info} />
    {loadError && <div className="p-panel"><p className="err p-alert" role="alert">{loadError}</p>
      <button onClick={() => void loadReleases()}>重试</button></div>}
    {loading && <p className="p-panel">正在加载发布记录…</p>}
    <div className="p-grid2">
      <section className="p-panel" aria-label="当前生效清单">
        <h3>当前生效清单</h3>
        <p>发布序号 <b>#{workspace.activeReleaseSeq ?? 0}</b> · {workspace.activeReleaseId || 'initial'}</p>
        <p>内容摘要 <code>{workspace.activeContentHash || '未提供'}</code></p>
        {workspace.desiredReleaseSeq != null && workspace.desiredReleaseSeq > (workspace.activeReleaseSeq ?? 0) &&
          <p className="p-warn">期望发布 #{workspace.desiredReleaseSeq} 尚未在全部目标实例生效（期望摘要 {short(workspace.desiredContentHash)}）。</p>}
        <p>历史发布状态：<Pill tone={workspace.latestReleaseStatus === 'active' ? 'ok' : workspace.latestReleaseStatus === 'none' ? 'neutral' : 'warn'}>
          {releaseStatusLabel[workspace.latestReleaseStatus] || workspace.latestReleaseStatus}</Pill></p>
        {frozenReason && <p className="err" role="note">{frozenReason}</p>}
      </section>
      <section className="p-panel" aria-label="运行状态">
        <RuntimeStatus onVerified={() => {}} />
      </section>
    </div>

    {action && <BuildReconciliation key={[action.seq, action.kind, action.build, action.pending?.releaseId, workspace.snapshot].join('/')}
      action={action} workspace={workspace} busy={busy} setBusy={setBusy} onNavigate={onNavigate}
      onDone={async (message, row) => {
        if (row && row.seq > highestSeenSeq.current) updateRelease(row, listRequest.current)
        setInfo(message)
        setError('')
        await onReload()
        await loadReleases()
      }} />}

    <section className="p-panel" aria-label="候选发布">
      <div className="p-toolbar"><h2>发布候选 · {candidates.length}</h2>
        <button onClick={() => onNavigate('settings', '#settings')}>前往设置维护全局提示词</button></div>
      {!candidates.length && <p className="p-empty">暂无候选。请先在技能工作台或设置页建立候选。</p>}
      {candidates.map(candidate => {
        const hash = candidate.candidate.candidateHash
        const blocked = !candidate.readiness.ready || (candidate.candidate.blockers?.length ?? 0) > 0
        const chatMissing = candidate.readiness.blockers.some(b => b.includes('chat'))
        const check = chatChecks[hash]
        const recovery = candidate.candidate.changes?.recoveryBuild
        const paused = recovery != null
          ? !permitsRecovery(action, candidate.candidate)
          : frozen
        const confirmDisabled = blocked || paused || busy || !checks[hash]
        return <article className="p-card p-candidate" key={hash} aria-label={'候选 ' + hash.slice(0, 12)}>
          <div className="p-toolbar">
            <b>候选 {hash.slice(0, 16)}…</b>
            <Pill tone={blocked ? 'bad' : 'ok'}>{blocked ? '已阻塞' : '待确认'}</Pill>
            <small>基线 #{candidate.candidate.baseReleaseSeq} · 内容摘要 {short(candidate.candidate.manifest?.contentHash)}</small>
          </div>
          <p>变更：{changeSummary(candidate)}</p>
          <p>路由：{Object.entries(candidate.routeSummary || {}).map(([range, v]: [string, any]) => `${range}→${v.skillId} v${v.revision}`).join('，') || '无'}</p>
          <p>证据摘要：{candidate.readiness.summary || '尚无'} · 任务 {candidate.readiness.taskId || '未创建'}</p>
          <Blockers blockers={candidate.readiness.blockers} />
          {chatMissing && !check && <div className="p-actions">
            <button disabled={busy} onClick={() => void doValidateChat(hash)}>验证聊天装配</button>
            <small>仅校验聊天装配。真实回复与退出行为尚未验证，当前不可发布。</small>
          </div>}
          {check && <p className={check.passed ? 'p-info' : 'err'}>聊天装配验证：{check.passed ? '通过' : check.blockers.join('；')}</p>}
          <div className="p-confirm-box">
            <label className="p-check">
              <input type="checkbox" checked={!!checks[hash]} disabled={blocked || paused}
                onChange={e => setChecks(prev => ({ ...prev, [hash]: e.target.checked }))} />
              我已核对候选摘要、证据、影响与目标实例（默认不勾选）
            </label>
            <label>确认原因<input value={reasons[hash] || ''} placeholder="填写确认原因（非敏感）"
              onChange={e => setReasons(prev => ({ ...prev, [hash]: e.target.value }))} /></label>
            {paused && <p className="err">{recovery != null ? '恢复条件已变化，请核对当前版本和实例回执。' : '普通发布已冻结，请先处理当前部分生效或待核实的发布。'}</p>}
            <button className="save" disabled={confirmDisabled} onClick={() => void doConfirm(candidate)}>确认发布</button>
          </div>
          {candidate.readiness.evidence?.length ? <JsonBlock label={'证据报告 · ' + candidate.readiness.evidence.length + ' 条'} value={candidate.readiness.evidence} /> : null}
        </article>
      })}
    </section>

    {selectedRelease && <section className="p-panel" aria-label="发布详情">
      <div className="p-toolbar">
        <h2>发布 #{selectedRelease.seq} · {selectedRelease.releaseId}</h2>
        <Pill tone={selectedRelease.status === 'active' ? 'neutral' : selectedRelease.status === 'partial' ? 'warn' : 'info'}>
          {releaseStatusLabel[selectedRelease.status] || selectedRelease.status}</Pill>
        {selectedRelease.status !== 'active' && <small>未收到全部回执前不显示全量生效</small>}
      </div>
      <p>基线摘要 {short(selectedRelease.baseHash)} → 内容摘要 {short(selectedRelease.contentHash)} · 父发布 {selectedRelease.parentSeq ?? '—'}
        {selectedRelease.rollbackTargetSeq != null ? ` · 回滚目标 #${selectedRelease.rollbackTargetSeq}` : ''}</p>
      <p><small>确认人 {selectedRelease.actor || '—'} · 会话事件 {selectedRelease.sessionId || '—'} · 时间 {time(selectedRelease.confirmedAt || selectedRelease.createdAt)} · 原因 {selectedRelease.reason || '—'}</small></p>
      <h3>实例回执 · 期望版本与实际版本</h3>
      {selectedRelease.liveHealth && <p>当前实例状态 · {selectedRelease.liveHealth.state}
        {selectedRelease.liveHealth.anomalies.map((reason, i) => <small key={i}> · {reason}</small>)}</p>}
      {!targets.length && <p className="p-empty">尚无目标实例回执。</p>}
      {targets.length > 0 && <DataTable headers={['实例', '期望版本', '实际版本', '状态', '构建', '最后观测', '原因']}>
        {targets.map((target, index) => <tr key={target.instanceId + '/' + index}>
          <td><b>{target.instanceId}</b></td>
          <td>#{target.desiredSeq} · {short(target.desiredHash)}</td>
          <td>{target.observedSeq ? '#' + target.observedSeq + ' · ' + short(target.observedHash) : '未观测'}
            {target.ackSeq ? <small> · 已确认 #{target.ackSeq}</small> : null}</td>
          <td><Pill tone={target.state === 'active' ? 'ok' : target.state === 'pending' ? 'warn' : 'bad'}>{target.state}</Pill></td>
          <td>{short(target.buildSha)}</td>
          <td>{target.lastObservedAt ? time(target.lastObservedAt) : '—'}</td>
          <td>{target.reason || '—'}</td>
        </tr>)}
      </DataTable>}
      <div className="p-actions">
        <button disabled={busy} onClick={() => void doReceipts(selectedRelease)}>刷新回执</button>
        {(selectedRelease.status !== 'active' || (selectedRelease.seq === latestRelease?.seq && blocker)) && <button disabled={busy} onClick={() => void doReceipts(selectedRelease, true)}>重试同一发布</button>}
      </div>
      {selectedRelease.status !== 'active' && latestRelease?.seq === selectedRelease.seq && <div className="p-confirm-box" aria-label="失败恢复">
        <h3>失败恢复（仅直接前序）</h3>
        <p>从已验证的直接前序清单恢复到更高发布序号；不会指定任意历史版本，也不使用旧 verified() 全量活跃前提。第三版本、成员漂移、丢失前序或凭据撤销会拒绝。</p>
        <label className="p-check"><input type="checkbox" checked={!!recoverChecks[selectedRelease.seq]}
          onChange={e => setRecoverChecks(prev => ({ ...prev, [selectedRelease.seq]: e.target.checked }))} />
          确认目标身份、直接前序清单与凭据核对结果</label>
        <label>恢复原因（必填）<input value={recoverReasons[selectedRelease.seq] || ''} placeholder="说明分裂/失败原因"
          onChange={e => setRecoverReasons(prev => ({ ...prev, [selectedRelease.seq]: e.target.value }))} /></label>
        <button className="save" disabled={busy || !recoverChecks[selectedRelease.seq] || !recoverReasons[selectedRelease.seq]?.trim()}
          onClick={() => void doRecover(selectedRelease.seq)}>执行失败恢复</button>
      </div>}
      {selectedRelease.events?.length > 0 && <details className="p-panel">
        <summary>发布审计事件 · {selectedRelease.events.length}</summary>
        {selectedRelease.events.map(event => <div key={event.seq} className="p-line">
          <b>{event.type}</b> · {time(event.createdAt)} · 操作者 {event.actor || '—'} · 会话 {event.sessionId || '—'}
          {event.reason ? ' · 原因 ' + event.reason : ''}
          <JsonBlock label="事件数据（非敏感）" value={event.data} />
        </div>)}
      </details>}
    </section>}

    <section className="p-panel" aria-label="发布历史">
      <h2>发布历史 · {history.length}</h2>
      {!history.length && <p className="p-empty">暂无发布记录。确认候选后将在此展示期望版本、回执与历史。</p>}
      {history.map(row => <div key={row.seq} className="p-line p-release-row">
        <button className="p-link" aria-pressed={selectedRelease?.seq === row.seq} onClick={() => { setSelectedSeq(row.seq); onSelectRelease(row.seq) }}>
          #{row.seq} · {row.releaseId}
        </button>
        <Pill tone={row.status === 'active' ? 'neutral' : 'warn'}>{releaseStatusLabel[row.status] || row.status}</Pill>
        <small>{row.reason || '无原因'} · 确认人 {row.actor || '—'} · {time(row.createdAt)} · 回执 {(row.liveHealth?.targets ?? row.targets)?.map(t => t.instanceId + ':' + t.state).join('、') || '无'}</small>
        {row.status === 'active' && row.seq !== activeSeq && <button disabled={busy || frozen} onClick={() => void doRollback(row.seq)}>发起正常回滚候选</button>}
      </div>)}
      {frozen && <p className="p-note">部分生效/未核实期间冻结正常回滚；请先完成失败恢复或重试当前发布。</p>}
      {rollbackInfo && <div className="p-confirm-box">
        <b>正常回滚候选 · 目标历史 #{rollbackInfo.seq}</b>
        <p>候选摘要 <code>{rollbackInfo.hash}</code>。回滚不会直接生效：需重新评测、主动确认、产生新发布序号并逐实例核对回执。</p>
        <Blockers blockers={rollbackInfo.blockers} />
        <button onClick={() => onNavigate('release', '#release')}>返回发布页</button>
      </div>}
    </section>
  </div>
}

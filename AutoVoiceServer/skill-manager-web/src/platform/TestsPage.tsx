import { useEffect, useMemo, useRef, useState } from 'react'
import {
  archiveCase, cancelTask, createTask, deriveTask, freezeSuite, getTask, importCases, legacyReport, listCases,
  saveCase, taskSummary,
  type CaseRevision, type TaskSummary, type TaskView, type WorkspaceView,
} from '../platformApi'
import { Devices, History, Stats, Trace, type ReportResult } from '../diagnostics'
import { Blockers, DataTable, JsonBlock, Notice, Pill, caseVerdictRank, errorText, pretty, short, taskStatusLabel, time } from './ui'

const PURPOSE_LABELS: Record<string, string> = {
  regression: '全量回归', single: '单技能验证', 'tool-validation': '工具/连接影响验证', chat: '聊天验证',
}
const ARM_LABELS: Record<string, string> = { baseline: 'A 基线', candidate: 'B 候选' }
const MODE_LABELS: Record<string, string> = { replay: '固定回放', model: '模型实测', readonly: '真实只读', single: '单技能' }

interface Props {
  workspace: WorkspaceView
  targetTaskId?: string
  onSelectTask: (id: string | undefined) => void
  onReload: () => Promise<void>
  onNavigate: (page: string, hash?: string) => void
}

function tupleFor(items: TaskView['items'], caseId: string, mode: string, trial: number) {
  const baseline = items.find(i => i.caseId === caseId && i.arm === 'baseline' && i.mode === mode && i.trial === trial)
  const candidate = items.find(i => i.caseId === caseId && i.arm === 'candidate' && i.mode === mode && i.trial === trial)
  return { baseline, candidate }
}

function eventToolName(event: { kind: string; data: unknown }): string {
  const payload = event.data as any
  const nested = payload?.data ?? payload
  return String(payload?.name || payload?.tool || nested?.name || nested?.tool || nested?.source || event.kind)
}
const TOOL_EVENTS = new Set(['source', '调度参数', 'call', 'dispatch'])

function toolPath(result: ReportResult | null): string {
  if (!result) return '—'
  const names = result.events
    .filter(e => TOOL_EVENTS.has(e.kind))
    .map(eventToolName)
    .filter(Boolean)
  return Array.from(new Set(names)).join(' → ') || '无工具调用'
}

function forbiddenExtra(baseline: ReportResult | null, candidate: ReportResult | null, expected: any): string[] {
  const forbidden = expected?.forbiddenTools as string[] | undefined
  if (!forbidden?.length || !candidate) return []
  const names = (result: ReportResult | null) => new Set((result?.events || [])
    .filter(e => TOOL_EVENTS.has(e.kind))
    .map(eventToolName))
  const a = names(baseline)
  const b = names(candidate)
  return forbidden.filter(name => b.has(name) && !a.has(name))
}

export default function TestsPage({ workspace, targetTaskId, onSelectTask, onReload, onNavigate }: Props) {
  const candidates = workspace.candidates || []
  const [candidateHash, setCandidateHash] = useState('')
  const [suiteHash, setSuiteHash] = useState('')
  const [suiteCases, setSuiteCases] = useState<string[]>([])
  const [tasks, setTasks] = useState<TaskView[]>(workspace.tasks || [])
  const [selectedTask, setSelectedTask] = useState<TaskView | null>(null)
  const [summary, setSummary] = useState<TaskSummary | null>(null)
  const [taskLoading, setTaskLoading] = useState(false)
  const [taskError, setTaskError] = useState('')
  const [error, setError] = useState('')
  const [info, setInfo] = useState('')
  const [busy, setBusy] = useState(false)
  const [groupFilter, setGroupFilter] = useState<'all' | 'target' | 'regression'>('all')
  const [onlyRegression, setOnlyRegression] = useState(false)
  const [selectedCaseId, setSelectedCaseId] = useState('')
  const [reports, setReports] = useState<{ caseId: string; baseline: ReportResult | null; candidate: ReportResult | null } | null>(null)
  const [reportError, setReportError] = useState('')
  const [reportLoading, setReportLoading] = useState(false)
  const [cases, setCases] = useState<CaseRevision[]>([])
  const [caseError, setCaseError] = useState('')
  const [caseInfo, setCaseInfo] = useState('')
  const [editingCase, setEditingCase] = useState('')
  const [caseDraft, setCaseDraft] = useState('')
  const [modes, setModes] = useState<{ replay: boolean; model: boolean }>({ replay: true, model: true })
  const pollRef = useRef<number | null>(null)

  useEffect(() => { setTasks(workspace.tasks || []) }, [workspace.tasks])
  useEffect(() => {
    if (!candidateHash && candidates.length) setCandidateHash(candidates[0].candidate.candidateHash)
  }, [candidates, candidateHash])
  useEffect(() => {
    let alive = true
    listCases().then(rows => { if (alive) setCases(rows) }).catch(() => { if (alive) setCases([]) })
    return () => { alive = false }
  }, [])
  useEffect(() => {
    if (!targetTaskId) {
      setSelectedTask(null); setSummary(null); setTaskError(''); setSelectedCaseId(''); setReports(null)
      return
    }
    let alive = true
    setSelectedTask(null); setSummary(null); setTaskError(''); setSelectedCaseId(''); setReports(null)
    setTaskLoading(true)
    getTask(targetTaskId).then(async task => {
      if (!alive) return
      setSelectedTask(task)
      setTasks(prev => prev.some(t => t.taskId === task.taskId) ? prev.map(t => t.taskId === task.taskId ? task : t) : [task, ...prev])
      if (task.status === 'completed' || task.items.some(i => i.reportSeq != null)) {
        try { const s = await taskSummary(task.taskId); if (alive) setSummary(s) }
        catch { if (alive) setSummary(null) }
      }
    }).catch(e => { if (alive) setTaskError(errorText(e, '任务不存在或已清理，请重新选择任务。')) })
      .finally(() => { if (alive) setTaskLoading(false) })
    return () => { alive = false }
  }, [targetTaskId])

  useEffect(() => {
    if (pollRef.current) window.clearTimeout(pollRef.current)
    if (!selectedTask || !['queued', 'running'].includes(selectedTask.status)) return
    let alive = true
    pollRef.current = window.setTimeout(async () => {
      try {
        const next = await getTask(selectedTask.taskId)
        if (!alive) return
        setSelectedTask(next)
        setTasks(prev => prev.map(t => t.taskId === next.taskId ? next : t))
        if (next.status === 'completed' && next.items.some(i => i.reportSeq != null)) {
          try { const s = await taskSummary(next.taskId); if (alive) setSummary(s) } catch { /* no summary yet */ }
        }
      } catch { /* keep frozen task */ }
    }, 700)
    return () => { alive = false; if (pollRef.current) window.clearTimeout(pollRef.current) }
  }, [selectedTask])

  const selectedCandidate = candidates.find(c => c.candidate.candidateHash === candidateHash)
  const candidateSkillId = useMemo(() => {
    const changes = selectedCandidate?.candidate.changes as any
    const first = changes?.skills?.[0]
    if (first) return typeof first === 'string' ? first.split(':').pop() : first.id
    return (selectedCandidate?.candidate.manifest.skills?.[0] as any)?.id || ''
  }, [selectedCandidate])

  const selectedModes = [modes.replay ? 'replay' : '', modes.model ? 'model' : ''].filter(Boolean) as string[]
  const rows = useMemo(() => {
    const list = [...(summary?.rows || [])]
    list.sort((a, b) => (caseVerdictRank[a.verdict] ?? 9) - (caseVerdictRank[b.verdict] ?? 9) || a.caseId.localeCompare(b.caseId))
    return list.filter(r => (groupFilter === 'all' || r.group === groupFilter)
      && (!onlyRegression || r.verdict === '退化' || r.verdict === '失败' || r.verdict === '不可比'))
  }, [summary, groupFilter, onlyRegression])
  const targetRows = rows.filter(r => r.group === 'target')
  const regressionRows = rows.filter(r => r.group !== 'target')
  const regressions = (summary?.rows || []).filter(r => r.verdict === '退化').length

  async function runTask(body: Record<string, unknown>) {
    setBusy(true); setError(''); setInfo('')
    try {
      const task = await createTask(body, true)
      setTasks(prev => [task, ...prev.filter(t => t.taskId !== task.taskId)])
      onSelectTask(task.taskId)
      onNavigate('tests', '#tests/' + task.taskId)
      setInfo('已创建服务端冻结任务 ' + task.taskId + '，刷新或重启后仍可按 ID 查询。')
    } catch (e) { setError(errorText(e, '创建任务失败')) }
    finally { setBusy(false) }
  }

  async function runSelectedTask() {
    if (!selectedTask) return
    setBusy(true); setError('')
    try {
      const next = await getTask(selectedTask.taskId)
      setSelectedTask(next)
      setTasks(prev => prev.map(t => t.taskId === next.taskId ? next : t))
    } catch (e) { setError(errorText(e, '任务读取失败')) }
    finally { setBusy(false) }
  }

  async function doCancel() {
    if (!selectedTask) return
    setBusy(true); setError(''); setInfo('')
    try {
      const next = await cancelTask(selectedTask.taskId)
      setSelectedTask(next); setTasks(prev => prev.map(t => t.taskId === next.taskId ? next : t))
      setInfo('已取消任务：停止派发；迟到结果仅入历史，不改变结论。')
    } catch (e) { setError(errorText(e, '取消任务失败')) }
    finally { setBusy(false) }
  }

  async function doDerive() {
    if (!selectedTask) return
    setBusy(true); setError(''); setInfo('')
    try {
      const derived = await deriveTask(selectedTask.taskId)
      setTasks(prev => [derived, ...prev])
      onSelectTask(derived.taskId); onNavigate('tests', '#tests/' + derived.taskId)
      setInfo('已派生失败项诊断任务（保留父任务 ID，仅用于诊断，不能作为发布证据）。')
      await onReload()
    } catch (e) { setError(errorText(e, '派生重跑失败')) }
    finally { setBusy(false) }
  }

  async function loadEvidence(caseId: string) {
    if (!selectedTask || !caseId) return
    setSelectedCaseId(caseId); setReports(null); setReportError(''); setReportLoading(true)
    try {
      const replay = tupleFor(selectedTask.items, caseId, 'replay', 0)
      const fallback = selectedTask.items.filter(i => i.caseId === caseId)
      const bSeq = replay.baseline?.reportSeq ?? fallback.find(i => i.arm === 'baseline')?.reportSeq
      const cSeq = replay.candidate?.reportSeq ?? fallback.find(i => i.arm === 'candidate')?.reportSeq
      const [baseline, candidate] = await Promise.all([
        bSeq ? legacyReport(bSeq) as unknown as Promise<ReportResult> : Promise.resolve(null),
        cSeq ? legacyReport(cSeq) as unknown as Promise<ReportResult> : Promise.resolve(null),
      ])
      setReports({ caseId, baseline, candidate })
    } catch (e) { setReportError(errorText(e, '证据读取失败')) }
    finally { setReportLoading(false) }
  }

  async function freezeFromLibrary() {
    setBusy(true); setError(''); setInfo('')
    try {
      if (!cases.length) throw new Error('用例库为空，请先导入用例')
      const frozen = await freezeSuite({ cases: cases.filter(c => !c.archived).map(c => c.body) })
      setSuiteHash(frozen.suiteHash); setSuiteCases(frozen.caseIds)
      setInfo('已冻结 ' + frozen.caseIds.length + ' 条用例，用例集摘要 ' + frozen.suiteHash.slice(0, 12) + '…')
    } catch (e) { setError(errorText(e, '冻结用例集失败')) }
    finally { setBusy(false) }
  }

  async function importSuiteFile(file: File) {
    setBusy(true); setError(''); setInfo('')
    try {
      const parsed = JSON.parse(await file.text())
      const frozen = await freezeSuite(parsed)
      setSuiteHash(frozen.suiteHash); setSuiteCases(frozen.caseIds)
      setInfo('已导入并冻结 ' + frozen.caseIds.length + ' 条用例。')
    } catch (e) { setError(errorText(e, '导入用例集失败：请检查 JSON 格式和最低回归断言。')) }
    finally { setBusy(false) }
  }

  async function importCaseFile(file: File) {
    setCaseError(''); setCaseInfo('')
    try {
      const parsed = JSON.parse(await file.text())
      const rows = Array.isArray(parsed) ? parsed : parsed.cases
      if (!Array.isArray(rows)) throw new Error('请导入 JSON 数组或包含 cases 的对象')
      const inputs = rows.map((body: Record<string, unknown>) => ({ caseId: String(body.caseId || ''), body }))
      const result = await importCases(inputs)
      if (result.errors?.length) {
        setCaseError(result.errors.map((e: any) => `第 ${e.row} 条 · ${e.message}`).join('；'))
      } else {
        setCaseInfo('已导入 ' + result.imported + ' 条用例修订：' + result.caseIds.join('、'))
        setCases(await listCases())
      }
    } catch (e) { setCaseError(errorText(e, '导入用例失败')) }
  }

  function selectCase(c: CaseRevision) {
    setEditingCase(c.caseId); setCaseDraft(pretty(c.body)); setCaseError(''); setCaseInfo('')
  }
  async function saveSelectedCase() {
    setCaseError(''); setCaseInfo('')
    try {
      const body = JSON.parse(caseDraft)
      const current = cases.find(c => c.caseId === editingCase)
      if (!current) throw new Error('用例不存在')
      const saved = await saveCase({ caseId: editingCase, baseRevision: current.revision, body })
      setCases(await listCases())
      setCaseDraft(pretty(saved.body))
      setCaseInfo('用例 ' + saved.caseId + ' 已创建修订 v' + saved.revision + '，历史任务仍保留旧输入。')
    } catch (e) { setCaseError(errorText(e, '用例保存失败，未部分覆盖原集合')) }
  }
  async function toggleArchive(c: CaseRevision) {
    setCaseError(''); setCaseInfo('')
    try {
      await archiveCase(c.caseId, !c.archived)
      setCases(await listCases())
      setCaseInfo(c.caseId + (c.archived ? ' 已恢复' : ' 已归档'))
    } catch (e) { setCaseError(errorText(e, '用例归档操作失败')) }
  }

  const selectedReports = reports?.caseId === selectedCaseId ? reports : null
  const expectationEvent = (selectedReports?.candidate || selectedReports?.baseline)?.events.find(e => e.kind === '发布评测')
  const expected = (expectationEvent?.data as any)?.expected
  const extraForbidden = forbiddenExtra(selectedReports?.baseline || null, selectedReports?.candidate || null, expected)
  const selectedRow = summary?.rows.find(r => r.caseId === selectedCaseId)

  return <div className="p-page">
    <div className="p-toolbar">
      <h2>测试与报告</h2>
      <Pill tone="info">固定回放 / 模型实测 / 真实只读分别记账</Pill>
      <button onClick={() => void onReload()}>刷新工作区</button>
    </div>
    <Notice error={error} info={info} />

    <section className="p-panel" aria-label="选择候选与运行">
      <div className="p-grid2">
        <label>选择候选
          <select value={candidateHash} onChange={e => setCandidateHash(e.target.value)}>
            <option value="">未选择候选</option>
            {candidates.map(c => <option key={c.candidate.candidateHash} value={c.candidate.candidateHash}>
              {c.candidate.candidateHash.slice(0, 12)} · {c.readiness.ready ? '待确认' : '待测/阻塞'} · 基线 #{c.candidate.baseReleaseSeq}
            </option>)}
          </select>
        </label>
        <div className="p-check-group">
          <span>测试模式</span>
          <label className="p-check"><input type="checkbox" checked={modes.replay} onChange={e => setModes(m => ({ ...m, replay: e.target.checked }))} />固定回放</label>
          <label className="p-check"><input type="checkbox" checked={modes.model} onChange={e => setModes(m => ({ ...m, model: e.target.checked }))} />模型实测（3 轮）</label>
        </div>
      </div>
      {!candidates.length && <p className="p-empty">暂无发布候选。请先在技能工作台或设置页建立候选。</p>}
      {selectedCandidate && <div className="p-panel">
        <p><b>候选 {selectedCandidate.candidate.candidateHash.slice(0, 16)}…</b> · 状态 {selectedCandidate.readiness.ready ? '待确认' : '待测/阻塞'} · 依赖 {short(selectedCandidate.dependencyHash)}</p>
        <p>路由：{Object.entries(selectedCandidate.routeSummary || {}).map(([range, v]: [string, any]) => `${range}→${v.skillId} v${v.revision}`).join('，') || '无活动技能路由'}</p>
        <Blockers blockers={selectedCandidate.readiness.blockers} />
        <div className="p-actions">
          <button disabled={busy || !candidateSkillId || !selectedModes.length} onClick={() => void runTask({
            candidateHash, purpose: 'single', modes: selectedModes, modelTrials: 3, explicitSkillId: candidateSkillId,
          })}>
            运行单技能验证{candidateSkillId ? ` · ${candidateSkillId}` : ''}
          </button>
          <button onClick={() => onNavigate('release', '#release')}>查看发布条件</button>
        </div>
        <small>单技能仅证明该技能自身行为；全量路径各自执行完整路由，不能用单技能结果替代全量路由证据。</small>
      </div>}
      <div className="p-grid2 p-suite">
        <div>
          <label>用例集摘要<input aria-label="用例集摘要" value={suiteHash} onChange={e => { setSuiteHash(e.target.value.trim()); setSuiteCases([]) }} placeholder="冻结用例集的 SHA-256" /></label>
          <div className="p-actions">
            <button disabled={busy || !suiteHash.trim() || !candidateHash || !selectedModes.length} onClick={() => void runTask({
              candidateHash, suiteHash, purpose: 'regression', modes: selectedModes, modelTrials: 3,
            })}>运行全量回归</button>
            <label className="p-inline-file">导入用例集文件<input type="file" accept=".json" onChange={e => {
              const file = e.target.files?.[0]; e.target.value = ''
              if (file) void importSuiteFile(file)
            }} /></label>
            <button disabled={busy || !cases.length} onClick={() => void freezeFromLibrary()}>冻结用例库</button>
          </div>
          {suiteCases.length > 0 && <p><small>已冻结 {suiteCases.length} 条：{suiteCases.join('、')}</small></p>}
          <p className="p-note">正式最低集以服务端 studio-regression.json 为准；N 条全量用例回放 2N 次、模型试验 6N 次，单技能另计。</p>
        </div>
        <div>
          <label>冻结服务端任务<input readOnly value={targetTaskId || selectedTask?.taskId || '从下方任务列表选择'} /></label>
          <div className="p-actions">
            <button onClick={() => onNavigate('tests', '#tests')}>清除任务深链接</button>
            {selectedTask && <button onClick={() => void runSelectedTask()} disabled={busy}>刷新任务</button>}
          </div>
          <small>任务、计划项和报告保存在服务端，刷新/重启后可按 ID 恢复；深链接 #tests/&lt;taskId&gt;。</small>
        </div>
      </div>
    </section>

    <section className="p-panel" aria-label="冻结任务列表">
      <div className="p-toolbar"><h3>任务 · {tasks.length}</h3></div>
      {!tasks.length && <p className="p-empty">暂无测试任务。</p>}
      {tasks.map(task => <div className="p-line p-task-row" key={task.taskId}>
        <button className="p-link" aria-pressed={selectedTask?.taskId === task.taskId} onClick={() => {
          onSelectTask(task.taskId); onNavigate('tests', '#tests/' + task.taskId)
        }}>{task.taskId}</button>
        <span>{PURPOSE_LABELS[task.purpose] || task.purpose}</span>
        <Pill tone={task.status === 'completed' ? 'ok' : task.status === 'cancelled' ? 'bad' : 'warn'}>
          {taskStatusLabel[task.status] || task.status}
        </Pill>
        <small>候选 {task.candidateHash.slice(0, 10)} · 用例集 {task.suiteHash.slice(0, 10)} · {task.items.length} 项 · {time(task.createdAt)}</small>
        {task.diagnostic && <Pill tone="info">诊断派生</Pill>}
        {!['completed', 'cancelled', 'failed', 'pending_verification'].includes(task.status) &&
          <button onClick={async () => {
            try {
              const t = await cancelTask(task.taskId)
              setTasks(prev => prev.map(x => x.taskId === t.taskId ? t : x))
              if (selectedTask?.taskId === t.taskId) setSelectedTask(t)
              setInfo('已取消任务 ' + t.taskId)
            } catch (e) { setError(errorText(e, '取消失败')) }
          }}>取消任务</button>}
      </div>)}
    </section>

    {targetTaskId && taskLoading && <p className="p-panel">正在读取冻结任务 {targetTaskId}…</p>}
    {taskError && <div className="p-panel"><p className="err p-alert" role="alert">{taskError}</p>
      <button onClick={() => { onSelectTask(targetTaskId); onNavigate('tests', '#tests/' + targetTaskId) }}>重试</button></div>}
    {selectedTask && !taskLoading && <section className="p-panel" aria-label="任务报告">
      <div className="p-toolbar">
        <h2>{selectedTask.taskId}</h2>
        <Pill tone="info">{PURPOSE_LABELS[selectedTask.purpose] || selectedTask.purpose}</Pill>
        <Pill tone={selectedTask.status === 'completed' ? 'ok' : 'warn'}>{taskStatusLabel[selectedTask.status] || selectedTask.status}</Pill>
        {selectedTask.diagnostic && <Pill tone="warn">诊断报告 · 不能作为发布证据</Pill>}
        {selectedTask.parentTaskId && <small>父任务 {selectedTask.parentTaskId}</small>}
      </div>
      <p className="p-note">冻结候选 {selectedTask.candidateHash.slice(0, 16)}… · 基线 {selectedTask.baselineHash.slice(0, 12)} · 用例集 {selectedTask.suiteHash.slice(0, 12)} · {time(selectedTask.createdAt)} · 共 {selectedTask.items.length} 个执行项</p>
      <div className="p-actions">
        {!['completed', 'cancelled', 'failed', 'pending_verification'].includes(selectedTask.status) && <button onClick={() => void doCancel()} disabled={busy}>取消任务</button>}
        {selectedTask.items.some(i => i.status !== 'passed') && <button onClick={() => void doDerive()} disabled={busy}>派生失败项重跑</button>}
        <button onClick={() => void loadEvidence(rows[0]?.caseId || selectedTask.items[0]?.caseId || '')} disabled={!selectedTask.items.some(i => i.reportSeq != null)}>查看首条证据</button>
      </div>
      {summary && <div aria-label="增益与稳定性摘要">
        <div className="st-stats">
          <b>目标</b><span>新增通过 {summary.target?.gain ?? 0}</span><span>保持 {summary.target?.maintain ?? 0}</span>
          <span>退化 {summary.target?.regression ?? 0}</span><span>持续失败 {summary.target?.persistentFailure ?? 0}</span>
          <span>配对轮次：回放 {summary.target?.pairedReplayRounds ?? 0} / 模型 {summary.target?.pairedModelRounds ?? 0}</span>
          <b>回归</b><span>通过 {summary.regression?.pass ?? 0}</span><span>失败 {summary.regression?.fail ?? 0}</span>
        </div>
        {!summary.gainProven && <p className="p-warn">未证明新增收益：A/B 都通过或缺少目标正例；三轮不作为三个独立用例。</p>}
        <p><small>{String(summary.groups?.denominator || '')}</small></p>
        <div className="p-toolbar">
          <label className="p-check"><input type="checkbox" checked={onlyRegression} onChange={e => setOnlyRegression(e.target.checked)} />仅看退化 · {regressions}</label>
          <button aria-pressed={groupFilter === 'all'} onClick={() => setGroupFilter('all')}>全部</button>
          <button aria-pressed={groupFilter === 'target'} onClick={() => setGroupFilter('target')}>目标</button>
          <button aria-pressed={groupFilter === 'regression'} onClick={() => setGroupFilter('regression')}>回归</button>
        </div>
        {!rows.length && <p className="p-empty">没有匹配的报告项。</p>}
        {rows.length > 0 && <>
          {targetRows.length > 0 && <h3>目标用例 · {targetRows.length}</h3>}
          {targetRows.length > 0 && <RowsTable rows={targetRows} selected={selectedCaseId} onEvidence={id => void loadEvidence(id)} />}
          {regressionRows.length > 0 && <h3>回归用例 · {regressionRows.length}（退化优先）</h3>}
          {regressionRows.length > 0 && <RowsTable rows={regressionRows} selected={selectedCaseId} onEvidence={id => void loadEvidence(id)} />}
        </>}
      </div>}
      {!summary && selectedTask.status === 'completed' && selectedTask.items.some(i => i.reportSeq != null) &&
        <p className="p-muted">正在读取或尚无完整报告摘要。</p>}
      {selectedTask.items.length > 0 && <details className="p-panel">
        <summary>冻结计划项 · {selectedTask.items.length}</summary>
        <DataTable headers={['#', '用例', '侧别', '模式', '轮次', '状态', '报告']}>
          {selectedTask.items.slice(0, 120).map(item => <tr key={item.itemId}>
            <td>{item.itemId}</td><td>{item.caseId}</td><td>{ARM_LABELS[item.arm] || item.arm}</td>
            <td>{MODE_LABELS[item.mode] || item.mode}</td><td>{item.trial + 1}</td>
            <td>{item.status === 'passed' ? '通过' : item.status === 'failed' ? '失败' : item.status === 'pending_verification' ? '外呼待核实' : item.status}</td>
            <td>{item.reportSeq ? <button onClick={() => {
              setSelectedCaseId(item.caseId); setReportError(''); setReportLoading(true)
              ;(legacyReport(item.reportSeq!) as unknown as Promise<ReportResult>).then(r => setReports({
                caseId: item.caseId, baseline: item.arm === 'baseline' ? r : null, candidate: item.arm === 'candidate' ? r : null,
              })).catch(() => setReportError('证据读取失败')).finally(() => setReportLoading(false))
            }}>#{item.reportSeq}</button> : '—'}</td>
          </tr>)}
        </DataTable>
      </details>}
    </section>}

    {selectedCaseId && <section className="p-panel" aria-label="A/B 证据">
      <div className="p-toolbar">
        <h3>用例 {selectedCaseId} 证据</h3>
        {selectedRow && <Pill tone={['退化', '失败', '持续失败'].includes(selectedRow.verdict) ? 'bad' : ['保持', '修复'].includes(selectedRow.verdict) ? 'ok' : 'warn'}>
          {selectedRow.verdict}
        </Pill>}
        {selectedRow && <span>{selectedRow.group === 'target' ? '目标' : '回归'} · A {selectedRow.baseline} / B {selectedRow.candidate}</span>}
      </div>
      {reportLoading && <p>正在读取脱敏证据…</p>}
      {reportError && <p className="err p-alert" role="alert">{reportError}</p>}
      {selectedReports && <>
        {extraForbidden.length > 0 && <p className="err p-alert">B 额外调用禁止工具 {extraForbidden.join('、')}，即使最终回复相同仍判定退化。</p>}
        {selectedReports.baseline && selectedReports.candidate && selectedReports.baseline.reply === selectedReports.candidate.reply &&
          <p className="p-warn">A/B 最终回复相同：{selectedReports.candidate.reply || '（空）'}</p>}
        <div className="p-grid2">
          <div>
            <h4>A · 基线</h4>
            <p>回复：{selectedReports.baseline?.reply ?? '缺证'}</p>
            <p>工具路径：{toolPath(selectedReports.baseline)}</p>
            {selectedReports.baseline && <><Stats label="A 总耗时" results={[selectedReports.baseline]} /><Trace label="A · 基线" result={selectedReports.baseline} /></>}
          </div>
          <div>
            <h4>B · 候选</h4>
            <p>回复：{selectedReports.candidate?.reply ?? '缺证'}</p>
            <p>工具路径：{toolPath(selectedReports.candidate)}</p>
            {selectedReports.candidate && <><Stats label="B 总耗时" results={[selectedReports.candidate]} /><Trace label="B · 候选" result={selectedReports.candidate} /></>}
          </div>
        </div>
        <JsonBlock label="冻结断言与元数据" value={expected || {}} />
      </>}
    </section>}
    {selectedTask && !reportLoading && selectedCaseId && !reportError && !selectedReports &&
      <p className="p-panel">正在准备证据…</p>}

    <section className="p-panel" aria-label="用例维护">
      <div className="p-toolbar">
        <h3>用例库 · {cases.length}</h3>
        <label className="p-inline-file">导入用例文件<input type="file" accept=".json" onChange={e => {
          const file = e.target.files?.[0]; e.target.value = ''
          if (file) void importCaseFile(file)
        }} /></label>
      </div>
      <p className="p-note">合法修改创建新修订并显示受影响套件；重复 ID、缺失回填和弱化最低断言会被拒绝且不部分覆盖旧集合。</p>
      <Notice error={caseError} info={caseInfo} />
      {!cases.length && <p className="p-empty">用例库为空，可导入 JSON 用例数组。</p>}
      {cases.length > 0 && <DataTable headers={['用例', '修订', '输入', '状态', '操作']}>
        {cases.map(c => <tr key={c.caseId}>
          <td><b>{c.caseId}</b></td><td>v{c.revision}</td><td>{String(c.body?.input || '')}</td>
          <td>{c.archived ? '已归档' : '有效'}</td>
          <td>
            <button onClick={() => selectCase(c)}>编辑</button>
            <button onClick={() => void toggleArchive(c)}>{c.archived ? '恢复' : '归档'}</button>
          </td>
        </tr>)}
      </DataTable>}
      {editingCase && <div className="p-panel">
        <h4>编辑用例 {editingCase}</h4>
        <textarea aria-label="用例 JSON" rows={8} value={caseDraft} onChange={e => setCaseDraft(e.target.value)} />
        <div className="p-actions">
          <button className="save" onClick={() => void saveSelectedCase()}>保存用例修订</button>
          <button onClick={() => { setEditingCase(''); setCaseError(''); setCaseInfo('') }}>关闭</button>
        </div>
      </div>}
    </section>

    <details className="p-panel" aria-label="诊断证据">
      <summary>诊断：历史报告、设备回执与端侧证据</summary>
      <p className="p-note">报告与设备证据分开标记；设备未采集时不能用文本结果证明端侧成功。</p>
      <div className="p-grid2"><History /><Devices /></div>
    </details>
  </div>
}

function RowsTable({ rows, selected, onEvidence }: {
  rows: TaskSummary['rows']; selected: string; onEvidence: (caseId: string) => void
}) {
  return <DataTable headers={['用例', '分组', 'A 基线', 'B 候选', '配对轮次', '结论', '证据']}>
    {rows.map(row => <tr key={row.caseId} className={row.verdict === '退化' ? 'p-row-bad' : ''}>
      <td><b>{row.caseId}</b></td>
      <td>{row.group === 'target' ? '目标' : '回归'}</td>
      <td>{row.baseline}</td><td>{row.candidate}</td>
      <td>{(row.pairedReplay ? '回放 1/1' : '回放缺证')} · {Object.entries(row.trials || {}).map(([k, v]) => `${k}:${v}`).join(' ') || '模型缺证'}</td>
      <td><Pill tone={['退化', '失败', '持续失败', '缺证', '不可比'].includes(row.verdict) ? 'bad' : 'ok'}>{row.verdict}</Pill></td>
      <td><button aria-pressed={selected === row.caseId} onClick={() => onEvidence(row.caseId)}>查看证据</button></td>
    </tr>)}
  </DataTable>
}

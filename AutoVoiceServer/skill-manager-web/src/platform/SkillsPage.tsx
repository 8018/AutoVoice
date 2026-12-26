import { useEffect, useMemo, useState } from 'react'
import {
  trialSkill, createCandidate, duplicateSkill, getSkill, lifecycleSkill, previewRequest, saveSkill,
  type Example, type RoutingSpec, type SkillDetail, type SkillSummary, type ToolBinding,
  type ToolView, type WorkspaceView,
} from '../platformApi'
import { Blockers, JsonBlock, Notice, Pill, errorText, pretty, skillStatusLabel, time } from './ui'

const RANGE_LABELS: Record<string, string> = {
  weather: '天气与带伞', datetime: '日期查询', news: '新闻简报', car_control: '车控', chat: '闲聊', system: '系统（代码）', '': '未选择',
}
const RANGE_OPTIONS = [
  { value: 'weather', label: '天气与带伞' },
  { value: 'datetime', label: '日期查询' },
  { value: 'news', label: '新闻简报' },
  { value: 'car_control', label: '车控' },
  { value: 'chat', label: '闲聊' },
]

const VEHICLE_SOURCE = 'builtin-vehicle'
const BUILTIN_RANGES = new Set(['weather', 'datetime', 'news', 'car_control', 'chat'])
const parseTerms = (text: string) => Array.from(new Set(text.split(/[,，\n]/).map(s => s.trim()).filter(Boolean)))
const formatTerms = (terms?: string[]) => (terms || []).join('，')

interface DraftForm {
  id: string; baseRevision: number; range: string; name: string; description: string; instructions: string
  bindings: ToolBinding[]; examples: Example[]
  routingKeywords: string; routingExcludeKeywords: string; allowFollowUp: boolean
}
const blankForm = (): DraftForm => ({
  id: '', baseRevision: 0, range: 'weather', name: '', description: '', instructions: '', bindings: [], examples: [],
  routingKeywords: '', routingExcludeKeywords: '', allowFollowUp: true,
})
const emptyExample = (): Example => ({ input: '', expected: '', requiredTool: '', forbiddenTool: '', fixtures: [] })
const toForm = (revision: SkillDetail['revisions'][number]): DraftForm => ({
  id: revision.id, baseRevision: revision.revision, range: revision.range, name: revision.name,
  description: revision.description || '', instructions: revision.instructions,
  bindings: revision.bindings || [], examples: revision.examples || [],
  routingKeywords: formatTerms(revision.routing?.keywords),
  routingExcludeKeywords: formatTerms(revision.routing?.excludeKeywords),
  allowFollowUp: revision.routing ? revision.routing.allowFollowUp : true,
})
const toDraftFromSummary = (summary: SkillSummary): DraftForm => ({
  id: summary.id, baseRevision: summary.revision, range: summary.range || '', name: summary.name || '',
  description: summary.description || '', instructions: summary.instructions || '',
  bindings: summary.bindings || [], examples: summary.examples || [],
  routingKeywords: formatTerms(summary.routing?.keywords),
  routingExcludeKeywords: formatTerms(summary.routing?.excludeKeywords),
  allowFollowUp: summary.routing ? summary.routing.allowFollowUp : true,
})
const buildRouting = (form: DraftForm): RoutingSpec | null => {
  if (form.range === 'chat') return null
  const keywords = parseTerms(form.routingKeywords)
  const excludeKeywords = parseTerms(form.routingExcludeKeywords)
  if (!keywords.length && !excludeKeywords.length && form.allowFollowUp) return null
  return { keywords, excludeKeywords, allowFollowUp: form.allowFollowUp }
}

interface Props {
  workspace: WorkspaceView
  targetId?: string
  onSelect: (id: string | undefined) => void
  onReload: () => Promise<void>
  onNavigate: (page: string, hash?: string) => void
  onNotice: (info: string, error?: string) => void
}

export default function SkillsPage({ workspace, targetId, onSelect, onReload, onNavigate, onNotice }: Props) {
  const [filter, setFilter] = useState('')
  const [detail, setDetail] = useState<SkillDetail | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [detailError, setDetailError] = useState('')
  const [form, setForm] = useState<DraftForm>(blankForm())
  const [savedBaseline, setSavedBaseline] = useState('')
  const [creating, setCreating] = useState(false)
  const [localError, setLocalError] = useState('')
  const [localInfo, setLocalInfo] = useState('')
  const [saving, setSaving] = useState(false)
  const [previewInput, setPreviewInput] = useState('我明天去杭州，出门得带伞吗？')
  const [preview, setPreview] = useState<Awaited<ReturnType<typeof previewRequest>> | null>(null)
  const [trial, setTrial] = useState<{ key: string; result: Awaited<ReturnType<typeof trialSkill>> } | null>(null)
  const [trying, setTrying] = useState(false)
  const trialKey = JSON.stringify([form.id, form.baseRevision, previewInput])
  const [previewMeta, setPreviewMeta] = useState('')
  const [duplicateId, setDuplicateId] = useState('')
  const [lifecycle, setLifecycle] = useState<{ action: string; impact: SkillDetail['impacts'][number] } | null>(null)
  const [candidateResult, setCandidateResult] = useState<Awaited<ReturnType<typeof createCandidate>> | null>(null)
  const [tab, setTab] = useState<'rules' | 'cases' | 'versions'>('rules')
  const [reloadToken, setReloadToken] = useState(0)

  const skills = workspace.skills || []
  const tools = workspace.tools || []
  const connections = workspace.connections || []
  const selectedSummary = skills.find(s => s.id === targetId)
  const isBuiltin = !!selectedSummary?.builtin || selectedSummary?.range === 'system' || !!selectedSummary?.id?.startsWith('core-')

  const filtered = useMemo(() => skills.filter(s => (s.id + ' ' + s.name + ' ' + (s.range || ''))
    .toLowerCase().includes(filter.trim().toLowerCase())), [skills, filter])

  useEffect(() => {
    setDetail(null); setDetailError(''); setPreview(null); setPreviewMeta(''); setCandidateResult(null)
    setLifecycle(null); setCreating(targetId === '__new__'); setLocalError(''); setLocalInfo('')
    if (!targetId || targetId === '__new__') {
      setForm(blankForm()); setSavedBaseline(JSON.stringify(blankForm())); return
    }
    let alive = true
    setDetailLoading(true)
    getSkill(targetId).then(result => {
      if (!alive) return
      setDetail(result)
      const latest = result.revisions[result.revisions.length - 1]
      const next = latest ? toForm(latest) : toDraftFromSummary(result.summary)
      setForm(next); setSavedBaseline(JSON.stringify(next))
    }).catch(error => {
      if (!alive) return
      setDetailError(errorText(error, '技能详情读取失败'))
    }).finally(() => { if (alive) setDetailLoading(false) })
    return () => { alive = false }
  }, [targetId, reloadToken])

  // Keep list-only drafts usable when frozen fixtures don't provide a detail endpoint.
  useEffect(() => {
    if (!targetId || targetId === '__new__' || detail) return
    const summary = skills.find(s => s.id === targetId)
    if (!summary || detailLoading || detailError) return
    const next = toDraftFromSummary(summary)
    setForm(next); setSavedBaseline(JSON.stringify(next))
  }, [skills, targetId, detail, detailLoading, detailError])

  const modified = JSON.stringify(form) !== savedBaseline
  const builtin = isBuiltin || !!form.id.startsWith('core-')

  const update = (patch: Partial<DraftForm>) => { setForm(prev => ({ ...prev, ...patch })); setLocalError(''); setLocalInfo('') }
  const toggleTool = (tool: ToolView, checked: boolean) => {
    const key = tool.connectionId + '/' + tool.name
    setForm(prev => {
      const bindings = checked
        ? [...prev.bindings.filter(b => b.sourceId + '/' + b.toolName !== key),
           { sourceId: tool.connectionId, toolName: tool.name, toolRevision: tool.revision }]
        : prev.bindings.filter(b => b.sourceId + '/' + b.toolName !== key)
      return { ...prev, bindings }
    })
  }
  const bindingMatches = (tool: ToolView) => form.bindings.some(b =>
    b.sourceId === tool.connectionId && b.toolName === tool.name)
  const exampleUpdate = (index: number, patch: Partial<Example>) =>
    update({ examples: form.examples.map((e, i) => i === index ? { ...e, ...patch } : e) })
  const connectionName = (id: string) => connections.find(c => c.id === id)?.name || id

  async function doSave() {
    setSaving(true); setLocalError(''); setLocalInfo('')
    try {
      const saved = await saveSkill({
        id: form.id.trim(), baseRevision: form.baseRevision, range: form.range.trim(), name: form.name,
        description: form.description, instructions: form.instructions, bindings: form.bindings, examples: form.examples,
        routing: buildRouting(form),
      })
      setDetail(saved)
      const latest = saved.revisions[saved.revisions.length - 1]
      const next = latest ? toForm(latest) : toDraftFromSummary(saved.summary)
      setForm(next); setSavedBaseline(JSON.stringify(next))
      setLocalInfo('已保存草稿 v' + saved.summary.revision + '，未修改线上配置。')
      onNotice('已保存草稿 v' + saved.summary.revision + '，未修改线上配置。')
      await onReload()
      if (creating) {
        onSelect(saved.summary.id)
        onNavigate('skills', '#skills/' + encodeURIComponent(saved.summary.id))
      }
    } catch (error) {
      // Preserve unsaved edits; only offer retry or explicit reload.
      setLocalError(errorText(error, '保存失败'))
    } finally { setSaving(false) }
  }

  async function doTrial() {
    setTrying(true); setTrial(null); setLocalError('')
    try {
      const result = await trialSkill(form.id, form.baseRevision, previewInput)
      setTrial({ key: trialKey, result })
    } catch (e) { setLocalError(errorText(e, '试跑未完成，请确认已导入对应回放且隔离评测器可用')) }
    finally { setTrying(false) }
  }

  async function doPreview() {
    setLocalError(''); setLocalInfo(''); setPreview(null)
    try {
      const result = await previewRequest({ input: previewInput, explicitSkillId: form.id || undefined })
      setPreview(result)
      setPreviewMeta('仅对应' + (form.baseRevision ? '草稿 v' + form.baseRevision : '当前未保存草稿') + '，不代表线上版本；不发起真实模型或 MCP 调用。')
    } catch (error) { setLocalError(errorText(error, '预览失败')) }
  }

  async function doDuplicate() {
    if (!form.id) return
    setLocalError(''); setLocalInfo('')
    try {
      const created = await duplicateSkill(form.id, duplicateId.trim())
      setDuplicateId('')
      setLocalInfo('已复制为独立草稿 ' + created.id + '，不继承已通过状态或发布资格。')
      await onReload()
      onSelect(created.id)
      onNavigate('skills', '#skills/' + created.id)
    } catch (error) { setLocalError(errorText(error, '复制失败')) }
  }

  async function previewLifecycle(action: string) {
    setLocalError(''); setLocalInfo('')
    try {
      const result = await lifecycleSkill(form.id, action, false)
      setLifecycle({ action, impact: result.impact })
      setLocalInfo('请先核对影响范围，再确认' + lifecycleLabel(action))
    } catch (error) { setLocalError(errorText(error, '无法检查生命周期影响')) }
  }

  async function confirmLifecycle() {
    if (!lifecycle) return
    setLocalError(''); setLocalInfo('')
    try {
      const result = await lifecycleSkill(form.id, lifecycle.action, true)
      setLifecycle(null)
      setLocalInfo(lifecycleLabel(lifecycle.action) + '候选已创建 ' + (result.candidateHash || '').slice(0, 12) + '。请完成评测与发布，当前线上版本未变。')
      await onReload()
      setReloadToken(n => n + 1)
    } catch (error) { setLocalError(errorText(error, lifecycleLabel(lifecycle.action) + '失败')) }
  }

  async function createDraftCandidate() {
    setLocalError(''); setLocalInfo(''); setCandidateResult(null)
    try {
      const sourceIds = Array.from(new Set(form.bindings.map(b => b.sourceId).filter(id => id !== VEHICLE_SOURCE)))
      const result = await createCandidate(workspace.activeReleaseSeq || 0, {
        connections: sourceIds, skills: [{ id: form.id, action: 'update' }],
      })
      setCandidateResult(result)
      setLocalInfo(result.readiness.ready ? '候选已建立并具备确认条件。' : '候选已建立，等待评测证据。')
      await onReload()
    } catch (error) { setLocalError(errorText(error, '创建候选失败')) }
  }

  const matching = (id: string, revision: number) => workspace.candidates?.filter(c =>
    c.candidate.baseReleaseSeq === workspace.activeReleaseSeq &&
    c.candidate.manifest.skills?.some(item => {
      const row = item as { id: string; revision: number }
      return row.id === id && row.revision === revision
    }) && (c.candidate.changes.skills as Array<string | {id: string}> | undefined)?.some(change =>
      (typeof change === 'string' ? change : change.id) === id)
  ).sort((a, b) => b.candidate.createdAt - a.candidate.createdAt)[0]
  const current = modified ? undefined : matching(form.id, form.baseRevision)
  return <div className={'p-page ' + (targetId ? 'editing-skill' : 'skill-index')}>
    <div className="p-toolbar">
      <h2>技能 · {skills.length}</h2>
      <input aria-label="搜索技能" placeholder="按名称或 ID 筛选" value={filter} onChange={e => setFilter(e.target.value)} />
      <button onClick={() => { onSelect('__new__'); onNavigate('skills', '#skills/new') }}>＋ 新建技能</button>
    </div>
    <p className="p-note">用户只管理技能：规则 + 工具绑定 + 用例。工具连接在「工具」独立维护；代码内置能力只读展示。</p>
    {!targetId && <div className="skill-totals">
      <div>技能总数<b>{skills.length}</b></div>
      <div>已发布技能<b>{skills.filter(s => !s.builtin && s.activeRevision != null).length}</b></div>
      <div>可确认候选<b>{workspace.candidates.filter(c => c.readiness.ready).length}</b></div>
      <div>待评测或阻塞<b>{workspace.candidates.filter(c => !c.readiness.ready).length}</b></div>
    </div>}
    <div className="p-split">
      <section aria-label="技能列表" className="p-list">
        {!targetId && <div className="skill-row-head"><span>技能</span><span>适用范围</span><span>线上版本</span><span>当前草稿</span><span>工具</span><span>用例</span><span>状态</span></div>}
        {!filtered.length && <p className="p-empty">暂无技能。新建技能或调整筛选条件。</p>}
        {filtered.map(skill => <button key={skill.id} className="p-skill-card" aria-pressed={skill.id === targetId}
          onClick={() => { onSelect(skill.id); onNavigate('skills', '#skills/' + skill.id) }}>
          <span className="p-card-title">{skill.name || skill.id} {skill.builtin && <Pill tone="info">代码只读</Pill>}</span>
          <span className="p-card-meta">{RANGE_LABELS[skill.range] || skill.range || '未选择范围'}</span>
          <span>{skill.activeRevision ? 'v' + skill.activeRevision : '—'}</span>
          <span>{skill.builtin ? '—' : 'v' + skill.revision}</span>
          <span>{skill.bindingCount ?? skill.bindings?.length ?? 0}</span>
          <span>{skill.exampleCount ?? skill.examples?.length ?? 0}</span>
          <Pill tone={skill.status === 'active' ? 'ok' : skill.status === 'readonly' ? 'neutral' : 'warn'}>
            {skillStatusLabel[skill.status || 'draft'] || skill.status}
          </Pill>
        </button>)}
      </section>
      <section aria-label="技能工作台" className="p-workspace">

        {targetId && detailLoading && <p>正在加载技能详情…</p>}
        {targetId && detailError && <div>
          <p className="err p-alert" role="alert">{detailError}</p>
          <button onClick={() => setReloadToken(n => n + 1)}>重试</button>
        </div>}
        {targetId && !detailLoading && !detailError && <div>
          <div className="p-toolbar">
            <h2>{creating ? '新建技能' : (form.name || form.id)}</h2>
            {!creating && !builtin && <Pill tone="ok">{selectedSummary?.activeRevision ? '线上 v' + selectedSummary.activeRevision : '未发布'}</Pill>}
            {!creating && <Pill tone="warn">草稿 v{form.baseRevision || 0}{modified ? '（未保存）' : ''}</Pill>}
            {builtin && <Pill tone="info">代码内置只读</Pill>}
            {(form.range === 'chat' || selectedSummary?.scope === 'chat') && <Pill tone="info">闲聊域</Pill>}
          </div>
          {builtin && <p className="p-readonly" role="note">代码内置能力由代码与发布流程管理，页面和接口均只读，不能修改规则或停用。</p>}
          <Notice error={localError} info={localInfo} />
          {localError && <div className="p-actions">
            <button onClick={() => { setLocalInfo(''); void doSave() }} disabled={saving || builtin || !modified}>重试保存</button>
            <button onClick={() => { setReloadToken(n => n + 1); void onReload() }}>重新读取</button>
          </div>}
          <div className="p-tabs" role="tablist">
            <button role="tab" aria-selected={tab === 'rules'} onClick={() => setTab('rules')}>规则与工具绑定</button>
            <button role="tab" aria-selected={tab === 'cases'} onClick={() => setTab('cases')}>用例 · {form.examples.length}</button>
            <button role="tab" aria-selected={tab === 'versions'} onClick={() => setTab('versions')}>版本 · {detail?.revisions.length ?? 1}</button>
          </div>
          <div className="skill-columns"><div className="p-panel skill-editor">
          {tab === 'rules' && <fieldset disabled={saving || builtin} className="p-fieldset">
            {creating && <label>技能 ID<input value={form.id} placeholder="字母、数字、-_" onChange={e => update({ id: e.target.value })} /></label>}
            <div className="p-grid2">
              <label>技能名称<input value={form.name} placeholder="输入业务名称" onChange={e => update({ name: e.target.value })} /></label>
              <label>适用范围
                <select value={BUILTIN_RANGES.has(form.range) ? form.range : '__custom__'}
                  onChange={e => update({ range: e.target.value === '__custom__' ? (BUILTIN_RANGES.has(form.range) ? '' : form.range) : e.target.value })}>
                  {RANGE_OPTIONS.map(o => <option key={o.value} value={o.value}>{o.label}</option>)}
                  <option value="__custom__">自定义范围…</option>
                </select>
              </label>
            </div>
            {!BUILTIN_RANGES.has(form.range) && <label>自定义范围标识
              <input value={form.range} placeholder="小写字母开头，2-32位字母/数字/_/-，如 poi_qa"
                onChange={e => update({ range: e.target.value.toLowerCase() })} />
            </label>}
            <label>技能描述<input value={form.description} onChange={e => update({ description: e.target.value })} /></label>
            {form.range !== 'chat' && <div className="p-card">
              <div className="p-subhead">
                <h3>路由触发规则</h3>
                <small>{BUILTIN_RANGES.has(form.range) && form.range !== 'car_control' ? '留空则沿用系统内置路由规则。' : '此范围必须填写至少 1 个 2-32 字的触发关键词。'}</small>
              </div>
              <label>触发关键词（逗号或换行分隔）
                <input value={form.routingKeywords} placeholder="如：推荐美食，有什么好吃的，附近咖啡推荐"
                  onChange={e => update({ routingKeywords: e.target.value })} />
              </label>
              <label>排除关键词（命中时不触发）
                <input value={form.routingExcludeKeywords} placeholder="如：做法，菜谱"
                  onChange={e => update({ routingExcludeKeywords: e.target.value })} />
              </label>
              <label className="p-check">
                <input type="checkbox" checked={form.allowFollowUp} onChange={e => update({ allowFollowUp: e.target.checked })} />
                允许同会话追问继承
              </label>
            </div>}
            <label>技能规则
              <textarea rows={8} value={form.instructions} placeholder="写明触发条件、排除场景、缺参处理、工具使用和回复要求"
                onChange={e => update({ instructions: e.target.value })} />
            </label>
            <small>规则会加入评测系统提示词；纯文本技能无需绑定工具。回复和路由分别由共享装配器生成最终脱敏请求。</small>
            <div className="p-subhead">
              <h3>运行时工具绑定 · {form.bindings.length}</h3>
              <small>运行时生效：未勾选工具不会出现在模型请求中；相同名称不同来源的工具不能自动替换。</small>
            </div>
            {!tools.length && <p className="p-empty">暂无工具。请先在「工具」页同步工具目录。</p>}
            {tools.map(tool => <label className="p-check p-tool" key={tool.connectionId + '/' + tool.name}>
              <input type="checkbox" checked={bindingMatches(tool)}
                disabled={tool.connectionId === VEHICLE_SOURCE && form.range !== 'car_control' && !bindingMatches(tool)}
                onChange={e => toggleTool(tool, e.target.checked)} />
              <span><b>{tool.name}</b> <small>{connectionName(tool.connectionId)} · {tool.connectionId} · rev {tool.revision}</small>
                <span className="p-tool-desc">{tool.description} {tool.readOnly ? '· 只读' : tool.approvedOperation ? '· 车端动作（仅车控范围）' : '· 非只读'}</span>
                {form.bindings.some(b => b.sourceId === tool.connectionId && b.toolName === tool.name && b.toolRevision !== tool.revision) &&
                  <span className="p-warn">当前绑定使用旧工具修订，请重新勾选或建立候选更新。</span>}
              </span>
            </label>)}
            <div className="p-actions">
              <button className="save" disabled={saving || !modified || !form.id.trim() || !form.name.trim() || !form.instructions.trim()}
                onClick={() => void doSave()}>保存草稿</button>
              <button disabled={saving || modified || !form.id || !form.baseRevision} onClick={() => void createDraftCandidate()}>建立发布候选</button>
            </div>
          </fieldset>}
          {tab === 'cases' && <div>
            <p className="p-note">用例随技能草稿保存；发布时仍需冻结用例集并关联目标用例，单句试跑结果不替代全量回归。</p>
            {form.examples.map((example, i) => <article className="p-card" key={i}>
              <div className="p-toolbar"><b>用例 {i + 1}</b>
                <button disabled={builtin} onClick={() => update({ examples: form.examples.filter((_, j) => j !== i) })}>移除</button>
              </div>
              <label>用户指令<input disabled={builtin} value={example.input} onChange={e => exampleUpdate(i, { input: e.target.value })} /></label>
              <div className="p-grid2">
                <label>回复需包含<input disabled={builtin} value={example.expected} onChange={e => exampleUpdate(i, { expected: e.target.value })} /></label>
                <label>固定返回（JSON 数组）<textarea rows={3} disabled={builtin} value={pretty(example.fixtures || [])}
                  onChange={e => {
                    try {
                      const parsed = JSON.parse(e.target.value)
                      if (Array.isArray(parsed)) exampleUpdate(i, { fixtures: parsed })
                    } catch { /* keep raw invalid edit prevented by controlled text below */ }
                  }} /></label>
              </div>
              <div className="p-grid2">
                <label>必须调用<input disabled={builtin} value={example.requiredTool || ''} onChange={e => exampleUpdate(i, { requiredTool: e.target.value })} /></label>
                <label>禁止调用<input disabled={builtin} value={example.forbiddenTool || ''} onChange={e => exampleUpdate(i, { forbiddenTool: e.target.value })} /></label>
              </div>
            </article>)}
            <button disabled={builtin} onClick={() => update({ examples: [...form.examples, emptyExample()] })}>＋ 添加用例</button>
          </div>}
          {tab === 'versions' && <div>
            <p className="p-note">每次保存追加不可变修订；线上版本仅在确认发布并收到目标实例回执后变化。</p>
            <ul className="p-version-list">
              {(detail?.revisions?.length ? [...detail.revisions].reverse() : [{
                id: form.id, revision: form.baseRevision || 1, name: form.name, range: form.range,
                instructions: form.instructions, description: form.description, bindings: form.bindings, examples: form.examples, builtin: false, scope: 'llm',
              }]).map(rev => <li key={rev.revision}>
                <b>v{rev.revision}</b> {rev.name} · {RANGE_LABELS[rev.range] || rev.range}
                {rev.revision === detail?.summary?.activeRevision && <Pill tone="ok">线上</Pill>}
                {rev.revision === form.baseRevision && <Pill tone="warn">当前草稿</Pill>}
                <code>{pretty(rev.instructions).slice(0, 80)}</code>
                <div><small>{time((rev as unknown as { createdAt?: number }).createdAt)} · {rev.bindings?.length ?? 0} 工具 · {rev.examples?.length ?? 0} 用例</small></div>
              </li>)}
            </ul>
          </div>}
          </div><div className="skill-side">
          <section className="p-panel" aria-label="单句试跑与请求预览">
            <h3>单句试跑 · 脱敏最终请求预览</h3>
            <div className="p-toolbar">
              <input aria-label="单句试跑输入" value={previewInput} onChange={e => { setPreviewInput(e.target.value); setPreview(null); setTrial(null) }} />
              <button disabled={modified || !form.baseRevision || builtin} onClick={() => void doPreview()}>预览请求</button>
              <button disabled={modified || trying || builtin || !form.baseRevision || !previewInput.trim() || form.range === 'chat'}
                onClick={() => void doTrial()}>{trying ? '回放中…' : '试跑此句'}</button>
            </div>
            <p className="p-note">{modified ? '请先保存草稿。' : '按已保存版本和用例库中的同句固定样本回放，不调用真实模型或工具。'}</p>
            {!modified && trial?.key === trialKey && <div role="status">
              <b>草稿 v{form.baseRevision} · 固定回放 · {trial.result.status}</b> · {trial.result.elapsedMs} ms
              <p>{trial.result.reply || '未收到最终回复'}</p>
              {trial.result.reasons.map((reason, i) => <p key={i} className="err">{reason}</p>)}
              <JsonBlock label="逐轮调用与回填" value={trial.result.events} />
              <button onClick={() => { update({ examples: [...form.examples, { ...emptyExample(), input: previewInput }] }); setTab('cases') }}>
                加入草稿用例，补充断言
              </button>
            </div>}
            {preview && !modified && <div>
              <p><small>{previewMeta}</small></p>
              <div className="p-toolbar">
                <Pill tone={preview.route === 'BUSINESS' ? 'ok' : preview.route === 'SYSTEM' ? 'info' : 'warn'}>路由 {preview.route}</Pill>
                <span>范围 {preview.range}</span><span>技能 {preview.skillId || '—'}</span>
                <span>依据 {preview.reason}</span>
              </div>
              <Blockers blockers={preview.blockers} />
              <label>脱敏请求预览<textarea readOnly rows={5} value={preview.prompt} /></label>
              <p>可见工具：{preview.tools.map(t => String(t.name)).join('、') || '无'}</p>
              <small>请求摘要 {preview.requestHash.slice(0, 16)}… · 预览与网关/隔离评测共用同一装配器。</small>
              <JsonBlock label="最终脱敏请求体" value={preview.requestPreview} />
            </div>}
          </section>
          {candidateResult && !modified && <section className="p-panel" aria-label="候选创建结果">
            <h3>发布候选</h3>
            <p>候选摘要 <code>{candidateResult.candidate.candidateHash.slice(0, 16)}…</code></p>
            <p>状态：{candidateResult.readiness.ready ? '待确认' : '待测/阻塞'}</p>
            <Blockers blockers={candidateResult.readiness.blockers} />
            <button onClick={() => onNavigate('release', '#release')}>前往发布页核对</button>
          </section>}
          {!creating && !builtin && <section className="p-panel">
            <h3>发布前检查</h3>
            <p>绑定工具 {form.bindings.length} 个 · 技能用例 {form.examples.length} 条</p>
            {modified ? <p className="p-warn">修改未保存，原报告不能用于当前编辑。</p> :
              <Blockers blockers={current?.readiness.blockers} empty={current?.readiness.ready ? '证据齐全，请前往发布页核对。' : '请建立候选并完成单技能及全量验证。'} />}
            <button onClick={() => onNavigate('tests', '#tests')}>测试与报告 →</button>
          </section>}
          </div></div>
          {!creating && !builtin && <section className="p-panel" aria-label="技能生命周期">
            <h3>技能生命周期</h3>
            <p className="p-note">停用、恢复和删除已发布技能需先经过候选影响检查；物理删除被发布/任务/回滚引用的修订会失败。</p>
            <div className="p-actions">
              <button onClick={() => void previewLifecycle('disable')}>停用技能</button>
              <button onClick={() => void previewLifecycle('restore')}>恢复技能</button>
              <button onClick={() => void previewLifecycle('delete')}>删除技能</button>
            </div>
            {lifecycle && <div className="p-confirm-box">
              <b>确认{lifecycleLabel(lifecycle.action)} {form.id}</b>
              <p>影响工具：{lifecycle.impact.tools?.join('、') || '无'}</p>
              {lifecycle.impact.blocked && <p className="err">阻塞原因：{lifecycle.impact.reason}</p>}
              <div className="p-actions">
                <button className="save" disabled={lifecycle.impact.blocked} onClick={() => void confirmLifecycle()}>确认{lifecycleLabel(lifecycle.action)}</button>
                <button onClick={() => setLifecycle(null)}>取消</button>
              </div>
            </div>}
            <div className="p-toolbar">
              <label>复制为独立草稿<input aria-label="新技能 ID" value={duplicateId} placeholder="新技能 ID" onChange={e => setDuplicateId(e.target.value)} /></label>
              <button disabled={!duplicateId.trim()} onClick={() => void doDuplicate()}>复制技能</button>
            </div>
          </section>}
        </div>}
      </section>
    </div>
  </div>
}

function lifecycleLabel(action: string) {
  return action === 'disable' ? '停用' : action === 'restore' ? '恢复' : '删除'
}

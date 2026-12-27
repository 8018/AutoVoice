import InvitePage from './platform/InvitePage'
import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { getWorkspace, type WorkspaceView } from './platformApi'
import SkillsPage from './platform/SkillsPage'
import ToolsPage from './platform/ToolsPage'
import TestsPage from './platform/TestsPage'
import ReleasePage from './platform/ReleasePage'
import SettingsPage from './platform/SettingsPage'
import { Pill, errorText, short, time } from './platform/ui'
import './studio.css'

type Page = 'skills' | 'tools' | 'tests' | 'release' | 'settings' | 'invite'
interface Route { page: Page; target?: string }

function parseRoute(raw: string, fallback: Page = 'skills'): Route {
  const hash = (raw || '').trim()
  if (hash === '#skills/new') return { page: 'skills', target: '__new__' }
  if (hash.startsWith('#skills/')) return { page: 'skills', target: decodeURIComponent(hash.slice('#skills/'.length)) }
  if (hash === '#skills' || hash === '#studio' || hash === '') return { page: 'skills' }
  if (hash === '#tools') return { page: 'tools' }
  if (hash === '#tests' || hash === '#test' || hash === '#reports') return { page: 'tests' }
  if (hash.startsWith('#tests/')) return { page: 'tests', target: decodeURIComponent(hash.slice('#tests/'.length)) }
  if (hash === '#release') return { page: 'release' }
  if (hash.startsWith('#release/')) return { page: 'release', target: hash.slice('#release/'.length) }
  if (hash === '#invite') return { page: 'invite' }
  if (hash === '#settings') return { page: 'settings' }
  return { page: fallback }
}

function emptyPrompts(): WorkspaceView['prompts'] {
  const blank = (scope: 'business' | 'chat') => ({
    scope, activeRevision: null as number | null, activeValue: '', activeEffectiveValue: '',
    activeHash: '', latestRevision: 0, candidate: null,
    revisions: [] as WorkspaceView['prompts']['business']['revisions'],
  })
  return { business: blank('business'), chat: blank('chat') }
}

function normalizeWorkspace(raw: any): WorkspaceView {
  const base: WorkspaceView = {
    snapshot: raw?.snapshot || raw?.workspaceVersion || 'workspace',
    migration: raw?.migration || { switchAllowed: true, issues: [] },
    activeReleaseSeq: raw?.activeReleaseSeq ?? 0,
    activeReleaseId: raw?.activeReleaseId || 'initial',
    activeContentHash: raw?.activeContentHash || '',
    desiredReleaseId: raw?.desiredReleaseId || '',
    desiredReleaseSeq: raw?.desiredReleaseSeq ?? null,
    desiredContentHash: raw?.desiredContentHash || '',
    latestReleaseStatus: raw?.latestReleaseStatus || 'none',
    skills: Array.isArray(raw?.skills) ? raw.skills : [],
    connections: Array.isArray(raw?.connections) ? raw.connections : [],
    tools: Array.isArray(raw?.tools) ? raw.tools : [],
    prompts: raw?.prompts && raw.prompts.business && raw.prompts.chat ? raw.prompts : emptyPrompts(),
    candidates: Array.isArray(raw?.candidates) ? raw.candidates : [],
    releases: Array.isArray(raw?.releases) ? raw.releases : [],
    tasks: Array.isArray(raw?.tasks) ? raw.tasks : [],
    supportedRanges: Array.isArray(raw?.supportedRanges) ? raw.supportedRanges : ['weather', 'datetime', 'news', 'chat'],
    workspaceMode: raw?.workspaceMode || 'single-admin',
  }
  return base
}

export default function Studio(props: {
  skills?: unknown[]
  dirty?: { current: boolean }
  page?: string
  connections?: ReactNode
  settings?: ReactNode
  onExit?: () => void
}) {
  const { page, dirty, connections, onExit } = props
  const initial = parseRoute(page ?? (typeof window !== 'undefined' ? window.location.hash : ''))
  const [route, setRoute] = useState<Route>(initial)
  const [workspace, setWorkspace] = useState<WorkspaceView | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [info, setInfo] = useState('')

  const workspaceRequest = useRef(0)
  const loadWorkspace = useCallback(async () => {
    const request = ++workspaceRequest.current
    try {
      const raw = await getWorkspace()
      if (request !== workspaceRequest.current) return
      setWorkspace(normalizeWorkspace(raw))
      setError('')
    } catch (e) {
      if (request === workspaceRequest.current) setError(errorText(e, '工作区加载失败，请重试。'))
    } finally {
      if (request === workspaceRequest.current) setLoading(false)
    }
  }, [])

  useEffect(() => { void loadWorkspace() }, [loadWorkspace])
  useEffect(() => {
    if (page === undefined) return
    setRoute(parseRoute(page))
  }, [page])
  useEffect(() => {
    if (page !== undefined) return
    const sync = () => setRoute(parseRoute(window.location.hash))
    window.addEventListener('popstate', sync)
    window.addEventListener('hashchange', sync)
    return () => { window.removeEventListener('popstate', sync); window.removeEventListener('hashchange', sync) }
  }, [page])
  useEffect(() => {
    if (!dirty) return
    const warn = (event: BeforeUnloadEvent) => { if (dirty.current) event.preventDefault() }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [dirty])

  const navigate = useCallback((nextPage: string, hash?: string) => {
    const resolved = hash || ('#' + nextPage)
    setRoute(parseRoute(resolved, nextPage as Page))
    if (page !== undefined && typeof window !== 'undefined' && window.location.hash !== resolved) {
      window.history.pushState(null, '', resolved)
    } else if (typeof window !== 'undefined' && window.location.hash !== resolved) {
      window.history.pushState(null, '', resolved)
    }
  }, [page])

  const nav: { page: Page; label: string }[] = [
    { page: 'skills', label: '技能' },
    { page: 'tools', label: '工具' },
    { page: 'tests', label: '测试与报告' },
    { page: 'release', label: '发布' },
    { page: 'invite', label: '邀请管理' },
  ]
  const migrationBlocked = workspace?.migration?.switchAllowed === false
  const migrationIssues: unknown[] = Array.isArray(workspace?.migration?.issues) ? workspace.migration.issues : []

  return <div className="studio platform-studio">
    <header className="p-header">
      <div className="p-brand">
        <b>AutoVoice</b> <span>技能管理平台</span>
        <small>工作区 {short(workspace?.snapshot, 10)}</small>
        {workspace && <small>{workspace.activeReleaseSeq ? '一致生效' : '初始清单'} #{workspace.activeReleaseSeq ?? 0} · {workspace.activeReleaseId || 'initial'}</small>}
      </div>
      <div className="p-header-actions">
        <button className="p-settings-entry" aria-pressed={route.page === 'settings'}
          onClick={() => navigate('settings', '#settings')}>设置</button>
        {onExit && <button onClick={onExit}>退出</button>}
      </div>
    </header>
    <nav className="p-nav" aria-label="主导航">
      <div className="nav-brand" aria-hidden="true"><b>AutoVoice</b><small>SKILL PLATFORM</small></div>
      {nav.map(item => <button key={item.page} aria-pressed={route.page === item.page}
        onClick={() => navigate(item.page, '#' + item.page)}>{item.label}</button>)}
    </nav>
    {error && <div className="p-error-bar">
      <p className="err p-alert" role="alert">{error}</p>
      <button onClick={() => { setLoading(true); void loadWorkspace() }}>重试</button>
    </div>}
    {info && <p className="p-info" role="status">{info}</p>}
    {workspace && migrationBlocked && <div className="p-panel p-migration-block" role="alert">
      <b>迁移存在未解决冲突，已暂停写入与切换</b>
      <ul className="p-blockers">{migrationIssues.map((issue: any, i) => <li key={i}>
        {String(issue?.kind || 'issue')} · {String(issue?.reference || '')} · {String(issue?.detail || '')}
      </li>)}</ul>
    </div>}
    {workspace && !migrationBlocked && <p className="p-workspace-note">
      当前工作区为单人确认；发布前需主动核对候选摘要、证据、影响与目标实例。最近刷新 {time(Date.now())}。
    </p>}
    {loading && !workspace && <p className="p-panel">正在加载工作区…</p>}
    {!loading && !workspace && error && <div className="p-panel">
      <button onClick={() => { setLoading(true); void loadWorkspace() }}>重新加载工作区</button>
    </div>}
    {route.page === 'invite' && <InvitePage />}
    {workspace && <>
      {route.page === 'skills' && <SkillsPage workspace={workspace}
        targetId={route.target}
        onSelect={id => {
          if (id === undefined) setRoute({ page: 'skills' })
          else setRoute({ page: 'skills', target: id })
        }}
        onReload={loadWorkspace}
        onNavigate={(p, hash) => navigate(p, hash)}
        onNotice={(message, err) => { setInfo(message); if (err) setError(err) }} />}
      {route.page === 'tools' && <ToolsPage workspace={workspace} onReload={loadWorkspace}
        legacyConnections={connections} />}
      {route.page === 'tests' && <TestsPage workspace={workspace}
        targetTaskId={route.target}
        onSelectTask={id => setRoute(id ? { page: 'tests', target: id } : { page: 'tests' })}
        onReload={loadWorkspace}
        onNavigate={(p, hash) => navigate(p, hash)} />}
      {route.page === 'release' && <ReleasePage workspace={workspace}
        targetReleaseSeq={route.target != null && /^\d+$/.test(route.target) ? Number(route.target) : undefined}
        onSelectRelease={seq => setRoute(seq ? { page: 'release', target: String(seq) } : { page: 'release' })}
        onReload={loadWorkspace}
        onNavigate={(p, hash) => navigate(p, hash)} />}
      {route.page === 'settings' && <SettingsPage workspace={workspace} onReload={loadWorkspace}
        onNavigate={(p, hash) => navigate(p, hash)}
        onDirty={value => { if (dirty) dirty.current = value }} />}
    </>}
    {!workspace && !loading && <section className="p-panel" aria-label="空状态">
      <p className="p-empty">暂无可用工作区数据。请检查管理服务与登录状态后重试。</p>
    </section>}
    <footer className="p-footer">
      <Pill tone="neutral">技能 / 工具 / 测试与报告 / 发布</Pill>
      <span>设置独立入口 · 全局提示词仅候选生效</span>
    </footer>
  </div>
}

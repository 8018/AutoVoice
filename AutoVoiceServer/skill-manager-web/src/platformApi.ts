export class ApiError extends Error {
  status: number
  body: unknown
  constructor(message: string, status: number, body?: unknown) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.body = body
  }
}

async function errorFrom(response: Response): Promise<ApiError> {
  const body = await response.json().catch(() => null) as { error?: string; message?: string } | null
  const detail = body?.error || body?.message
  if (response.status === 401) return new ApiError('登录已过期，请重新登录。', response.status, body)
  if (response.status === 409) return new ApiError(detail || '配置已变化，请重新读取后核对版本。', response.status, body)
  if (response.status === 412) return new ApiError(detail || '证据不足、已过期或存在阻塞，请核对原因。', response.status, body)
  if (response.status === 403) return new ApiError(detail || '当前操作被拒绝或需要管理员确认。', response.status, body)
  if (response.status === 404) return new ApiError(detail || '目标不存在或已被清理。', response.status, body)
  if (response.status === 429) return new ApiError(detail || '操作过于频繁，请稍后重试。', response.status, body)
  if (response.status >= 500) return new ApiError(detail || '服务暂时不可用，请稍后重试。', response.status, body)
  return new ApiError(detail || `请求失败 · ${response.status}`, response.status, body)
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch('/api/admin/platform' + path, {
    headers: { 'Content-Type': 'application/json' },
    cache: 'no-store',
    ...init,
  })
  if (!response.ok) throw await errorFrom(response)
  const text = await response.text()
  return (text ? JSON.parse(text) : null) as T
}

async function legacy<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, {
    headers: { 'Content-Type': 'application/json' },
    cache: 'no-store',
    ...init,
  })
  if (!response.ok) throw await errorFrom(response)
  const text = await response.text()
  return (text ? JSON.parse(text) : null) as T
}

export interface ToolBinding { sourceId: string; toolName: string; toolRevision: number }
export interface RoutingSpec { keywords: string[]; excludeKeywords: string[]; allowFollowUp: boolean }
export interface Example {
  input: string; expected: string; requiredTool: string; forbiddenTool: string
  fixtures: { name: string; arguments: Record<string, unknown>; result: unknown }[]
}
export interface SkillSummary {
  id: string; revision: number; range: string; name: string; description?: string; instructions?: string
  bindings?: ToolBinding[]; builtin?: boolean; examples?: Example[]; scope?: string; status?: string
  activeRevision?: number | null; bindingCount?: number; exampleCount?: number; routing?: RoutingSpec | null
}
export interface SkillRevision {
  id: string; revision: number; range: string; name: string; description: string;
  instructions: string; bindings: ToolBinding[]; builtin: boolean; examples: Example[]; scope: string;
  routing?: RoutingSpec | null;
}
export interface SkillDetail {
  summary: SkillSummary
  revisions: SkillRevision[]
  activeRevision: SkillRevision | null
  impacts: { skillId: string; range: string; revision: number; tools: string[]; blocked: boolean; reason: string }[]
  tests: Record<string, unknown>
  lastRun: Record<string, unknown>
}
export interface ConnectionView {
  id: string; revision: number; name: string; description: string; scope: string
  mcpUrl: string; authHeader: string; authValue: string; toolsJson: string; enabled: boolean
  capabilities?: string[] | null; revoked: boolean; credentialVersion: string
  referencedBy: string[]; affectedSkills: string[]
}
export interface ToolView {
  connectionId: string; name: string; revision: number; description: string; inputSchema: unknown
  readOnly: boolean; parallelSafe: boolean; cacheSuccess: boolean; approvedOperation: boolean
  connectionRevision: number; status: string; contentHash: string; referencedBy: string[]
}
export interface PromptState {
  scope: 'business' | 'chat'; activeRevision: number | null; activeValue: string
  activeEffectiveValue: string; activeHash: string; latestRevision: number
  candidate: { scope: string; baseRevision: number; value: string; createdAt: number; updatedAt: number } | null
  revisions: { scope: string; revision: number; value: string; contentHash: string; createdAt: number; createdBy: string }[]
}
export interface Candidate {
  candidateHash: string; baseReleaseSeq: number; baseHash: string
  manifest: { contentHash: string; promptHash: string; chatPromptHash: string; skills: unknown[]; routes: unknown[]; grants: unknown[]; sources: unknown[] }
  changes: Record<string, unknown>; dependency: Record<string, unknown>
  status: string; blockers: string[]; createdAt: number; updatedAt: number
}
export interface EvidenceView {
  taskId: string; caseId: string; arm: string; mode: string; trial: number; reportSeq: number
  candidateHash: string; baselineHash: string; suiteHash: string; dependencyHash: string
  status: string; bodyHash: string; complete: boolean; createdAt: number
}
export interface Readiness {
  ready: boolean; blockers: string[]; taskId: string | null; summary: string
  evaluatorTaskStatus: string | null; evidence: EvidenceView[]
}
export interface CandidateView {
  candidate: Candidate; dependencyHash: string; readiness: Readiness; routeSummary: Record<string, unknown>
}
export interface TaskItem {
  itemId: number; caseId: string; arm: string; mode: string; trial: number; status: string
  reportSeq: number | null; error: string | null; evidenceHash: string | null; attempts: number
}
export interface TaskView {
  taskId: string; parentTaskId: string | null; purpose: string; candidateHash: string; baselineHash: string
  suiteHash: string; plan: Record<string, any>; status: string; diagnostic: boolean
  createdAt: number; updatedAt: number; cancelled: boolean; items: TaskItem[]
}
export interface ReleaseTarget {
  instanceId: string; desiredHash: string; desiredSeq: number; desiredReleaseId: string
  state: string; observedHash: string; observedSeq: number; buildSha: string; reason: string
  lastObservedAt: number; ackSeq: number; ackHash: string
}
export interface ReleaseEvent {
  seq: number; releaseSeq: number | null; type: string; actor: string; sessionId: string
  reason: string; data: unknown; createdAt: number
}
export interface ReleaseView {
  seq: number; releaseId: string; parentSeq: number | null; baseHash: string; candidateHash: string
  contentHash: string; manifestJson: string; status: string; rollbackTargetSeq: number | null
  reason: string; actor: string; sessionId: string; idempotencyKey: string | null
  createdAt: number; confirmedAt: number | null; activatedAt: number | null
  targets: ReleaseTarget[]; events: ReleaseEvent[]
  liveHealth?: { state: string; targets: ReleaseTarget[]; anomalies: string[]; feedBlocker?: string; availableBuild?: string; recoveryBuild?: string } | null
}
export interface CaseRevision {
  caseId: string; revision: number; body: Record<string, unknown>; archived: boolean; createdAt: number
}
export interface TaskSummary {
  groups: Record<string, unknown>
  target: Record<string, any>
  regression: Record<string, any>
  rows: { caseId: string; group: string; baseline: string; candidate: string; verdict: string; trials: Record<string, string>; pairedReplay: boolean; pairedModel: boolean }[]
  gainProven: boolean
  verdict: string
}
export interface WorkspaceView {
  snapshot: string
  migration: Record<string, any>
  activeReleaseSeq: number | null
  activeReleaseId: string
  activeContentHash: string
  desiredReleaseId: string
  desiredReleaseSeq: number | null
  desiredContentHash: string
  latestReleaseStatus: string
  skills: SkillSummary[]
  connections: ConnectionView[]
  tools: ToolView[]
  prompts: { business: PromptState; chat: PromptState }
  candidates: CandidateView[]
  releases: Record<string, any>[]
  tasks: TaskView[]
  supportedRanges: string[]
  workspaceMode: string
}

export const getWorkspace = () => request<WorkspaceView>('/workspace')
export const migrate = () => request<Record<string, any>>('/migrate', { method: 'POST', body: '{}' })
export const listSkills = () => request<SkillSummary[]>('/skills')
export const getSkill = (id: string) => request<SkillDetail>('/skills/' + encodeURIComponent(id))
export const saveSkill = (input: unknown) => request<SkillDetail>('/skills', { method: 'POST', body: JSON.stringify(input) })
export const duplicateSkill = (id: string, newId: string) =>
  request<SkillSummary>(`/skills/${encodeURIComponent(id)}/duplicate`, { method: 'POST', body: JSON.stringify({ newId }) })
export const lifecycleSkill = (id: string, action: string, confirmed: boolean) =>
  request<{ id: string; action: string; status: string; impact: SkillDetail['impacts'][number]; releaseSeq: number | null; candidateHash?: string }>(
    `/skills/${encodeURIComponent(id)}/lifecycle`, { method: 'POST', body: JSON.stringify({ action, confirmed }) })
export const deleteSkillRevision = (id: string, revision: number) =>
  request<void>(`/skills/${encodeURIComponent(id)}/revisions/${revision}`, { method: 'DELETE' })
export const listConnections = () => request<ConnectionView[]>('/connections')
export const saveConnection = (input: unknown) => request<ConnectionView>('/connections', { method: 'POST', body: JSON.stringify(input) })
export const connectionImpact = (id: string) => request<Record<string, unknown>[]>(`/connections/${encodeURIComponent(id)}/impact`)
export const discoverTools = (id: string, body: Record<string, unknown>) =>
  request<{ name: string; description: string; inputSchema?: unknown }[]>(
    `/connections/${encodeURIComponent(id)}/discover`, { method: 'POST', body: JSON.stringify(body) })
export const importTools = (id: string, tools: unknown) =>
  request<Record<string, any>>(`/connections/${encodeURIComponent(id)}/import-tools`, { method: 'POST', body: JSON.stringify({ tools }) })
export const rotateCredential = (id: string, input: unknown) =>
  request<ConnectionView>(`/connections/${encodeURIComponent(id)}/rotate`, { method: 'POST', body: JSON.stringify(input) })
export const revokeCredential = (id: string) =>
  request<ConnectionView>(`/connections/${encodeURIComponent(id)}/revoke`, { method: 'POST', body: '{}' })
export const listTools = () => request<ToolView[]>('/tools')
export const toolRevisions = (connectionId: string, name: string) =>
  request<Record<string, unknown>[]>(`/tools/${encodeURIComponent(connectionId)}/${encodeURIComponent(name)}/revisions`)
export const getPrompt = (scope: 'business' | 'chat') => request<PromptState>('/prompts/' + scope)
export const savePrompt = (scope: 'business' | 'chat', value: string, baseRevision: number | null) =>
  request<PromptState>('/prompts/' + scope, { method: 'POST', body: JSON.stringify({ value, baseRevision }) })
export const listCases = () => request<CaseRevision[]>('/cases')
export const caseHistory = (id: string) => request<CaseRevision[]>(`/cases/${encodeURIComponent(id)}/history`)
export const saveCase = (input: unknown) => request<CaseRevision>('/cases', { method: 'POST', body: JSON.stringify(input) })
export const importCases = (cases: unknown[]) => request<{ imported: number; caseIds: string[]; errors: Record<string, unknown>[] }>('/cases/import', { method: 'POST', body: JSON.stringify({ cases }) })
export const archiveCase = (id: string, archive: boolean) =>
  request<CaseRevision>(`/cases/${encodeURIComponent(id)}/${archive ? 'archive' : 'restore'}`, { method: 'POST', body: '{}' })
export const trialSkill = (id: string, revision: number, input: string) =>
  request<{ reply: string; status: string; reasons: string[]; elapsedMs: number; events: unknown[] }>(
    '/skills/' + encodeURIComponent(id) + '/trial', { method: 'POST', body: JSON.stringify({ revision, input }) })
export const previewRequest = (input: { input: string; context?: Record<string, unknown>; candidateHash?: string; explicitSkillId?: string }) =>
  request<{ route: string; reason: string; range: string; skillId: string; prompt: string; tools: Record<string, unknown>[]; allowedTools: string[]; requestHash: string; requestPreview: string; blockers: string[] }>(
    '/preview', { method: 'POST', body: JSON.stringify(input) })
export const previewChatRequest = (input: { input?: string; context?: Record<string, unknown>; candidateHash?: string }) =>
  request<{ route: string; reason: string; range: string; skillId: string; prompt: string; tools: Record<string, unknown>[]; allowedTools: string[]; requestHash: string; requestPreview: string; blockers: string[] }>(
    '/preview/chat', { method: 'POST', body: JSON.stringify(input) })
export const listCandidates = () => request<CandidateView[]>('/candidates')
export const createCandidate = (baseReleaseSeq: number, changes: Record<string, unknown>) =>
  request<CandidateView>('/candidates', { method: 'POST', body: JSON.stringify({ baseReleaseSeq, changes }) })
export const getCandidate = (hash: string) => request<CandidateView>('/candidates/' + encodeURIComponent(hash))
export const candidateSummary = (hash: string) => request<TaskSummary>('/candidates/' + encodeURIComponent(hash) + '/summary')
export const validateChat = (hash: string) =>
  request<{ candidateHash: string; passed: boolean; evidenceHash: string; checks: Record<string, unknown>; blockers: string[] }>(
    `/candidates/${encodeURIComponent(hash)}/validate-chat`, { method: 'POST', body: '{}' })
export const confirmCandidate = (hash: string, body: { confirmed: boolean; reason: string; idempotencyKey: string; targetIds?: string[] }) =>
  request<ReleaseView>(`/candidates/${encodeURIComponent(hash)}/confirm`, { method: 'POST', body: JSON.stringify(body) })
export const listTasks = () => request<TaskView[]>('/tasks')
export const createTask = (body: Record<string, unknown>, autoRun = true) =>
  request<TaskView>('/tasks?autoRun=' + autoRun, { method: 'POST', body: JSON.stringify(body) })
export const getTask = (id: string) => request<TaskView>('/tasks/' + encodeURIComponent(id))
export const runTask = (id: string) => request<TaskView>(`/tasks/${encodeURIComponent(id)}/run`, { method: 'POST', body: '{}' })
export const cancelTask = (id: string) => request<TaskView>(`/tasks/${encodeURIComponent(id)}/cancel`, { method: 'POST', body: '{}' })
export const deriveTask = (id: string) => request<TaskView>(`/tasks/${encodeURIComponent(id)}/derive`, { method: 'POST', body: '{}' })
export const taskSummary = (id: string) => request<TaskSummary>(`/tasks/${encodeURIComponent(id)}/summary`)
export const listReleases = () => request<ReleaseView[]>('/releases')
export const getRelease = (seq: number) => request<ReleaseView>('/releases/' + seq)
export const confirmBuild = (seq: number, build: string) =>
  request<ReleaseView>(`/releases/${seq}/confirm-build/${encodeURIComponent(build)}`, { method: 'POST', body: '{}' })
export const refreshRelease = (seq: number) => request<ReleaseView>(`/releases/${seq}/refresh`, { method: 'POST', body: '{}' })
export const retryRelease = (seq: number) => request<ReleaseView>(`/releases/${seq}/retry`, { method: 'POST', body: '{}' })
export const recoverRelease = (seq: number, body: { confirmed: boolean; reason: string }) =>
  request<ReleaseView>(`/releases/${seq}/recover`, { method: 'POST', body: JSON.stringify(body) })
export const rollbackCandidate = (seq: number) => request<CandidateView>(`/releases/${seq}/rollback-candidate`, { method: 'POST', body: '{}' })

// Legacy read/discovery endpoints retained for report details, device evidence and suite freezing.
export const legacyReports = (before?: number) => legacy<Record<string, any>[]>('/api/admin/studio/reports' + (before ? '?before=' + before : ''))
export const legacyReport = (seq: number) => legacy<Record<string, any>>('/api/admin/studio/reports/' + seq)
export const legacyDevices = (id: string) => legacy<Record<string, any>[]>('/api/admin/studio/devices?id=' + encodeURIComponent(id))
export const freezeSuite = (suite: unknown) => legacy<{ suiteHash: string; caseIds: string[] }>('/api/admin/studio/suites', { method: 'POST', body: JSON.stringify(suite) })
export const legacyDiscover = (id: string, body: { mcpUrl: string; authHeader: string; authValue?: string }) =>
  legacy<{ name: string; description: string; inputSchema?: unknown }[]>(`/api/skills/${encodeURIComponent(id)}/discover`, { method: 'POST', body: JSON.stringify(body) })

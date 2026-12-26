import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import type { Candidate, ReleaseView, WorkspaceView } from '../platformApi'
import { buildAction, permitsRecovery } from './BuildReconciliation'
import ReleasePage from './ReleasePage'
import ToolsPage from './ToolsPage'

vi.mock('../RuntimeStatus', () => ({ default: () => null }))
afterEach(() => vi.unstubAllGlobals())

const build = 'c'.repeat(64)
const targets = ['east', 'west'].map(instanceId => ({ instanceId, observedSeq: 2, buildSha: build }))
const row = {
  seq: 2, releaseId: 'release', contentHash: 'hash', status: 'active', targets, events: [],
  liveHealth: { state: 'partial', targets, anomalies: [], recoveryBuild: build },
} as unknown as ReleaseView
const connection = { id: 'maps', name: '天气', revision: 3, enabled: true, revoked: false, authHeader: 'Key',
  authValue: '****', referencedBy: ['umbrella'], affectedSkills: [], scope: 'llm', mcpUrl: 'https://example.com' }
const candidate = (hash: string, recoveryBuild?: string) => ({
  candidate: { candidateHash: hash, baseReleaseSeq: 2, changes: { recoveryBuild }, blockers: [] },
  readiness: { ready: true, blockers: [] }, routeSummary: {},
})
const workspace = {
  activeReleaseSeq: 2, desiredReleaseSeq: 2, activeReleaseId: 'release', desiredReleaseId: 'release',
  activeContentHash: 'hash', desiredContentHash: 'hash', connections: [connection],
  skills: [{ id: 'umbrella', revision: 3 }], tools: [],
  candidates: [candidate('ordinary'), candidate('recovery', build), candidate('stale', 'a'.repeat(64))],
} as unknown as WorkspaceView

function mount(release: ReleaseView) {
  const fetch = vi.fn(async (url: string, init: RequestInit) => {
    if (init.method === 'POST') return Response.json(url.endsWith('/candidates') ? candidate('new', build) : release)
    return Response.json([release])
  })
  vi.stubGlobal('fetch', fetch)
  render(<ReleasePage workspace={workspace} onSelectRelease={vi.fn()} onReload={vi.fn()} onNavigate={vi.fn()} />)
  return fetch
}

it('requires the same complete cohort, baseline and exactly one server-authorized operation', () => {
  const live = row.liveHealth!
  for (const patch of [
    { targets: [] }, { targets: [targets[0], targets[0]] }, { anomalies: ['duplicate_instance:east'] },
    { targets: [targets[0], { ...targets[1], buildSha: 'd'.repeat(64) }] },
    { targets: [targets[0], { ...targets[1], observedSeq: 1 }] },
    { recoveryBuild: '' }, { feedBlocker: 'missing' }, { availableBuild: build }, { recoveryBuild: 'x' },
  ]) {
    expect(buildAction({ ...row, liveHealth: { ...live, ...patch } as typeof live }, workspace)).toBeNull()
  }
  expect(buildAction(row, { ...workspace, desiredReleaseSeq: 3 })).toBeNull()
})

it('binds a pending upgrade recovery to the active baseline and observed parent', () => {
  const pending = { ...row, seq: 3, parentSeq: 2, status: 'partial', releaseId: 'upgrade', baseHash: 'hash',
    contentHash: 'new', liveHealth: { ...row.liveHealth!, targets: row.targets.map(t => ({ ...t, observedSeq: 3 })) } }
  const current = { ...workspace, desiredReleaseSeq: 3, desiredReleaseId: 'upgrade', desiredContentHash: 'new' }
  const action = buildAction(pending, current)
  expect(action?.seq).toBe(2)
  const draft = candidate('evaluated', build).candidate as unknown as Candidate
  expect(permitsRecovery(action, draft)).toBe(false)
  draft.dependency = { recoveryParentSeq: 3, recoveryParentId: 'upgrade', recoveryParentHash: 'new' }
  expect(permitsRecovery(action, draft)).toBe(true)
  expect(permitsRecovery(buildAction(row, workspace), draft)).toBe(false)
  expect(buildAction({ ...pending, baseHash: 'other' }, current)).toBeNull()
  expect(buildAction({ ...pending, liveHealth: { ...pending.liveHealth, availableBuild: build, recoveryBuild: '' } }, current)).toBeNull()
  draft.dependency.recoveryParentId = 'other'
  expect(permitsRecovery(action, draft)).toBe(false)
})

it('keeps ordinary candidates frozen and only permits the evaluated matching recovery', async () => {
  const user = userEvent.setup()
  const fetch = mount(row)
  const panel = within(await screen.findByRole('region', { name: '网关构建核对' }))
  expect(panel.getByText('创建恢复候选')).toBeDisabled()
  await user.click(panel.getByLabelText(/maps/))
  await user.click(panel.getByLabelText(/我已核对/))
  await user.click(panel.getByText('创建恢复候选'))
  expect(await screen.findByText(/已创建恢复候选/)).toBeVisible()
  expect(fetch).toHaveBeenCalledWith('/api/admin/platform/candidates', expect.objectContaining({
    method: 'POST', body: JSON.stringify({ baseReleaseSeq: 2, changes: {
      recoveryBuild: build, connections: ['maps'], skills: ['umbrella'],
    } }),
  }))
  const checks = screen.getAllByLabelText(/我已核对候选摘要/)
  expect(checks[0]).toBeDisabled()
  expect(checks[2]).toBeDisabled()
  await user.click(checks[1])
  await user.click(screen.getAllByText('确认发布')[1])
  expect(fetch).toHaveBeenCalledWith('/api/admin/platform/candidates/recovery/confirm', expect.objectContaining({ method: 'POST' }))
})

it('requires explicit approval for the exact observed build', async () => {
  const user = userEvent.setup()
  const fetch = mount({ ...row, liveHealth: { ...row.liveHealth!, recoveryBuild: '', availableBuild: build } })
  const button = await screen.findByText('确认构建升级')
  expect(button).toBeDisabled()
  await user.click(screen.getByLabelText(/我已核对所有实例/))
  await user.click(button)
  expect(fetch).toHaveBeenCalledWith('/api/admin/platform/releases/2/confirm-build/' + build,
    expect.objectContaining({ method: 'POST' }))
})

it('requires fresh credentials and submits a revision-bound rotation draft', async () => {
  const user = userEvent.setup()
  const fetch = vi.fn(async () => Response.json(connection))
  vi.stubGlobal('fetch', fetch)
  render(<ToolsPage workspace={{ ...workspace, connections: [{ ...workspace.connections[0], revoked: true }] }}
    onReload={vi.fn()} />)
  await user.click(screen.getByRole('button', { name: /天气/ }))
  const button = screen.getByText('保存替换凭据草稿')
  expect(button).toBeDisabled()
  const password = screen.getByLabelText(/替换凭据值/)
  await user.type(password, 'placeholder')
  await user.click(button)
  expect(fetch).toHaveBeenCalledWith('/api/admin/platform/connections/maps/rotate',
    expect.objectContaining({ method: 'POST', body: expect.stringContaining('"baseRevision":3') }))
  expect(password).toHaveValue('')
})

it.each([40, 64])('accepts uppercase hex without folding build identity (%i)', length => {
  const upper = 'C'.repeat(length)
  const liveHealth = { ...row.liveHealth!, recoveryBuild: upper, targets: row.targets.map(t => ({ ...t, buildSha: upper })) }
  expect(buildAction({ ...row, liveHealth }, workspace)?.build).toBe(upper)
  expect(buildAction({ ...row, liveHealth: { ...liveHealth, recoveryBuild: upper.toLowerCase() } }, workspace)).toBeNull()
  expect(buildAction({ ...row, liveHealth: { ...liveHealth, availableBuild: upper, recoveryBuild: '' } }, workspace)?.kind)
    .toBe('upgrade')
})

it('binds repeated rotation to the same active baseline and immediate parent', () => {
  const proof = { baseSeq: 2, originalHash: 'hash', parentSeq: 3, parentHash: 'third', newBuild: build }
  const pending = { ...row, seq: 4, parentSeq: 3, status: 'partial', releaseId: 'four', baseHash: 'third',
    contentHash: 'fourth', liveHealth: { ...row.liveHealth!, targets: row.targets.map(t => ({ ...t, observedSeq: 4 })) },
    events: [{ type: 'credential_recovery', data: proof }] as ReleaseView['events'] }
  const current = { ...workspace, desiredReleaseSeq: 4, desiredReleaseId: 'four', desiredContentHash: 'fourth' }
  const action = buildAction(pending, current)
  expect(action?.seq).toBe(2)
  expect(buildAction({ ...pending, events: [] }, current)).toBeNull()
  expect(buildAction({ ...pending, baseHash: 'other' }, current)).toBeNull()
  expect(buildAction(pending, { ...current, activeContentHash: 'other' })).toBeNull()
  const draft = candidate('evaluated', build).candidate as unknown as Candidate
  draft.dependency = { recoveryParentSeq: 4, recoveryParentId: 'four', recoveryParentHash: 'fourth',
    recoveryBaseSeq: 2, recoveryBaseId: 'release', recoveryTargets: ['east', 'west'] }
  draft.baseHash = 'hash'
  expect(permitsRecovery(action, draft)).toBe(true)
  draft.dependency.recoveryTargets = ['east']
  expect(permitsRecovery(action, draft)).toBe(false)
})

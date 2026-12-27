import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import type { WorkspaceView } from '../platformApi'
import ReleasePage from './ReleasePage'

const api = vi.hoisted(() => ({
  listReleases: vi.fn(), getRelease: vi.fn(), refreshRelease: vi.fn(), retryRelease: vi.fn(),
}))
vi.mock('../RuntimeStatus', () => ({ default: () => null }))
vi.mock('../platformApi', () => api)

function observed(seq: number, releaseId: string, state = 'active') {
  const contentHash = 'a'.repeat(64)
  const targets = ['east', 'west'].map(instanceId => ({
    instanceId, desiredSeq: seq, desiredReleaseId: releaseId, desiredHash: contentHash, state: 'active',
    observedSeq: seq, observedHash: contentHash, ackSeq: seq, ackHash: contentHash, lastObservedAt: 123,
    buildSha: 'b'.repeat(40), reason: '',
  }))
  return { seq, releaseId, contentHash, status: 'active', targets, events: [],
    liveHealth: { state, anomalies: [] as string[], targets: targets.map(t => ({ ...t })), feedBlocker: '' } }
}

function rows(state: string) {
  return [observed(2, 'two', state), { ...observed(1, 'one'), liveHealth: undefined }]
}

function pending<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function page(targetReleaseSeq?: number, onReload = vi.fn(), workspace: Partial<WorkspaceView> = {}) {
  return <ReleasePage workspace={{ snapshot: 'ws', activeReleaseSeq: 2, activeReleaseId: 'two', ...workspace } as WorkspaceView}
    targetReleaseSeq={targetReleaseSeq} onSelectRelease={vi.fn()} onReload={onReload} onNavigate={vi.fn()} />
}

it.each(['list', 'detail'])('preserves a pending release seen in the %s when a later refresh falls behind', async source => {
  const previous = rows('active')
  const next = { ...previous[0], seq: 3, releaseId: 'three', status: 'pending' }
  api.listReleases.mockResolvedValueOnce(source === 'list' ? [next, ...previous] : previous)
    .mockResolvedValueOnce(previous)
  if (source === 'detail') api.getRelease.mockResolvedValueOnce(next)
  const user = userEvent.setup()
  const view = render(page(source === 'detail' ? 3 : undefined))
  expect(await screen.findByText('发布 #3 · three')).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  view.rerender(page())
  await user.click(screen.getByText('刷新发布记录'))
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  expect(screen.getByText('发布 #3 · three')).toBeVisible()
  expect(screen.getByRole('alert')).toHaveTextContent('#3')
})

it('rejects an unnumbered row instead of losing the latest pending release', async () => {
  const previous = rows('active')
  const next = { ...previous[0], seq: 3, releaseId: 'three', status: 'pending' }
  api.listReleases.mockResolvedValueOnce([next, ...previous]).mockResolvedValueOnce([...previous, { status: 'active' }])
  const user = userEvent.setup()
  render(page())
  await screen.findByText('发布 #3 · three')
  await user.click(screen.getByText('刷新发布记录'))
  expect(screen.getByText('发布 #3 · three')).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
})

it.each(['activeReleaseSeq', 'desiredReleaseSeq'])('freezes rollback until the list catches up to workspace %s', async field => {
  const previous = rows('active')
  const next = observed(3, 'three')
  api.listReleases.mockResolvedValueOnce(previous)
  const user = userEvent.setup()
  render(page(undefined, vi.fn(), { [field]: 3 }))
  for (const rollback of await screen.findAllByText('发起正常回滚候选')) expect(rollback).toBeDisabled()
  expect(screen.getByRole('alert')).toHaveTextContent('#3')
  api.listReleases.mockResolvedValueOnce([next, ...previous])
  await user.click(screen.getByText('重试'))
  expect(await screen.findByText('发布 #3 · three')).toBeVisible()
  expect(screen.queryByRole('alert')).toBeNull()
  for (const rollback of screen.getAllByText('发起正常回滚候选')) expect(rollback).toBeEnabled()
})

it.each(['success', 'failure'])('ignores stale list %s after a newer observation freezes rollback', async outcome => {
  const earlier = pending<ReturnType<typeof rows>>()
  api.listReleases.mockReturnValueOnce(earlier.promise).mockResolvedValueOnce(rows('partial'))
  const user = userEvent.setup()
  render(page())
  await user.click(screen.getByText('刷新发布记录'))
  expect(api.listReleases).toHaveBeenCalledTimes(2)
  expect(await screen.findByText(/当前实例状态 · partial/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  await act(async () => {
    if (outcome === 'success') earlier.resolve(rows('active'))
    else earlier.reject(new Error('obsolete'))
  })
  expect(screen.getByText(/当前实例状态 · partial/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  expect(screen.queryByRole('alert')).toBeNull()
})

it('only finishes loading and reloads the workspace for the current list request', async () => {
  const first = pending<ReturnType<typeof rows>>()
  const second = pending<ReturnType<typeof rows>>()
  api.listReleases.mockResolvedValueOnce(rows('active')).mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
  const user = userEvent.setup()
  const reload = vi.fn()
  render(page(undefined, reload))
  await screen.findByText(/当前实例状态 · active/)
  await user.click(screen.getByText('刷新发布记录'))
  await user.click(screen.getByText('刷新发布记录'))
  await act(async () => first.resolve(rows('active')))
  expect(screen.getByText(/正在加载发布记录/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  expect(reload).not.toHaveBeenCalled()
  await act(async () => second.reject(new Error('current failure')))
  expect(screen.getByRole('alert')).toHaveTextContent('current failure')
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
})

it.each(['刷新回执', '重试同一发布'])('keeps %s results when a previous list finishes later', async label => {
  const earlier = pending<ReturnType<typeof rows>>()
  const initial = rows('active')
  initial[0].status = 'pending'
  api.listReleases.mockResolvedValueOnce(initial).mockReturnValueOnce(earlier.promise)
  const command = label === '刷新回执' ? api.refreshRelease : api.retryRelease
  command.mockResolvedValueOnce(rows('partial')[0])
  const user = userEvent.setup()
  render(page())
  await screen.findByText(/当前实例状态 · active/)
  await user.click(screen.getByText('刷新发布记录'))
  await user.click(screen.getByText(label))
  expect(await screen.findByText(/当前实例状态 · partial/)).toBeVisible()
  expect(screen.queryByText(/正在加载发布记录/)).toBeNull()
  await act(async () => earlier.resolve(rows('active')))
  expect(screen.getByText(/当前实例状态 · partial/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
})

it.each(['success', 'failure'])('discards detail %s for a previously selected release', async outcome => {
  const detail = pending<object>()
  api.listReleases.mockResolvedValueOnce(rows('active'))
  api.getRelease.mockReturnValueOnce(detail.promise)
  const view = render(page(3))
  await screen.findByText(/发布历史 · 2/)
  expect(api.getRelease).toHaveBeenCalledWith(3)
  view.rerender(page(2))
  await act(async () => {
    if (outcome === 'success') detail.resolve({ ...rows('partial')[0], seq: 3 })
    else detail.reject(new Error('obsolete detail'))
  })
  expect(screen.queryByRole('alert')).toBeNull()
  expect(screen.getByText(/发布历史 · 2/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeEnabled()
})

it('retries missing details without unfreezing or targeting a different release', async () => {
  const rowsInList = rows('active')
  const detail = pending<object>()
  api.listReleases.mockResolvedValueOnce(rowsInList).mockResolvedValueOnce(rows('active'))
  api.getRelease.mockRejectedValueOnce(new Error('detail missing')).mockReturnValueOnce(detail.promise)
  const user = userEvent.setup()
  render(page(3))
  expect(await screen.findByRole('alert')).toHaveTextContent('detail missing')
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  expect(screen.queryByText('刷新回执')).toBeNull()
  await user.click(screen.getByText('重试'))
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  await act(async () => detail.resolve({ ...rows('partial')[0], seq: 3, releaseId: 'three', status: 'partial' }))
  expect(screen.getByText('发布 #3 · three')).toBeVisible()
  expect(screen.queryByRole('alert')).toBeNull()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
})

it('ignores a stale detail error when a new list already includes that release', async () => {
  const detail = pending<object>()
  api.listReleases.mockResolvedValueOnce([]).mockResolvedValueOnce(rows('active'))
  api.getRelease.mockReturnValueOnce(detail.promise)
  const user = userEvent.setup()
  render(page(2))
  await vi.waitFor(() => expect(api.getRelease).toHaveBeenCalledWith(2))
  await user.click(screen.getByText('刷新发布记录'))
  await act(async () => detail.reject(new Error('obsolete detail')))
  expect(screen.queryByRole('alert')).toBeNull()
  expect(screen.getByText('发起正常回滚候选')).toBeEnabled()
})

const ready = {
  candidate: { candidateHash: 'ready', baseReleaseSeq: 2, changes: {}, blockers: [] },
  readiness: { ready: true, blockers: [] }, routeSummary: {},
} as unknown as WorkspaceView['candidates'][number]

function expectFrozen(frozen: boolean) {
  const controls = [screen.getByLabelText(/我已核对候选摘要/), ...screen.getAllByText('发起正常回滚候选')]
  for (const control of controls) {
    if (frozen) expect(control).toBeDisabled()
    else expect(control).toBeEnabled()
  }
}

it.each(['刷新回执', '重试同一发布'])('discards an older %s after a later membership drift for the same release', async label => {
  const old = pending<object>()
  const initial = rows('active')
  if (label === '重试同一发布') initial[0].status = 'pending'
  const drift = rows('partial')
  drift[0].liveHealth!.feedBlocker = 'membership_changed'
  api.listReleases.mockResolvedValueOnce(initial).mockResolvedValueOnce(drift).mockResolvedValueOnce(rows('active'))
  const command = label === '刷新回执' ? api.refreshRelease : api.retryRelease
  command.mockReturnValueOnce(old.promise)
  const user = userEvent.setup()
  const reload = vi.fn()
  render(page(undefined, reload, { candidates: [ready] }))
  await screen.findByText(/当前实例状态 · active/)
  await user.click(screen.getByText(label))
  expect(command).toHaveBeenCalledTimes(1)
  await user.click(screen.getByText('刷新发布记录'))
  expect(await screen.findByText(/membership_changed/)).toBeVisible()
  expectFrozen(true)
  await act(async () => old.resolve(rows('active')[0]))
  expect(screen.getByText(/membership_changed/)).toBeVisible()
  expect(screen.getByText(/当前实例状态 · partial/)).toBeVisible()
  expect(reload).toHaveBeenCalledTimes(1)
  expectFrozen(true)
  await user.click(screen.getByText('刷新发布记录'))
  expectFrozen(false)
})

it('keeps a later list pending when an earlier receipt arrives before that list', async () => {
  const old = pending<object>()
  const latest = pending<object[]>()
  api.listReleases.mockResolvedValueOnce(rows('active')).mockReturnValueOnce(latest.promise)
  api.refreshRelease.mockReturnValueOnce(old.promise)
  const user = userEvent.setup()
  render(page(undefined, vi.fn(), { candidates: [ready] }))
  await user.click(await screen.findByText('刷新回执'))
  await user.click(screen.getByText('刷新发布记录'))
  await act(async () => old.resolve(rows('active')[0]))
  expect(screen.getByText(/正在加载发布记录/)).toBeVisible()
  expectFrozen(true)
  await act(async () => latest.resolve(rows('partial')))
  expect(screen.getByText(/当前实例状态 · partial/)).toBeVisible()
  expectFrozen(true)
})

it.each(['list', 'detail'])('requires a current observation for the new active head from %s', async source => {
  const head = observed(3, 'three')
  const historical = { ...head, liveHealth: undefined }
  const previous = rows('active')
  api.listReleases.mockResolvedValueOnce(source === 'detail' ? previous : [historical, ...previous])
  if (source === 'detail') api.getRelease.mockResolvedValueOnce(historical)
  api.refreshRelease.mockResolvedValueOnce(head)
  const user = userEvent.setup()
  render(page(3, vi.fn(), { candidates: [ready] }))
  await screen.findByText('发布 #3 · three')
  expectFrozen(true)
  await user.click(screen.getByText('刷新回执'))
  expect(api.refreshRelease).toHaveBeenCalledWith(3)
  expectFrozen(false)
})

it.each(['anomaly', 'empty', 'duplicate', 'missing', 'wrong id', 'stale', 'no ACK', 'different build'])(
  'rejects active labels with invalid current target evidence (%s)', async fault => {
    const head = observed(2, 'two')
    const live = head.liveHealth
    switch (fault) {
      case 'anomaly': live.anomalies.push('membership_changed'); break
      case 'empty': live.targets = []; head.targets = []; break
      case 'duplicate': live.targets[0] = live.targets[1]; break
      case 'missing': live.targets.pop(); break
      case 'wrong id': live.targets[0].desiredReleaseId = 'other'; break
      case 'stale': live.targets[0].observedSeq = 1; break
      case 'no ACK': head.targets[0].ackSeq = 0; break
      case 'different build': live.targets[1].buildSha = 'e'.repeat(40); break
    }
    api.listReleases.mockResolvedValueOnce([head, rows('active')[1]])
    render(page(undefined, vi.fn(), { candidates: [ready] }))
    await screen.findByText(/当前实例状态 · active/)
    expectFrozen(true)
  })

it.each(['wrong sequence', 'wrong release', 'wrong hash', 'failure'])(
  'keeps actions frozen after a receipt response with %s', async fault => {
    const wrong = observed(2, 'two')
    if (fault === 'wrong sequence') wrong.seq = 1
    if (fault === 'wrong release') wrong.releaseId = 'other'
    if (fault === 'wrong hash') wrong.contentHash = 'd'.repeat(64)
    api.listReleases.mockResolvedValueOnce(rows('partial'))
    if (fault === 'failure') api.refreshRelease.mockRejectedValueOnce(new Error('offline'))
    else api.refreshRelease.mockResolvedValueOnce(wrong)
    const user = userEvent.setup()
    render(page(undefined, vi.fn(), { candidates: [ready] }))
    await user.click(await screen.findByText('刷新回执'))
    expect(await screen.findByRole('alert')).toHaveTextContent(fault === 'failure' ? 'offline' : '回执与请求的发布不符')
    expect(screen.getByText('发布 #2 · two')).toBeVisible()
    expectFrozen(true)
  })

it('keeps both actions frozen after two identical offline lists overtake an active receipt', async () => {
  const first = pending<object>()
  const offline = rows('unverified')
  api.listReleases.mockResolvedValueOnce(rows('active')).mockResolvedValueOnce(offline).mockResolvedValueOnce(offline)
  api.refreshRelease.mockReturnValueOnce(first.promise)
  const user = userEvent.setup()
  render(page(undefined, vi.fn(), { candidates: [ready] }))
  await user.click(await screen.findByText('刷新回执'))
  for (let i = 0; i < 2; i++) {
    await user.click(screen.getByText('刷新发布记录'))
    expect(await screen.findByText(/当前实例状态 · unverified/)).toBeVisible()
    expectFrozen(true)
  }
  expect(api.listReleases).toHaveBeenCalledTimes(3)
  await act(async () => first.resolve(rows('active')[0]))
  expect(screen.getByText(/当前实例状态 · unverified/)).toBeVisible()
  expectFrozen(true)
})

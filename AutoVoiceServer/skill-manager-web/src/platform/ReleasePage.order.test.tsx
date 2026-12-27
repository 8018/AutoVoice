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

function rows(state: string) {
  const row = { seq: 2, releaseId: 'two', status: 'active', targets: [], events: [] }
  return [{ ...row, liveHealth: { state, anomalies: [], targets: [] } }, { ...row, seq: 1, releaseId: 'one' }]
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
  const next = { ...previous[0], seq: 3, releaseId: 'three' }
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

import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import type { WorkspaceView } from '../platformApi'
import ReleasePage from './ReleasePage'

const controls = vi.hoisted(() => ({ blocker: '' }))
vi.mock('../RuntimeStatus', () => ({ default: () => null }))
vi.mock('../platformApi', () => {
  const contentHash = 'a'.repeat(64)
  const targets = [{ instanceId: 'east', desiredSeq: 2, desiredReleaseId: 'two', desiredHash: contentHash, state: 'active',
    observedHash: contentHash, observedSeq: 2, ackSeq: 2, ackHash: contentHash, lastObservedAt: 123, buildSha: 'f'.repeat(40) }]
  const row = { seq: 2, releaseId: 'two', contentHash, status: 'active', targets, events: [] }
  return {
    listReleases: async () => [
      { ...row, liveHealth: { state: controls.blocker ? 'active' : 'partial', feedBlocker: controls.blocker, anomalies: controls.blocker ? [] : ['duplicate_instance:east'], targets: [
        { instanceId: 'east', state: 'mismatch', reason: 'release_id_mismatch' },
      ] } },
      { ...row, seq: 1, releaseId: 'one' },
    ],
    refreshRelease: async () => ({ ...row, liveHealth: { state: 'active', targets, anomalies: [] } }),
  }
})

it('keeps activation history and pauses rollback until current receipts recover', async () => {
  const user = userEvent.setup()
  render(<ReleasePage workspace={{ activeReleaseSeq: 2, activeReleaseId: 'two' } as WorkspaceView}
    onSelectRelease={vi.fn()} onReload={vi.fn()} onNavigate={vi.fn()} />)
  expect(await screen.findByText('release_id_mismatch')).toBeVisible()
  expect(screen.getByText(/duplicate_instance:east/)).toBeVisible()
  expect(screen.getByText(/最近确认生效 #2/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  await user.click(screen.getByText('刷新回执'))
  expect(await screen.findByText(/当前实例状态 · active/)).toBeVisible()
  expect(screen.getByText('发起正常回滚候选')).toBeEnabled()
  expect(screen.queryByText('release_id_mismatch')).toBeNull()
})

it('blocks publication when live instances are healthy but stored ACKs are missing', async () => {
  controls.blocker = 'ack_evidence_missing'
  try {
    render(<ReleasePage workspace={{ activeReleaseSeq: 2, activeReleaseId: 'two' } as WorkspaceView}
      onSelectRelease={vi.fn()} onReload={vi.fn()} onNavigate={vi.fn()} />)
    expect(await screen.findByText(/已停止下发（ack_evidence_missing）/)).toBeVisible()
    expect(screen.getByText(/当前实例状态 · active/)).toBeVisible()
    expect(screen.getByText('发起正常回滚候选')).toBeDisabled()
  } finally {
    controls.blocker = ''
  }
})

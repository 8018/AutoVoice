import { afterEach, expect, it, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import InvitePage from './InvitePage'

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })

it('shows a new code only once and targets the selected member, invite and device', async () => {
  const user = userEvent.setup()
  const member = { memberId: 'm1', note: '测试', deviceId: 'd1', status: 'active',
    inviteId: 'i1', expiresAtMs: Date.now(), voiceMillis: 1234, modelUnits: 56 }
  const fetch = vi.fn(async (url: string, init: RequestInit) => {
    const body = init.method === 'GET' ? [member] : url.endsWith('/members')
      ? { code: 'sample-code', expiresAtMs: Date.now() } : { ok: true }
    return new Response(JSON.stringify(body))
  })
  vi.stubGlobal('fetch', fetch)
  vi.spyOn(window, 'confirm').mockReturnValue(true)
  render(<InvitePage />)
  await screen.findByText('语音 1.234 秒')
  await user.type(screen.getByLabelText('成员备注'), '新成员')
  await user.click(screen.getByText('生成邀请码'))
  expect(await screen.findByText('sample-code')).toBeVisible()
  await user.click(screen.getByText('已记录，隐藏邀请码'))
  for (const action of ['换机', '取消待用码', '吊销设备']) {
    await waitFor(() => expect(screen.getByText(action)).toBeEnabled())
    await user.click(screen.getByText(action))
  }
  expect(screen.queryByText('sample-code')).toBeNull()
  const writes = fetch.mock.calls.filter(([, init]) => init.method === 'POST')
  expect(writes.map(([url]) => url)).toEqual(['members', 'members/m1/replace', 'invites/i1/cancel',
    'devices/d1/revoke'].map(path => '/api/admin/invite/' + path))
  expect(writes[0][1].body).toEqual(JSON.stringify({ note: '新成员' }))
  writes.forEach(([, init]) => expect(init.headers).toHaveProperty('X-Invite-CSRF', '1'))
})

it('does not echo an upstream error or permit writes after access is denied', async () => {
  vi.stubGlobal('fetch', async () => new Response('sensitive', { status: 403 }))
  render(<InvitePage />)
  await screen.findByRole('alert')
  expect(screen.queryByText('sensitive')).toBeNull()
  expect(screen.getByText('生成邀请码')).toBeDisabled()
})

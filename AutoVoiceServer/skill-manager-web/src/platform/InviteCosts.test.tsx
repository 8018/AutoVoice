import { afterEach, expect, it, vi } from 'vitest'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import InvitePage from './InvitePage'

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })

const today = { settledNanos: 15000000000, heldNanos: 1000000000, attempts: 4, inputTokens: 123, calls: 7 }
const cumulative = { settledNanos: 17000000000, heldNanos: 2000000000, attempts: 8, inputTokens: 125, calls: 10 }
const summary = {
  date: '2026-12-20', cycle: 3, dailyLimitNanos: 20000000000, totalLimitNanos: 100000000000,
  today, cumulative, services: [{ key: 'CHAT_ASR', today, cumulative }],
  members: [{ key: 'm1', today, cumulative }], level: 80, blocked: false,
  alerts: ['今日预算曾达到 80%'],
  invoices: [{ date: '2026-12-19', service: 'CHAT_ASR', nanos: 4200000000, estimatedNanos: 4000000000 }],
}

async function open(level = 80, blocked = false) {
  const user = userEvent.setup()
  const fetch = vi.fn(async (url: string, init: RequestInit) => {
    if (url.endsWith('/reset')) return new Response('private', { status: 409 })
    const body = url.endsWith('/members') ? [{ memberId: 'm1', note: '测试成员' }]
      : init.method === 'GET' ? { ...summary, level, blocked } : { ok: true }
    return new Response(JSON.stringify(body))
  })
  vi.stubGlobal('fetch', fetch)
  render(<InvitePage />)
  await waitFor(() => expect(screen.getByText('费用与预算')).toBeEnabled())
  await user.click(screen.getByText('费用与预算'))
  await screen.findByText('测试成员')
  return { user, fetch }
}

it('separates estimates, holds and invoices and submits exact nanos', async () => {
  const { user, fetch } = await open()
  expect(screen.getByText(/暂停开启新闲聊/)).toBeVisible()
  expect(screen.getByText(/今日预算曾达到 80%/)).toBeVisible()
  expect(screen.getAllByText('¥15.00')).toHaveLength(2)
  expect(screen.getAllByText('¥2.00')).toHaveLength(2)
  await user.click(screen.getByText(/服务用量明细/))
  expect(screen.getByText('123 / 125')).toBeVisible()
  expect(screen.getByText('7 / 10')).toBeVisible()
  expect(screen.getByText('¥4.00')).toBeVisible()
  expect(screen.getByText('¥4.20')).toBeVisible()
  expect(screen.getByText('¥0.20')).toBeVisible()
  vi.spyOn(window, 'confirm').mockReturnValue(true)
  const field = screen.getByLabelText('账单金额（元）')
  await user.selectOptions(screen.getByLabelText('计费服务'), 'CHAT_ASR')
  await user.type(field, '0.0000000001')
  expect(screen.getByText('保存账单')).toBeDisabled()
  await user.clear(field)
  await user.type(field, '6.000000001')
  await user.click(screen.getByText('保存账单'))
  await screen.findByText('账单已保存。')
  expect(fetch).toHaveBeenCalledWith('/api/admin/invite/costs/invoice', expect.objectContaining({
    method: 'POST', headers: expect.objectContaining({ 'X-Invite-CSRF': '1' }),
    body: JSON.stringify({ date: '2026-12-20', service: 'CHAT_ASR', nanos: 6000000001 }),
  }))
})

it('requires both confirmations, binds reset to cycle, hides stale data after conflict', async () => {
  const { user, fetch } = await open(50, true)
  expect(screen.getByText(/已熔断/)).toBeVisible()
  const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(true).mockReturnValueOnce(false).mockReturnValue(true)
  await user.click(screen.getByText('重置累计预算'))
  expect(fetch.mock.calls.filter(([, init]) => init.method === 'POST')).toHaveLength(0)
  await user.click(screen.getByText('重置累计预算'))
  expect(confirm).toHaveBeenCalledTimes(4)
  expect(fetch).toHaveBeenCalledWith('/api/admin/invite/costs/reset', expect.objectContaining({
    method: 'POST', headers: expect.objectContaining({ 'X-Invite-CSRF': '1' }),
    body: JSON.stringify({ expectedCycle: 3, confirmed: true }),
  }))
  expect(await screen.findByRole('alert')).toHaveTextContent('累计周期已变化')
  expect(screen.queryByText('private')).toBeNull()
  expect(screen.queryByText('重置累计预算')).toBeNull()
})

it.each([[50, '预算已使用过半'], [90, '仅开放讯飞语音识别'], [100, '已熔断']] as const)(
  'shows active policy at %i percent', async (level, message) => {
    await open(level, level === 100)
    expect(screen.getByText(new RegExp(message + '.*当前预警档位'))).toBeVisible()
  })

it('refreshes visible costs without changing an invoice in progress', async () => {
  const intervals = vi.spyOn(window, 'setInterval')
  const { user, fetch } = await open()
  const refresh = intervals.mock.calls.find(([, delay]) => delay === 45000)?.[0]
  if (typeof refresh !== 'function') throw new Error('Missing refresh timer')
  const field = screen.getByLabelText('账单金额（元）')
  await user.type(field, '1.23')
  const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
  await act(async () => { refresh() })
  expect(fetch).toHaveBeenCalledTimes(2)
  visibility.mockReturnValue('visible')
  await act(async () => { refresh() })
  expect(fetch).toHaveBeenCalledTimes(3)
  expect(field).toHaveValue('1.23')
})

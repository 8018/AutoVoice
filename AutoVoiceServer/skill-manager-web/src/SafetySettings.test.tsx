import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import SafetySettings from './SafetySettings'

const path = '/api/admin/studio/content-safety'
const initial = { policy: { version: 0, words: [], semanticMode: 'ENFORCE' }, history: [] }
const policy = { version: 0, words: ['星河计划'], semanticMode: 'AUDIT' }
const saved = { policy: { ...policy, version: 1 }, history: [] }

afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals() })

describe('内容审核', () => {
  it('previews an unpublished draft, publishes with version and restores a revision', async () => {
    const user = userEvent.setup()
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(initial))
      .mockResolvedValueOnce(Response.json({blocked:true, source:'DICTIONARY',categories:[]}))
      .mockResolvedValueOnce(Response.json(saved))
      .mockResolvedValueOnce(Response.json({ ...initial,policy:{...initial.policy,version:2} }))
    vi.stubGlobal('fetch',fetch)
    vi.stubGlobal('confirm',()=>true)
    render(<SafetySettings active onDirty={vi.fn()} />)
    await user.type(await screen.findByLabelText('附加敏感词'), '星河计划')
    await user.selectOptions(screen.getByLabelText('语义审核'), 'AUDIT')
    await user.type(screen.getByLabelText('试判文本'), '星河计划')
    await user.click(screen.getByText('试判草稿'))
    expect(await screen.findByText(/拒答 · 附加词表/)).toBeInTheDocument()
    expect(fetch).toHaveBeenLastCalledWith(path+'/preview', expect.objectContaining({
      method:'POST', body:JSON.stringify({ policy, text:'星河计划' })
    }))
    await user.click(screen.getByText('发布策略'))
    expect(await screen.findByText('当前版本 v1')).toBeInTheDocument()
    expect(fetch).toHaveBeenLastCalledWith(path,expect.objectContaining({ method:'PUT',body:JSON.stringify(policy) }))
    await user.click(screen.getByText('回滚到 v0'))
    expect(await screen.findByText('当前版本 v2')).toBeInTheDocument()
    expect(screen.getByLabelText('附加敏感词')).toHaveValue('')
  })

  it('keeps unsaved changes on version conflict', async () => {
    const user = userEvent.setup()
    vi.stubGlobal('fetch',vi.fn().mockResolvedValueOnce(Response.json(initial))
      .mockResolvedValueOnce(new Response(null,{status:409})))
    vi.stubGlobal('confirm',()=>true)
    render(<SafetySettings active onDirty={vi.fn()} />)
    await user.type(await screen.findByLabelText('附加敏感词'), '敏感示例')
    await user.click(screen.getByText('发布策略'))
    expect(await screen.findByRole('alert')).toHaveTextContent('版本已变化')
    expect(screen.getByLabelText('附加敏感词')).toHaveValue('敏感示例')
  })
})

import { useEffect, useState } from 'react'
import {
  createCandidate, getPrompt, previewChatRequest, previewRequest, savePrompt, validateChat,
  type CandidateView, type PromptState, type WorkspaceView,
} from '../platformApi'
import SafetySettings from '../SafetySettings'
import { Blockers, Notice, Pill, errorText, short } from './ui'

interface Props {
  workspace: WorkspaceView
  onReload: () => Promise<void>
  onNavigate: (page: string, hash?: string) => void
  onDirty?: (value: boolean) => void
}

function initialValue(prompt?: PromptState) {
  return prompt?.candidate?.value ?? prompt?.activeValue ?? ''
}
function initialBaseline(prompt?: PromptState) {
  return JSON.stringify(initialValue(prompt))
}

export default function SettingsPage({ workspace, onReload, onNavigate, onDirty }: Props) {
  const [prompts, setPrompts] = useState(workspace.prompts)
  const [businessText, setBusinessText] = useState(initialValue(workspace.prompts?.business))
  const [chatText, setChatText] = useState(initialValue(workspace.prompts?.chat))
  const [businessBaseline, setBusinessBaseline] = useState(initialBaseline(workspace.prompts?.business))
  const [chatBaseline, setChatBaseline] = useState(initialBaseline(workspace.prompts?.chat))
  const [error, setError] = useState('')
  const [info, setInfo] = useState('')
  const [busy, setBusy] = useState(false)
  const [previewInput, setPreviewInput] = useState('我明天去杭州，出门得带伞吗？')
  const [businessPreview, setBusinessPreview] = useState<Awaited<ReturnType<typeof previewRequest>> | null>(null)
  const [businessCandidate, setBusinessCandidate] = useState<CandidateView | null>(null)
  const [chatCandidate, setChatCandidate] = useState<CandidateView | null>(null)
  const [chatValidation, setChatValidation] = useState<{ passed: boolean; blockers: string[]; checks: Record<string, unknown> } | null>(null)
  const [chatPreview, setChatPreview] = useState<Awaited<ReturnType<typeof previewChatRequest>> | null>(null)
  const [policyDirty, setPolicyDirty] = useState(false)

  useEffect(() => { onDirty?.(policyDirty || businessText !== businessBaseline || chatText !== chatBaseline) },
    [policyDirty, businessText, businessBaseline, chatText, chatBaseline, onDirty])
  useEffect(() => () => onDirty?.(false), [onDirty])

  useEffect(() => {
    // Sync only when the local editor has no unsaved edits (for example after an explicit reload/save).
    if (JSON.stringify(initialValue(workspace.prompts?.business ?? prompts?.business)) === businessBaseline) {
      setPrompts(workspace.prompts)
    }
  }, [workspace.prompts])

  const businessModified = businessText !== businessBaseline
  const chatModified = chatText !== chatBaseline

  async function readPrompt(scope: 'business' | 'chat') {
    setError(''); setInfo('')
    try {
      const fresh = await getPrompt(scope)
      setPrompts(prev => ({ ...prev, [scope]: fresh }))
      if (scope === 'business') { setBusinessText(initialValue(fresh)); setBusinessBaseline(initialBaseline(fresh)) }
      else { setChatText(initialValue(fresh)); setChatBaseline(initialBaseline(fresh)) }
      setInfo('已重新读取' + (scope === 'business' ? '业务' : '聊天') + '提示词当前版本。')
    } catch (e) { setError(errorText(e, '提示词读取失败')) }
  }

  async function doSave(scope: 'business' | 'chat') {
    setBusy(true); setError(''); setInfo('')
    try {
      const text = scope === 'business' ? businessText : chatText
      const base = prompts?.[scope]?.latestRevision ?? null
      const saved = await savePrompt(scope, text, base)
      setPrompts(prev => ({ ...prev, [scope]: saved }))
      if (scope === 'business') { setBusinessText(saved.candidate?.value ?? saved.activeValue); setBusinessBaseline(JSON.stringify(saved.candidate?.value ?? saved.activeValue)) }
      else { setChatText(saved.candidate?.value ?? saved.activeValue); setChatBaseline(JSON.stringify(saved.candidate?.value ?? saved.activeValue)) }
      setInfo('已保存' + (scope === 'business' ? '业务' : '聊天') + '提示词候选，尚未生效；必须进入发布链完成评测与主动确认。')
      await onReload()
    } catch (e) {
      setError(errorText(e, '提示词候选保存失败，已保留未保存编辑'))
    } finally { setBusy(false) }
  }

  async function previewBusiness() {
    setError(''); setInfo('')
    try {
      const result = await previewRequest({ input: previewInput, candidateHash: businessCandidate?.candidate.candidateHash })
      setBusinessPreview(result)
    } catch (e) { setError(errorText(e, '业务请求预览失败')) }
  }

  async function createBusinessCandidate() {
    setBusy(true); setError(''); setInfo('')
    try {
      if (businessModified) {
        const saved = await savePrompt('business', businessText, prompts?.business?.latestRevision ?? null)
        setPrompts(prev => ({ ...prev, business: saved }))
        setBusinessText(saved.candidate?.value ?? saved.activeValue)
        setBusinessBaseline(JSON.stringify(saved.candidate?.value ?? saved.activeValue))
      }
      const candidate = await createCandidate(workspace.activeReleaseSeq || 0, { prompts: ['business'] })
      setBusinessCandidate(candidate)
      setInfo('已创建业务提示词候选 ' + candidate.candidate.candidateHash.slice(0, 12) + '…，需全量回归证据后才能确认。')
      await onReload()
    } catch (e) { setError(errorText(e, '创建业务提示词候选失败')) }
    finally { setBusy(false) }
  }

  async function createAndValidateChat() {
    setBusy(true); setError(''); setInfo('')
    try {
      if (chatModified) {
        const saved = await savePrompt('chat', chatText, prompts?.chat?.latestRevision ?? null)
        setPrompts(prev => ({ ...prev, chat: saved }))
        setChatText(saved.candidate?.value ?? saved.activeValue)
        setChatBaseline(JSON.stringify(saved.candidate?.value ?? saved.activeValue))
      }
      const candidate = await createCandidate(workspace.activeReleaseSeq || 0, { prompts: ['chat'] })
      setChatCandidate(candidate)
      const validation = await validateChat(candidate.candidate.candidateHash)
      setChatValidation(validation)
      setInfo(validation.passed
        ? '聊天装配验证通过；仍需进入发布链并满足证据门槛。'
        : '聊天验证未通过：' + validation.blockers.join('；'))
      await onReload()
    } catch (e) { setError(errorText(e, '聊天验证或候选创建失败')) }
    finally { setBusy(false) }
  }

  async function previewChat() {
    setError(''); setInfo('')
    try {
      const result = await previewChatRequest({ input: '你好', candidateHash: chatCandidate?.candidate.candidateHash,
        context: { chatEvent: true } })
      setChatPreview(result)
    } catch (e) { setError(errorText(e, '聊天请求预览失败')) }
  }

  const business = prompts?.business
  const chat = prompts?.chat

  return <div className="p-page">
    <div className="p-toolbar">
      <h2>设置</h2>
      <Pill tone="info">单人管理确认</Pill>
      <button onClick={() => onNavigate('release', '#release')}>前往发布页</button>
    </div>
    <p className="p-note" role="note">
      当前工作区为单人确认：由同一位管理员主动核对并确认发布，系统记录非敏感会话事件；多人角色审核（RBAC）在试点之后。全局提示词只能保存为候选，不能直接生效。
    </p>
    <Notice error={error} info={info} />
    <div className="p-grid2">
      <section className="p-panel" aria-label="业务提示词面板">
        <div className="p-toolbar">
          <h3>业务 LLM 系统提示词</h3>
          <Pill tone="ok">线上 v{business?.activeRevision ?? '—'}</Pill>
          {business?.candidate && <Pill tone="warn">候选待发布</Pill>}
          {businessModified && <Pill tone="info">未保存修改</Pill>}
        </div>
        <p><small>适用于导航、车控与业务工具调用；与选中技能规则、代码约束分别展示。空值恢复对应构建默认词，摘要绑定实际有效内容。</small></p>
        <label>业务基础词
          <textarea aria-label="业务系统提示词" rows={10} value={businessText}
            placeholder="留空 = 使用对应构建的默认业务提示词" onChange={e => { setBusinessText(e.target.value); setBusinessPreview(null); setError('') }} />
        </label>
        <small>当前线上摘要 {short(business?.activeHash)} · 最新修订 v{business?.latestRevision ?? '—'} · 候选 {business?.candidate ? 'v' + business.latestRevision : '无'}</small>
        <div className="p-actions">
          <button className="save" disabled={busy || !businessModified} onClick={() => void doSave('business')}>保存为候选</button>
          <button disabled={busy} onClick={() => void readPrompt('business')}>重新读取</button>
          <button disabled={busy || (!business?.candidate && !businessModified)} onClick={() => void createBusinessCandidate()}>建立业务候选</button>
        </div>
        <div className="p-subhead"><h4>业务请求预览</h4>
          <small>保存不生效；预览明确标注对应草稿候选，不串用聊天证据。</small></div>
        <div className="p-toolbar">
          <input aria-label="业务预览输入" value={previewInput} onChange={e => setPreviewInput(e.target.value)} />
          <button disabled={busy} onClick={() => void previewBusiness()}>预览业务请求</button>
        </div>
        {businessPreview && <div className="p-panel">
          <p><Pill tone="info">路由 {businessPreview.route}</Pill> 范围 {businessPreview.range} · 技能 {businessPreview.skillId || '—'}</p>
          <Blockers blockers={businessPreview.blockers} />
          <label>业务脱敏最终提示词<textarea readOnly rows={5} value={businessPreview.prompt} /></label>
          <p>可见工具：{businessPreview.tools.map(t => String(t.name)).join('、') || '无'}</p>
          <small>请求摘要 {businessPreview.requestHash.slice(0, 16)}…；与网关/隔离评测共用同一装配器。</small>
        </div>}
        {businessCandidate && <div className="p-panel">
          <p>业务候选 <code>{businessCandidate.candidate.candidateHash.slice(0, 16)}…</code></p>
          <Blockers blockers={businessCandidate.readiness.blockers} />
          <button onClick={() => onNavigate('release', '#release')}>在发布页核对业务候选</button>
        </div>}
        {business?.candidate && <details className="p-panel"><summary>候选与版本历史</summary>
          {business.revisions.map(rev => <div key={rev.revision} className="p-line">
            <b>v{rev.revision}</b> {rev.revision === business.activeRevision ? <Pill tone="ok">线上</Pill> : rev.revision === business.latestRevision ? <Pill tone="warn">最新</Pill> : null}
            {' '}· 摘要 {short(rev.contentHash)} · {rev.createdBy || '—'}
            <pre>{rev.value || '（空 = 使用构建默认词）'}</pre>
          </div>)}
        </details>}
      </section>

      <section className="p-panel" aria-label="聊天提示词面板">
        <div className="p-toolbar">
          <h3>S2S 闲聊系统提示词</h3>
          <Pill tone="ok">线上 v{chat?.activeRevision ?? '—'}</Pill>
          {chat?.candidate && <Pill tone="warn">候选待发布</Pill>}
          {chatModified && <Pill tone="info">未保存修改</Pill>}
        </div>
        <p><small>独立修订，保留聊天专用系统工具（如 exit_chat）。通过实际聊天装配验证普通回答、退出工具和跨域隔离；缺少聊天验证时只允许草稿与预览，确认接口会拒绝。</small></p>
        <label>聊天系统提示词
          <textarea aria-label="聊天系统提示词" rows={10} value={chatText}
            placeholder="留空 = 使用对应构建的默认闲聊提示词" onChange={e => { setChatText(e.target.value); setChatValidation(null); setError('') }} />
        </label>
        <small>当前线上摘要 {short(chat?.activeHash)} · 最新修订 v{chat?.latestRevision ?? '—'} · 候选 {chat?.candidate ? 'v' + chat.latestRevision : '无'}</small>
        <div className="p-actions">
          <button className="save" disabled={busy || !chatModified} onClick={() => void doSave('chat')}>保存为候选</button>
          <button disabled={busy} onClick={() => void readPrompt('chat')}>重新读取</button>
          <button disabled={busy || (!chat?.candidate && !chatModified)} onClick={() => void createAndValidateChat()}>生成聊天候选并验证装配</button>
        </div>
        <div className="p-panel">
          <h4>聊天预览与证据隔离</h4>
          <p>聊天域只加载 chat 范围连接与提示词，不读取业务工具定义或业务证据。</p>
          <div className="p-actions">
            <button disabled={busy} onClick={() => void previewChat()}>预览聊天请求</button>
          </div>
          {chatPreview && <div className="p-panel">
            <p><Pill tone="info">路由 {chatPreview.route}</Pill> 范围 {chatPreview.range} · 不加载业务工具</p>
            <Blockers blockers={chatPreview.blockers} />
            <label>聊天脱敏最终提示词<textarea readOnly rows={5} value={chatPreview.prompt} /></label>
            <p>可见工具：{chatPreview.tools.map(t => String(t.name)).join('、') || '无'}</p>
            <small>聊天请求摘要 {chatPreview.requestHash.slice(0, 16)}…；与业务预览、证据隔离。</small>
          </div>}
          <label>聊天脱敏提示词候选<textarea readOnly rows={5} value={chat?.candidate?.value ?? chatText} /></label>
          <p><small>当前线上摘要 {short(chat?.activeHash)}；业务全量回归不能证明聊天生效，聊天证据也不能用于业务范围。</small></p>
          {chatCandidate && <p>聊天候选 <code>{chatCandidate.candidate.candidateHash.slice(0, 16)}…</code>
            {' '}<Blockers blockers={chatCandidate.readiness.blockers} /></p>}
          {chatValidation && <div className={chatValidation.passed ? 'p-info' : 'err'}>
            <p>聊天装配验证：{chatValidation.passed ? '通过' : '未通过'} · {(chatValidation.blockers || []).join('；')}</p>
            <details><summary>验证项</summary><pre>{JSON.stringify(chatValidation.checks, null, 2)}</pre></details>
          </div>}
        </div>
        {chat?.candidate && <details className="p-panel"><summary>聊天提示词版本历史</summary>
          {chat.revisions.map(rev => <div key={rev.revision} className="p-line">
            <b>v{rev.revision}</b> {rev.revision === chat.activeRevision ? <Pill tone="ok">线上</Pill> : rev.revision === chat.latestRevision ? <Pill tone="warn">最新</Pill> : null}
            {' '}· 摘要 {short(rev.contentHash)}<pre>{rev.value || '（空 = 使用构建默认闲聊词）'}</pre>
          </div>)}
        </details>}
      </section>
    </div>

    <section className="p-panel" aria-label="安全设置">
      <SafetySettings active={true} onDirty={setPolicyDirty} />
    </section>
  </div>
}

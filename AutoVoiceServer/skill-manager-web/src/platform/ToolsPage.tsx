import { useEffect, useState, type ReactNode } from 'react'
import {
  connectionImpact, discoverTools, importTools, revokeCredential, rotateCredential, saveConnection, toolRevisions,
  type ConnectionView, type ToolView, type WorkspaceView,
} from '../platformApi'
import { Blockers, DataTable, JsonBlock, Notice, Pill, errorText, short } from './ui'

interface Props {
  workspace: WorkspaceView
  onReload: () => Promise<void>
  legacyConnections?: ReactNode
}

interface ConnectionForm {
  id: string; baseRevision: number; name: string; description: string; scope: string
  mcpUrl: string; authHeader: string; authValue: string; toolsJson: string; enabled: boolean
}
const blankConnection = (): ConnectionForm => ({
  id: '', baseRevision: 0, name: '', description: '', scope: 'llm', mcpUrl: '',
  authHeader: '', authValue: '', toolsJson: '[]', enabled: true,
})
const fromConnection = (connection: ConnectionView): ConnectionForm => ({
  id: connection.id, baseRevision: connection.revision, name: connection.name,
  description: connection.description || '', scope: connection.scope, mcpUrl: connection.mcpUrl,
  authHeader: connection.authHeader || '', authValue: '', toolsJson: connection.toolsJson || '[]',
  enabled: connection.enabled,
})

export default function ToolsPage({ workspace, onReload, legacyConnections }: Props) {
  const [selectedId, setSelectedId] = useState<string>('')
  const [form, setForm] = useState<ConnectionForm>(blankConnection())
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState('')
  const [info, setInfo] = useState('')
  const [impact, setImpact] = useState<Record<string, unknown>[] | null>(null)
  const [impactFor, setImpactFor] = useState('')
  const [revisions, setRevisions] = useState<{ tool: string; rows: Record<string, unknown>[] } | null>(null)
  const [discovered, setDiscovered] = useState<Record<string, any> | null>(null)
  const [busy, setBusy] = useState(false)
  const connections = workspace.connections || []
  const tools = workspace.tools || []
  const selected = connections.find(c => c.id === selectedId)

  useEffect(() => {
    if (selected) setForm(fromConnection(selected))
  }, [selectedId])

  function choose(connection?: ConnectionView) {
    setError(''); setInfo(''); setImpact(null); setRevisions(null); setDiscovered(null)
    if (!connection) { setSelectedId(''); setCreating(true); setForm(blankConnection()); return }
    setSelectedId(connection.id); setCreating(false); setForm(fromConnection(connection))
  }
  const update = (patch: Partial<ConnectionForm>) => { setForm(prev => ({ ...prev, ...patch })); setError(''); setInfo('') }

  const rotating = !creating && !!selected?.revoked
  async function save() {
    setBusy(true); setError(''); setInfo('')
    try {
      const input = {
        id: form.id.trim(), baseRevision: creating ? null : form.baseRevision, name: form.name,
        description: form.description, scope: form.scope, mcpUrl: form.mcpUrl,
        authHeader: form.authHeader, authValue: form.authValue || undefined,
        toolsJson: form.toolsJson, enabled: form.enabled, capabilities: selected?.capabilities,
      }
      const saved = rotating ? await rotateCredential(input.id, input) : await saveConnection(input)
      setSelectedId(saved.id); setCreating(false); setForm(fromConnection(saved))
      setInfo(rotating ? '替换凭据已保存为新修订。请到发布页创建恢复候选并重新评测。' : '已保存连接修订 rev ' + saved.revision + '，仅生成草稿/候选，确认发布前线上不变。')
      await onReload()
    } catch (e) { setError(errorText(e, '保存连接失败')) }
    finally { setBusy(false) }
  }

  async function discoverAndImport() {
    if (!form.id) return
    setBusy(true); setError(''); setInfo(''); setDiscovered(null)
    try {
      const toolsFound = await discoverTools(form.id, {
        mcpUrl: form.mcpUrl, authHeader: form.authHeader,
        ...(form.authValue ? { authValue: form.authValue } : {}),
      })
      const result = await importTools(form.id, toolsFound)
      setDiscovered(result)
      setInfo('发现 ' + toolsFound.length + ' 个工具，新增修订 ' + result.added + ' 个；受影响技能：' + ((result.affectedSkills as string[])?.join('、') || '无'))
      await onReload()
    } catch (e) {
      setError(errorText(e, '发现或导入工具失败：请确认连接已生效或填写正确地址与凭据。'))
    } finally { setBusy(false) }
  }

  async function checkImpact(id: string) {
    setError(''); setInfo('')
    try {
      setImpact(await connectionImpact(id)); setImpactFor(id)
    } catch (e) { setError(errorText(e, '缺少连接变更影响')) }
  }

  async function showRevisions(tool: ToolView) {
    setError('')
    try {
      const rows = await toolRevisions(tool.connectionId, tool.name)
      setRevisions({ tool: tool.connectionId + '/' + tool.name, rows })
    } catch (e) { setError(errorText(e, '工具修订读取失败')) }
  }

  async function revoke(id: string) {
    setBusy(true); setError(''); setInfo('')
    try {
      await revokeCredential(id)
      setInfo('已记录撤销。请核对网关撤销回执，旧凭据不能通过回滚恢复。')
      await onReload()
      setSelectedId('')
    } catch (e) { setError(errorText(e, '撤销凭据失败')) }
    finally { setBusy(false) }
  }

  return <div className="p-page">
    <div className="p-toolbar">
      <h2>工具与服务连接</h2>
      <button onClick={() => choose()}>＋ 新建连接</button>
      {info && <span className="p-info" role="status">{info}</span>}
    </div>
    <Notice error={error} info={info} />
    <div className="p-split">
      <section aria-label="服务连接" className="p-list">
        <h3>连接 · {connections.length}</h3>
        {!connections.length && <p className="p-empty">暂无服务连接。可新建连接并同步工具目录。</p>}
        {connections.map(c => <button key={c.id} className="p-skill-card" aria-pressed={c.id === selectedId}
          onClick={() => choose(c)}>
          <span className="p-card-title">{c.name || c.id} <Pill tone={c.revoked ? 'bad' : c.enabled ? 'ok' : 'neutral'}>
            {c.revoked ? '已撤销' : c.enabled ? '已启用' : '已停用'}</Pill></span>
          <span className="p-card-meta"><code>{c.id}</code> · {c.scope === 'chat' ? '闲聊域' : '业务域'} · rev {c.revision}</span>
          <span className="p-card-meta">引用技能：{(c.referencedBy || []).map(id => workspace.skills.find(s => s.id === id)?.name ? `${workspace.skills.find(s => s.id === id)!.name}（${id}）` : id).join('、') || '暂无'} · 受变更影响：{(c.affectedSkills || []).map(id => workspace.skills.find(s => s.id === id)?.name || id).join('、') || '无'}</span>
          <span className="p-card-meta">凭据：{c.revoked ? '已撤销' : c.authValue ? `已配置（${short(c.credentialVersion)}）` : c.mcpUrl.endsWith('?****') ? '地址含凭据' : '无认证头'}</span>
        </button>)}
        {selected && <div className="p-actions">
          <button onClick={() => void checkImpact(selected.id)}>查看变更影响</button>
          <button onClick={() => void discoverAndImport()} disabled={busy}>发现并导入工具</button>
          {!selected.revoked && <button className="danger" onClick={() => void revoke(selected.id)} disabled={busy}>撤销凭据</button>}
        </div>}
        {impact && <section className="p-panel" aria-label="连接变更影响">
          <h3>连接 {impactFor} 变更影响</h3>
          {!impact.length && <p className="p-empty">当前没有技能引用此连接。</p>}
          {impact.map((row, i) => <div key={i} className="p-line">
            <b>{String(row.skillId)}</b> · 范围 {String(row.range || '未选择')} · 工具 {(row.tools as string[])?.join('、')}
            {(row.active as boolean) && <Pill tone="info">当前生效</Pill>} · {String(row.action || '')}
          </div>)}
        </section>}
        {legacyConnections && <section className="p-panel" aria-label="原服务连接列表">
          <h3>原服务连接列表</h3>
          {legacyConnections}
        </section>}
      </section>
      <section aria-label="连接编辑" className="p-workspace">
        {(selected || creating) ? <fieldset disabled={busy} className="p-fieldset">
          <h3>{creating ? '新建连接' : '编辑连接 · ' + form.id}</h3>
          <p className="p-note">保存只生成新的连接草稿修订，不修改线上配置、不通知网关；需进入发布链并等待实例回执。</p>
          {creating && <label>连接 ID<input value={form.id} onChange={e => update({ id: e.target.value })} /></label>}
          <div className="p-grid2">
            <label>连接名称<input value={form.name} onChange={e => update({ name: e.target.value })} /></label>
            <label>模型域
              <select value={form.scope} onChange={e => update({ scope: e.target.value })} disabled={!creating}>
                <option value="llm">业务 LLM</option><option value="chat">S2S 闲聊</option>
              </select>
            </label>
          </div>
          <label>描述<input value={form.description} onChange={e => update({ description: e.target.value })} /></label>
          <label>MCP 地址<input value={form.mcpUrl} placeholder="https://..." onChange={e => update({ mcpUrl: e.target.value })} /></label>
          <div className="p-grid2">
            <label>认证头<input value={form.authHeader} onChange={e => update({ authHeader: e.target.value })} /></label>
            <label>{rotating ? '替换凭据值（必填）' : '凭据值（留空保持旧值）'}<input type="password" value={form.authValue} onChange={e => update({ authValue: e.target.value })} /></label>
          </div>
          <p className="p-note">地址中请勿填写密钥。若服务使用查询参数，在认证头填 <code>query:key</code>（按需替换 key），
            在凭据值填 <code>env:变量名</code> 或 <code>file:/路径</code>。旧地址中的 <code>?****</code> 须在保存前移除并改用独立引用。</p>
          <label>勾选工具清单 JSON<textarea rows={3} value={form.toolsJson} onChange={e => update({ toolsJson: e.target.value })} /></label>
          <label className="p-check"><input type="checkbox" checked={form.enabled} onChange={e => update({ enabled: e.target.checked })} />启用连接</label>
          <div className="p-actions">
            <button className="save" disabled={busy || !form.id.trim() || (rotating && (!form.authValue.trim() || !form.authHeader.trim() || !form.enabled))}
              onClick={() => void save()}>{rotating ? '保存替换凭据草稿' : '保存连接草稿'}</button>
            {!creating && <button disabled={busy} onClick={() => { setForm(fromConnection(selected!)) }}>放弃修改</button>}
          </div>
          {!creating && selected && <DetailsConnection connection={selected} />}
        </fieldset> : <p className="p-empty">选择连接查看修订、工具与引用影响，或新建连接。</p>}
      </section>
    </div>
    <section className="p-panel" aria-label="工具目录">
      <div className="p-toolbar"><h2>工具目录 · {tools.length}</h2></div>
      {!tools.length && <p className="p-empty">暂无已导入工具。同步连接工具目录后在此核对修订、来源和引用技能。</p>}
      {tools.length > 0 && <DataTable headers={['工具', '来源连接', '修订', '只读', '被引用技能', '操作']}>
        {tools.map(tool => <tr key={tool.connectionId + '/' + tool.name}>
          <td><b>{tool.name}</b><small>{tool.description}</small></td>
          <td><code>{tool.connectionId}</code></td>
          <td>rev {tool.revision} <small>{short(tool.contentHash)}</small></td>
          <td>{tool.readOnly ? '只读' : '非只读'}</td>
          <td>{tool.referencedBy?.join('、') || '暂无'}</td>
          <td><button onClick={() => void showRevisions(tool)}>查看修订</button></td>
        </tr>)}
      </DataTable>}
      {revisions && <section className="p-panel" aria-label="工具修订历史">
        <h3>工具修订 · {revisions.tool}</h3>
        {revisions.rows.map((row, i) => <div key={i} className="p-line">
          <b>rev {String(row.revision)}</b> · {String(row.description)} · {row.readOnly ? '只读' : '非只读'}
          {' '}· 内容 {short(String(row.contentHash || ''))}
        </div>)}
        <JsonBlock label="工具 schema 与执行特性" value={revisions.rows} />
      </section>}
      {discovered && <JsonBlock label="最近一次导入结果" value={discovered} />}
    </section>
  </div>
}

function DetailsConnection({ connection }: { connection: ConnectionView }) {
  return <div className="p-panel">
    <h3>当前修订 rev {connection.revision}</h3>
    <p><span>状态：{connection.revoked ? '已撤销' : connection.enabled ? '已启用' : '已停用'} · 模型域 {connection.scope}</span></p>
    <p><code>{connection.mcpUrl}</code></p>
    <small>凭据管理：{connection.authValue || (connection.mcpUrl.endsWith('?****') ? '地址含凭据' : '无')}（凭据版本 {short(connection.credentialVersion)}）。</small>
    <Blockers blockers={connection.revoked ? ['连接凭据已撤销，请核对网关回执。回滚不能恢复权限。'] : []} />
  </div>
}

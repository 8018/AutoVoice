import { useEffect, useMemo, useRef, useState, type MutableRefObject } from 'react';
import * as api from './api';
import type { Skill, SkillDraft, ToolInfo } from './types';
import './editor.css';

interface FormState extends SkillDraft {
  tools: ToolInfo[];
  checked: Record<string, boolean>;
  readOnly: Record<string, boolean>;
}

const emptyForm = (): FormState => ({
  id: '', name: '', description: '', scope: 'llm', mcpUrl: '', authHeader: '', authValue: '', toolsJson: '[]',
  enabled: true, tools: [], checked: {}, readOnly: {},
});

function initialForm(s?: Skill): FormState {
  if (!s) return emptyForm();
  const checked: Record<string, boolean> = {};
  const readOnly: Record<string, boolean> = {};
  const savedTools: ToolInfo[] = [];
  try {
    const arr = JSON.parse(s.toolsJson) as { name: string; enabled?: boolean; readOnly?: boolean }[];
    // 保留已禁用的勾选状态（enabled:false 的条目显示为未勾选，而非重置为全选）
    arr.forEach((t) => {
      if (!t?.name) return;
      checked[t.name] = t.enabled !== false;
      if (t.readOnly === true) readOnly[t.name] = true;
      savedTools.push({ name: t.name, description: '' });
    });
  } catch { /* 忽略非法清单 */ }
  return {
    id: s.id, name: s.name, description: s.description, mcpUrl: s.mcpUrl,
    scope: s.scope || 'llm', capabilities: s.capabilities,
    authHeader: s.authHeader, authValue: '', toolsJson: s.toolsJson,
    enabled: s.enabled, tools: savedTools, checked, readOnly,
  };
}

function buildToolsJson(form: Pick<FormState, 'toolsJson' | 'checked' | 'readOnly'>): string {
  // 保留已有工具条目上的 D04 执行特性（readOnly/parallelSafe/cacheSuccess/approvedOperation）
  const existingByName: Record<string, Record<string, unknown>> = {};
  try {
    const parsed = JSON.parse(form.toolsJson);
    if (Array.isArray(parsed)) {
      for (const item of parsed) {
        if (item && typeof item.name === 'string') {
          existingByName[item.name] = item as Record<string, unknown>;
        }
      }
    }
  } catch { /* 忽略非法清单 */ }
  // 全量输出勾选状态（含未勾选）：后端 parseToolsJson 对未列出工具默认 true，
  // 必须显式写 enabled:false 禁用才生效
  const enabledTools = Object.entries(form.checked).map(([name, v]) => {
    const existing = existingByName[name];
    const next: Record<string, unknown> = { ...existing, name, enabled: !!v };
    if (form.readOnly[name]) {
      next.readOnly = true;
      if (typeof next.parallelSafe !== 'boolean') {
        next.parallelSafe = true;
      }
    } else if (existing?.readOnly === true) {
      next.readOnly = false;
      next.parallelSafe = false;
      next.cacheSuccess = false;
    }
    return next;
  });
  return JSON.stringify(enabledTools);
}

const icons = {
  voice: 'M3 10v4m4-9v14m5-17v20m5-15v10m4-8v6',
  check: 'M4 12l5 5L20 6',
  skill: 'M12 2 2 7l10 5 10-5zM2 12l10 5 10-5M2 17l10 5 10-5',
  info: 'M5 2h9l5 5v15H5zM14 2v6h5M9 12h6m-6 4h6',
  tools: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  mcp: 'M8 3v5m8-5v5M5 8h14v3a7 7 0 0 1-14 0zM12 18v4',
  expand: 'M4 9V4h5m6 0h5v5m0 6v5h-5M9 20H4v-5',
  collapse: 'M9 4v5H4m11-5v5h5M4 15h5v5m11-5h-5v5',
  refresh: 'M20 10A8 8 0 0 0 6 6L3 9m0-6v6h6m-5 5a8 8 0 0 0 14 4l3-3m0 6v-6h-6',
};

function Icon({ name }: { name: keyof typeof icons }) {
  return <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor"
              strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <path d={icons[name]} />
  </svg>;
}

const tabs = { info: '基本信息', tools: '工具', mcp: 'MCP 连接' };
type Tab = keyof typeof tabs;

interface EditorProps {
  skill?: Skill;
  dirtyRef: MutableRefObject<boolean>;
  onClose: (message?: string) => void;
}

export default function SkillEditor({ skill, dirtyRef, onClose }: EditorProps) {
  const [initial] = useState(() => initialForm(skill));
  const [form, setForm] = useState(initial);
  const [tab, setTab] = useState<Tab>('info');
  const [focused, setFocused] = useState(false);
  const [confirmLeave, setConfirmLeave] = useState(false);
  const [saving, setSaving] = useState(false);
  const [discovering, setDiscovering] = useState(false);
  const [err, setErr] = useState('');
  const description = useRef<HTMLTextAreaElement>(null);
  const enabledCount = form.tools.filter(t => form.checked[t.name]).length;
  const { toolsJson, checked, readOnly } = form;
  const draftTools = useMemo(() => {
    const next = buildToolsJson({ toolsJson, checked, readOnly });
    // 只改描述或连接时，保持原始工具配置不变。
    return next === buildToolsJson(initial) ? initial.toolsJson : next;
  }, [toolsJson, checked, readOnly, initial]);
  const draft: SkillDraft = {
    id: form.id, name: form.name, description: form.description, scope: form.scope,
    mcpUrl: form.mcpUrl, authHeader: form.authHeader, authValue: form.authValue,
    enabled: form.enabled, toolsJson: draftTools, capabilities: form.capabilities,
  };
  const dirty = (Object.keys(draft) as (keyof SkillDraft)[]).some(key => draft[key] !== initial[key]);

  useEffect(() => {
    if (!dirty) return;
    dirtyRef.current = true;
    function beforeUnload(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = true;
    }
    window.addEventListener('beforeunload', beforeUnload);
    return () => {
      dirtyRef.current = false;
      window.removeEventListener('beforeunload', beforeUnload);
    };
  }, [dirty, dirtyRef]);

  function cancel() {
    if (dirty) setConfirmLeave(true);
    else onClose();
  }

  async function discover() {
    if (!skill) return;
    setErr('');
    setDiscovering(true);
    try {
      const tools = await api.discoverTools(skill.id, form);
      setForm(current => ({
        ...current, tools,
        checked: Object.fromEntries(tools.map(t => [t.name, current.checked[t.name] ?? true])),
      }));
    } catch {
      setErr('发现工具失败，请检查 MCP 地址和认证信息。');
    } finally {
      setDiscovering(false);
    }
  }

  async function save() {
    setErr('');
    if (!form.id.trim() || !form.name.trim()) {
      setFocused(false);
      setTab('info');
      setErr(!form.id.trim() ? '请填写 连接 ID' : '请填写 连接名称');
      return;
    }
    setSaving(true);
    try {
      if (skill) await api.updateSkill(skill.id, draft);
      else await api.createSkill(draft);
      onClose(skill ? '已保存' : '已创建');
    } catch (e) {
      const message = e instanceof Error ? e.message : String(e);
      setErr(message === 'http 409' ? '连接 ID 已存在' : message);
      setSaving(false);
    }
  }

  return (
    <main className="editor">
      <header>
        <div className="editor-line">
          <div className="editor-group">
            <span className="brand-icon"><Icon name="voice" /></span><strong>AutoVoice</strong>
            <span>/</span><button className="plain" onClick={cancel} disabled={saving}>服务连接</button>
            <span>/ {skill ? '编辑' : '新建'}</span>
          </div>
          <div className="editor-group">
            {dirty && <span className="dirty">有未保存的修改</span>}
            <button onClick={cancel} disabled={saving}>取消</button>
            <button className="save" onClick={save} disabled={!dirty || saving || discovering}>
              <Icon name="check" />{saving ? '保存中…' : skill ? '保存更改' : '创建'}
            </button>
          </div>
        </div>
        {confirmLeave && <div className="editor-line leave" role="alert">
          有未保存的修改，确定离开？
          <div className="editor-group">
            <button onClick={() => setConfirmLeave(false)}>继续编辑</button>
            <button onClick={() => onClose()}>放弃修改</button>
          </div>
        </div>}
        {err && <div className="err" role="alert">{err}</div>}
      </header>
      <fieldset className="editor-body" disabled={saving}>
        {!focused && <>
          <div className="editor-line">
            <div className="editor-group">
              <span className="skill-icon"><Icon name="skill" /></span>
              <h1>{form.name || (skill ? skill.id : '新建连接')}</h1>
              <code>{form.id}</code>
            </div>
            <label className="editor-group">
              {form.enabled ? '已启用' : '已停用'}
              <input type="checkbox" role="switch" aria-label="启用连接" checked={form.enabled}
                     onChange={e => setForm({ ...form, enabled: e.target.checked })} />
            </label>
          </div>
          <nav aria-label="连接配置">
            {(Object.keys(tabs) as Tab[]).map(key => (
              <button key={key} aria-pressed={tab === key} onClick={() => setTab(key)}>
                <Icon name={key} />{tabs[key]}
                {key === 'tools' && <span>{enabledCount}/{form.tools.length}</span>}
              </button>
            ))}
          </nav>
        </>}
        <section className="editor-sheet" hidden={tab !== 'info'}>
          {!focused && <div className="editor-fields">
            {!skill && <label>连接 ID<input value={form.id} placeholder="例如 maps"
              onChange={e => setForm({ ...form, id: e.target.value })} /></label>}
            <label>连接名称<input value={form.name} onChange={e => setForm({ ...form, name: e.target.value })} /></label>
            <label>模型域<select value={form.scope}
              onChange={e => setForm({ ...form, scope: e.target.value as Skill['scope'],
                capabilities: e.target.value === 'chat' && form.capabilities?.length ? [] : form.capabilities })}>
              <option value="llm">业务 LLM</option>
              <option value="chat">S2S 闲聊</option>
            </select></label>
            {form.scope === 'llm' && <label>工具模式<select
              value={(form.capabilities?.includes('navigation') ?? (form.id === 'amap-maps')) ? 'navigation' : 'direct'}
              onChange={e => setForm({ ...form, capabilities: e.target.value === 'navigation' ? ['navigation'] : [] })}>
              <option value="direct">普通工具</option>
              <option value="navigation">导航解析（隐藏地图原始工具）</option>
            </select></label>}
          </div>}
          <div className="editor-line">
            <div><label htmlFor="description">连接描述</label> <small>供模型判断何时调用</small></div>
            <button className="plain" onClick={() => {
              setFocused(!focused);
              description.current?.focus();
            }}>
              <Icon name={focused ? 'collapse' : 'expand'} />{focused ? '退出专注' : '专注编辑'}
            </button>
          </div>
          <textarea id="description" ref={description} className={focused ? 'focused' : ''}
            value={form.description} onChange={e => setForm({ ...form, description: e.target.value })}
            onKeyDown={e => { if (e.key === 'Escape') setFocused(false); }} />
          <div className="editor-line editor-foot">
            <small>{focused ? '按 Esc 退出专注' : '切换配置时保留草稿'}</small>
            <small>{Array.from(form.description).length} 字符</small>
          </div>
        </section>
        {tab === 'tools' && <section className="editor-sheet">
          <div className="editor-line">
            <strong>可用工具</strong>
            <button onClick={discover} disabled={!skill || !form.mcpUrl || discovering}>
              <Icon name="refresh" />{discovering ? '发现中…' : '发现工具'}
            </button>
          </div>
          <p role="status">{!skill ? '创建连接 后可发现工具。' : !form.mcpUrl ? '请先在 MCP 连接中填写地址。'
            : `已启用 ${enabledCount} 项，共 ${form.tools.length} 项`}</p>
          {form.tools.map(t => (
            <div className="tool-row" key={t.name}>
              <label>
                <input type="checkbox" checked={!!form.checked[t.name]}
                  onChange={e => setForm({ ...form, checked: { ...form.checked, [t.name]: e.target.checked } })} />
                <span>{t.name}<small>{t.description}</small></span>
              </label>
              <label>
                <input type="checkbox" aria-label={t.name + ' 只读'} checked={!!form.readOnly[t.name]}
                  onChange={e => setForm({ ...form, readOnly: { ...form.readOnly, [t.name]: e.target.checked } })} />
                只读
              </label>
            </div>
          ))}
        </section>}
        {tab === 'mcp' && <section className="editor-sheet">
          <label>MCP 地址<input value={form.mcpUrl} placeholder="https://mcp.example.com/mcp" disabled={discovering}
            onChange={e => setForm({ ...form, mcpUrl: e.target.value })} /></label>
          <div className="editor-fields">
            <label>认证头名<input value={form.authHeader} placeholder="x-api-key（可留空）" disabled={discovering}
              onChange={e => setForm({ ...form, authHeader: e.target.value })} /></label>
            <label>认证头值<input type="password" value={form.authValue} disabled={discovering}
              placeholder={skill ? '留空保持不变' : '可留空'} autoComplete="new-password"
              onChange={e => setForm({ ...form, authValue: e.target.value })} /></label>
          </div>
        </section>}
      </fieldset>
    </main>
  );
}

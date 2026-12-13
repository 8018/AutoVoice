import { useEffect, useState } from 'react';
import * as api from './api';
import type { Skill, SkillDraft, ToolInfo } from './types';

interface FormState extends SkillDraft {
  tools: ToolInfo[];
  checked: Record<string, boolean>;
  readOnly: Record<string, boolean>;
}

const emptyForm = (): FormState => ({
  id: '', name: '', description: '', scope: 'llm', mcpUrl: '', authHeader: '', authValue: '', toolsJson: '[]',
  enabled: true, tools: [], checked: {}, readOnly: {},
});

export default function App() {
  const [authed, setAuthed] = useState<boolean>(() => localStorage.getItem('skill-authed') === '1');
  const [password, setPassword] = useState('');
  const [skills, setSkills] = useState<Skill[] | null>(null);
  const [page, setPage] = useState(window.location.hash);
  useEffect(() => {
    function navigate() {
      setPage(window.location.hash);
      setMsg('');
      setErr('');
    }
    window.addEventListener('hashchange', navigate);
    return () => window.removeEventListener('hashchange', navigate);
  }, []);

  useEffect(() => {
    document.documentElement.scrollTop = 0;
  }, [page]);
  const [msg, setMsg] = useState('');
  const [err, setErr] = useState('');
  const [prompt, setPrompt] = useState('');
  const [chatPrompt, setChatPrompt] = useState('');

  async function load() {
    try {
      setSkills(await api.listSkills());
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  async function loadPrompt() {
    try {
      setPrompt(await api.getSystemPrompt());
      setChatPrompt(await api.getChatSystemPrompt());
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  useEffect(() => {
    if (authed) { load(); loadPrompt(); }
  }, [authed]);

  async function doLogin() {
    try {
      await api.login(password);
      localStorage.setItem('skill-authed', '1');
      setAuthed(true);
      setErr('');
    } catch {
      setErr('口令错误');
    }
  }

  async function doToggle(s: Skill) {
    try {
      await api.setEnabled(s.id, !s.enabled);
      load();
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  async function doDelete(s: Skill) {
    if (!confirm(`删除 skill ${s.id}？`)) return;
    try {
      await api.deleteSkill(s.id);
      load();
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  async function doSavePrompt() {
    setMsg(''); setErr('');
    try {
      await api.setSystemPrompt(prompt);
      setMsg('系统提示词已保存（网关将热更新）');
      await loadPrompt();
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  async function doResetPrompt() {
    setPrompt('');
    setMsg(''); setErr('');
    try {
      await api.setSystemPrompt('');
      setMsg('已恢复默认系统提示词');
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false);
        localStorage.removeItem('skill-authed');
      } else {
        setErr(String(e.message || e));
      }
    }
  }

  async function doSaveChatPrompt() {
    setMsg(''); setErr('');
    try {
      await api.setChatSystemPrompt(chatPrompt);
      setMsg('闲聊提示词已保存（网关将热更新）');
      await loadPrompt();
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false); localStorage.removeItem('skill-authed');
      } else setErr(String(e.message || e));
    }
  }

  async function doResetChatPrompt() {
    setChatPrompt(''); setMsg(''); setErr('');
    try {
      await api.setChatSystemPrompt('');
      setMsg('已恢复默认闲聊提示词');
    } catch (e: any) {
      if (e.message === 'unauthorized') {
        setAuthed(false); localStorage.removeItem('skill-authed');
      } else setErr(String(e.message || e));
    }
  }

  const editing = page.startsWith('#edit/');
  const selected = skills?.find(s => page === '#edit/' + encodeURIComponent(s.id));

  function saved(message: string) {
    window.history.replaceState(null, '', window.location.pathname + window.location.search);
    setPage('');
    setMsg(message);
    load();
  }

  if (!authed) {
    return (
      <div className="login">
        <h1>Skill 管理平台</h1>
        <input type="password" placeholder="管理口令" value={password}
               onChange={(e) => setPassword(e.target.value)} />
        <button onClick={doLogin}>登录</button>
        {err && <p className="err">{err}</p>}
      </div>
    );
  }

  return (
    <div className="app">
      <div className="topbar">
        <h1>Skill 管理平台</h1>
        <button onClick={() => { setAuthed(false); localStorage.removeItem('skill-authed'); }}>退出</button>
      </div>
      {msg && <p className="msg" role="status">{msg}</p>}
      {err && <p className="err" role="alert">{err}</p>}
      {editing && !selected ? (
        <div className="form-pane">
          <a href="#">← 返回列表</a>
          <p>{skills ? '未找到该 Skill' : err ? '加载失败' : '加载中…'}</p>
        </div>
      ) : editing || page === '#new' ? (
        <SkillEditor key={page} skill={selected} onSaved={saved} />
      ) : (
        <>
          <details className="prompt-pane">
            <summary>业务 LLM 系统提示词（导航、车控与工具调用）</summary>
            <textarea value={prompt} rows={3}
                      onChange={(e) => setPrompt(e.target.value)}
                      placeholder="留空 = 使用内置默认提示词" />
            <div className="prompt-actions">
              <button onClick={doSavePrompt}>保存</button>
              <button onClick={doResetPrompt}>恢复默认</button>
            </div>
          </details>
          <details className="prompt-pane">
            <summary>S2S 闲聊系统提示词（仅“陪我聊会天”后生效）</summary>
            <textarea value={chatPrompt} rows={3}
                      onChange={(e) => setChatPrompt(e.target.value)}
                      placeholder="留空 = 使用内置闲聊提示词" />
            <div className="prompt-actions">
              <button onClick={doSaveChatPrompt}>保存</button>
              <button onClick={doResetChatPrompt}>恢复默认</button>
            </div>
          </details>
          <div className="list-pane">
            {skills?.map((s) => (
              <div key={s.id} className="row">
                <a className="skill-link" href={'#edit/' + encodeURIComponent(s.id)}>
                  <span className="name">{s.name}</span>
                  <span className="desc">{s.description || s.id}</span>
                </a>
                <span className="badge on">{s.scope === 'chat' ? '闲聊' : 'LLM'}</span>
                <span className={`badge ${s.enabled ? 'on' : 'off'}`}>{s.enabled ? '启用' : '禁用'}</span>
                <button onClick={() => doToggle(s)}>{s.enabled ? '禁用' : '启用'}</button>
                <button onClick={() => doDelete(s)}>删除</button>
              </div>
            ))}
            <button className="new" onClick={() => { window.location.hash = 'new'; }}>+ 新建 skill</button>
          </div>
        </>
      )}
    </div>
  );
}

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
    scope: s.scope || 'llm',
    authHeader: s.authHeader, authValue: '', toolsJson: s.toolsJson,
    enabled: s.enabled, tools: savedTools, checked, readOnly,
  };
}

function SkillEditor({ skill, onSaved }: { skill?: Skill; onSaved: (message: string) => void }) {
  const editingId = skill?.id;
  const [form, setForm] = useState(() => initialForm(skill));
  const [err, setErr] = useState('');

  async function doDiscover() {
    if (!editingId) return;
    setErr('');
    try {
      const tools = await api.discoverTools(editingId, form);
      const checked: Record<string, boolean> = {};
      tools.forEach((t) => (checked[t.name] = true));
      setForm(current => ({ ...current, tools, checked }));
    } catch {
      setErr('发现工具失败（MCP server 不可达？）');
    }
  }

  function buildDraft(): SkillDraft {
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
    return {
      id: form.id, name: form.name, description: form.description,
      scope: form.scope,
      mcpUrl: form.mcpUrl, authHeader: form.authHeader, authValue: form.authValue,
      toolsJson: JSON.stringify(enabledTools), enabled: form.enabled,
    };
  }

  async function doSave() {
    setErr('');
    try {
      if (editingId) {
        await api.updateSkill(editingId, buildDraft());
      } else {
        await api.createSkill(buildDraft());
      }
      onSaved(editingId ? '已保存' : '已创建');
    } catch (e: any) {
      setErr(e.message === 'http 409' ? 'skill id 已存在' : String(e.message || e));
    }
  }

  return (
    <div className="form-pane">
      <a href="#">← 返回列表</a>
      <h2>{editingId ? `编辑 ${editingId}` : '新建 skill'}</h2>
      <label>id<input value={form.id} disabled={!!editingId}
             onChange={(e) => setForm({ ...form, id: e.target.value })} /></label>
      <label>名称<input value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} /></label>
      <label>描述（面向 LLM）<textarea rows={8} value={form.description}
             onChange={(e) => setForm({ ...form, description: e.target.value })} /></label>
      <label>模型域<select value={form.scope}
             onChange={(e) => setForm({ ...form, scope: e.target.value as 'llm' | 'chat' })}>
        <option value="llm">业务 LLM（导航/车控）</option>
        <option value="chat">S2S 闲聊</option>
      </select></label>
      <label>MCP 地址<input value={form.mcpUrl} placeholder="https://mcp.example.com/mcp"
             onChange={(e) => setForm({ ...form, mcpUrl: e.target.value })} /></label>
      <label>认证头名<input value={form.authHeader} placeholder="x-api-key（可留空）"
             onChange={(e) => setForm({ ...form, authHeader: e.target.value })} /></label>
      <label>认证头值<input type="password" value={form.authValue}
             placeholder={editingId ? '留空保持不变' : ''}
             onChange={(e) => setForm({ ...form, authValue: e.target.value })} /></label>
      <label>启用<input type="checkbox" checked={form.enabled}
             onChange={(e) => setForm({ ...form, enabled: e.target.checked })} /></label>
      <button onClick={doDiscover} disabled={!editingId || !form.mcpUrl}>发现工具</button>
      {form.tools.length > 0 && (
        <div className="tools">
          {form.tools.map((t) => (
            <div key={t.name} className="tool-row">
              <label className="tool-main">
                <input type="checkbox" checked={!!form.checked[t.name]}
                       onChange={(e) => setForm({ ...form, checked: { ...form.checked, [t.name]: e.target.checked } })} />
                {t.name} <span className="tool-desc">{t.description}</span>
              </label>
              <label className="tool-readonly" title="声明为只读工具以通过网关 D04 准入（readOnly + parallelSafe）">
                <input type="checkbox" aria-label={`${t.name} 只读`} checked={!!form.readOnly[t.name]}
                       onChange={(e) => setForm({ ...form, readOnly: { ...form.readOnly, [t.name]: e.target.checked } })} />
                只读
              </label>
            </div>
          ))}
        </div>
      )}
      <div className="actions">
        <button className="save" onClick={doSave}>{editingId ? '保存' : '创建'}</button>
        <a href="#">取消</a>
        {err && <span className="err">{err}</span>}
      </div>
    </div>
  );
}

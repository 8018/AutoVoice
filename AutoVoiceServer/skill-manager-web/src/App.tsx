import { useEffect, useRef, useState } from 'react';
import * as api from './api';
import type { Skill } from './types';
import SkillEditor from './SkillEditor';
import Studio from './Studio';

export default function App() {
  const [authed, setAuthed] = useState<boolean>(() => localStorage.getItem('skill-authed') === '1');
  const [password, setPassword] = useState('');
  const [skills, setSkills] = useState<Skill[] | null>(null);
  const [page, setPage] = useState(window.location.hash);
  const dirty = useRef(false);

  useEffect(() => {
    function navigate() {
      if (dirty.current && !window.confirm('有未保存的修改，确定放弃并离开？')) {
        window.history.pushState(null, '', page);
        return;
      }
      setPage(window.location.hash);
      setMsg('');
      setErr('');
    }
    window.addEventListener('hashchange', navigate);
    return () => window.removeEventListener('hashchange', navigate);
  }, [page]);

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
    if (!confirm(`删除 MCP 连接 ${s.id}？`)) return;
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

  function returnToList(message = '') {
    window.history.replaceState(null, '', window.location.pathname + window.location.search+'#tools');
    setPage('#tools');
    setMsg(message);
    setErr('');
    if (message) load();
  }

  if (!authed) {
    return (
      <div className="login">
        <h1>技能管理平台</h1>
        <input type="password" placeholder="管理口令" value={password}
               onChange={(e) => setPassword(e.target.value)} />
        <button onClick={doLogin}>登录</button>
        {err && <p className="err">{err}</p>}
      </div>
    );
  }

  if (selected || page === '#new') {
    return <SkillEditor key={page} skill={selected} dirtyRef={dirty} onClose={returnToList} />;
  }

  return (
    <div className="app">
      {msg && <p className="msg" role="status">{msg}</p>}
      {err && <p className="err" role="alert">{err}</p>}
      {editing ? (
        <div className="list-pane">
          <a href="#">← 返回列表</a>
          <p>{skills ? '未找到该连接' : err ? '加载失败' : '加载中…'}</p>
        </div>
      ) : (
        skills && <Studio skills={skills} dirty={dirty} page={page} onExit={async()=>{
          if(dirty.current&&!confirm('放弃修改并退出？'))return
          await fetch('/api/admin/logout',{method:'POST'})
          setAuthed(false);setPassword('');setSkills(null);localStorage.removeItem('skill-authed')
        }} settings={<>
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
        </>} connections={
          <div className="list-pane">
            {skills?.map((s) => (
              <div key={s.id} className="row">
                <a className="skill-link" href={'#edit/' + encodeURIComponent(s.id)}>
                  <span className="name">{s.name || s.id}</span>
                  <span className="desc">{s.description || s.id}</span>
                </a>
                <span className="badge on">{s.scope === 'chat' ? '闲聊' : 'LLM'}</span>
                <span className={`badge ${s.enabled ? 'on' : 'off'}`}>{s.enabled ? '启用' : '禁用'}</span>
                <button onClick={() => doToggle(s)}>{s.enabled ? '禁用' : '启用'}</button>
                <button onClick={() => doDelete(s)}>删除</button>
              </div>
            ))}
            <button className="new" onClick={() => { window.location.hash = 'new'; }}>+ 新建连接</button>
          </div>
        }/>
      )}
    </div>
  );
}

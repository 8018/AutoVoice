import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import * as api from './api';
import type { Skill } from './types';

vi.mock('./api', () => ({
  login: vi.fn(),
  listSkills: vi.fn(),
  createSkill: vi.fn(),
  updateSkill: vi.fn(),
  setEnabled: vi.fn(),
  deleteSkill: vi.fn(),
  discoverTools: vi.fn(),
  getSystemPrompt: vi.fn(),
  setSystemPrompt: vi.fn(),
  getChatSystemPrompt: vi.fn(),
  setChatSystemPrompt: vi.fn(),
}));

const mapsSkill: Skill = {
  id: 'maps',
  name: '高德导航',
  description: '搜索周边并导航',
  scope: 'llm',
  mcpUrl: 'https://mcp.example/mcp',
  authHeader: 'Authorization',
  authValue: '****',
  toolsJson: '[{"name":"search","enabled":true}]',
  enabled: true,
  updatedAt: 1,
};

describe('skill manager', () => {
  beforeEach(() => {
    window.history.replaceState(null, '', '/');
    localStorage.clear();
    vi.mocked(api.listSkills).mockResolvedValue([mapsSkill]);
    vi.mocked(api.getSystemPrompt).mockResolvedValue('业务提示词');
    vi.mocked(api.getChatSystemPrompt).mockResolvedValue('闲聊提示词');
    vi.mocked(api.discoverTools).mockResolvedValue([
      { name: 'search', description: '搜索 POI' },
      { name: 'route', description: '路线规划' },
    ]);
    vi.mocked(api.updateSkill).mockResolvedValue(mapsSkill);
    vi.mocked(api.setEnabled).mockResolvedValue({ ...mapsSkill, enabled: false });
  });

  it('shows a failed login without entering the console', async () => {
    vi.mocked(api.login).mockRejectedValue(new Error('unauthorized'));
    const user = userEvent.setup();
    render(<App />);

    await user.type(screen.getByPlaceholderText('管理口令'), 'bad-password');
    await user.click(screen.getByRole('button', { name: '登录' }));

    expect(await screen.findByText('口令错误')).toBeInTheDocument();
    expect(localStorage.getItem('skill-authed')).toBeNull();
  });

  it('discovers tools, preserves selections and saves an edited skill', async () => {
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);

    await user.click(await screen.findByText('高德导航'));
    const formPane = (await screen.findByRole('heading', { name: '编辑 maps' })).closest('.form-pane') as HTMLElement;

    await user.click(screen.getByRole('button', { name: '发现工具' }));
    const route = await screen.findByRole('checkbox', { name: /路线规划/ });
    await user.click(route);
    await user.click(within(formPane).getByRole('button', { name: '保存' }));

    expect(api.updateSkill).toHaveBeenCalledWith(
      'maps',
      expect.objectContaining({
        authValue: '',
        toolsJson: JSON.stringify([
          { name: 'search', enabled: true },
          { name: 'route', enabled: false },
        ]),
      }),
    );
    expect(await screen.findByText('已保存')).toBeInTheDocument();
  });

  it('opens a standalone editor from its URL and discards changes on return', async () => {
    localStorage.setItem('skill-authed', '1');
    window.history.replaceState(null, '', '/skill-manager/#edit/maps');
    const user = userEvent.setup();
    render(<App />);

    expect(await screen.findByDisplayValue('搜索周边并导航')).toBeInTheDocument();
    expect(screen.queryByText(/业务 LLM 系统提示词/)).toBeNull();
    await user.click(screen.getByText(/返回列表/));
    await user.click(await screen.findByText('+ 新建 skill'));
    expect(await screen.findByLabelText('名称')).toHaveValue('');
    await user.click(screen.getByText('取消'));
    expect(await screen.findByText('高德导航')).toBeInTheDocument();
    expect(api.createSkill).not.toHaveBeenCalled();
    expect(api.updateSkill).not.toHaveBeenCalled();
  });

  it('updates the business prompt and toggles a skill', async () => {
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);

    const skillRow = (await screen.findByText('高德导航')).closest('.row') as HTMLElement;
    await user.click(within(skillRow).getByRole('button', { name: '禁用' }));
    expect(api.setEnabled).toHaveBeenCalledWith('maps', false);

    const pane = screen.getByText(/业务 LLM 系统提示词/).closest('details') as HTMLElement;
    await user.click(within(pane).getByText(/业务 LLM 系统提示词/));
    const input = within(pane).getByRole('textbox');
    await user.clear(input);
    await user.type(input, '优先返回附近地点');
    await user.click(within(pane).getByRole('button', { name: '保存' }));

    expect(api.setSystemPrompt).toHaveBeenCalledWith('优先返回附近地点');
    expect(await screen.findByText(/系统提示词已保存/)).toBeInTheDocument();
  });

  it('toggles readOnly trait on discovered and saved tools', async () => {
    const weatherSkill: Skill = {
      ...mapsSkill,
      toolsJson: '[{"name":"search","enabled":true,"readOnly":true,"parallelSafe":true,"cacheSuccess":true}]',
    };
    vi.mocked(api.listSkills).mockResolvedValue([weatherSkill]);
    vi.mocked(api.discoverTools).mockResolvedValue([
      { name: 'search', description: '搜索 POI' },
      { name: 'maps_weather', description: '查询天气' },
    ]);
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);

    await user.click(await screen.findByText('高德导航'));
    const formPane = (await screen.findByRole('heading', { name: '编辑 maps' })).closest('.form-pane') as HTMLElement;

    // 已保存的只读工具在发现前即显示且已勾选只读
    const initialSearchReadOnly = screen.getByRole('checkbox', { name: 'search 只读' });
    expect(initialSearchReadOnly).toBeChecked();

    await user.click(screen.getByRole('button', { name: '发现工具' }));
    const weatherReadOnly = await screen.findByRole('checkbox', { name: 'maps_weather 只读' });
    expect(weatherReadOnly).not.toBeChecked();

    // 取消 search 只读，勾选 maps_weather 只读
    await user.click(screen.getByRole('checkbox', { name: 'search 只读' }));
    await user.click(weatherReadOnly);
    await user.click(within(formPane).getByRole('button', { name: '保存' }));

    expect(api.updateSkill).toHaveBeenCalledWith(
      'maps',
      expect.objectContaining({
        toolsJson: JSON.stringify([
          { name: 'search', enabled: true, readOnly: false, parallelSafe: false, cacheSuccess: false },
          { name: 'maps_weather', enabled: true, readOnly: true, parallelSafe: true },
        ]),
      }),
    );
  });
});

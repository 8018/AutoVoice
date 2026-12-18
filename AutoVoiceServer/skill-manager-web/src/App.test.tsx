import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import * as api from './api';
import type { Skill } from './types';

vi.mock('./api', () => ({
  login: vi.fn(),
  listSkills: vi.fn(),
  getCapabilityCatalog: vi.fn(),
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

const navigation = {
  name: 'navigation', displayName: '导航解析', version: '1', scope: 'llm' as const,
  toolName: 'resolve_navigation', requiredAll: ['maps_geo'], requiredAny: ['maps_text_search', 'maps_around_search'],
  optional: ['maps_search_detail', 'maps_regeocode'], alwaysDirect: true, legacySourceIds: ['amap-maps'],
};

const lookup = {
  name: 'lookup', displayName: '只读检索', version: '2', scope: 'llm' as const,
  toolName: 'lookup_read_only', requiredAll: ['search'], requiredAny: [],
  optional: [], alwaysDirect: false, legacySourceIds: [],
};

const catalog = { capabilities: [navigation, lookup], bindings: [], revisions: {} };

describe('skill manager', () => {
  beforeEach(() => {
    window.history.replaceState(null, '', '/#tools');
    vi.stubGlobal('fetch',vi.fn(async()=>new Response(JSON.stringify({snapshot:'abc',state:{ready:true,drafts:[],tools:[]}}))));
    localStorage.clear();
    vi.mocked(api.listSkills).mockResolvedValue([mapsSkill]);
    vi.mocked(api.getCapabilityCatalog).mockResolvedValue(catalog);
    vi.mocked(api.getSystemPrompt).mockResolvedValue('业务提示词');
    vi.mocked(api.getChatSystemPrompt).mockResolvedValue('闲聊提示词');
    vi.mocked(api.discoverTools).mockResolvedValue([
      { name: 'search', description: '搜索 POI' },
      { name: 'route', description: '路线规划' },
    ]);
    vi.mocked(api.updateSkill).mockResolvedValue(mapsSkill);
    vi.mocked(api.setEnabled).mockResolvedValue({ ...mapsSkill, enabled: false });
  });

  it('saves the navigation capability separately from tool selections', async () => {
    localStorage.setItem('skill-authed', '1');
    const toolsJson = '[{"name":"maps_geo","enabled":true},{"name":"maps_text_search","enabled":true}]';
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, toolsJson }]);
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await user.selectOptions(screen.getByLabelText('工具模式'), await screen.findByRole('option', { name: /导航解析/ }));
    await user.click(screen.getByRole('button', { name: '保存更改' }));
    expect(api.updateSkill).toHaveBeenCalledWith('maps', expect.objectContaining({
      capabilities: ['navigation'], toolsJson,
    }));
  });

  it('catalogDrivesEditor selects a second installed capability and shows the actual gateway binding', async () => {
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await user.selectOptions(screen.getByLabelText('工具模式'), await screen.findByRole('option', { name: /只读检索/ }));
    expect(screen.getByText(/期望配置/)).toHaveTextContent('lookup_read_only');
    expect(screen.getByText(/网关生效/)).toHaveTextContent('未绑定');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, capabilities: ['lookup'] }]);
    vi.mocked(api.getCapabilityCatalog).mockResolvedValue({
      ...catalog, revisions: { maps: 1 },
      bindings: [{ sourceId: 'maps', scope: 'llm', capability: 'lookup', toolName: 'lookup_read_only',
        status: 'active', missingTools: [] }],
    });
    await user.click(screen.getByText('保存更改'));
    expect(api.updateSkill).toHaveBeenCalledWith('maps', expect.objectContaining({ capabilities: ['lookup'] }));
    await user.click(await screen.findByText('高德导航'));
    await screen.findByRole('option', { name: /只读检索/ });
    expect(screen.getByLabelText('工具模式')).toHaveValue('lookup');
    expect(screen.getByText(/网关生效/)).toHaveTextContent('已生效');
    expect(screen.getByLabelText('模型域')).toBeDisabled();
  });

  it('explains missing alternatives separately from the gateway status', async () => {
    localStorage.setItem('skill-authed', '1');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, capabilities: ['navigation'],
      toolsJson: '[{"name":"maps_geo","enabled":true},{"name":"maps_around_search","enabled":false}]' }]);
    vi.mocked(api.getCapabilityCatalog).mockResolvedValue({
      ...catalog, revisions: { maps: 0 },
      bindings: [{ sourceId: 'maps', scope: 'llm', capability: 'navigation', toolName: 'resolve_navigation',
        status: 'missing_tools', missingTools: ['maps_geo'] }],
    });
    render(<App />);
    await userEvent.click(await screen.findByText('高德导航'));
    expect(await screen.findByText(/至少一项/)).toHaveTextContent('maps_text_search 或 maps_around_search');
    expect(screen.getByText(/网关生效/)).toHaveTextContent('缺少工具 maps_geo');
    expect(screen.getByText(/网关生效/)).toHaveTextContent('当前配置未生效');
    expect(screen.getByText(/搜索策略/)).toHaveTextContent('启动');
  });

  it.each(['removed', 'unverified'])('preserves declarations when the catalog is %s', async state => {
    localStorage.setItem('skill-authed', '1');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, capabilities: ['lookup'] }]);
    if (state === 'removed') vi.mocked(api.getCapabilityCatalog).mockResolvedValue({ ...catalog, capabilities: [navigation] });
    else vi.mocked(api.getCapabilityCatalog).mockRejectedValue(new Error('http 409'));
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await screen.findByText(state === 'removed' ? /目录中没有此能力/ : /能力目录不可用/);
    expect(screen.getByLabelText('工具模式')).toBeDisabled();
    expect(screen.getByLabelText('工具模式')).toHaveValue('lookup');
    expect(screen.getByLabelText('模型域')).toBeDisabled();
    expect(screen.getByText(/网关生效/)).toHaveTextContent(state === 'removed' ? '未绑定' : '未核实');
    await user.type(screen.getByLabelText('连接名称'), '2');
    await user.click(screen.getByText('保存更改'));
    expect(api.updateSkill).toHaveBeenCalledWith('maps', expect.objectContaining({ capabilities: ['lookup'] }));
  });

  it('uses catalog legacy IDs only when declarations are omitted, and preserves an explicit opt-out', async () => {
    localStorage.setItem('skill-authed', '1');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, id: 'amap-maps' }]);
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await screen.findByRole('option', { name: /导航解析/ });
    expect(screen.getByLabelText('工具模式')).toHaveValue('navigation');
    await user.selectOptions(screen.getByLabelText('工具模式'), '普通工具');
    await user.selectOptions(screen.getByLabelText('模型域'), 'chat');
    expect(screen.queryByRole('option', { name: /导航解析/ })).toBeNull();
    await user.click(screen.getByText('保存更改'));
    expect(api.updateSkill).toHaveBeenCalledWith('amap-maps', expect.objectContaining({ capabilities: [], scope: 'chat' }));
  });

  it('does not infer an inactive chat source from a business-only catalog', async () => {
    localStorage.setItem('skill-authed', '1');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, id: 'amap-maps', scope: 'chat' }]);
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    expect(await screen.findByLabelText('模型域')).toHaveValue('chat');
    await user.type(screen.getByLabelText('连接名称'), '2');
    expect(screen.queryByText(/当前配置未生效/)).toBeNull();
    expect(screen.queryByRole('option', { name: /导航解析/ })).toBeNull();
    await user.click(screen.getByText('保存更改'));
    expect(api.updateSkill).toHaveBeenCalledWith('amap-maps', expect.objectContaining({ capabilities: undefined }));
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
    await user.click(await screen.findByRole('button', { name: /工具 1\/1/ }));

    await user.click(screen.getByRole('button', { name: '发现工具' }));
    const route = await screen.findByRole('checkbox', { name: /路线规划/ });
    await user.click(route);
    await user.click(screen.getByRole('button', { name: '保存更改' }));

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
    await user.click(screen.getByText('服务连接'));
    await user.click(await screen.findByText('+ 新建连接'));
    expect(await screen.findByLabelText('连接名称')).toHaveValue('');
    await user.click(screen.getByText('取消'));
    expect(await screen.findByText('高德导航')).toBeInTheDocument();
    expect(api.createSkill).not.toHaveBeenCalled();
    expect(api.updateSkill).not.toHaveBeenCalled();
  });

  it('keeps the draft across tabs and focus mode, and checks before leaving', async () => {
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await user.click(await screen.findByText('专注编辑'));
    expect(screen.queryByText('MCP 连接')).toBeNull();
    const description = screen.getByLabelText('连接描述');
    expect(description).toHaveFocus();
    await user.clear(description);
    await user.type(description, '新描述{Escape}');
    await user.click(screen.getByText('MCP 连接'));
    expect(screen.getByLabelText('认证头值')).toHaveValue('');
    await user.click(screen.getByText('取消'));
    await user.click(screen.getByText('继续编辑'));
    await user.click(screen.getByText('基本信息'));
    expect(screen.getByLabelText('连接描述')).toHaveValue('新描述');
    expect(screen.getByText('3 字符')).toBeVisible();
    const unload = new Event('beforeunload', { cancelable: true });
    window.dispatchEvent(unload);
    expect(unload.defaultPrevented).toBe(true);
    await user.click(screen.getByText('服务连接'));
    await user.click(screen.getByText('放弃修改'));
    expect(await screen.findByText('搜索周边并导航')).toBeVisible();
    expect(api.updateSkill).not.toHaveBeenCalled();
  });

  it('keeps disabled tools disabled on discovery and preserves the draft after a failed save', async () => {
    localStorage.setItem('skill-authed', '1');
    vi.mocked(api.listSkills).mockResolvedValue([{ ...mapsSkill, toolsJson: '[{"name":"search","enabled":false}]' }]);
    vi.mocked(api.updateSkill).mockRejectedValueOnce(new Error('http 500'));
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('高德导航'));
    await user.click(await screen.findByRole('button', { name: /工具 0/ }));
    await user.click(screen.getByText('发现工具'));
    expect(await screen.findByRole('checkbox', { name: /搜索 POI/ })).not.toBeChecked();
    await user.click(screen.getByText('保存更改'));
    expect(await screen.findByRole('alert')).toHaveTextContent('http 500');
    expect(screen.getByRole('checkbox', { name: /路线规划/ })).toBeChecked();
    expect(screen.getByText('保存更改')).toBeEnabled();
  });

  it('creates a skill with settings from different tabs', async () => {
    localStorage.setItem('skill-authed', '1');
    const user = userEvent.setup();
    render(<App />);
    await user.click(await screen.findByText('+ 新建连接'));
    await user.type(await screen.findByLabelText('连接 ID'), 'maps2');
    await user.type(screen.getByLabelText('连接名称'), '导航');
    await user.click(screen.getByText('MCP 连接'));
    await user.type(screen.getByLabelText('MCP 地址'), mapsSkill.mcpUrl);
    await user.click(screen.getByText('创建'));
    expect(await screen.findByText('已创建')).toBeVisible();
    expect(api.createSkill).toHaveBeenCalledWith(expect.objectContaining({
      id: 'maps2', name: '导航', mcpUrl: mapsSkill.mcpUrl,
    }));
  });

  it('updates the business prompt through a candidate and toggles a skill', async () => {
    localStorage.setItem('skill-authed', '1');
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/admin/platform/workspace') return new Response(JSON.stringify({
        snapshot: 'ws', migration: { switchAllowed: true, issues: [] }, activeReleaseSeq: 2, activeReleaseId: 'rel-2',
        activeContentHash: 'a'.repeat(64), latestReleaseStatus: 'active', skills: [], connections: [], tools: [],
        candidates: [], releases: [], tasks: [],
        prompts: {
          business: { scope: 'business', activeRevision: 12, activeValue: '业务提示词', activeEffectiveValue: '业务提示词', activeHash: 'a'.repeat(64), latestRevision: 12, candidate: null, revisions: [] },
          chat: { scope: 'chat', activeRevision: 5, activeValue: '闲聊提示词', activeEffectiveValue: '闲聊提示词', activeHash: 'b'.repeat(64), latestRevision: 5, candidate: null, revisions: [] },
        },
      }), { status: 200 });
      if (url === '/api/admin/platform/prompts/business' && init?.method === 'POST') {
        const body = JSON.parse(String(init.body));
        return new Response(JSON.stringify({
          scope: 'business', activeRevision: 12, activeValue: '业务提示词', activeEffectiveValue: '业务提示词',
          activeHash: 'a'.repeat(64), latestRevision: 13,
          candidate: { scope: 'business', baseRevision: 12, value: body.value, createdAt: 1, updatedAt: 1 }, revisions: [],
        }), { status: 200 });
      }
      if (url === '/api/admin/studio/content-safety') return new Response(JSON.stringify({ policy: { version: 1, words: [], semanticMode: 'ENFORCE' }, history: [] }), { status: 200 });
      return new Response('{}', { status: 200 });
    }));
    const user = userEvent.setup();
    render(<App />);

    const skillRow = (await screen.findByText('高德导航')).closest('.row') as HTMLElement;
    await user.click(within(skillRow).getByRole('button', { name: '禁用' }));
    expect(api.setEnabled).toHaveBeenCalledWith('maps', false);

    await user.click(screen.getByRole('button', { name: '设置' }));
    const input = await screen.findByLabelText('业务系统提示词');
    await user.clear(input);
    await user.type(input, '优先返回附近地点');
    await user.click(within(screen.getByRole('region', { name: '业务提示词面板' })).getByRole('button', { name: '保存为候选' }));

    expect(api.setSystemPrompt).not.toHaveBeenCalled();
    expect(await screen.findByText(/提示词候选，尚未生效/)).toBeInTheDocument();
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
    await user.click(await screen.findByRole('button', { name: /工具 1\/1/ }));

    // 已保存的只读工具在发现前即显示且已勾选只读
    const initialSearchReadOnly = screen.getByRole('checkbox', { name: 'search 只读' });
    expect(initialSearchReadOnly).toBeChecked();

    await user.click(screen.getByRole('button', { name: '发现工具' }));
    const weatherReadOnly = await screen.findByRole('checkbox', { name: 'maps_weather 只读' });
    expect(weatherReadOnly).not.toBeChecked();

    // 取消 search 只读，勾选 maps_weather 只读
    await user.click(screen.getByRole('checkbox', { name: 'search 只读' }));
    await user.click(weatherReadOnly);
    await user.click(screen.getByRole('button', { name: '保存更改' }));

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

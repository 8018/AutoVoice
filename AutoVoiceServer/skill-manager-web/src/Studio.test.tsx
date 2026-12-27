import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import Studio from './Studio'

const HASH_A = 'a'.repeat(64)
const HASH_B = 'b'.repeat(64)
const HASH_D = 'd'.repeat(64)

const json = (data: unknown, status = 200) => Promise.resolve(new Response(JSON.stringify(data), {
  status, headers: { 'Content-Type': 'application/json' },
}))

const exampleW01 = {
  input: '我明天去杭州，出门得带伞吗？', expected: '带伞', requiredTool: 'maps_weather', forbiddenTool: '', fixtures: [],
}
const exampleNegative = {
  input: '导航到上海天气博物馆', expected: '', requiredTool: '', forbiddenTool: 'maps_weather', fixtures: [],
}

function skillSummary(overrides: Record<string, unknown> = {}) {
  return {
    id: 'umbrella', revision: 4, activeRevision: 3, range: 'weather', name: '出门带伞建议',
    description: '按目的地查询天气', instructions: '按目的地和日期查询天气一次，遇雨提醒带伞。缺少城市先追问。',
    bindings: [{ sourceId: 'amap-maps', toolName: 'maps_weather', toolRevision: 12 }],
    builtin: false, examples: [exampleW01, exampleNegative], scope: 'llm', status: 'active_draft',
    bindingCount: 1, exampleCount: 2, ...overrides,
  }
}

function workspaceFixture(overrides: Record<string, unknown> = {}) {
  return {
    snapshot: 'ws-1', migration: { switchAllowed: true, issues: [], runAt: 1 },
    activeReleaseSeq: 2, activeReleaseId: 'rel-2026.12.17-2', activeContentHash: HASH_A,
    desiredReleaseId: 'rel-2026.12.17-2', desiredReleaseSeq: 2, desiredContentHash: HASH_A,
    latestReleaseStatus: 'active', supportedRanges: ['weather', 'datetime', 'news', 'chat'], workspaceMode: 'single-admin',
    skills: [
      skillSummary(),
      skillSummary({
        id: 'date', revision: 3, activeRevision: 2, range: 'datetime', name: '日期查询',
        instructions: '查询实际日期、星期与跨时区日期。翻译、复述时间词时不查日期。',
        bindings: [{ sourceId: 'builtin-datetime', toolName: 'get_current_datetime', toolRevision: 4 }],
        examples: [{ input: '明天是几月几日，星期几？', expected: '星期五', requiredTool: 'get_current_datetime', forbiddenTool: '', fixtures: [] }],
        bindingCount: 1, exampleCount: 1,
      }),
      skillSummary({
        id: 'news', revision: 2, activeRevision: 1, range: 'news', name: '新闻简报',
        instructions: '只播报公开检索结果，最多三条。',
        bindings: [{ sourceId: 'builtin-web-search', toolName: 'web_search', toolRevision: 3 }],
      }),
      skillSummary({
        id: 'core-navigation', revision: 1, activeRevision: 1, range: 'system', name: '导航解析（代码）',
        description: '代码内置能力，只读展示，不通过技能配置覆盖', instructions: '', bindings: [],
        builtin: true, examples: [], scope: 'llm', status: 'readonly', bindingCount: 0, exampleCount: 0,
      }),
    ],
    connections: [
      {
        id: 'amap-maps', revision: 12, name: '高德地图', description: '天气与地点', scope: 'llm',
        mcpUrl: 'https://mcp.amap.com/mcp?key=masked', authHeader: '', authValue: '****',
        toolsJson: '[{"name":"maps_weather","enabled":true,"readOnly":true}]', enabled: true,
        capabilities: ['navigation'], revoked: false, credentialVersion: 'cred-amap-1',
        referencedBy: ['umbrella'], affectedSkills: [],
      },
    ],
    tools: [
      {
        connectionId: 'amap-maps', name: 'maps_weather', revision: 12, description: '按城市和日期返回天气预报',
        inputSchema: { type: 'object', properties: { city: { type: 'string' } } }, readOnly: true,
        parallelSafe: true, cacheSuccess: false, approvedOperation: false, connectionRevision: 12,
        status: 'active', contentHash: 'e'.repeat(64), referencedBy: ['umbrella'],
      },
      {
        connectionId: 'builtin-datetime', name: 'get_current_datetime', revision: 4,
        description: '按 IANA 时区查询日期与星期', inputSchema: { type: 'object' }, readOnly: true,
        parallelSafe: true, cacheSuccess: false, approvedOperation: false, connectionRevision: 4,
        status: 'active', contentHash: 'f'.repeat(64), referencedBy: ['date'],
      },
    ],
    prompts: {
      business: {
        scope: 'business', activeRevision: 12, activeValue: '你是车载语音助手，说话简短。',
        activeEffectiveValue: '你是车载语音助手，说话简短。', activeHash: 'c'.repeat(64), latestRevision: 12,
        candidate: null, revisions: [{ scope: 'business', revision: 12, value: '你是车载语音助手，说话简短。', contentHash: 'c'.repeat(64), createdAt: 1, createdBy: 'admin' }],
      },
      chat: {
        scope: 'chat', activeRevision: 5, activeValue: '你是陪伴型闲聊助手。',
        activeEffectiveValue: '你是陪伴型闲聊助手。', activeHash: 'c'.repeat(63) + '1', latestRevision: 5,
        candidate: null, revisions: [{ scope: 'chat', revision: 5, value: '你是陪伴型闲聊助手。', contentHash: 'c'.repeat(63) + '1', createdAt: 1, createdBy: 'admin' }],
      },
    },
    candidates: [
      {
        candidate: {
          candidateHash: 'umbrella-v4-hash', baseReleaseSeq: 2, baseHash: HASH_A,
          manifest: { contentHash: HASH_B, promptHash: 'c'.repeat(64), chatPromptHash: 'c'.repeat(63) + '1', skills: [{ id: 'umbrella', revision: 4 }], routes: [{ range: 'weather', skillId: 'umbrella', skillRevision: 4 }], grants: [], sources: [] },
          changes: { skills: [{ id: 'umbrella', action: 'update' }] }, dependency: {}, status: 'blocked', blockers: [], createdAt: 1, updatedAt: 1,
        },
        dependencyHash: HASH_D,
        readiness: {
          ready: false, blockers: ['关键回归 G09 退化：候选 B 多调用了禁止工具 maps_weather', 'missing_regression_evidence'],
          taskId: 'task-umbrella', summary: '关键回归存在退化', evaluatorTaskStatus: 'completed', evidence: [],
        },
        routeSummary: { weather: { skillId: 'umbrella', revision: 4 } },
      },
      {
        candidate: {
          candidateHash: 'date-v3-hash', baseReleaseSeq: 2, baseHash: HASH_A,
          manifest: { contentHash: '1'.repeat(64), promptHash: 'c'.repeat(64), chatPromptHash: 'c'.repeat(63) + '1', skills: [{ id: 'date', revision: 3 }], routes: [{ range: 'datetime', skillId: 'date', skillRevision: 3 }], grants: [], sources: [] },
          changes: { skills: [{ id: 'date', action: 'update' }] }, dependency: {}, status: 'pending_test', blockers: [], createdAt: 2, updatedAt: 2,
        },
        dependencyHash: '2'.repeat(64),
        readiness: {
          ready: true, blockers: [], taskId: 'task-date', summary: '证据齐全', evaluatorTaskStatus: 'completed',
          evidence: [{ taskId: 'task-date', caseId: 'D01', arm: 'candidate', mode: 'model', trial: 0, reportSeq: 205, candidateHash: 'date-v3-hash', baselineHash: HASH_A, suiteHash: '3'.repeat(64), dependencyHash: '2'.repeat(64), status: '通过', bodyHash: '4'.repeat(64), complete: true, createdAt: 2 }],
        },
        routeSummary: { datetime: { skillId: 'date', revision: 3 } },
      },
    ],
    releases: [],
    tasks: [
      {
        taskId: 'task-umbrella', parentTaskId: null, purpose: 'regression', candidateHash: 'umbrella-v4-hash',
        baselineHash: HASH_A, suiteHash: '3'.repeat(64), plan: { purpose: 'regression', itemCount: 4 },
        status: 'completed', diagnostic: false, createdAt: 1000, updatedAt: 2000, cancelled: false,
        items: [
          { itemId: 0, caseId: 'G09', arm: 'baseline', mode: 'replay', trial: 0, status: 'passed', reportSeq: 101, error: null, evidenceHash: '5'.repeat(64), attempts: 1 },
          { itemId: 1, caseId: 'G09', arm: 'candidate', mode: 'replay', trial: 0, status: 'failed', reportSeq: 102, error: '误调用 maps_weather', evidenceHash: '6'.repeat(64), attempts: 1 },
          { itemId: 2, caseId: 'W01', arm: 'baseline', mode: 'replay', trial: 0, status: 'passed', reportSeq: 103, error: null, evidenceHash: '7'.repeat(64), attempts: 1 },
          { itemId: 3, caseId: 'W01', arm: 'candidate', mode: 'replay', trial: 0, status: 'passed', reportSeq: 104, error: null, evidenceHash: '8'.repeat(64), attempts: 1 },
        ],
      },
    ],
    ...overrides,
  }
}

function umbrellaDetail() {
  const summary = skillSummary()
  return {
    summary, revisions: [
      { ...summary, revision: 2, instructions: '旧版规则' },
      { ...summary, revision: 3, instructions: '线上 v3 规则' },
      { ...summary, revision: 4, instructions: summary.instructions },
    ],
    activeRevision: { ...summary, revision: 3, instructions: '线上 v3 规则' },
    impacts: [
      { skillId: 'umbrella', range: 'weather', revision: 4, tools: ['maps_weather'], blocked: false, reason: '' },
      { skillId: 'umbrella', range: 'weather', revision: 4, tools: ['maps_weather'], blocked: false, reason: '' },
      { skillId: 'umbrella', range: 'weather', revision: 4, tools: ['maps_weather'], blocked: false, reason: '' },
    ],
    tests: { singleTasks: 1, regressionTasks: 1 },
    lastRun: {},
  }
}

function releaseFixture(overrides: Record<string, unknown> = {}) {
  const release = {
    seq: 2, releaseId: 'rel-2026.12.17-2', parentSeq: 1, baseHash: HASH_A, candidateHash: 'date-v2-hash',
    contentHash: HASH_A, manifestJson: '{}', status: 'active', rollbackTargetSeq: null, reason: '发布日期 v2',
    actor: 'admin', sessionId: 'sess-abc', idempotencyKey: 'key-2', createdAt: 1000, confirmedAt: 1100, activatedAt: 1200,
    targets: [
      { instanceId: 'gw-east', desiredHash: HASH_A, desiredSeq: 2, desiredReleaseId: 'rel-2026.12.17-2', state: 'active', observedHash: HASH_A, observedSeq: 2, buildSha: '9'.repeat(64), reason: '', lastObservedAt: 1200, ackSeq: 2, ackHash: HASH_A },
      { instanceId: 'gw-west', desiredHash: HASH_A, desiredSeq: 2, desiredReleaseId: 'rel-2026.12.17-2', state: 'active', observedHash: HASH_A, observedSeq: 2, buildSha: '9'.repeat(64), reason: '', lastObservedAt: 1200, ackSeq: 2, ackHash: HASH_A },
    ],
    events: [
      { seq: 1, releaseSeq: 2, type: 'confirmed', actor: 'admin', sessionId: 'sess-abc', reason: '发布日期 v2', data: { candidateHash: 'date-v2-hash' }, createdAt: 1100 },
      { seq: 2, releaseSeq: 2, type: 'active', actor: '', sessionId: '', reason: '', data: { contentHash: HASH_A }, createdAt: 1200 },
    ],
    ...overrides,
  }
  return { ...release, liveHealth: release.seq === 2 ? { state: release.status, targets: release.targets, anomalies: [] } : null }
}

function summaryFixture() {
  return {
    groups: { totalRows: 2, denominator: '按用例及配对轮次分别统计；缺证不计通过，三轮不作为三个独立用例' },
    target: { gain: 0, maintain: 1, regression: 0, persistentFailure: 0, pairedReplayRounds: 1, pairedModelRounds: 3, gainProven: false, note: '未证明新增收益' },
    regression: { pass: 0, fail: 1 },
    rows: [
      { caseId: 'W01', group: 'target', baseline: '通过', candidate: '通过', verdict: '保持', trials: { trial1: '保持', trial2: '保持', trial3: '保持' }, pairedReplay: true, pairedModel: true },
      { caseId: 'G09', group: 'regression', baseline: '通过', candidate: '失败', verdict: '退化', trials: { trial1: '退化', trial2: '退化', trial3: '退化' }, pairedReplay: true, pairedModel: true },
    ],
    gainProven: false, verdict: '存在退化',
  }
}

function reportA() {
  return {
    seq: 101, status: '通过', reply: '已找到上海天气博物馆', elapsedMs: 20, reasons: [],
    events: [
      { kind: '发布评测', round: 0, data: { caseId: 'G09', trial: 0, model: '已采集', protocol: '未采集', device: '未采集', expected: { group: 'forbidden', forbiddenTools: ['maps_weather'], candidateContains: ['上海天气博物馆'] } } },
      { kind: 'source', round: 1, data: { name: 'maps_text_search', source: 'amap-maps' } },
    ],
  }
}
function reportB() {
  return {
    seq: 102, status: '失败', reply: '已找到上海天气博物馆', elapsedMs: 25, reasons: ['误调用 maps_weather'],
    events: [
      { kind: '发布评测', round: 0, data: { caseId: 'G09', trial: 0, model: '已采集', protocol: '未采集', device: '未采集', expected: { group: 'forbidden', forbiddenTools: ['maps_weather'], candidateContains: ['上海天气博物馆'] } } },
      { kind: 'source', round: 1, data: { name: 'maps_text_search', source: 'amap-maps' } },
      { kind: 'source', round: 2, data: { name: 'maps_weather', source: 'amap-maps' } },
    ],
  }
}

type Overrides = (url: string, init?: RequestInit) => Promise<Response> | undefined

function stubFetch(workspace = workspaceFixture(), overrides?: Overrides) {
  const calls: { url: string; method: string; body: any }[] = []
  const fn = vi.fn((rawUrl: string, init?: RequestInit) => {
    const url = String(rawUrl)
    const method = (init?.method || 'GET').toUpperCase()
    let body: any = undefined
    try { body = init?.body ? JSON.parse(String(init.body)) : undefined } catch { body = init?.body }
    calls.push({ url, method, body })
    if (overrides) {
      const custom = overrides(url, init)
      if (custom) return custom
    }
    if (url === '/api/admin/platform/workspace') return json(workspace)
    if (url === '/api/admin/platform/releases' && method === 'GET') return json([releaseFixture(), releaseFixture({ seq: 1, releaseId: 'rel-2026.12.17-1', parentSeq: null, status: 'active', reason: '发布日期 v1', targets: releaseFixture().targets.map(t => ({ ...t, desiredSeq: 1, observedSeq: 1, ackSeq: 1 })) })])
    if (url === '/api/admin/platform/releases/2' && method === 'GET') return json(releaseFixture())
    if (/\/api\/admin\/platform\/releases\/\d+\/refresh$/.test(url)) return json(releaseFixture())
    if (/\/api\/admin\/platform\/releases\/\d+\/retry$/.test(url)) return json(releaseFixture())
    if (/\/api\/admin\/platform\/releases\/\d+\/recover$/.test(url)) return json(releaseFixture({ seq: 3, releaseId: 'recover-2-abc', status: 'recovering', parentSeq: 2, reason: body?.reason || '恢复', targets: releaseFixture().targets.map(t => ({ ...t, desiredSeq: 3, state: 'pending', observedSeq: 1, observedHash: HASH_A })) }))
    if (/\/api\/admin\/platform\/releases\/\d+\/rollback-candidate$/.test(url)) return json(workspace.candidates?.[0] || workspaceFixture().candidates[0])
    if (url === '/api/admin/platform/candidates/date-v3-hash/confirm' && method === 'POST') return json(releaseFixture({ seq: 3, releaseId: 'rel-2026.12.17-3', status: 'pending', parentSeq: 2, candidateHash: 'date-v3-hash', contentHash: '1'.repeat(64), reason: body?.reason || '', targets: releaseFixture().targets.map(t => ({ ...t, desiredSeq: 3, desiredHash: '1'.repeat(64), state: 'pending', observedSeq: 2, observedHash: HASH_A, ackSeq: 0 })) }))
    if (/\/api\/admin\/platform\/candidates\/[^/]+\/validate-chat$/.test(url) && method === 'POST') return json({ candidateHash: 'chat-candidate', passed: true, evidenceHash: 'b'.repeat(64), checks: { normalReply: true, exitToolHandledByChatProvider: true, crossDomainIsolation: true }, blockers: [] })
    if (url === '/api/admin/platform/candidates' && method === 'POST') {
      const scope = body?.changes?.prompts?.[0] || 'business'
      const hash = scope === 'chat' ? 'chat-candidate' : 'business-candidate'
      return json({
        candidate: { candidateHash: hash, baseReleaseSeq: 2, baseHash: HASH_A, manifest: { contentHash: 'f'.repeat(63) + '1', skills: [], routes: [], grants: [], sources: [] }, changes: body?.changes || {}, dependency: {}, status: 'pending_test', blockers: [], createdAt: 3, updatedAt: 3 },
        dependencyHash: 'e'.repeat(64),
        readiness: { ready: false, blockers: scope === 'chat' ? [] : ['missing_regression_evidence'], taskId: null, summary: '尚无', evaluatorTaskStatus: null, evidence: [] },
        routeSummary: {},
      })
    }
    if (url === '/api/admin/platform/tasks/task-umbrella/summary') return json(summaryFixture())
    if (url === '/api/admin/platform/tasks/task-umbrella') return json(workspace.tasks?.[0])
    if (url.startsWith('/api/admin/platform/tasks') && method === 'POST' && !url.includes('/run') && !url.includes('/cancel') && !url.includes('/derive')) return json({
      taskId: 'task-new', parentTaskId: null, purpose: body?.purpose || 'regression', candidateHash: body?.candidateHash || '',
      baselineHash: HASH_A, suiteHash: body?.suiteHash || 'single:umbrella:4', plan: { itemCount: 4 },
      status: 'completed', diagnostic: false, createdAt: 3000, updatedAt: 3000, cancelled: false, items: [],
    })
    if (url === '/api/admin/platform/tasks/task-new') return json({
      taskId: 'task-new', parentTaskId: null, purpose: 'regression', candidateHash: 'umbrella-v4-hash',
      baselineHash: HASH_A, suiteHash: '3'.repeat(64), plan: { itemCount: 4 },
      status: 'completed', diagnostic: false, createdAt: 3000, updatedAt: 3000, cancelled: false, items: [],
    })
    if (url === '/api/admin/platform/tasks/task-new/summary') return json(summaryFixture())
    if (url === '/api/admin/platform/cases') return json([{
      caseId: 'W01', revision: 1, archived: false, createdAt: 1,
      body: { caseId: 'W01', input: '我明天去杭州，出门得带伞吗？', clock: '2026-12-15T00:00:00Z', context: {}, history: [], fixtures: [], modelTurns: [], assertions: { group: 'target', replyContains: ['带伞'] } },
    }])
    if (url === '/api/admin/platform/skills/umbrella' && method === 'GET') return json(umbrellaDetail())
    if (url === '/api/admin/platform/skills/core-navigation' && method === 'GET') {
      const core = workspace.skills?.find(s => s.id === 'core-navigation')
      return json({ summary: core, revisions: [], activeRevision: null, impacts: [], tests: {}, lastRun: {} })
    }
    if (url === '/api/admin/platform/skills' && method === 'POST') {
      const detail = umbrellaDetail()
      const revision = { ...detail.summary, revision: 5, instructions: body?.instructions || detail.summary.instructions }
      return json({ ...detail, summary: { ...detail.summary, revision: 5 }, revisions: [...detail.revisions, revision] })
    }
    if (url.endsWith('/trial') && method === 'POST') return json({
      status: '通过', reply: '回放结果：杭州明天有雨，建议带伞', reasons: [], elapsedMs: 3, events: [],
    })
    if (url === '/api/admin/platform/preview' && method === 'POST') return json({
      route: 'BUSINESS', reason: 'explicit_target', range: 'weather', skillId: 'umbrella', skillRevision: '4',
      prompt: '你是车载语音助手，说话简短。\n\n[出门带伞建议]\n按目的地和日期查询天气一次，遇雨提醒带伞。缺少城市先追问。\n关联工具 [maps_weather]',
      tools: [{ name: 'maps_weather', description: '按城市和日期返回天气预报', parametersJson: '{}' }],
      allowedTools: ['amap-maps/maps_weather'], requestHash: '1'.repeat(64), requestPreview: '{"prompt":"脱敏预览"}', blockers: [],
    })
    if (url === '/api/admin/platform/prompts/business' && method === 'POST') return json({
      scope: 'business', activeRevision: 12, activeValue: '你是车载语音助手，说话简短。', activeEffectiveValue: '你是车载语音助手，说话简短。',
      activeHash: 'c'.repeat(64), latestRevision: 13,
      candidate: { scope: 'business', baseRevision: 12, value: body?.value || '', createdAt: 1, updatedAt: 1 },
      revisions: workspace.prompts?.business?.revisions || [],
    })
    if (url === '/api/admin/platform/prompts/chat' && method === 'POST') return json({
      scope: 'chat', activeRevision: 5, activeValue: '你是陪伴型闲聊助手。', activeEffectiveValue: '你是陪伴型闲聊助手。',
      activeHash: 'c'.repeat(63) + '1', latestRevision: 6,
      candidate: { scope: 'chat', baseRevision: 5, value: body?.value || '', createdAt: 1, updatedAt: 1 },
      revisions: workspace.prompts?.chat?.revisions || [],
    })
    if (url === '/api/admin/platform/prompts/business' && method === 'GET') return json(workspace.prompts?.business)
    if (url === '/api/admin/platform/prompts/chat' && method === 'GET') return json(workspace.prompts?.chat)
    if (url === '/api/admin/platform/connections/amap-maps/impact') return json([{ skillId: 'umbrella', range: 'weather', revision: 4, tools: ['maps_weather'], active: true, action: '先建立候选' }])
    if (url === '/api/admin/platform/tools/amap-maps/maps_weather/revisions') return json([
      { connectionId: 'amap-maps', name: 'maps_weather', revision: 12, description: '按城市和日期返回天气预报', readOnly: true, contentHash: 'e'.repeat(64) },
      { connectionId: 'amap-maps', name: 'maps_weather', revision: 11, description: '旧版天气描述', readOnly: true, contentHash: 'd'.repeat(64) },
    ])
    if (url === '/api/admin/runtime') return json({ state: 'active', instances: [
      { instanceId: 'gw-east', state: 'active', buildSha: '9'.repeat(64), snapshotVersion: 2, contentHash: HASH_A, reason: '' },
      { instanceId: 'gw-west', state: 'active', buildSha: '9'.repeat(64), snapshotVersion: 2, contentHash: HASH_A, reason: '' },
    ] })
    if (url.startsWith('/api/admin/studio/content-safety')) return json({ policy: { version: 1, words: [], semanticMode: 'ENFORCE' }, history: [] })
    if (url === '/api/admin/studio/reports/101') return json(reportA())
    if (url === '/api/admin/studio/reports/102') return json(reportB())
    if (url === '/api/admin/studio/reports/103' || url === '/api/admin/studio/reports/104') return json(reportA())
    if (url === '/api/admin/studio/reports') return json([])
    if (url.startsWith('/api/admin/studio/devices')) return json([{
      id: 'measurement', model: 'PHB110', start: 123, input: 'explicit_text', intent: 'navigate', result: 'ok',
      offsets: { utterance_start: 0 }, spans: { user_wait: 680, candidates_drawn: 0 },
    }])
    if (url === '/api/admin/studio/suites' && method === 'POST') return json({ suiteHash: '3'.repeat(64), caseIds: ['W01'] })
    return json({ error: 'unmocked ' + method + ' ' + url }, 404)
  })
  vi.stubGlobal('fetch', fn)
  return calls
}

function candidateCard(prefix: string) {
  const card = screen.getAllByRole('article').find(a => (a.getAttribute('aria-label') || '').includes(prefix))
  if (!card) throw new Error('candidate card not found ' + prefix)
  return card
}

beforeEach(() => {
  window.history.replaceState(null, '', '/#skills')
})
afterEach(() => {
  vi.unstubAllGlobals()
})

it('keeps the latest workspace summary across overlapping release refreshes', async () => {
  let request = 0
  let reply!: (res: Response) => void
  const stale = new Promise<Response>(resolve => { reply = resolve })
  stubFetch(workspaceFixture(), url => {
    if (url !== '/api/admin/platform/workspace') return
    request++
    if (request === 2) return stale
    if (request === 3) return json(workspaceFixture({ activeReleaseId: 'current' }))
  })
  const user = userEvent.setup()
  render(<Studio page="#release" />)
  await user.click(await screen.findByText('刷新发布记录'))
  await user.click(screen.getByText('刷新发布记录'))
  expect(await screen.findByText(/最近确认生效 #2 · current/)).toBeVisible()
  await act(async () => reply(await json(workspaceFixture({ activeReleaseId: 'obsolete' }))))
  expect(screen.getByText(/最近确认生效 #2 · current/)).toBeVisible()
})

describe('Skill Platform V1 UI', () => {
  it('sends only remote connections when creating a vehicle candidate', async () => {
    const car = skillSummary({
      id: 'car-control', range: 'car_control', name: '车窗控制',
      bindings: [{ sourceId: 'builtin-vehicle', toolName: 'car_control', toolRevision: 1 },
        ...skillSummary().bindings],
    })
    const calls = stubFetch(workspaceFixture({ skills: [car] }), url =>
      url === '/api/admin/platform/skills/car-control' ? json({ ...umbrellaDetail(), summary: car, revisions: [car] }) : undefined)
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await user.click(within(await screen.findByLabelText('技能列表')).getByRole('button', { name: /车窗控制/ }))
    expect(await screen.findByText(/此范围必须填写至少/)).toBeVisible()
    await user.click(screen.getByRole('button', { name: '建立发布候选' }))
    expect(calls.find(c => c.url === '/api/admin/platform/candidates' && c.method === 'POST')?.body.changes)
      .toEqual({ connections: ['amap-maps'], skills: [{ id: 'car-control', action: 'update' }] })
  })

  it('shows four main entries with settings independent and walks skill draft/preview', async () => {
    stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByRole('navigation', { name: '主导航' })
    const nav = screen.getByRole('navigation', { name: '主导航' })
    for (const label of ['技能', '工具', '测试与报告', '发布']) {
      expect(within(nav).getByRole('button', { name: label })).toBeInTheDocument()
    }
    expect(within(nav).queryByRole('button', { name: '设置' })).toBeNull()
    expect(screen.getByRole('button', { name: '设置' })).toBeInTheDocument()

    // Step 1: open the skill from the list and see draft v4 alongside active v3.
    const list = screen.getByLabelText('技能列表')
    await user.click(within(list).getByRole('button', { name: /出门带伞建议/ }))
    await screen.findByText('线上 v3')
    expect(screen.getAllByText(/草稿 v4/).length).toBeGreaterThan(0)
    expect((screen.getByLabelText('技能规则') as HTMLTextAreaElement).value).toContain('按目的地')

    // Runtime-effective binding note and masked preview only for draft v4.
    expect(screen.getByText(/运行时生效：未勾选工具不会出现在模型请求中/)).toBeVisible()
    await user.click(screen.getByRole('button', { name: '试跑此句' }))
    expect(await screen.findByText(/回放结果：杭州明天有雨/)).toBeVisible()
    await user.click(screen.getByRole('button', { name: '预览请求' }))
    const previewText = await screen.findByLabelText('脱敏请求预览') as HTMLTextAreaElement
    expect(previewText.value).toContain('出门带伞建议')
    expect(screen.getByText(/仅对应草稿 v4，不代表线上版本/)).toBeVisible()
    expect(screen.getByText(/可见工具：maps_weather/)).toBeVisible()

    // Builtin code skill is read-only.
    await user.click(within(list).getByRole('button', { name: /导航解析（代码）/ }))
    expect(await screen.findByText(/页面和接口均只读/)).toBeVisible()
    expect(screen.getByRole('button', { name: '保存草稿' })).toBeDisabled()
    expect(screen.queryByRole('button', { name: '停用技能' })).toBeNull()
  })

  it('tools page shows source, revision, referenced skills and change impact', async () => {
    stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '工具' }))
    await screen.findByText('工具与服务连接')
    expect(screen.getAllByText(/rev 12/).length).toBeGreaterThan(0)
    expect(await screen.findByText('maps_weather')).toBeVisible()
    expect(screen.getByText(/引用技能：出门带伞建议/)).toBeVisible()
    await user.click(screen.getByRole('button', { name: /高德地图/ }))
    await user.click(screen.getByRole('button', { name: '查看变更影响' }))
    const impact = await screen.findByLabelText('连接变更影响')
    expect(within(impact).getByText(/umbrella/)).toBeVisible()
    await user.click(screen.getAllByRole('button', { name: '查看修订' })[0])
    expect((await screen.findAllByText('旧版天气描述', { exact: false })).length).toBeGreaterThan(0)
  })

  it('tests page prioritizes regressions and explains G09 equal reply with forbidden maps_weather', async () => {
    const calls = stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '测试与报告' }))
    await screen.findByRole('heading', { name: '测试与报告' })
    await user.click(screen.getByRole('button', { name: 'task-umbrella' }))
    await screen.findByRole('heading', { name: 'task-umbrella' })
    expect(await screen.findByText(/未证明新增收益/)).toBeVisible()
    // G09 regression appears in the regression group with 退化 priority.
    const row = screen.getAllByText('G09').map(el => el.closest('tr')).find(tr => tr && within(tr).queryByRole('button', { name: '查看证据' }))!
    expect(row).toBeTruthy()
    expect(within(row).getByText('退化')).toBeVisible()
    await user.click(within(row).getByRole('button', { name: '查看证据' }))
    expect(await screen.findByText(/B 额外调用禁止工具 maps_weather/)).toBeVisible()
    expect(screen.getByText(/A\/B 最终回复相同/)).toBeVisible()
    expect(screen.getByText(/工具路径：maps_text_search → maps_weather/)).toBeVisible()
    expect(screen.getAllByText('模型 · 已采集').length).toBeGreaterThan(0)
    expect(screen.getAllByText('设备 · 未采集').length).toBeGreaterThan(0)
    expect(calls.some(c => c.url === '/api/admin/studio/reports/101')).toBe(true)
    expect(calls.some(c => c.url === '/api/admin/studio/reports/102')).toBe(true)
  })

  it('runs a new frozen task with suite hash and shows server task id', async () => {
    const calls = stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '测试与报告' }))
    await user.type(await screen.findByLabelText('用例集摘要'), '3'.repeat(64))
    await user.click(screen.getByRole('button', { name: '运行全量回归' }))
    const post = calls.find(c => c.url.startsWith('/api/admin/platform/tasks?') && c.method === 'POST')
    expect(post?.body).toMatchObject({ purpose: 'regression', suiteHash: '3'.repeat(64), modes: ['replay', 'model'] })
    expect(await screen.findByRole('heading', { name: 'task-new' })).toBeInTheDocument()
  })

  it('blocks G09 regression candidate, gates confirm behind explicit checkbox, and shows receipts', async () => {
    const calls = stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '发布' }))
    await screen.findByText('发布候选 · 2')
    const blockedCard = candidateCard('umbrella-v4')
    expect(within(blockedCard).getByText(/关键回归 G09 退化/)).toBeVisible()
    const blockedButton = within(blockedCard).getByRole('button', { name: '确认发布' })
    expect(blockedButton).toBeDisabled()
    const readyCard = candidateCard('date-v3-ha')
    const checkbox = within(readyCard).getByRole('checkbox')
    expect(checkbox).not.toBeChecked()
    const confirm = within(readyCard).getByRole('button', { name: '确认发布' })
    expect(confirm).toBeDisabled()
    await user.click(checkbox)
    expect(confirm).toBeEnabled()
    await user.type(within(readyCard).getByPlaceholderText('填写确认原因（非敏感）'), '确认日期 v3')
    await user.click(confirm)
    const call = calls.find(c => c.url.endsWith('/candidates/date-v3-hash/confirm'))
    expect(call?.body).toMatchObject({ confirmed: true, reason: '确认日期 v3' })
    expect(call?.body.idempotencyKey).toBeTruthy()
    expect(await screen.findByText(/在收到目标实例全部回执前不会宣布全量生效/)).toBeVisible()
    // The fixture's list still ends at #2 after confirmation. Do not regress or unfreeze.
    expect(await screen.findByRole('alert')).toHaveTextContent('发布列表尚未包含已确认的发布 #3')
    expect(screen.getByText('发布 #3 · rel-2026.12.17-3')).toBeVisible()
    expect(screen.getByRole('button', { name: '发起正常回滚候选' })).toBeDisabled()
    expect((await screen.findAllByText(/期望版本/)).length).toBeGreaterThan(0)
    expect(screen.getAllByText(/gw-east/).length).toBeGreaterThan(0)
    // History exposes normal rollback candidate separate from failure recovery.
    expect(screen.getByRole('button', { name: '发起正常回滚候选' })).toBeInTheDocument()
  })

  it('freezes ordinary release and rollback on partial receipts while allowing failure recovery', async () => {
    const partialRelease = releaseFixture({
      seq: 3, releaseId: 'rel-2026.12.17-3', status: 'partial', parentSeq: 2, reason: '发布带伞 v4', contentHash: 'b'.repeat(64),
      targets: [
        { instanceId: 'gw-east', desiredHash: 'b'.repeat(64), desiredSeq: 3, desiredReleaseId: 'rel-2026.12.17-3', state: 'active', observedHash: 'b'.repeat(64), observedSeq: 3, buildSha: '9'.repeat(64), reason: '', lastObservedAt: 1300, ackSeq: 3, ackHash: 'b'.repeat(64) },
        { instanceId: 'gw-west', desiredHash: 'b'.repeat(64), desiredSeq: 3, desiredReleaseId: 'rel-2026.12.17-3', state: 'pending', observedHash: HASH_A, observedSeq: 2, buildSha: '9'.repeat(64), reason: 'stale_release_seq', lastObservedAt: 1300, ackSeq: 0, ackHash: '' },
      ],
    })
    const workspace = workspaceFixture({
      activeReleaseSeq: 2, desiredReleaseSeq: 3, desiredReleaseId: 'rel-2026.12.17-3', desiredContentHash: 'b'.repeat(64),
      latestReleaseStatus: 'partial',
    })
    const calls = stubFetch(workspace, (url, init) => {
      const method = (init?.method || 'GET').toUpperCase()
      if (url === '/api/admin/platform/releases' && method === 'GET') return json([partialRelease, releaseFixture()])
      if (url.endsWith('/recover') && method === 'POST') return json(releaseFixture({ seq: 4, releaseId: 'recover-3', status: 'recovering' }))
      return undefined
    })
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '发布' }))
    await screen.findAllByText(/部分生效/)
    expect(screen.getAllByText(/未收到全部回执前不显示全量生效/).length).toBeGreaterThan(0)
    const readyCard = candidateCard('date-v3-ha')
    expect(within(readyCard).getByRole('button', { name: '确认发布' })).toBeDisabled()
    expect(screen.getByText(/普通发布与正常回滚已冻结/)).toBeVisible()
    // Recovery is a separate explicit flow with own confirmation checkbox/reason.
    const recoverButton = screen.getByRole('button', { name: '执行失败恢复' })
    expect(recoverButton).toBeDisabled()
    await user.click(screen.getByLabelText(/确认目标身份、直接前序清单与凭据核对结果/))
    await user.type(screen.getByLabelText(/恢复原因（必填）/), 'west 仍停留在 A')
    expect(recoverButton).toBeEnabled()
    await user.click(recoverButton)
    const call = calls.find(c => /\/releases\/3\/recover$/.test(c.url))
    expect(call?.body).toMatchObject({ confirmed: true, reason: 'west 仍停留在 A' })
  })

  it('keeps prompts candidate-only with separate business/chat preview, validation and single-admin note', async () => {
    const calls = stubFetch()
    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '设置' }))
    expect((await screen.findAllByText(/当前工作区为单人确认/)).length).toBeGreaterThan(0)
    const businessPanel = screen.getByRole('region', { name: '业务提示词面板' })
    const chatPanel = screen.getByRole('region', { name: '聊天提示词面板' })
    const businessInput = within(businessPanel).getByLabelText('业务系统提示词')
    await user.clear(businessInput)
    await user.type(businessInput, '你是新的业务提示词')
    await user.click(within(businessPanel).getByRole('button', { name: '保存为候选' }))
    const bizCall = calls.find(c => c.url === '/api/admin/platform/prompts/business' && c.method === 'POST')
    expect(bizCall?.body).toMatchObject({ value: '你是新的业务提示词', baseRevision: 12 })
    expect(await screen.findByText(/提示词候选，尚未生效/)).toBeVisible()
    expect(calls.some(c => c.url === '/api/config/system-prompt' && c.method === 'PUT')).toBe(false)

    const chatInput = within(chatPanel).getByLabelText('聊天系统提示词')
    await user.clear(chatInput)
    await user.type(chatInput, '你是新的闲聊提示词')
    await user.click(within(chatPanel).getByRole('button', { name: '保存为候选' }))
    const chatCall = calls.find(c => c.url === '/api/admin/platform/prompts/chat' && c.method === 'POST')
    expect(chatCall?.body).toMatchObject({ value: '你是新的闲聊提示词', baseRevision: 5 })
    await user.click(within(chatPanel).getByRole('button', { name: '生成聊天候选并验证装配' }))
    const candidateCreate = calls.find(c => c.url === '/api/admin/platform/candidates' && c.method === 'POST' && c.body?.changes?.prompts?.[0] === 'chat')
    expect(candidateCreate).toBeTruthy()
    expect(calls.some(c => c.url.endsWith('/chat-candidate/validate-chat'))).toBe(true)
    expect(await within(chatPanel).findByText(/聊天装配验证：通过/)).toBeVisible()
    expect(within(chatPanel).getByText(/业务全量回归不能证明聊天生效/)).toBeVisible()
  })

  it('shows explicit empty, load failure, unauthorized and save conflict states without discarding edits', async () => {
    const empty = workspaceFixture({ skills: [], connections: [], tools: [], candidates: [], tasks: [] })
    stubFetch(empty)
    const user = userEvent.setup()
    const first = render(<Studio dirty={{ current: false }} />)
    expect(await screen.findByText(/暂无技能/)).toBeVisible()
    first.unmount()

    // Load failure with retry.
    vi.unstubAllGlobals()
    let attempts = 0
    vi.stubGlobal('fetch', vi.fn((url: string) => {
      if (url === '/api/admin/platform/workspace') {
        attempts++
        if (attempts === 1) return json({ error: '服务暂时不可用' }, 500)
        return json(workspaceFixture())
      }
      return json([])
    }))
    const second = render(<Studio dirty={{ current: false }} />)
    expect((await screen.findAllByRole('alert')).some(a => a.textContent?.includes('服务暂时不可用'))).toBe(true)
    await user.click(screen.getByRole('button', { name: '重试' }))
    expect(await screen.findByLabelText('技能列表')).toBeVisible()
    second.unmount()

    // Unauthorized.
    vi.unstubAllGlobals()
    vi.stubGlobal('fetch', vi.fn(() => json({ error: 'unauthorized' }, 401)))
    const third = render(<Studio dirty={{ current: false }} />)
    expect((await screen.findAllByRole('alert')).some(a => a.textContent?.includes('登录已过期'))).toBe(true)
    third.unmount()

    // Save conflict preserves unsaved edits and offers retry/reload.
    vi.unstubAllGlobals()
    stubFetch(workspaceFixture(), (url, init) => {
      if (url === '/api/admin/platform/skills' && (init?.method || 'GET').toUpperCase() === 'POST')
        return json({ error: '草稿版本已变化，请重读工作区' }, 409)
      return undefined
    })
    window.history.replaceState(null, '', '/#skills/umbrella')
    render(<Studio dirty={{ current: false }} />)
    const rules = await screen.findByLabelText('技能规则')
    await user.clear(rules)
    await user.type(rules, '未保存的新规则内容')
    await user.click(screen.getByRole('button', { name: '保存草稿' }))
    expect((await screen.findAllByRole('alert')).some(a => a.textContent?.includes('草稿版本已变化'))).toBe(true)
    expect(screen.getByLabelText('技能规则')).toHaveValue('未保存的新规则内容')
    expect(screen.getByRole('button', { name: '重新读取' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '重试保存' })).toBeInTheDocument()
  })

  it('restores a frozen task from a deep link and keeps device evidence reachable', async () => {
    const calls = stubFetch()
    const user = userEvent.setup()
    window.history.replaceState(null, '', '/#tests/task-umbrella')
    render(<Studio dirty={{ current: false }} />)
    expect(await screen.findByRole('heading', { name: 'task-umbrella' })).toBeVisible()
    expect(await screen.findByText(/回归用例/)).toBeVisible()
    expect(calls.some(c => c.url === '/api/admin/platform/tasks/task-umbrella')).toBe(true)
    const diagnostic = screen.getByLabelText('诊断证据')
    await user.click(within(diagnostic).getByText(/诊断：历史报告、设备回执与端侧证据/))
    await user.click(within(diagnostic).getByRole('button', { name: '读取设备回执' }))
    const device = await within(diagnostic).findByText(/PHB110/)
    await user.click(device)
    expect(within(diagnostic).getByText('候选绘制 0 ms')).toBeVisible()
    expect(within(diagnostic).getByText('用户选择 680 ms')).toBeVisible()
    expect(within(diagnostic).getByText('启动请求已受理 未采集')).toBeVisible()
  })

  it('opens the new skill form on click and #skills/new without fetching /skills/new, then transitions after save', async () => {
    const createdSummary = skillSummary({
      id: 'commute-tip', revision: 1, activeRevision: null, range: 'weather', name: '通勤提醒',
      description: '出门前提醒天气', instructions: '结合通勤时间提醒降雨', bindings: [], examples: [],
      status: 'draft', bindingCount: 0, exampleCount: 0,
    })
    const createdDetail = {
      summary: createdSummary,
      revisions: [createdSummary],
      activeRevision: null,
      impacts: [],
      tests: {},
      lastRun: {},
    }
    let created = false
    const calls = stubFetch(workspaceFixture(), (url, init) => {
      const method = (init?.method || 'GET').toUpperCase()
      if (url === '/api/admin/platform/workspace') {
        const base = workspaceFixture()
        return json(created ? { ...base, skills: [...base.skills, createdSummary] } : base)
      }
      if (url === '/api/admin/platform/skills' && method === 'POST') {
        created = true
        return json(createdDetail)
      }
      if (url === '/api/admin/platform/skills/commute-tip' && method === 'GET') {
        return json(createdDetail)
      }
      if (url === '/api/admin/platform/skills/new' && method === 'GET') {
        return json({ error: '技能不存在' }, 404)
      }
      return undefined
    })

    const user = userEvent.setup()
    const first = render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '＋ 新建技能' }))

    expect(await screen.findByRole('heading', { name: '新建技能' })).toBeVisible()
    expect(screen.getByLabelText('技能 ID')).toBeVisible()
    expect(window.location.hash).toBe('#skills/new')
    expect(calls.some(c => c.url === '/api/admin/platform/skills/new')).toBe(false)
    expect(screen.queryByText('技能不存在')).toBeNull()

    await user.type(screen.getByLabelText('技能 ID'), 'commute-tip')
    await user.type(screen.getByLabelText('技能名称'), '通勤提醒')
    await user.type(screen.getByLabelText('技能规则'), '结合通勤时间提醒降雨')
    await user.click(screen.getByRole('button', { name: '保存草稿' }))

    expect(await screen.findByRole('heading', { name: '通勤提醒' })).toBeVisible()
    expect(window.location.hash).toBe('#skills/commute-tip')
    expect(screen.queryByLabelText('技能 ID')).toBeNull()
    first.unmount()

    // Direct navigation / refresh on #skills/new also opens the creation form.
    window.history.replaceState(null, '', '/#skills/new')
    render(<Studio dirty={{ current: false }} />)
    expect(await screen.findByRole('heading', { name: '新建技能' })).toBeVisible()
    expect(screen.getByLabelText('技能 ID')).toBeVisible()
    expect(calls.some(c => c.url === '/api/admin/platform/skills/new')).toBe(false)
  })

  it('creates a custom-range skill with declarative routing keywords and exclude terms', async () => {
    let savedBody: Record<string, unknown> | null = null
    const createdSummary = {
      id: 'amap-nearby', revision: 1, activeRevision: null, range: 'nearby_qa', name: '周边美食问答',
      description: '高德周边美食', instructions: '简短口语推荐周边美食', bindings: [],
      builtin: false, examples: [], scope: 'llm', status: 'draft', bindingCount: 0, exampleCount: 0,
      routing: { keywords: ['推荐美食', '有什么好吃的'], excludeKeywords: ['做法'], allowFollowUp: false },
    }
    const createdDetail = {
      summary: createdSummary, revisions: [createdSummary], activeRevision: null, impacts: [], tests: {}, lastRun: {},
    }
    stubFetch(workspaceFixture(), (url, init) => {
      const method = (init?.method || 'GET').toUpperCase()
      if (url === '/api/admin/platform/skills' && method === 'POST') {
        savedBody = JSON.parse(String(init?.body || '{}'))
        return json(createdDetail)
      }
      if (url === '/api/admin/platform/skills/amap-nearby' && method === 'GET') {
        return json(createdDetail)
      }
      return undefined
    })

    const user = userEvent.setup()
    render(<Studio dirty={{ current: false }} />)
    await screen.findByLabelText('技能列表')
    await user.click(screen.getByRole('button', { name: '＋ 新建技能' }))

    await user.type(screen.getByLabelText('技能 ID'), 'amap-nearby')
    await user.type(screen.getByLabelText('技能名称'), '周边美食问答')
    await user.selectOptions(screen.getByLabelText('适用范围'), '__custom__')
    await user.type(screen.getByLabelText('自定义范围标识'), 'nearby_qa')
    await user.type(screen.getByLabelText('触发关键词（逗号或换行分隔）'), '推荐美食，有什么好吃的')
    await user.type(screen.getByLabelText('排除关键词（命中时不触发）'), '做法')
    await user.click(screen.getByLabelText('允许同会话追问继承'))
    await user.type(screen.getByLabelText('技能规则'), '简短口语推荐周边美食')
    await user.click(screen.getByRole('button', { name: '保存草稿' }))

    expect(await screen.findByRole('heading', { name: '周边美食问答' })).toBeVisible()
    expect(savedBody).toMatchObject({
      id: 'amap-nearby',
      range: 'nearby_qa',
      routing: { keywords: ['推荐美食', '有什么好吃的'], excludeKeywords: ['做法'], allowFollowUp: false },
    })
  })
})

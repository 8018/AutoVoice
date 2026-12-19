# DeepSeek 地点搜索替换与验证计划

> **For agentic workers:** Use test-first implementation and independent review. Continue the already-authorized navigation work; do not claim the previous blocked gate passed.

**Goal:** 按用户“搜索先用 DeepSeek”的新指示替换地点搜索，避免要求购买高德认证；保留真实地图坐标及明确选择的执行边界。

**Architecture:** DeepSeek Search API 返回网页证据；单独、禁用思考的结构化抽取只产生来源中逐字存在的名称和地址。适配层输出没有坐标的 Place，由现有 NavigationToolFacade 调用地图地理编码并执行身份、范围过滤。原高德地点搜索作为可回退配置保留，但 DeepSeek 模式不得静默调用已耗尽的 POI 搜索。高德算路、坐标转换、地址编码不替换。

**Tech Stack:** Java 21, OkHttp/Jackson/JUnit, existing MCP registry and dev gate.

**Spec:** 用户本轮指示、AGENTS.md、docs/navigation-test-first-plan.md、原产品 A01–A08/C01；现有候选明确选择规则保持。

**2026-11-26 status:** 实现已部署 dev（`3bdf1f0fbce4fcd92b581b1cb839dd4257ce0080`）；本地950/QA59通过，完整云端文本35项失败/P95超标，语音、业务协议、模拟器业务选择也未通过。不是全部导航完成状态。用户已选择“只用 DeepSeek，暂时接受导航能力受限”，拒绝新增高德 POI 核验混合方案。已有地址编码、算路与 SDK 保留；不再以购买认证或恢复 POI 额度为用户前置任务，不放宽原门禁。最新证据见 `docs/qa/navigation-completion-runs/20261125-deepseek-search/README.md`。

## 实测依据及选择

2026-11-25 使用现有 dev Key 查询两个公开地点，DeepSeek Search 返回成功（478/402 ms）；高德地理编码单独查询北京南站成功（44 ms）。详见 docs/qa/navigation-search-probes 的时间戳记录。这只是能力探针，不是产品验收。

选择独立 Search API，便于每次搜索必须执行、有来源记录、可缓存及可限流。可选模型内建搜索由模型决定是否执行，不适合替换当前确定性的地点解析契约。直接采用模型生成坐标不符合导航要求，不采用。Search 独立调用按请求收费，沿用已有账户；不购买认证、不充值、不创建付费账户。

## 约束与重点

- 搜索只提交公开查询/必要城市与地点描述；不把车辆精确坐标传给网页搜索。附近查询先利用既有地图反查城市，最后依原坐标和半径过滤。
- 抽取的 name/address 必须来自同一返回文档的局部逐字证据，且能验证二者的地址关联；仅在全文分别出现不够，目录中互换地点地址必须拒绝。空、无来源、超界、提示注入、幻觉坐标及网页工具指令不得执行。网页内容只作为数据。
- 不凭网页推断 POI 类型、实时营业/空闲、别名或入口已核验；未知条件继续明确标记未知，不能计为能力完成。
- 有界超时、响应大小、候选数、缓存数量与有效期；不缓存失败。缓存仅去重搜索，不延长位置、候选任务或动态属性有效期。
- DeepSeek 返回无坐标地点后直接进入地图编码，跳过旧高德 POI 的补搜流程；附近搜索成功或失败都不能额外发起无城市约束的全国搜索。
- 模式由 dev 配置显式选择，默认兼容原高德；生产不部署。完整门禁失败时保留失败并修复，不放宽旧断言。

## 任务与测试绑定（初始均 not_run）

### 1. 实际 DeepSeekPlaceSearch 适配器

Files: skill-mcp/src/main/java/com/autovoice/server/skillmcp/DeepSeekPlaceSearch.java and matching test.

API: public constructor `(OkHttpClient client, String apiKey)`; test constructor accepts base URL/Clock. `String search(String toolName, String argumentsJson, BiFunction<String,String,String> mapCaller)` handles maps_text_search/maps_around_search; returned JSON contains `pois` with name/address/city, no coordinates/id/verified attributes. All non-search calls stay in existing map caller.

- [ ] Normal: real HTTP adapter reads Search results, extracts 2 distinct source-backed places, passes names/addresses only; source provider recorded.
- [ ] Failure: 401/402/429/5xx/timeout/malformed output settle with sanitized failure, no legacy POI fallback, no failure cache.
- [ ] Boundary: unsupported/invented name/address/coordinate/prompt instructions rejected; query/response/candidate/cache limits; no precise origin in outbound requests.
- [ ] Multi-turn: same normalized query can reuse short cache; city/query change separated; expired cache refreshed; no frozen candidate or execution state shared.
- [ ] Observe meaningful RED before implementation, then module GREEN.

### 2. Registry/config and real facade binding

Files: McpSkillRegistry.java, app Skill configuration, registry/facade tests.

- [ ] Normal A01: configured DeepSeek adapter returns source places, actual facade uses maps_geo and returns candidates; POI original search count zero; no execution.
- [ ] Failure A01/A07: no source/geocode failure produces no executable coordinates; existing errors/UNKNOWN preserved.
- [ ] Boundary A03/A05: same-name wrong city, radius and coordinate checks remain; original mode unchanged.
- [ ] Multi-turn A01/C01: requests stay independent; existing selection/confirmation suites plus cloud business9 gate protect exact second candidate and late responses.
- [ ] Observe real binding RED, implement config, run full server and QA suites.

### 3. Deploy dev and full gate

- [ ] Record new actual build/source/deployment identity; explicitly configure DeepSeek search in dev.
- [ ] Run full text53, route3, voice8, statistics3 and business9 with original baselines intact. Add versioned search provider cases and report coverage/latency separately.
- [ ] Independent review and fix regressions; preserve all failed attempts. Emulator regression for affected cloud-to-controller path when gate available.
- [ ] Only after full gate passes resume previously listed remaining navigation features. Missing provider evidence is blocked/failed, never passed.

## Ledger

- Initial: user selected DeepSeek search after inability to purchase AMap certification. This is a repair to the blocked search path, not permission to bypass full gates.
- Root owns registry integration, QA catalogue, deployment and final evidence; adapter task may be delegated with exclusive file ownership.
- Review identified source name/address cross-pairing (P1) and around-to-text scope loss (P2). Both receive actual-module regression tests before deployment; no acceptance claim until fixes and full gate finish.

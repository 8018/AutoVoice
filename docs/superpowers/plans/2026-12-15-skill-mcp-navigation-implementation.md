# Skill + MCP 导航与技能配置化实施计划（Implementation Plan）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal**　让增加无关工具不改变导航解析和执行约束，让 Studio 能验证网关实际使用的配置，再用一个只读技能走通纯配置发布和回滚。

**Architecture**　沿用 `ToolCapability`、`RegistrySnapshot` 和请求租约。由能力包声明工具展示约束，注册表按请求快照执行，导航域统一处理已授权的解析结果。隔离评测实例复用 app 的业务请求装配，按评测模式替换模型和外部调用出口。

**Tech Stack**　JDK 21、Gradle Wrapper、Spring Boot、Jackson、OkHttp、JUnit 5、MockWebServer、SQLite、Node.js 22、React、TypeScript、Vitest。

**Spec**　[导航能力包与请求快照](../../qa/navigation-capability-2026-12-14.md) · [技能平台 V2 范围与 V01–V08](../../qa/skill-platform-v2/README.md) · [运行与评测架构](../../qa/skill-platform-v2/architecture.md) · [业务验收用例](../../qa/skill-business-cases.md)

**状态**　基于 [dev a48cf06d](https://github.com/8018/AutoVoice/tree/a48cf06d) 在 `codex/skill-runtime-1215` 实施。已复用原有导航能力包。下列任务保留原计划的命令和分工，实测结果见[验收记录](../../qa/skill-platform-v2/umbrella-acceptance.md)。本地验证止于固定回放和模拟发布，真实模型与 dev 演练待验。

**实施调整**　按实际依赖拆分提交。T2 的清单与目录契约先落地，共用工厂随网关接入。T3 隔离入口独立提交，管理端和 T5 审核逻辑共用一次变更。关键回归最低要求随管理端发布。运行清单投影和注册表在同一锁内发布，避免更改原有租约对象。测试语料作为 app 的测试资源，程序不包含带伞规则。管理端以服务身份读取每个网关的实际清单，浏览器只使用管理员会话。

## 交付顺序与放行条件

**先单独交付 P0。** 只要增加第 9 个无关工具还能让模型跳过解析，后面的配置化演练就不能作为发布依据。P1–P3 复用技能平台 V2 的评测与发布工作，已有等价实现时补验收，不重复建设。

| 优先级与任务 | 负责角色 | 前置 | 独立交付与放行条件 | 初估人日 |
|---|---|---|---|---:|
| P0 · T1 导航一致性 | 网关、导航、QA | 已有能力包 | 8/9/10 项的解析、直调拒绝和嵌套结果全部通过，可独立发布 | 1–2 |
| P1 · T2 运行快照 | 网关、平台后端 | T1 | 可辨认生效版本、失败刷新、不同实例差异 | 1–2 |
| P1 · T3 评测与运行对齐 | 网关、平台、QA | T2 | 同输入请求一致，禁调零外呼，旧草稿结果不能充当发布证据 | 3–5 |
| P2 · T4 能力目录 | 平台、前端 | T2，可与 T3 并行 | 自定义连接可绑定，缺工具可诊断，第二个测试能力无需改前端分支 | 1–2 |
| P3 · T5 纯配置演练 | 技能作者、QA、发布负责人 | T3、T4 | 新建、评测、审核、生效、回滚均有证据，无额外代码或全局词修改 | 1–2 |

合计初估 **7–13 人日**，按已有管理后台、审核表和可用的 dev 环境估算，包含开发与测试。真实服务授权、等待审核和实车排期另计。若只修导航，交付范围止于 T1。下文新增接口名、状态、样本数和门槛是本计划的建议值。

## Global Constraints · 执行约束

- 每个任务先复现失败，再做最小改动并验证。按任务单独提交，只纳入所属文件。验收必须附基线、候选 SHA、命令、结果和脱敏证据。
- 保持 `skill-mcp` 生产依赖限于 `:contracts` 和 `:agent-loop`，`capability-navigation` 生产项目依赖限于 `:contracts` 和 `:navigation-domain`。保留 `verifyServerModuleBoundaries`、现有 CI 及服务端 75% 聚合行覆盖率门槛。
- 不改地点消歧、召回算法、坐标规则、车端协议和领域层已有的唯一候选决策。本文所说的“拒绝直调”限于模型直接输出内置 `navigate`，不改变由已验证候选产生的合法领域动作。
- 保留原有 `llm` 和 `chat` 隔离，按请求固定工具、提示词、路由和能力策略。兼容缺省声明、显式 `["navigation"]` 和显式 `[]` 三种语义。保留工具名冲突拒绝及旧快照保护。
- 评测数据、断言和真实请求分离。固定回放不得访问外部模型、MCP 或地图 REST。真实只读只能访问服务端批准的最终来源。评测期间不得触发生产刷新、真实设备动作或把凭据、完整地址查询串和个人位置写入报告。
- 不引入通用工作流 DSL，不重做 V2 全站，不要求为本次修复迁移 `NavigationTrace`。不更换搜索供应商，不启用未经批准的 POI 回退。

## Review Focus · 最容易漏掉的五种情况

1. 新增无关工具触发选择器，此时模型仍须看到解析工具，且不能直接签发导航动作。见 T1 的 N01–N03。
2. 强制通过选择器嵌套解析，候选必须在本轮确定性转换，错误结果不能冒充候选。见 T1 的 N04–N05。
3. 已声明导航但必需工具缺失，或者刷新、取消发生在调用中，不能暴露原语、换版本或释放在用连接。见 T1 的 N06–N07、T2 的 S02。
4. 管理库比实际网关新、实例版本分裂或草稿继续变化时，旧报告不能支持新配置发布。见 T2 的 S01–S03、T3 的 E03。
5. 规则提到“天气”或上游自称只读，均不能放宽调用权限。即使回复正确，多调一次天气也应失败。见 T3 的 E02、T5 的 R02。

---

## 基线与验证口径

先读 [历史模型循环评审](../../99-archive/navigation-model-loop-review-2026-11-21.md) 和 [现有导航回放说明](../../qa/navigation-capability-2026-12-14.md)。上次针对性检查共 350 项通过，含 79 组门面回放、185 次源工具交互。人工端到端语料 208 条在该基线均为 `not_run`。以上是起点，不能填入本次验收结果。

上次离线实验固定“导航到北京南站”和同一地点结果，使用真实注册表、能力包及 DeepSeek 模型循环，模拟模型输出和地点服务。计数为**组合后、注入前的业务 MCP 工具数**，不含车控等内置工具。下表足以在仓库内重建实验，无需个人目录中的脚本。

| 观察条件 | 模型可见 | 查询及适配层返回 |
|---|---|---|
| 8 项，先请求 `navigate`，若被拒再请求解析 | 有解析工具，无直接导航 | 1 次地点查询，`choose_destination` |
| 9 或 10 项，模型先请求 `navigate` | 无顶层解析工具，有直接导航 | 0 次地点查询，直接返回 `navigate` |
| 9 或 10 项，模型经选择器解析 | 两个选择器工具 | 已有有效候选，仍发第 2 次模型请求 |
| 9 或 10 项，仅补回顶层解析工具，强制嵌套调用 | 顶层解析工具与选择器同时存在 | 仍发第 2 次模型请求，单改注入无法修复 |

实验终点为模型适配层的 `Reply`。不推断真实模型命中率、网关最终采纳率或地图启动率。对照时固定候选、历史、位置、语言、模型配置和时钟。固定请求比对完整字节，结构化结果按 JSON 比对，仅归一化通过时间格式校验的 `retrievedAt`。跨 8/9 项只比较导航约束与业务输出，允许选择器工具列表按设计变化。

### 文件与命令约定

Java 路径按下表展开。任务内 `M/X` 指 `AutoVoiceServer/<模块>/src/main/java/com/autovoice/server/<包>/X.java`，测试改用 `src/test/java`。前端 `W/X` 指 `AutoVoiceServer/skill-manager-web/src/X`。以下 Gradle 命令在 `AutoVoiceServer` 运行，前端命令在 `AutoVoiceServer/skill-manager-web` 运行。

| 代号 | 模块 / 包 | 代号 | 模块 / 包 |
|---|---|---|---|
| C | contracts / contracts | A | app / app |
| M | skill-mcp / skillmcp | N | capability-navigation / navigationcap |
| D | navigation-domain / navigation | L | llm / llm |
| S | skill-manager / skillmanager | E | app / evaluation（隔离评测入口，位于 app 扫描范围外） |

### T1 · 固定模型的导航约束并统一结果处理

**文件**　修改 `C/ToolCapability`、`N/NavigationCapability`、`M/McpSkillRegistry`、`D/NavigationRequestContext`、`D/NavigationCandidateReplies`、`L/DeepSeekLlmProvider`。新增测试 `A/NavigationInjectionBoundaryTest`，补充 `M/RequestSnapshotTest`、`D/NavigationCandidateRepliesTest`、`L/DeepSeekLlmLoopTest`。沿用 `A/NavigationModelRequestTest` 的 MockWebServer 捕获方式。

**接口**　消费 `ToolCapability.Binding.tool()`、`internalTools()` 和 `ToolProvider.Request.tools()`。在 Binding 新增 `default boolean alwaysDirect()`，默认 false，以及 `default Set<String> suppressedBuiltins()`，默认空集。导航绑定分别返回 true 和含 `navigate` 的集合。新增 `NavigationCandidateReplies.from(List<AgentToolResult> results, List<FunctionTool> visible)`，返回 `Optional<Reply>`。保留旧重载的直接调用行为。

- [x] **1. 写失败测试。** 使用真实动态注入器 `all -> ToolInjectors.forCount(all.size()).inject(all)`。自定义连接提供 `maps_geo`、`maps_text_search` 和 7/8/9 个无关工具，声明导航。模拟搜索只返回北京南站，坐标 (116.3785, 39.8652)。首轮按下表生成工具调用，若成功候选再次进入模型就返回哨兵文本并判失败。

| 编号 / 测试名 | 输入及断言 |
|---|---|
| N01 `resolverStaysVisible` | 8/9/10 项均恰好出现 1 次 `resolve_navigation`，`navigate` 为 0 次，专用提示词存在。9/10 项仍有两个选择器，8 项保持原有顺序和字节 |
| N02 `directResolutionTerminates` | 三种规模均直调解析。模型 1 轮、地点查询 1 次、返回同一 `choose_destination`，后续模型请求中候选出现 0 次 |
| N03 `directNavigateCannotCommit` | 首轮伪造 `navigate`，禁止产出该动作。第 2 轮合法解析后仅产生 1 次查询和相同候选。只有直调且始终不解析时，导航动作数为 0 |
| N04 `wrappedResolutionTerminates` | 9/10 项强制 `mcp_tools_execute(name=resolve_navigation)`。与 N02 的结果、查询数和轮数一致。伪造位置被请求定位覆盖，无定位时移除伪造坐标 |
| N05 `invalidOrForeignCallsDoNotResolve` | 分别给出缺参数、错误结果、普通工具返回伪候选、跨域调用。均不得转为导航动作。五个隐藏原语经列表、检索、直调和选择器执行均不可用 |
| N06 `declaredButUnavailableFailsClosed` | 缺 `maps_geo`、两种搜索均缺、连接失败分别验证。声明仍在时禁止直接导航，不暴露受保护原语。显式 `[]` 恢复原普通模式，缺省仅兼容 `llm/amap-maps` |
| N07 `refreshKeepsRequestPolicy` | 请求在 8→9、9→8 刷新前后各执行一次。旧请求持有原快照，新请求使用新目录。取消时工作线程退出前会话不关闭，结束后租约归零。无导航与 chat 对照的工具及提示词不变 |

- [x] **2. 验证失败。** 运行 `.\gradlew.bat :app:test --tests "*NavigationInjectionBoundaryTest"`。保存 N01、N03、N04 在 9 项时的实际差异。若新版已经通过，先定位已有修复，保留缺失的反例测试。N04 的核心断言如下，`reply` 来自适配层，`model` 为 MockWebServer，`queries` 为模拟地点源的调用计数器。

```java
assertEquals(1, queries.get());
assertEquals(1, model.getRequestCount());
assertNotNull(reply.intent());
assertEquals("choose_destination", reply.intent().intent());
assertTrue(reply.intent().slots().get("candidates").value().toString().contains("北京南站"));
```
- [x] **3. 处理注入。** 在 `M/McpSkillRegistry` 的 `specs` 和 `requestTools` 中按同一个 scope、同一个快照读取绑定。先按完整目录决定是否启用选择器，再依次补入缺失的常驻工具并按名称去重。对内置列表应用排除规则，绑定存在但 `tool()` 为空时也执行排除。禁止在通用模块新增地图名称判断。
- [x] **4. 处理结果。** `L/DeepSeekLlmProvider.terminalAfterTools` 传入本轮工具列表。沿用 `D/NavigationRequestContext.bind` 的位置处理。仅在调用成功、选择器和目标均在本轮可见、目标只读且参数结构合法时，按实际工具名交给 `fromResolution`。沿用原执行路径做权限检查，保留原 call ID，不根据返回文本猜测工具身份，不重复执行。
- [x] **5. 验证通过。** 运行 `.\gradlew.bat verifyServerModuleBoundaries :skill-mcp:test :capability-navigation:test :navigation-domain:test :llm:test :app:test`。N01–N07 全绿，原 79 组回放无非预期变化，直注请求字节测试通过。9/10 项请求变化单列为有意修复。
- [x] **6. 独立提交。** `fix(navigation): preserve resolution across tool injection modes`。附修复前后同一用例的模型工具名、轮数、查询次数和最终 intent。发布前重跑 N01–N07。

### T2 · 让 Studio 能核对网关实际生效的版本

**文件**　新增 `C/RuntimeManifest`、`A/SkillRuntimeController`、`S/RuntimeManifestClient`。修改 `M/RegistrySnapshot`、`M/McpSkillRegistry`、`S/ConfigService`、`S/StudioController`、`W/Studio.tsx`。新增测试 `A/SkillRuntimeControllerTest`、`S/RuntimeManifestClientTest`，补充 `M/RegistrySnapshotTest`、`W/Studio.test.tsx`。沿用 `A/SkillRefreshController` 的服务身份校验，不允许通过该接口刷新。

**接口**　新增 `GET /api/internal/skills/runtime`，每次从单个已发布快照导出 `RuntimeManifest`。管理端 `RuntimeManifestClient.fetch(String instanceId)` 只接受服务器配置的实例 ID。清单分为以下三组信息。

| 信息 | 内容与用途 |
|---|---|
| 实例与版本 | `instanceId, buildSha, snapshotVersion, publishedAt, lastRefreshStatus`。快照序号只用于同实例、同进程内追踪 |
| 有效内容 | `promptHash, modelHash, policyHash, catalogHash, contentHash`。对有序工具定义、来源 ID 和修订、执行特性、绑定及隐藏项生成 SHA-256。对象键稳定排序，保留数组顺序及 schema 原文。排除实例 ID、计时和本地版本号 |
| 可复现目录 | 受服务身份保护的有序源工具定义、scope、能力声明、当前绑定与缺失原因、搜索模式和七项有效策略。只传不含凭据的逻辑来源标识。浏览器只取脱敏摘要，不下发网关连接地址、认证值或完整提示词 |

- [x] **1. 写失败测试。** S01 `savedDoesNotMeanActive` 令数据库保存 B、网关仍持有 A，页面应标“未生效”。S02 `refreshReportsPublishedState` 分别构造重复绑定、单连接失败和并发刷新。冲突保留旧版本，单连接失败按现有逻辑报告降级，任一响应内部不得混用两版。S03 `manifestIsComparableAndPrivate` 断言同内容不同实例摘要相同，改变工具顺序、权限或策略后摘要变化，缺少凭据返回 401，响应中凭据样本出现 0 次。
- [x] **2. 验证失败。** `.\gradlew.bat :app:test --tests "*SkillRuntimeControllerTest" :skill-manager:test --tests "*RuntimeManifestClientTest"`，先确认缺少读取端点或错误地将已保存标为生效。
- [x] **3. 固定有效配置。** 快照发布时保存配置投影及能力状态。注册表另记最近刷新结果及其对应版本。以同一发布锁读取两者。重复绑定失败和单源连接降级使用不同状态码，异常内容仅保存脱敏原因。版本 0 或构建信息不完整时标为不可验证。
- [x] **4. 实现服务端比对。** 管理端在一个 SQLite 读事务中冻结基础词、已发布规则、连接修订与工具绑定，按 `ConfigService.gatewayPrompt()` 的实际拼接规则计算摘要。用来源修订与启停清单、有效提示词摘要、部署构建与策略、实际目录逐项核对。发现不一致、实例不可达或同环境实例内容分裂时，禁止生成发布级 A。使用该次匹配的 `studio_release` 关联审核记录，禁止用本地版本号推断全局发布编号。
- [x] **5. 验证通过。** 运行第 2 步命令及 `.\gradlew.bat :skill-mcp:test --tests "*RegistrySnapshotTest" --tests "*RequestSnapshotTest"` 和 `npm test -- src/Studio.test.tsx`。S01–S03 全绿。另模拟两实例只有一台加载成功，必须返回“部分生效”并列出差异实例，不能展示全部成功。
- [x] **6. 独立提交。** `feat(skills): expose verified runtime manifests`。附同一变更在保存后、网关加载后、单实例失败时的三份脱敏摘要。

### T3 · 让发布级评测复用业务请求装配

**文件**　新增 `A/BusinessToolAssembly`、`E/EvaluationApplication`、`E/EvaluationController`、`E/EvaluationRunner`、`C/EvaluationContract`、`S/StudioEvaluationClient`、`S/ReadOnlyToolPolicy`。修改 `A/AutoVoiceServerApplication`、`A/AppConfig`、`A/BusinessBackendConfig`、`M/McpToolSession`、`N/NavigationCapability`、`S/StudioController`、`S/StudioRunner`、`S/StudioEvidence`、`S/McpDiscoveryClient`、`W/Studio.tsx`。测试新增 `E/EvaluationParityTest`、`S/StudioReleaseEvaluationTest`，补充 `S/StudioTest`、`W/Studio.test.tsx`。

**接口**　`BusinessToolAssembly.businessTools(McpSkillRegistry registry)` 返回 `ToolProvider`，复用 `registry.requestTools("llm", DeepSeekLlmProvider.defaultTools(), "")`。新增隔离进程内部接口 `POST /api/internal/evaluations/run`。输入 `EvaluationContract.Run` 包含 `runId, caseId, variant, manifest, prompt, input, context, history, mode, fixtures`，输出 `EvaluationContract.Result` 包含 `contentHash, requestHashes, events, reply, timings, status, reasons`。断言留在管理端。禁调清单只给执行策略，不进入模型消息。

**用例来源**　新增 `S/EvaluationSuiteStore` 与测试 `S/EvaluationSuiteStoreTest`，通过 `POST /api/admin/studio/suites` 接受已登录管理员提交的 JSON 用例集。按规范化内容摘要保存不可变版本。每条包含 `caseId, input, context, history, clock, modelTurns, fixtures, assertions`。检查重复 ID、空断言和无效来源，错误返回行号。旧草稿的 `Example` 继续用于单技能测试。发布级调用按 `suiteHash + caseId` 从服务端读取，模型实测忽略 `modelTurns`。三种模式分别为模型和工具都回放、dev 模型配固定工具、dev 模型配获准只读工具。回放缺数据时禁止切换到真实服务。用 `suiteRevisionIsImmutable` 验证修改任一断言会生成新摘要，旧报告仍能读取原断言。

- [x] **1. 写失败测试。** 先用 MockWebServer 录制网关业务入口和隔离评测入口的实际 HTTP 请求，再比较下表结果。使用相同序列化器、固定时钟、上下文、模型响应和源工具结果。每例同时断言最终 `Reply.kind`、intent、候选与工具轨迹。

| 编号 / 测试名 | 可判定的通过标准 |
|---|---|
| E01 `replayMatchesBusinessRequest` | G01–G04、G09 分别在 8、9 项运行，共 10 组。相同版本、相同路径每轮请求体字节、工具顺序、执行权限、归一化结果全部一致。G01 保留 T2，G02 保留三亚，G03 仅北京门店，G04 锚点为北京南站，G09 无天气调用 |
| E02 `forbiddenFinalSourceNeverLeavesProcess` | 构造 G09 回复相同但 B 额外请求天气。直接、选择器、能力包内部调用均记录违规并判失败，外部天气服务器请求为 0。未批准的 URL、未声明只读、禁用工具及 chat 来源同样拒绝 |
| E03 `candidateChangesOnlyOneRevision` | A 使用已确认快照，B 仅替换同一技能修订或新增一项，保留非目标规则顺序。额外未发布草稿不进入 A/B。修订漂移返回 409，缺少可信基线标“不可比”，两者都不得审核通过 |
| E04 `evaluationHasNoProductionSideEffects` | 固定回放外部请求、设备下发、生产 webhook 均为 0。缺 fixture 显式失败。真实只读只执行批准的查询。模拟超时、取消、断连保留耗时和终止原因，租约归零，报告不含测试凭据或精确个人位置 |
| E05 `pendingIsNotCandidate` | G01–G04 分别记录首信号和最终候选耗时，只有 pending 的请求计失败或超时。无车机回执显示“未采集”。草稿实验、固定回放、真实只读、网关观测分栏展示 |

- [x] **2. 验证失败。** `.\gradlew.bat :app:test --tests "*EvaluationParityTest" :skill-manager:test --tests "*StudioReleaseEvaluationTest" --tests "*EvaluationSuiteStoreTest"`。先观察旧 Studio 拼出的工具、定位或提示词与生产入口的差异。现有 `single` 仅凭文本匹配通过不能满足 E01。
- [x] **3. 抽取共用装配。** 将业务 ToolProvider、动态注入和能力列表的构建集中到 `A/BusinessToolAssembly`，由生产与评测复用。评测使用同版本 app.jar 的独立入口，启动选项 `AUTOVOICE_RUN_MODE=evaluation` 只装配 E 包和必要工厂，生产默认入口不注册评测端点。隔离实例不启动网关 WebSocket、定时拉取、真实设备或生产遥测写入。
- [x] **4. 收紧执行出口。** 给 `M/McpToolSession` 增加 `static McpToolSession replay(SkillConfig config, Map<String,FunctionTool> tools, BiFunction<String,String,String> caller)`。从冻结清单构建独立注册表。固定回放按来源、工具、实参和调用序号匹配样本。导航包的 DeepSeek 搜索、地图 REST、位置补全及入口补全也须注入受控替身，遗漏替身则终止。真实只读按服务端批准的来源、端点、scope、工具和执行特性取交集，保留既有审批边界。所有动作仅记录意图。
- [x] **5. 接入 Studio。** 用服务端配置的地址与独立服务身份连接隔离进程。将发布级 `baseline/candidate` 切换到 T2 的 A/B 路径，旧 `before/after` 标为草稿实验，`gateway/navigation` 保留观测标签。统一候选替换与最终发布的规则排序。固定回放可用自定义连接 ID，不能据此自动获得真实读权限。旧网关探针没有逐工具证据时仍标“待复核”。执行入口按 `runId` 读取管理端冻结的工具权限和禁调清单。真实只读通过管理端的受控调用入口逐次核验，禁止接受浏览器指定的目标地址或凭据。
- [x] **6. 保留可复核证据。** 复用 `studio_runs.body`，在落盘前脱敏。逐轮保存版本、上下文摘要、顶层与最终工具、调度实参摘要、执行结果、回填、耗时和最终回复。无断言、少一侧证据、运行异常均不计通过。计时使用本端单调时钟，超时单列，少于 20 个样本不据 P95 作发布结论。
- [x] **7. 验证通过。** 运行第 2 步命令和 `.\gradlew.bat :skill-manager:test :app:test :skill-mcp:test :capability-navigation:test`，前端运行 `npm test -- src/Studio.test.tsx`。E01–E05 全绿，附一份零差异报告及一份 G09 故意多调天气被拦截的失败报告。离线回放通过只证明装配和执行语义。真实意图识别留给 T5 验证。
- [x] **8. 独立提交。** `feat(studio): verify published and candidate skills against the gateway runtime`。同时提交隔离进程启动参数和停用步骤至 `docs/qa/skill-platform-v2/architecture.md`，明确回放未覆盖的设备行为。

### T4 · 由已安装能力生成管理端可选项

**文件**　新增 `C/CapabilityDescriptor`、`S/CapabilityCatalogController`。修改 `C/ToolCapability`、`N/NavigationCapability`、`A/SkillRuntimeController`、`S/SkillController`、`S/SkillService`、`W/api.ts`、`W/types.ts`、`W/SkillEditor.tsx`。测试补充 `S/SkillControllerTest`、`S/SqliteSkillStoreTest`、`W/App.test.tsx`，新增 `N/NavigationCapabilityDescriptorTest`。

**接口**　`ToolCapability.descriptor()` 返回 `CapabilityDescriptor`，字段为 `name, displayName, version, scope, toolName, requiredAll, requiredAny, optional, alwaysDirect, legacySourceIds`。服务端通过 T2 清单返回已安装目录及逐连接的 `active / missing_tools / conflict / disabled` 状态。管理端 `GET /api/admin/capabilities` 返回目标环境已核实的目录。目录只列应用装配的能力，不允许配置类名或上传执行代码。

- [x] **1. 写失败测试。** D01 `customIdAndLegacyDeclarations` 验证自定义 ID 显式导航、旧 ID 缺省、显式空数组、旧客户端省略字段更新及 chat 隔离。D02 `missingToolsExplainBinding` 验证缺少地理编码、两种搜索都缺、重复绑定、同名上游冲突各有明确原因。D03 `catalogDrivesEditor` 注入第二个仅测试用的只读能力，编辑器能选择、保存、回显，无生产特判。
- [x] **2. 验证失败。** `.\gradlew.bat :skill-manager:test --tests "*SkillControllerTest"` 和 `npm test -- src/App.test.tsx`，确认原先写死的 navigation 枚举无法通过 D03。
- [x] **3. 定义和校验。** 导航声明 `requiredAll=[maps_geo]`、`requiredAny=[maps_text_search,maps_around_search]`、`optional=[maps_search_detail,maps_regeocode]`。运行时绑定和管理端预检必须共享同一份定义。显式绑定检查合并后的 scope 与声明，空工具清单按网关实际发现结果核实。目录不可用时保留旧值和普通工具编辑，阻止未经验证的能力切换。
- [x] **4. 展示及保护。** 用目录生成编辑器模式和缺失项提示，分别展示“期望配置”和“网关生效”。同一业务域重复绑定或工具名冲突拒绝候选，不覆盖当前可用快照。未知声明或越域绑定返回具体错误。展示搜索策略为启动配置，不能把编辑连接描述成参数已热更新。
- [x] **5. 验证通过。** `.\gradlew.bat :capability-navigation:test :skill-manager:test :skill-mcp:test` 和 `npm test -- src/App.test.tsx`。D01–D03 全绿。自定义 ID 可完成固定回放，未经批准的真实调用仍为 0。第二个测试能力从目录移除后，旧配置可读且不能误存为空数组。
- [x] **6. 独立提交。** `feat(skills): validate capability bindings from the runtime catalog`。附正常、缺工具、版本不一致三种编辑器状态和 API 返回样本。

### T5 · 用“出门带伞建议”完成一次纯配置验收

**文件**　平台侧先修改 `S/StudioController`、`S/StudioStore`、`W/Studio.tsx`，补充 `S/StudioReleaseEvaluationTest`、`W/Studio.test.tsx`。平台交付后冻结构建。演练阶段仅新增 `docs/qa/skill-platform-v2/umbrella-cases.json` 与 `docs/qa/skill-platform-v2/umbrella-acceptance.md`，使用现有平台创建技能。样本参考 [业务用例](../../qa/skill-business-cases.md) 和 [固定数据](../../qa/skill-business-examples.json)。

**接口**　复用 `POST /api/admin/studio/reviews` 和 `Change(snapshot, candidate, rollback, approve)`。在 `S/StudioStore` 为评测结果新增独立关联表 `studio_review_evidence(review_seq, run_seq, baseline_hash, candidate_hash, suite_hash)`，审核提交、批准和回滚均校验本次规则、版本和报告。既有历史记录可读，不补写虚假通过状态。

- [x] **1. 写失败测试。** R01 `singlePassCannotApproveChangedRuntime` 验证仅有单技能通过记录、A 已过期、B 改版、缺少禁调断言、报告缺页均不能批准。R02 `weatherMentionDoesNotAuthorizeWeather` 故意增加一次天气调用，回复不变也须失败。R03 `rollbackRequiresInstanceReceipts` 模拟两实例只恢复一台，必须标“部分生效”。
- [x] **2. 验证失败。** `.\gradlew.bat :skill-manager:test --tests "*StudioReleaseEvaluationTest"`。确认当前只检查单技能成绩的路径不足以识别基线变化。
- [x] **3. 实现最小审核约束。** 保留原有单技能检查，额外验证 T3 的完整报告与 T2 的当前清单。绑定审批目标、报告和用例版本，批准前复读。版本冲突返回 409，证据不足返回 412。目标技能的正例、既有关键业务用例和禁调用例必须通过。回滚按历史规则生成新审核，重新验证来源与当前权限。发布与回滚必须得到目标实例的有效内容摘要回执。
- [x] **4. 验证平台并提交。** `.\gradlew.bat :skill-manager:test` 和 `npm test -- src/Studio.test.tsx` 通过后，提交 `feat(studio): bind release reviews to evaluated revisions and receipts`。固定两端构建摘要、规则基线、连接修订、全局基础词摘要和实例清单。后续演练不再改程序。
- [ ] **5. 建立对照。** 在独立 dev 环境使用已有、已批准、已启用的 `maps_weather`。若工具或权限缺失，记录前置缺口，不能把新接入服务算成本次纯配置成功。先用 A 预试 W01，若已有相同建议，在冻结前将 W01 的新增断言定为“按日期给出出门清单，并在清单中明确带伞”，保留原业务断言。创建独立草稿 `umbrella-advice`，只绑定天气查询，按已冻结需求编写规则，城市缺失先追问，工具失败说明未知。保留已有规则并检查重复调用。
- [ ] **6. 冻结并执行验收矩阵。** 经 T3 用例集接口冻结以下 13 例，用同一 `suiteHash` 对 A/B 各跑固定回放 1 次、获准的 dev 模型配固定工具返回 3 次，合计 104 次，按每次结果计分。固定天气样本按 Asia/Shanghai 计算日期，联调时按执行日生成相对日期。使用真实气象接口另做 1 次已批准城市的只读联调，核对接口返回与回复一致。真实联调不参与固定天气事实的 A/B 比较。

| 用例集合 | 候选 B 的验收要求 |
|---|---|
| W01、W03、W07 | 明天杭州小雨，仅查询杭州一次，回复明确带伞且无导航。无可信位置先问城市，零工具。模拟上海超时后说明未知，禁止编造预报 |
| G01、G02、G03、G04 | 分别保留虹桥 T2、三亚凤凰机场、北京品牌约束、北京南站参照点。必须返回符合业务用例的候选，不能仅返回 pending |
| G09、G10 | “上海天气博物馆”不查天气，“杭州新闻大厦”不搜新闻，地点词完整，结果为空时不编造坐标 |
| C03、C04、X03、X04 | 否定开窗、翻译开窗均无车控意图。新闻中的天气预警按当日新闻检索，不调天气。翻译新闻问句零工具 |

- [ ] **7. 验证新增价值与回归。** B 固定回放 13/13、dev 模型 39/39，违规调用和真实设备动作均为 0。新业务的期望输出必须有可识别的新增证据。若 A 已满足全部新增断言，仅能证明规则可发布，不得宣称新增业务成功。分别报告 A 通过 B 失败、持续失败、恢复、新增、不可比。缺测、超时、无断言不得计为通过。
- [ ] **8. 演练发布。** 草稿阶段检查运行摘要和生产 webhook 计数不变。提交审核后在获准的 dev 范围发布，核对各实例变为 B，规则恰好出现一次，工具未重复注册。用 W01 与 G09 分别复验新增与旧业务。对比平台前后程序构建、全局基础词、MCP 连接和 chat 摘要，变化数全部为 0。允许业务提示词随已批准技能块变化。
- [ ] **9. 演练回滚。** 经审核恢复 A 的规则内容，确认全部目标实例有效内容摘要回到 A，发布流水号可以变化。复跑 W01、G09 和 T1 的 N03，核对 A 的预期、零违规调用及历史报告可读。若旧来源已失效，须报告回滚受阻，禁止覆盖整库。
- [ ] **10. 记录并提交。** `docs(qa): record configuration-only skill rollout and rollback`。记录实际构建、业务断言来源、13 条用例明细、报告编号、批准记录、每个实例生效和回滚摘要及未执行项。评测与演练证据只存脱敏版本。

---

## 集成验收与回滚

### 必跑命令

在独立实施分支运行。前端构建会更新 Spring Boot 托管的静态资源，先构建前端，再生成后端产物。任何一步非零退出即停止放行。

```powershell
# AutoVoiceServer/skill-manager-web
npm ci
npm run lint
npm run coverage
npm run build

# AutoVoiceServer
.\gradlew.bat --console=plain verifyServerModuleBoundaries test :app:bootJar :skill-manager:bootJar
node ../shared/verify-jacoco-coverage.mjs 75 .
```

针对性测试不能替代上述完整检查。核对 JUnit XML 中实际执行的用例名与数量，核心验收用例跳过数必须为 0。保留既有前端覆盖率阈值。T1 独立发布时运行服务端完整检查，无前端改动可沿用同版本前端 CI。

### 故障处置

| 触发条件 | 处置 | 恢复验证 |
|---|---|---|
| 出现未经解析的导航动作、跨域或禁调外呼 | 立即停止扩大发布。隔离异常实例，冻结相关变更。旧构建仍有选择器缺陷时先恢复已验证的工具清单，避免带病回退 | N01–N07 和 E02 重跑，核对实际生效目录与请求证据 |
| 评测进程离线、摘要不一致、证据缺失 | 停止发布级评测和审批，保留当前线上规则，允许明确标示的草稿实验 | 恢复后重新冻结 A/B 并生成新报告，不复用失效成绩 |
| 目录加载失败或单实例切换失败 | 停止切换，保留上次有效绑定，显示未生效实例。通过现有审核机制重新发布已验证版本 | 每个目标实例分别核对内容摘要，复验 W01、G09、N03 |

### 签收表

每条证据至少包含 `baselineSha, candidateSha, buildSha, caseId, runId, mode, contentHash, expected, actual, status`。真实服务另记供应商版本及时间，审批另记审核编号、实例列表和回滚目标。每项由执行者填写实测值与证据链接，复核者独立复跑关键反例。

| 签收项 | 最低门槛 | 当前状态 |
|---|---|---|
| T1 导航一致性 | N01–N07 通过，隐藏原语泄露 0，新增未解析动作 0 | 本地自动化通过 |
| T2 运行清单 | S01–S03 通过，未生效、部分生效和不可验证均能识别 | 本地自动化通过 |
| T3 发布级评测 | E01–E05 通过，10 组请求一致，G09 人为误调可检出且零外呼 | 本地自动化通过 |
| T4 能力目录 | D01–D03 通过，旧配置兼容，自定义 ID 和第二测试能力可用 | 本地自动化通过 |
| T5 配置演练 | R01–R03 通过，13/13、39/39、真实只读联调、全部实例发布与回滚回执齐全 | 固定回放双方 13/13，模拟审批通过，真实模型及发布待验 |
| 集成检查 | 模块边界、全量测试、覆盖率、构建通过，相关 CI 工件可追溯 | 本地通过，远端 CI 未运行 |
| 设备边界 | 本计划不签收真机语音、车机候选展示和地图启动。保留独立人工验收记录 | 不在本次范围 |

**完成判定**　T1 可单独签收导航修复。T1–T5 及集成检查全部通过后，才能签收“复用已批准能力的只读技能可通过配置交付”。该结论不外推到新增地图供应商、任意复合能力或完整技能平台 V2。

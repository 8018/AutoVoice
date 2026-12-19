> 这是早期阶段记录。现行范围只验收单网关，下文涉及多个网关的计划已取消。后续变更与验证范围见 [收尾记录](../../99-archive/qa/skill-platform-v1/closeout-2026-12-17.md)。

> 核对验收标准与收尾记录的基准。原型验证、工作树测试与 dev 试点分别保留证据。 参见 [Skill 平台 V1 验收标准](../skill-platform-ui-v1/acceptance.md)、[Skill 平台 V1 收尾验收记录](../../99-archive/qa/skill-platform-v1/closeout-2026-12-17.md)。

# Skill 平台 V1 实现状态与验收追踪

> 本文记录 **2026-12-17 当前工作树** 的实现情况，对照[需求与原型](../skill-platform-ui-v1/requirements.md)、[28 项验收标准](../skill-platform-ui-v1/acceptance.md)和[实施方案](../../superpowers/plans/2026-12-17-skill-platform-v1.md)。
> 本文件只陈述已检查的代码与离线自动化结果；**未运行真实模型、真实 MCP、真实只读联调、DEV 双实例或 Android 设备验收**。验收表不因本文件而签收。

## 结论摘要

- **后端核心（P1–P4 的离线部分）已落地并有新增测试**：统一对象与幂等迁移、确定性范围路由、共享请求装配器、技能级工具授权与二次执行检查、凭据吊销/Schema 漂移拒绝事件、服务端冻结评测任务与恢复、证据门槛、确认发布/幂等、逐实例回执与部分生效冻结、失败恢复、普通回滚候选、提示词候选、用例修订、脱敏预览、生命周期基础操作。
- **P0 文档已补齐**：[路由决策表](routing-decision-table.md)、[性能与成本基线模板](performance-baseline.md)、[DEV 试点运行手册](dev-pilot-runbook.md)。
- **P5 六页前端已接入**：`skill-manager-web/src/Studio.tsx` 与 `src/platform/*` 已接入 `/api/admin/platform`，提供技能/工具/测试与报告/发布四主入口 + 独立设置入口、技能工作台与预览、候选阻塞原因、实例回执/恢复/回滚、两类提示词候选与聊天预览；前端测试 29 项、lint、tsc 与构建通过，托管静态产物已重建。
- **旧写入口默认已封闭**：`/api/skills`（POST/PUT/DELETE/PATCH）与 `/api/config/system-prompt`、`/api/config/chat-system-prompt` 的 PUT 默认返回 409，只保留 GET/发现/内部种子逻辑；仅在显式设置 `autovoice.skill-manager.legacy-writes-enabled=true` 时为旧测试兼容开放。
- **真实环境项全部未执行**：真实 DeepSeek 复测、真实只读 MCP、真实 DEV 两实例回执、性能基线采样、A20 独立作者走查与设备证据均未采集。

## 已落地的代码位置

| 层 | 关键类 / 入口 | 说明 |
|---|---|---|
| contracts | `SkillRouter`、`RuntimeManifest`（schema v3）、`EvaluationContract.Run`（含 `trial`）、`ToolProvider.open(..., input, context)` | 确定性范围路由；清单新增 `skills/routes/grants/chatSources/chatPromptHash/releaseSeq/releaseId`；请求级授权上下文；3 轮复测轮次可追溯 |
| skill-mcp | `PlatformConfig`、`SkillRequestAssembler`、`SkillPlatformClient.fetchPlatformConfig()`、`McpSkillRegistry`、`RegistrySnapshot` | 工作台/隔离评测/网关共用装配；发布序号单调与前置摘要校验；声明/授权/漂移校验；请求级 `allowed` 与拒绝事件；selector 二次过滤；凭据即时吊销；chat 域隔离与 `exit_chat` 保留 |
| skill-manager | `SkillPlatformSchema`、`SkillPlatformModel`、`SkillPlatformStore`、`SkillManifestCompiler`、`SkillPlatformMigrator`、`SkillPlatformService`、`SkillPlatformEvaluation`、`SkillPlatformApi` | 版本化表、不可变修订、候选编译、证据门槛、任务计划/取消/派生/恢复、发布与回执、恢复/回滚、聊天验证、用例与提示词候选、生命周期 |
| skill-manager REST | `SkillPlatformController`（`/api/admin/platform/**`，仅管理员会话 cookie，`/api/skills/platform-config` 除外）、`SkillPlatformRuntimeController`（`/api/skills/platform-config`） | 见下表接口清单；`WebMvcConfig` 将 `/api/admin/platform/**` 排除出 service token 可访问范围；`ApplicationRunner` 启动时调用 `recoverTasks()` |
| app | `SkillRuntimeController`、`EvaluationRunner`、`EvaluationTrace`、`DeepSeekLlmProvider` | 网关运行清单包含平台字段并排序工具；隔离评测从清单构造 `PlatformConfig` 并校验；模型请求把当前文本与 `SessionContext` 传入 `ToolProvider.open` |
| 测试 | `contracts/.../SkillRouterTest`、`skill-mcp/.../SkillPlatformAuthorizationTest`、`skill-manager/.../SkillPlatformV1Test`、`SkillPlatformReleaseTest` | 仅离线/模拟；不替代真实模型、真实 MCP 或 DEV 证据 |

### 平台接口清单（实现快照）

- 管理员会话（`/api/admin/platform`）：`GET /workspace`、`POST /migrate`；`GET/POST /skills`、`GET /skills/{id}`、`POST /skills/{id}/duplicate`、`POST /skills/{id}/lifecycle`、`DELETE /skills/{id}/revisions/{revision}`；`GET/POST /connections`、`GET /connections/{id}/impact`、`POST /connections/{id}/import-tools`、`POST /connections/{id}/revoke`；`GET /tools`、`GET /tools/{connectionId}/{name}/revisions`；`GET/POST /prompts/{scope}`；`GET/POST /cases`、`GET /cases/{id}/history`、`POST /cases/import`、`POST /cases/{id}/archive|restore`；`POST /preview`；`GET/POST /candidates`、`GET /candidates/{hash}`、`GET /candidates/{hash}/readiness|summary`、`POST /candidates/{hash}/validate-chat`、`POST /candidates/{hash}/confirm`；`GET/POST /tasks`、`GET /tasks/{id}`、`POST /tasks/{id}/run|cancel|derive`、`GET /tasks/{id}/summary`；`GET /releases`、`GET /releases/{seq}`、`POST /releases/{seq}/refresh|retry|recover|rollback-candidate`。
- 运行时（service token）：`GET /api/skills/platform-config` 由 `SkillPlatformRuntimeController` 返回 `PlatformConfig`，供网关 `McpSkillRegistry` 和隔离评测拉取。

### 已验证的后端自动化命令与结果

- `java -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain :skill-manager:test --console=plain`：**通过**（包含新增 `SkillPlatformV1Test`、`SkillPlatformReleaseTest` 和已有 `skill-manager` 测试；其中 `RuntimeManifestClientTest` 的 schema 版本断言已随 v3 更新）。
- `:contracts:test --tests '*SkillRouterTest'`、`:skill-mcp:test --tests '*SkillPlatformAuthorizationTest'`：**通过**；此前一次 `:contracts:test`、`:skill-mcp:test` 全量也通过。
- 新增测试覆盖：迁移幂等与草稿保留、草稿/提示词保存不生效不通知、复制独立、预览路由隔离、生命周期只读/确认、用例修订/弱化最低断言拒绝/部分导入拒绝、技能级工具授权与伪造调用零外呼、导航系统路径不加载业务技能、chat 隔离、在途吊销、Schema 漂移、完整证据门槛/确认幂等/回执推进/分裂恢复/回滚兼容/吊销阻塞、篡改证据/最低用例、G09 应答相同但禁调阻塞、2/3 复测不等于通过与派生诊断、聊天验证、停用生命周期。
- `:contracts:test :skill-mcp:test :app:test`：**通过**（含新增 `PlatformEvaluationParityTest`、`SkillRuntimePlatformControllerTest`、`SkillPlatformAuthorizationTest` 等）；`:skill-manager:test` 全量通过。
- 前端在 `skill-manager-web`：`npm test`（4 个文件、29 项）、`npm run lint`、`npx tsc --noEmit`、`npm run build` 均通过，并已重建 `skill-manager/src/main/resources/static/skill-manager` 托管产物。
- **仍未运行/未采集**：真实 DeepSeek/只读评测、真实 MCP `initialize/list_tools/call_tool`、`SKILL_RUNTIME_INSTANCES` 双实例真实网关、DEV 性能基线、A20 独立作者走查与 Android 设备证据。

## A01–A28 验收追踪

状态口径：**已实现（离线）**=代码与离线测试覆盖主要路径，但仍不能替代验收表中的真实验收；**部分实现**=有代码/部分测试或存在已知缺口；**未实现/未执行**=未达到验收条件。所有项最终签收状态仍为未验收。

| 编号 | 计划阶段 | 当前实现与测试证据 | 离线状态 | 未执行 / 缺口 |
|---|---|---|---|---|
| A01 | P1 | `SkillPlatformSchema` 版本表；`SkillPlatformMigrator.migrate()` 幂等（已有 `platform_migration_v1` + 活动清单时直接返回）、复制连接/工具/草稿/历史/提示词，检测 `duplicate_tool`、`dangling_reference`、`unmappable_active_skill`、`migration_failed` 并写报告阻止切换；仅从可核实旧配置编译初始清单，`alignInitialBaselineBuild` 对齐网关构建参数。测试：`SkillPlatformV1Test.migrationIsIdempotentAndPreservesDraftsAndRejectsConflicts` | 部分实现（离线） | 同名工具/失效引用/中途失败恢复/备份恢复演练无专门自动化；异常恢复后与备份逐项对照未做 |
| A02 | P1 | 新平台 API：`saveSkill`/`saveConnection`/`importTools`/`savePrompt` 仅追加草稿或候选，不更新活动设置、不通知网关；确认后才投影并通知。旧 `/api/skills` 写方法与 `/api/config/*` PUT 默认返回 409（`legacy-writes-enabled=true` 仅作旧测试兼容）；平台新写接口测试与 `AdminAuthTest.legacyWriteEndpointsAreClosedByDefaultAndKeepLiveSettings` | 已实现（离线） | 旧测试兼容开关不是生产默认；旧读取接口/内部种子仍保留 |
| A03 | P1 | 连接/工具独立修订；`importTools` 只在描述/schema/特征变化时新增修订并返回受影响技能；`revokeCredential` 清除凭据、撤销标记、事件、投影并即刻生效；编译器检查工具修订匹配/只读/来源可用；注册表校验声明与发现 schema，漂移进入 `driftedTools` 并拒绝 `schema_drift`；同名不同源刷新拒绝保留旧快照。测试：`schemaDriftIsNeverSubstitutedAndKeepsReason`、`inFlightRequestKeepsOldSnapshotAndEmergencyRevocationStopsIt` | 部分实现（离线） | 端点变更影响列表/旧修订可解析接口、远端未声明 schema 漂移的真实进程测试、同名冲突迁移专项测试未完成 |
| A04 | P2 | `SkillManifestCompiler` 计算技能绑定→工具授予；`SkillRequestAssembler` 先过滤再注入并校验声明 schema；`McpSkillRegistry` 请求级 `allowed`、selector `mcp_tools_get/execute` 二次授权、伪造 `skillId` 拒绝、拒绝事件脱敏；伪造调用不触达 MCP。测试：`weatherRequestSeesOnlyGrantedToolAndForgedCallsNeverReachMcp`、`navigationRouteKeepsSystemPermissionsWithoutLoadingBusinessSkills`、`chatScopeIsIsolatedAndKeepsBuiltinExitTool`、`previewUsesSharedAssemblerAndRespectsRouteIsolation` | 部分实现（离线，主要路径已覆盖） | 预览与真实网关实际外发请求逐字节对照未运行；真实 MCP 外呼计数未采集 |
| A05 | P2 | 共享 `SkillRequestAssembler`（预览/隔离评测/网关），`PlatformConfig` 由运行时接口下发，`RuntimeManifest` v3 携带技能/路由/授予/提示词摘要/发布字段；`EvaluationRunner.matches` 校验平台配置字段；`SkillRuntimeController` 输出平台清单；编译器投影导航能力描述/绑定与源工具排序 | 部分实现 | 缺少工作台/隔离/网关三面同作用域逐字段一致性专项测试；app 模块全量测试未运行 |
| A06 | P2 | 请求持有 `RegistrySnapshot.Lease`，同请求所有工具回填使用打开时快照；`revokedConnections` 在每次 dispatch 实时检查（含旧租约）；平台刷新发布序号单调、前置摘要不满足保留旧快照；追问上下文从 `RequestMemory`/`TurnContext` 推导并限制同会话有效；路由器测试覆盖跨会话/过期不继承、新目标优先。测试：`inFlightRequestKeepsOldSnapshotAndEmergencyRevocationStopsIt`、`SkillRouterTest.followUpOnlyInheritsInsideValidSameConversationAndNewTargetWins`、既有 `RequestSnapshotTest` | 部分实现（离线） | 网关跨轮真实链路/分步读取混版故障注入未运行；`RequestMemory` 之外的持久路由上下文过期时间未实现 |
| A07 | P3 | `StudioEvaluationClient` 隔离执行 + `StudioRunner.grade` 统一断言；平台任务计划 replay/model；提示词/规则只在候选清单；测试用模拟评测传输覆盖 W01 通过 | 部分实现（离线） | 真实模型 W01/W03/翻译/W07/空预报及修改规则后的旧试跑归属未在真实模型执行 |
| A08 | P3 | `StudioRunner.grade` 已判禁止调用为失败（回复相同亦失败）；平台门槛将关键失败标为 `critical_failure` 阻塞；测试 `criticalForbiddenCallBlocksEvenWhenReplyMatches`（模拟结果 B 多出 `maps_weather` 调用） | 部分实现（离线） | 拦截/模拟回填两种真实隔离路径的区分展示、模型门面与来源调用计数核对、真实外呼为 0 的实机报告未归档 |
| A09 | P3 | 证据门槛：最低集覆盖（同 ID/输入/断言包含）、目标关联、基线旧侧缺正例有限例外、回滚反向例外、关键失败/禁调不可豁免、不可比/缺证阻塞；`taskSummary` 计算目标修复/保持/退化/持续失败与配对轮次并标注“未证明新增收益” | 部分实现 | 双通过/仅 A/仅 B/双失败/超时/缺证/协议不完整等全部组合未逐一自动化；回滚反向检验有代码路径但缺专门测试 |
| A10 | P3 | `platform_tasks`/`platform_task_items` 冻结计划；创建返回 ID；`runTaskNow/runTaskAsync` 持久化条目；`cancelTask` 停止后续派发且迟到结果不更新条目；`deriveFailedTask` 标记 `diagnostic` 并保留父任务；`recoverTasks` 将中断的 running 项标 `pending_verification`，重新调度 planned 项；启动 `ApplicationRunner` 恢复 | 部分实现 | 刷新/重启/取消/迟到结果/服务端恢复无完整集成测试；已测试派生任务为诊断且不能作为发布证据（`twoOfThreeModelPassesIsNotEnoughAndDerivedRerunIsDiagnosticOnly`） |
| A11 | P3 | 任务计划按用例生成双侧 replay 1 次 + model 3 次（测试 11 例=88 项，公式 N=15 时 30/90）；单技能任务单独计数；readonly 需 `AUTOVOICE_EVALUATION_ALLOW_READONLY=true` 或系统属性 `autovoice.evaluation.allowReadonly`，否则 403；预算 `maxModelTrials` 派发前拒绝；执行器缺失或健康检查失败返回 503，不静默降级 | 部分实现 | 预算/无授权/执行器不可用的专门测试未加入；Token/费用实际对账、真实只读独立记账未执行 |
| A12 | P4 | `SkillPlatformEvaluation.readiness`：最低集不可移除/弱化、目标案例关联、报告正文 SHA-256 与 `platform_run_meta` 批内一致、跨批/派生不互拼、每个 replay/model 轮次逐项通过（2/3 失败阻塞）、关键失败与禁调阻塞、未知变更类型阻塞；确认接口要求 `confirmed=true`；测试 `fullEvidence...`、`gateBlocksMissingMinimumCoverageTamperedEvidenceAndIncompleteTrials`、`twoOfThree...`、`criticalForbidden...` | 部分实现（离线，门槛主路径较完整） | 直接 HTTP 提交确认被拒的集成断言、同 ID 弱化/缺目标关联/混批等逐场景独立测试仍可补充 |
| A13 | P4 | 候选用清单摘要+依赖摘要标识；确认前按当前对象重编译比较清单与依赖，已用规则/绑定/提示词/工具/模型变化返回 409；基线序号/摘要变化阻塞；幂等键返回原发布；目标成员变化拒绝；无关草稿不进入候选依赖。测试：`fullEvidence...` 覆盖基线推进、幂等；`SkillPlatformV1Test.preview...` 覆盖候选依赖 | 部分实现 | 无关草稿不作废证据、竞争确认并发、用例修订后旧证据失效无专门测试；用例库最新修订与冻结套件交叉失效检查未实现 |
| A14 | P4 | 确认必须主动勾选（服务端拒绝 `confirmed` 非 true）；记录 actor/非敏感会话哈希/时间/原因/报告编号集合摘要/目标/前后摘要到 `platform_release_events`；幂等重试返回原发布；确认后仅写期望清单，回执齐前保持 `confirmed/pending`，不提前推进一致基线。测试：`fullEvidence...` 验证未勾选 400、幂等单条记录、回执前仍 pending | 部分实现（离线） | 响应丢失重试的真实 HTTP/网关场景未演练 |
| A15 | P4 | `refreshReceipts` 按固定目标清单核对实例状态/发布序号/内容摘要/构建，重复实例记异常且不补足，额外实例/未来序号记异常；逐实例展示 observed/desired/lastObserved；部分生效 `partial` 冻结普通确认/回滚（`bookkeepingReleaseAllowed`）；测试：`fullEvidence...` 覆盖 pending→active、east=B/west=A partial 不推进基线 | 部分实现 | 缺失/重复 ID/心跳过期/旧序号/延迟恢复的逐故障注入测试未补齐；真实网关周期拉取未运行 |
| A16 | P4 | `createRollbackCandidate(targetSeq)` 从一致活动基线创建普通回滚候选，校验历史清单构建/连接/工具修订/凭据未撤销，走正常评测确认链并生成新序号；`recoverRelease` 与普通回滚分离。测试：`fullEvidence...` 回滚候选摘要历史一致、缺证据阻塞、吊销后 `rollback_dependency_unavailable` | 部分实现 | 正常回滚完整评测→确认→双实例回执端到端未跑；旧端点不可达场景未自动化 |
| A17 | P5 | `Studio.tsx` 四主入口（技能/工具/测试与报告/发布）+ 独立设置入口，`SkillsPage` 技能列表/详情/线上 vs 草稿/版本/用例/绑定/脱敏预览/只读代码技能/复制停用恢复删除，`ToolsPage` 连接修订/工具目录/修订历史/引用与影响/发现导入/撤销凭据；`Studio.test.tsx` 覆盖 | 已实现（离线） | 未做真实浏览器/DEV 走查 |
| A18 | P5 | `TestsPage` 候选/任务/A-B/单技能/全量切换、任务深链接、退化优先、目标/回归分组、配对轮次分母、取消/派生、历史报告与设备证据；`Studio.test.tsx` 固定走查、空数据、加载失败、保存冲突保留编辑、未授权与深链接状态 | 已实现（离线） | 真实网络/长时间任务恢复与真实模型结果未走查 |
| A19 | P5 | 后端提供业务/聊天提示词候选、`/preview` 与 `/preview/chat` 独立预览、`validateChat` 结构化检查与门槛缺聊天验证阻塞；`SettingsPage` 两类提示词分离候选/预览/聊天装配验证，旧 `/api/config/*` PUT 默认 409 | 已实现（离线） | 聊天验证仍为结构性装配检查（提示词/范围/工具隔离），未执行真实聊天模型普通回答/退出；跨范围连接同时影响两侧的证据合并未在 UI 自动编排 |
| A20 | P6 | 仅提供[运行手册](dev-pilot-runbook.md)；未由独立作者执行 | 未执行 | 无 DEV 双实例、截图、任务 ID、发布/恢复记录 |
| A21 | P2 | `SkillRouter` 决策表与测试覆盖导航/车控保持 SYSTEM、翻译/引号不激活、单目标（雨伞/日期/新闻）、时间/地点单词不激活、多目标澄清、追问同会话/跨会话/过期/新目标优先、范围不可用澄清、显式技能与 chat 事件；编译器 `range_occupied` 阻塞同范围第二技能、示例正反例缺失阻塞；注册表测试验证导航不加载业务技能及伪造调用拒绝 | 部分实现（离线） | “已有候选确认”依赖既有点击/系统链未在平台路由测试中联测；伪造技能 ID 仅测试请求内字段拒绝，HTTP/外部传入更多入口可补测 |
| A22 | P4 | 候选依赖只含基线清单、显式变更技能/提示词/工具/连接；无关草稿不进入编译与依赖摘要；基线变化在确认时 409；全量回归证据门槛强制；单技能按依赖复用非发布放行路径 | 部分实现 | 无无关草稿修改前后候选摘要/调用次数对照测试；单技能证据依赖复用未单独实现 |
| A23 | P3 | `SkillPlatformEvaluation.summary` 按用例/配对轮次分组计算目标修复、保持、退化、持续失败、配对轮次分母、`gainProven` 与“未证明新增收益”；目标是目标分组；回归另列 | 部分实现 | 行摘要缺多余工具/调用次数/耗时变化指标；无 UI 展示；无正式测试断言 summary 全部分类 |
| A24 | P0 | 已写[性能基线模板](performance-baseline.md)，所有数值为待采集/待测；未编造基线 | 未执行 | 同构建环境/输入集/模型/并发/冷暖条件采样、P0 阈值冻结、P6 交错对照、真实模型/工具费用对账均未执行 |
| A25 | P1/P3 | 平台用例表按 `(case_id,revision)` 修订、历史查询、归档/恢复；`saveCase` 拒绝弱化最低集断言；`importCases` 先全量校验、错误带行号、不部分覆盖；套件表不可变内容哈希；测试 `casesMaintainRevisionsAndRejectWeakenedMinimumOrPartialImports` | 部分实现 | 界面/API 展示受影响套件未做；临时报告清理并保留发布引用证据未实现；缺字段回填默认策略未专门测试 |
| A26 | P4 | `recoverRelease`：仅当前失败发布、直接前序摘要必须等于 `baseHash` 且 `intact`、原因/主动确认必填、前序依赖凭据可用、目标成员不得漂移、实例仅允许处于 A/B（第三版本拒绝）、生成更高序号恢复发布、保持 `recovering` 直到全部新回执、网关注册表拒绝旧序号延迟指令/普通回滚被部分生效冻结；测试 `fullEvidence...` 覆盖第三版本拒绝、恢复生成新序号与生效、延迟 B 回执不影响、吊销阻断回滚 | 部分实现 | 离线 west 待核实/重连、恢复期间重启管理端、篡改直接前序/目标成员漂移/切换成员/撤销凭据的恢复边界专项测试未补齐；真实双实例未演练 |
| A27 | P4/P5 | 平台管理员接口仅 cookie；运行时清单仅 service token；报告/事件/预览经 `StudioEvidence.mask`/`EvaluationEvidence`（含手机号/位置/密钥）；确认事件仅脱敏 actor/会话哈希/原因/摘要；凭据撤销清空并旋转版本；旧写接口默认 409；新增后端专项脱敏与 HTTP 鉴权测试 | 已实现（离线） | 真实日志/导出全路径与供应商外呼计数未在 DEV 验证 |
| A28 | P1/P4 | 复制技能生成新 ID 草稿且不继承路由/证据；`core-*`/`builtin:` 代码技能写操作 403；停用/恢复/删除需 `confirmed=true` 影响检查并产生生命周期发布事件，恢复检查范围占用/工具/端点/凭据；物理删修订若被发布/任务引用 409；旧报告与历史保留；测试 `duplicate...`、`lifecycleDisable...`、`chatChange...` | 部分实现 | 恢复受阻（范围占用/工具撤销/端点不可用）与删除物理引用专项测试未完整；生命周期变化与评测/回执关系较简化（直接激活，未走双实例回执） |

## P0–P6 计划阶段对照

| 阶段 | 状态 | 说明 |
|---|---|---|
| P0 冻结架构与对照基线 | 部分完成（文档） | 路由表/性能模板/运行手册已写；性能与调用质量基线采集、阈值冻结、恢复演练环境未执行 |
| P1 迁移对象及依赖 | 部分实现 | 新平台对象/迁移/生命周期/用例修订已实现并有新测试；旧写入口默认已封闭（兼容开关仅测试用）；计划点名的旧 `StudioTest`/`SqliteSkillStoreTest`/`EvaluationSuiteStoreTest` 有部分扩展，备份恢复演练仅离线模拟 |
| P2 请求授权与一致性 | 部分实现 | 路由、共享装配、工具过滤、二次检查、chat 隔离、吊销/漂移、在途快照已实现并测试；缺工作台/隔离/网关三面逐字节一致专项与网关真实链路测试 |
| P3 评测与报告 | 部分实现 | 冻结任务/恢复/派生、门槛、模拟评测、增益分类已实现并测试；预算/授权/执行器不可用专项测试、真实模型验证、报告清理未完成 |
| P4 发布、回执与恢复 | 部分实现 | 确认/幂等/回执/部分生效冻结/恢复/回滚候选/吊销/脱敏/竞争确认/重启恢复/旧入口封闭已有实现与离线测试；真实双实例与离线重连演练待补 |
| P5 六页接入 | 已实现（离线） | `Studio.tsx` + `src/platform/*` 接入平台 API，四主入口 + 独立设置、五步走查/错误/冲突/未授权/深链接测试通过，静态产物已重建 |
| P6 DEV 试点 | 未执行 | 仅运行手册草稿；需在受控双实例环境实际完成 |

## 已知缺口与阻塞项（按优先级）

1. **旧写入口默认已关闭**：`/api/skills` 写方法与 `/api/config/*` PUT 默认 409；`legacy-writes-enabled` 仅用于兼容旧回归测试，生产配置不应开启。旧内部种子仍直接写 `skills` 表，并需 `POST /api/admin/platform/migrate` 或重启迁移同步到平台对象。
2. **P5 前端已接入并有离线测试**：29 项前端测试、lint、tsc、构建通过；仍缺真实浏览器与 DEV 走查、真实长时间任务恢复/断网体验验证。
3. **验收测试仍偏离线/模拟**：真实隔离评测进程、真实模型、真实 MCP 只读、真实 `gw-east`/`gw-west` 回执与离线重连均未跑；部分故障组合（如真实 HTTP 响应丢失重试、离线实例延迟送达）需在 DEV 演练并归档。
4. **P0/A24 数据空白**：无基线样本、阈值、费用/Token 统计；正式切换前必须冻结并复验。
5. **设计简化点需复核**：生命周期停用/恢复/删除目前由服务直接生成活动生命周期发布，不走实例回执；单技能证据仅记录 `single` 诊断任务、发布放行以全量回归为主；聊天验证为结构装配检查而非真实聊天回答验证；`SkillPlatformService.recoverRelease` 未显式校验失败发布的目标身份与凭据撤销在途组合；平台用例最新修订与冻结套件的交叉失效约束尚未实现。
6. **文档位置**：原需求/验收/原型在 `docs/qa/skill-platform-ui-v1/`；本次新增状态与运行文档在 `docs/qa/skill-platform-v1/`。未修改计划文件中的勾选框，避免将离线部分冒充阶段完成。

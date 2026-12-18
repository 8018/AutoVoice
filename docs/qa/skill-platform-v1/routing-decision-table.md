# Skill 平台 V1 路由决策表与入口盘点（P0）

> 依据当前工作树代码核对；对应验收 A21 与实施方案 P0 第 1 项。本文是决策记录与测试对照，不代表 DEV 真实流量已验证。
> 实现位置：`contracts/.../SkillRouter.java`、`skill-mcp/.../SkillRequestAssembler.java`、`skill-mcp/.../McpSkillRegistry.java`，测试见 `contracts/.../SkillRouterTest.java`、`skill-mcp/.../SkillPlatformAuthorizationTest.java`、`skill-manager/.../SkillPlatformV1Test.java`。

## 1. 现有业务、聊天和系统门面入口盘点

| 入口 / 装配点 | 代码位置 | 现有职责与本轮边界 |
|---|---|---|
| 业务 LLM 主入口 | `app/.../BusinessBackendConfig.businessLlmProvider` | 通过 `BusinessToolAssembly.businessTools(registry)` 调用 `registry.requestTools("llm", DeepSeekLlmProvider.defaultTools(), "")`；默认内置终局工具来自 `VehicleAgentTools.definitions()`（车控 `car_control`、导航 `navigate`、退出/旅行等，以实际契约为准） |
| 业务工具统一装配 | `app/.../BusinessToolAssembly` | `businessTools(registry)` 支撑业务网关与隔离评测；动态注入器按工具数量选择 direct/selector；导航能力 `NavigationCapability` 作为 `ToolCapability` 绑定 |
| 业务模型循环 | `llm/.../DeepSeekLlmProvider` | 终止工具（`car_control` / `navigate` / 导航策略终止 / `exit_dialogue` / `plan_travel`）直接形成动作或文本；其他调用走 `ToolProvider.Request.executor`；本轮把当前输入与 `SessionContext` 传入 `ToolProvider.open(..., input, context)` 供请求级授权与路由使用 |
| 导航能力门面 | `capability-navigation/.../NavigationCapability` 与 `app/.../NavigationTurnService` | 既有 `resolve_navigation` 能力门面、候选/路线/确认状态机与三轮编辑；内部工具（`maps_geo`、`maps_text_search`、`maps_around_search`、`maps_search_detail`、`maps_regeocode`）由能力持有，不直接暴露给模型；`NavigationTurnService` 通过 `ToolCapability.Invocation` 走既有确认链 |
| 聊天域入口 | `app/.../OmniBackendConfig`、`speech-qwen-omni/.../QwenOmniSpeechProvider`、`QwenOmniRealtimeChatProvider` | 独立 `requestTools("chat", List.of(exitChatTool), DEFAULT_CHAT_SYSTEM_PROMPT)`；`exit_chat` 为聊天域终局工具，由 Qwen provider 内部处理；`ChatSystemPromptStore` 与业务 `SystemPromptStore` 分离；Realtime 使用独立 chat prompt |
| 隔离评测入口 | `app/.../evaluation/EvaluationRunner`、`EvaluationTrace` | 由 `RuntimeManifest` 重建 `PlatformConfig` 与 `McpSkillRegistry`，并走 `BusinessToolAssembly.businessTools(registry)`；本轮将输入/上下文透传到 `open`，并校验平台技能/路由/授予/发布字段与清单一致 |
| 网关运行清单 | `app/.../SkillRuntimeController` | 输出 `RuntimeManifest`（schema v3），携带 `skills/routes/grants/chatSources/businessPrompt/chatPrompt/releaseSeq/releaseId`；本轮按源 ID 与工具名排序以稳定摘要 |
| skill-mcp 拉取与快照 | `skill-mcp/.../SkillPlatformClient`、`McpSkillRegistry`、`RegistrySnapshot`、`PlatformConfig` | 拉取启用连接、新旧提示词、活动平台配置；请求打开时固定快照并签发租约；本轮加入范围路由、请求级允许工具集合、selector 二次过滤、拒绝事件、凭据吊销设置、声明/发现 Schema 漂移检测、发布序号单调与前置摘要检查 |
| 共享请求装配 | `skill-mcp/.../SkillRequestAssembler` | 工作台 `SkillPlatformService.preview`、隔离评测与生产网关共用：先选范围/技能，再按授予与声明 Schema 过滤工具，最后组合基线与技能规则提示词 |
| 旧管理写入口（待封闭） | `skill-manager/.../SkillController` / `SkillService`、`ConfigController` / `ConfigService` | 旧 `/api/skills` 与 `/api/config/*` 仍直接写库并通知网关；新 `/api/admin/platform/**` 已改为草稿/候选。迁移完成前旧写旁路是 A02/A19/A27 的阻塞项 |
| 内容安全与只读边界 | `contracts/.../ContentSafetyPolicy`（`McpSkillRegistry` 调用）、`skill-manager/.../ReadOnlyToolPolicy` | 工具名/参数/结果仍经过内容安全检查；评测真实只读需要显式授权和运行期 grants；本轮不改变内容安全算法 |

## 2. 确定性路由决策表（`SkillRouter.route`）

输入：当前用户文本 `rawInput` 与服务端 `Context`（会话 ID、上一会话 ID、上一范围、上下文是否有效、上一输入、是否聊天事件、显式范围、显式技能 ID、可用范围）。**按以下顺序短路**：

| 顺序 | 条件 | 决策 `Kind` | 依据 `reason` | 行为与授权结果 |
|---|---|---|---|---|
| 1 | `explicitRange == "chat"` | `CHAT` | `explicit_chat` | 仅 chat 域提示词与 chat 范围装配 |
| 1b | `explicitRange ∈ {weather, datetime, news}` | `BUSINESS` | `explicit_skill` | 仅用于单技能/工作台显式指定；带 `explicitSkillId` 时由装配器定位该技能；不得作为全量路由证据 |
| 2 | `chatEvent == true`（已有聊天会话事件） | `CHAT` | `chat_session_event` | 仅 chat 域 |
| 3 | 空输入 | `NONE` | `empty` | 无业务工具 |
| 4 | 命中非执行语境正则（翻译/英文/英语/译文/translate/怎么念/怎么读/怎么说/什么意思/复述/改写/转述/解释一下）或引号内包含工具动作词（天气/新闻/车窗/导航/日期/星期/几号/带伞/搜索/查询/打开/关闭） | `NONE` | `non_execution` | 不激活任何业务技能或业务工具 |
| 5 | 退出对话（结束/退出当前语音对话、结束对话） | `SYSTEM` | `exit_dialogue` | 保留现有系统退出链 |
| 6 | 明确导航表达（导航/规划路线/路线规划/怎么走/怎么去/开车去/带我去/去或到…机场航站楼站/找…附近或星巴克/充电站等/找北京上海等） | `SYSTEM` | `navigation` | 保留既有导航处理、候选确认与系统权限；**不加载天气/新闻/日期技能规则与业务工具** |
| 7 | 明确车控表达（车窗/开窗/关窗/摇下/空调/温度调到 N 度/打开灯门/关闭灯门等） | `SYSTEM` | `car_control` | 保留既有车控语义（含否定判断由下游处理）与系统权限 |
| 8 | 显式闲聊请求（陪我聊/闲聊/聊会天/聊聊天/随便聊聊） | `CHAT` | `chat_request` | 仅 chat 域 |
| 9 | 按连接词（然后/接着/再/并且/同时/以及/还有/，/；等）拆分分句，逐句识别 `news`（新闻/简报/资讯/头条/播报）、`datetime`（几月几号/几号/星期几/周几/礼拜几/什么日期/日期/现在几点/几点了/什么时间/几点钟）、`weather`（带伞/下雨/天气/气温/温度/多少度/多少摄氏度/预报/晴天/阴天/冷吗/热吗/穿什么/刮风） | 见下 | — | 新闻中出现“新闻里提到天气/天气预警”等主题词时抑制 weather；同一分句多目标无法消歧时不产生单一目标 |
| 9a | 识别出 1 个以上业务范围 | `CLARIFY` | `multiple_business_targets` | `candidates` 返回范围集合；不加载任何两组工具，不取并集 |
| 9b | 唯一目标范围，且该范围在可用路由中（`availableRanges` 为空视为不限制） | `BUSINESS` | `explicit_target` | 选中该范围活动技能；技能内工具按授予过滤 |
| 9c | 唯一目标范围，但当前没有活动技能路由 | `CLARIFY` | `range_unavailable` | 明确澄清，不暴露工具；不回退为全部工具 |
| 10 | 无显式目标，但 `previousRange ∈ {weather, datetime, news}`、`contextValid=true`、同会话（`conversationId == previousConversationId` 非空）、`previousInput` 非空、且输入匹配追问正则（那/那么/还有/换成/改成/继续/然后…呢/吗/怎么样，或继续/还有呢/然后呢） | `BUSINESS` | `follow_up` | 继承上一范围并重新按当前清单/当前授予授权；新显式目标已在第 9 步优先，转问日期后不保留天气权限 |
| 11 | 其他（地点/时间词单独出现、无匹配、跨会话或过期追问） | `NONE` | `no_match` | 普通对话继续，不加载业务工具 |

补充约束：

- **范围由服务端维护**：支持范围固定为 `weather`、`datetime`、`news`、`chat`（`SkillRouter.SUPPORTED_RANGES`）；未知范围不会从技能文本、工具名或自由文本推断。
- **同范围唯一**：`SkillManifestCompiler.compileSkill` 在同一范围已有其他活动技能时产生 `range_occupied` 阻塞；编译器还要求更新/恢复技能具备覆盖该范围的正例与反例（`missing_positive_or_negative_examples`）及受支持范围（`unsupported_range`），缺失时禁止发布。
- **显式技能仅限单技能路径**：`explicitSkillId`/`explicitRange` 用于工作台与隔离试跑；全量 A/B 必须不设置显式范围，以证明真实路由。

## 3. 最终请求装配与授权（`SkillRequestAssembler` + `McpSkillRegistry`）

| 路由结果 | 提示词 | 模型可见工具 | 执行时校验 |
|---|---|---|---|
| `BUSINESS`（选中技能） | 业务基词 + 仅选中技能规则块（`[技能名]` + 指令 + 关联工具名）；不含其他技能规则 | 仅该技能授予（`SkillGrant.tools`）且来源连接/修订/Schema 与声明完全一致的工具；先过滤再经动态注入器；工具过多时 selector 仅返回允许集合；同一暴露名多来源不重复注入 | 请求级 `allowed` 必须包含 `sourceId/toolName`；拒绝非授权工具、伪造 `skillId`、selector 信封额外字段、同名异源、已吊销连接（含在途租约）和 `driftedTools`；拒绝写入脱敏 `DenialEvent`，不触达 MCP |
| `SYSTEM` | 业务基词（不含业务技能规则） | 既有内置系统工具（经既有抑制规则）+ `alwaysDirect` 能力门面（如 `resolve_navigation`）；不加载可配置业务技能工具 | 能力门面按自身范围与既有调用链执行；非授权业务工具调用被拒绝 |
| `CHAT` | chat 域提示词（业务与聊天提示词独立）或默认聊天提示词 | chat 范围固定内置工具（如 `exit_chat`）+ chat 连接已验证工具；无业务范围工具 | chat 请求不能调用业务工具；业务请求不能见 chat 工具；跨范围来源/工具由配置校验与 chat 验证阻塞 |
| `CLARIFY` | 业务基词 + 范围澄清提示（单/多目标或范围不可用说明） | 无工具 | 任何伪造工具调用被拒绝 |
| `NONE` | 业务基词（或聊天域上下文时对应域） | 无业务工具 | 任何伪造工具调用被拒绝 |

## 4. A21 样例对照（正向 / 反向）

> “预期”包含路由结果、加载技能版本、最终工具定义、拦截和实际调用计数口径；离线测试覆盖在最后一列标出。真实网关调用计数与真实工具外呼为 0 仍需在 DEV 记录。

| 输入或前置条件 | 路由与加载技能 | 工具与提示词预期 | 离线测试证据 |
|---|---|---|---|
| “导航到上海天气博物馆” | `SYSTEM/navigation`；不加载天气/新闻技能 | 系统内置+导航能力门面；无 `maps_weather`/`web_search` 技能工具；业务技能规则不进入提示词 | `SkillRouterTest.navigationAndCarControlKeepSystemOwnership`；`SkillPlatformAuthorizationTest.navigationRouteKeepsSystemPermissionsWithoutLoadingBusinessSkills` |
| 明确车控（如“打开车窗”“别打开车窗。”） | `SYSTEM/car_control`；不加载业务技能 | 保留既有车控/否定处理链；无天气/新闻工具 | `SkillRouterTest.navigationAndCarControlKeepSystemOwnership` |
| 已有候选确认（如“第二个”，导航候选上下文） | 由既有导航/会话状态机处理；业务路由不抢占（无业务目标时 `NONE` 或系统链） | 不新增业务技能或工具集合；候选确认沿用原状态机 | 既有 `EvaluationParityTest`/导航状态机测试；平台路由未单独联测此场景（缺口） |
| “把‘明天需要带伞吗’翻成英文” / “把‘今天有什么新闻’翻译成英文。” | `NONE/non_execution` | 零工具、不加载天气/新闻技能 | `SkillRouterTest.translationQuotesAndNonExecutionDoNotActivateBusinessTools`；`SkillPlatformV1Test.preview...` |
| “我明天去杭州，出门得带伞吗？” | `BUSINESS/weather` → 天气技能 | 仅天气技能规则与授权工具（如 `maps_weather`） | `SkillRouterTest.singleTargetsRequireRealBusinessIntent`；`SkillPlatformAuthorizationTest.weatherRequestSeesOnlyGrantedToolAndForgedCallsNeverReachMcp` |
| “明天是几月几日，星期几？” / “查实际日期” | `BUSINESS/datetime` → 日期技能 | 仅日期技能规则与授权工具 | `SkillRouterTest.singleTargetsRequireRealBusinessIntent` |
| “今天有什么新闻？” / “今天的新闻里提到天气预警了吗？” | `BUSINESS/news` → 新闻技能（不因“天气预警”激活天气） | 仅新闻技能规则与授权工具（如 `web_search`） | `SkillRouterTest.singleTargetsRequireRealBusinessIntent` |
| 仅“杭州”“明天” | `NONE/no_match` | 无业务工具，不因地点或时间词激活技能 | `SkillRouterTest.singleTargetsRequireRealBusinessIntent` |
| “查天气再播新闻” | `CLARIFY/multiple_business_targets`，候选 `[weather, news]`；不加载两组工具 | 无工具；提示澄清 | `SkillRouterTest.multipleExplicitTargetsAskForClarification`；`SkillPlatformAuthorizationTest.navigationRoute...` 澄清片段 |
| W05 有效同会话追问“那后天呢”（上一轮上海天气、上下文有效、同会话） | `BUSINESS/weather`，`reason=follow_up`；重新按当前清单授权 | 仅天气技能授权工具；不沿用旧工具权限 | `SkillRouterTest.followUpOnlyInheritsInsideValidSameConversationAndNewTargetWins` |
| W05 跨会话 / 上下文过期 | `NONE/no_match`（或 `CLARIFY/range_unavailable` 若显式目标但范围不可用） | 无业务工具，不沿用旧权限 | `SkillRouterTest.followUpOnlyInherits...` |
| 追问中转问日期（如“那今天几号呢”） | `BUSINESS/datetime`（新目标优先） | 仅日期技能规则/工具；不保留天气权限 | `SkillRouterTest.followUpOnlyInherits...` |
| 无匹配 / 范围不支持 / 伪造技能 ID / 停用后追问 | `NONE` 或 `CLARIFY/range_unavailable`；`availableRanges` 来自活动路由，停用后无路由 | 不扩大工具集合；伪造 `skillId` 请求字段被拒并产生拒绝事件；普通对话可继续 | `SkillRouterTest.unavailableRangeClarifies...`；`SkillPlatformAuthorizationTest.weatherRequest...`（伪造 `skillId` 拒绝） |
| 新范围草稿缺少匹配器/正反例 | 草稿可保存；发布候选编译产生 `unsupported_range` / `missing_positive_or_negative_examples` 阻塞 | 不可发布 | 编译器与 `SkillPlatformV1Test` 路径覆盖；无独立单测 |

## 5. 最低回归集与原型演示数据差异

- 正式最低集以服务端 `AutoVoiceServer/skill-manager/src/main/resources/studio-regression.json`（基线 `35e3db6d`）为准，当前为 **10 条**：`G01, G02, G03, G04, G09, G10, C03, C04, X03, X04`。
- 验收标准中的原型演示统计（12 条/15 条、演示版本号等）仅作交互参考，不是正式回归集；`SkillPlatformEvaluation.readiness` 按 `studio-regression.json` 校验名称、输入与断言包含关系，删除或弱化同 ID 用例会产生 `minimum_coverage_missing:<id>`。
- 同名用例需按[业务用例](../skill-business-cases.md)核对：例如原型中“晴天带伞”类演示与正式业务用例 `W02`（“明天北京最高多少度？”/北京最高 3℃）不同，原型中的晴天带伞例必须另编号，不得填入正式 `W02` 冒充实测。
- 目标用例由候选技能示例关联：候选变更技能必须至少有一条冻结套件用例 `group=target` 且 `replyContains` 与示例输入匹配，否则 `target_association_missing:<skillId>` 阻塞；原型演示中的 G09 等跨技能回归仍属于正式关键集，不因演示 UI 隐藏而豁免。

# 导航统一实施计划 · Navigation Unification Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**目标**　让设备上同一次行程只有一个状态提交点和一个启动入口，用可重复的跨端回放证明用户确认的是最终执行的行程。

**架构**　Android 纯 Kotlin 领域决定每一步，现有任务协调器按版本提交。服务端只查询、补槽、复核并生成提议。地图、地址、语音、MCP 和评测通过端口接入，旧协议在边缘翻译。

**技术栈**　JDK 21、Gradle、Kotlin/JVM、Java、JUnit、JSON Schema、Node 22、GitHub Actions。

**依据**　先读[架构设计](../specs/2026-12-15-navigation-unification-design.md)，同时使用[独立验收手册](../../qa/navigation-unification-acceptance.md)。[PR #209](https://github.com/8018/AutoVoice/pull/209) 已合入 `dev@8e90a4dc`，与集成基线 `f61f5728` 的文件树相同，包含 `e2b6a888` 与 `f9f3caaa`。各阶段按下方的实测范围分别签收。

## DEV 集成进度 · 2026-12-16

以下记录已落地的行为和实际测试入口。原计划中的复合验收项保留原文，尚无完整证据的复选框保持未勾选。

- [x] T01–T05 已合入 [PR #210](https://github.com/8018/AutoVoice/pull/210)。T06 接入协商、只读降级与查询。用 `NavigationTurnAssemblyTest`、`EvaluationParityTest`、`VoiceGatewayHandlerTest` 和 `QwenOmniSpeechProviderTest` 验证。只有实际协商成功才切换协议。
- [x] T07 接入采纳后的语音、文字和按钮。用 `NavigationInputParityTest` 验证旧按钮与新草稿并发、在途停止和补站保持。缺站时只有设备采纳后才能发起单站 REFINE。
- [x] T08–T09 落地地址版本、坐标授权、计划绑定和启动核对。用 `TripPreparationTest`、`NavigationDispatchTest`、`NavigationRuntimeTest`、`NavigationMapPortContractTest` 验证。无法证明避开高速时禁止启动。
- [x] T10 接入 `EvidenceVerifier` 和设备提交前复核。用 `EvidenceVerifierTest`、`NavigationEvidenceAssemblyTest` 和 `TripEvidenceTest` 验证。缺少可信属性或补能来源时只给建议。
- [x] T11 以 [PR #211](https://github.com/8018/AutoVoice/pull/211) 为基线，把网关和 JVM 记录器从 19 个变体扩展到冻结的全部 82 个。CI 校验同一提交的原始合成下行、运行清单、冻结索引与执行效果，并归档脱敏证据。G05-M 使用真实单站细化，A05 使用真实复核。其他成功分支使用可控适配器。Studio 分开呈现服务端和设备证据，服务端评测不能证明地图启动。
- [x] T12 的开关、匿名协商统计、分母和离线回滚已实现。验证入口包括 `NavigationRolloutTest`、`VoiceGatewayHandlerTest`、`NavigationStatisticsTest`、`NavigationWireReplayTest` 及两端模块边界检查。
- [ ] T12 的实机试点和真实回退回执暂停。不能把 JVM 记录器的结果填到真实地图栏。默认助手手机禁止执行会中止目标进程的 instrumentation。详见[设备联测说明](../../qa/skill-platform-v2/android-probe.md)。
- [x] T13 领域、兼容适配和通用模型解耦。运行时清单 v2 采用能力特性集合，保留 v1 旧摘要核对。用 `verifyServerModuleBoundaries` 阻断供应商、模型及领域传递依赖回流。
- [ ] T13 物理删除仍受支持的旧端路径须等完整周期没有旧协商、支持矩阵退出和回退演练。正式客户端默认仍未请求新协议，不能注销旧路径。见[退役检查](../../qa/navigation-unification-acceptance.md#5-旧客户端退役检查)。

## Global Constraints

- 一次任务由设备提交。1–5 个有序站点，零站仅能补充目的地。单站也用行程，展示候选最多三项。
- 目的为 `SEARCH / PREVIEW / NAVIGATE`，偏好、硬约束、启动授权互相独立。模型和 Skill 配置都不能签发授权。云端唯一候选要求选择，唯一有效的本机常用地址适用设计第 1 节的例外。
- 只新增 `navigation_proposal_v1` 能力，预览和文字能力单独协商。语音、文字与点击共用输入快照。不得借协议降级放宽授权。
- 一个授权至多调用一次物理启动端口。Web 预览不可当 SDK 计划，URI 已交接不等于 SDK 已启动。未核清前禁止重试。
- 保留原有配额、检索质量、属性和补能证据。测试使用虚构地点、假时钟和无外呼适配器，不在日志保存真实地址、精确位置或查询令牌。
- 当前交互选择按设计稿执行。改变就近机场、常用地址、硬约束或旧端降级规则时，同一提交先改设计决策与相应断言，不能通过降低预期让测试通过。

## Review Focus

1. 同一句“第二个”跨越地点列表与路线列表的切换，旧语音只能作用于起始时所见对象，见 T04。
2. 已播出的流式语音可能早于工具结果，用户不应听到虚假的启动承诺，见 T06。
3. 用户在异步转换期间修改“家”或收回坐标发送授权，不能使用旧地址或继续外发，见 T08。
4. SDK 超时后用户要求停止，迟到两次的启动事件只能停止原行程一次，见 T09。
5. 已确认的充电行程在复核前发生车辆进度或路径变化，原授权立即失效，见 T10。

---

## 文件与交付顺序

路径简写按下表展开。表中 `main` 替换为 `test` 即为相同包的测试目录。带 `+` 的文件或目录在该任务新增，后续任务沿用。`A/test/` 表示 A 的测试包，以此类推。所有任务都在独立集成分支实施，禁止用真实设备或外部地图做影子执行。

| 简写 | 仓库相对路径 | 责任 |
|---|---|---|
| K | `AutoVoice/navigation-domain/src/main/kotlin/com/autovoice/navigation` | 新的无框架领域 |
| B | `AutoVoice/business/src/main/kotlin/com/autovoice/voicebusiness` | 任务提交与副作用调度 |
| C | `AutoVoice/common/src/main/kotlin/com/autovoice` | 消息编解码与传输 |
| A | `AutoVoice/app/src/main/kotlin/com/autovoice/app` | 协议桥接、地址、地图、界面装配 |
| J(模块,包) | `AutoVoiceServer/<模块>/src/main/java/com/autovoice/server/<包>` | 服务端包根 |
| D / P / G | `J(navigation-domain,navigation)` / `J(capability-navigation,navigationcap)` / `J(gateway,gateway)` | 查询规则、来源适配器、网关 |
| S / E / X | `J(app,app)` / `J(app,evaluation)` / `J(contracts,contracts)` | 应用、评测、公共契约 |

| 交付批次 | 任务及依赖 | 此时允许的行为 |
|---|---|---|
| A · 对照基线 | T01 → T02 | 固定旧结果，建立跨端消息样本。任何新能力均关闭。 |
| B · 内部实现 | T03 → T04，T05 → T06，两条线只依赖 T02 | 两端分别在测试进程通过，不切生产流量。 |
| C · 设备接入 | T07 依赖 T04、T06。T08 和 T09 接 T07，T10 依赖 T05、T08、T09 | 仅测试设备可协商。先让新服兼容旧端，再发新端。 |
| D · 验收与退出 | T11 → T12 → T13 | T11 取得端到端证据，T12 控制放量，T13 独立删除旧路径。 |

**执行约定**　下列 `S>` 表示在 `AutoVoiceServer`、`A>` 表示在 `AutoVoice` 执行后面的 Gradle 参数，命令前加 `.\gradlew.bat --console=plain --rerun-tasks`。每项仅在对应测试先失败后通过时提交，提交前运行 `git diff --check`，用 `git add -- <本项路径>` 和 `git commit -m "<本项提交名>" -- <本项路径>` 限定范围。保留首次失败的断言、通过的报告和提交 SHA。老用例表达了有意修改的交互时，先固定旧版本，再给新模式独立断言。不得为了绿灯改写已冻结的基线。

### T01 · 固定两端当前行为

**文件**　新增 `shared/fixtures/navigation/+baseline.json`、`S/test/+NavigationBaselineTest.java`、`A/test/navigation/+NavigationBaselineTest.kt`。案例来自 `docs/qa/skill-platform-v2/umbrella-cases.json`、`docs/qa/skill-business-cases.md` 与两份 `gateway-navigation-trip-draft*.json`。

**契约**　同一条记录含 `caseId, utterance, toolArgs, sourceFixtures, oldReply, expectedEffect`。两端分别验证最终回复与执行次数，测试启动器仅计数。固定来源顺序和时间，临时 ID 按首次出现稳定替换，不删版本、站序、偏好或候选 ID。

- [x] Java 断言 G01/G09 在 `NavigationDialogService.complete` 后的意图，Kotlin 将同一回复交给 `NavigationExecutor.executeWithResult`。先用“启动次数等于 0”做对照。
- [x] 运行 `S> :app:test --tests "*NavigationBaselineTest"` 与 `A> :app:testOpenDebugUnitTest --tests "*NavigationBaselineTest"`，记录旧链两例各触发一次模拟 URI 的红灯。禁止真实外呼。
- [x] 分离 `legacy` 观察值与 `proposal` 目标值。补 G05 显式偏好被拒、漏传偏好丢失、G03/G10 零启动、缺引用的 G06。旧链测试只锁定旧结果。新链零启动断言由 T11 执行。
- [x] 重跑两命令，旧链全部通过，反转任一启动次数须失败。提交 `test(navigation): capture legacy turns and effects`。

### T02 · 统一两端消息和拒绝条件

**文件**　`shared/protocol.md`、`shared/contracts/gateway-messages.schema.json`、`shared/validate-fixtures.mjs`、`shared/fixtures/+gateway-navigation-proposal*.json`、`shared/fixtures/invalid/+gateway-navigation-proposal*.json`、`G/test/GatewayCodecTest.java`、`C/test/gatewayclient/GatewaySharedContractTest.kt`、`G/GatewayCodec.java`、`C/gatewayclient/+NavigationProposalWire.kt`。

**契约**　设计第 5 节为 JSON 依据。首轮 `base=null`，继续轮为 `{taskId,revision,interactionId}` 并关联期待对象。普通回复与 `audio_reply_end` 使用同一个 `navigationProposal`。细化、复核和预览回显 `turnId, base, operationId`。初次解析的临时站点 ID 仅在采用时进入本地任务。

- [x] 编写音频、文字、普通与流式回复、REFINE、REVALIDATE、预览正例。反例覆盖漏 base、混入旧任务字段、既有提议又有动作、重复站点 ID、空候选未标 missing、越界坐标和第六站。
- [x] 在 `shared` 运行 `npm ci`、`npm test`。新增有效类型尚未注册时应失败，记录具体夹具名。
- [x] 扩展 schema、协议索引和两端 DTO。跨字段唯一性、会话与能力校验由解码器及 T06 负责。确保校验脚本实际枚举新增正反例。只实现读写，保持协商默认关闭。
- [x] 重跑 `npm test`、`S> :gateway:test --tests "*GatewayCodecTest"`、`A> :common:test --tests "*GatewaySharedContractTest"`。两端拒绝同一批非法输入。提交 `feat(protocol): specify navigation proposals and read-only queries`。

### T03 · 提取端侧纯行程决策

**文件**　`AutoVoice/settings.gradle.kts`、`AutoVoice/build.gradle.kts`、`AutoVoice/+navigation-domain/build.gradle.kts`、`K/+TripState.kt`、`K/+TripDecision.kt`、`K/test/+TripDecisionTest.kt`。参考 `B/navigation/NavigationTripDraft.kt` 和 `NavigationDialoguePolicy.kt` 的值校验，不搬入执行器依赖。

**接口**　`decide(state: TripState, event: TripEvent): Transition` 返回不可变 `next` 和 `effects`。事件传入时间与身份。状态保留 purpose、orderedStops、preferences、requirements、expectation、evidence、plan、pendingOperation。所有效果均为值对象。

- [x] 先注册空 JVM 测试模块。用同一候选构造 SEARCH、PREVIEW、NAVIGATE 三组序列，断言前两者无 Start，第三组明确选择前无 Start。再覆盖 0/1/5/6 站、缺中间站、修改顺序、唯一常用地址和替换在途。
- [x] 运行 `A> :navigation-domain:test --tests "*TripDecisionTest"`，应缺少决策入口或授权断言失败。
- [x] 实现选择、补站、整程确认、重新规划和取消转移。编辑只重查受影响的站，立即清除旧计划和授权。给纯模块增加零项目依赖检查及覆盖率收集。把行程判定测试加入 `androidUnitTestCoverage` 的报告范围。
- [x] 重跑该测试，增加“按名字后缀自动启动”的反例。SDK、Intent、Gson、网络依赖均不得进入领域模块。提交 `feat(navigation): decide ordered trips in pure Kotlin`。

### T04 · 每轮采用和状态提交只做一次

**文件**　`AutoVoice/business/build.gradle.kts`、`B/dialog/TaskDialogueCoordinator.kt`、`B/navigation/+NavigationTaskUseCase.kt`、`B/navigation/NavigationTaskContextRef.kt`、`B/test/dialog/TaskDialogueCoordinatorTest.kt`、`B/test/navigation/+NavigationTaskUseCaseTest.kt`。

**接口**　`capture(turnId: String, sessionEpoch: Long): InputSnapshot` 在输入开始时冻结版本、期待对象和空任务代次。`submit(input: InputSnapshot, event: TripEvent): Admission` 在获胜轮执行。`advance(expected: TaskIdentity, update: (T) -> T): DialogueTask<T>?` 只在预期版本匹配时保留任务 ID 并推进版本。

- [x] 用可控队列模拟语音“第二个”到达前列表变为路线、同一轮云端和本地都返回、两次确认同一版本、取消后迟到首轮、跨连接重放。
- [x] 运行 `A> :business:test --tests "*TaskDialogueCoordinatorTest" --tests "*NavigationTaskUseCaseTest"`，旧 offer 会重建任务或无法拒绝旧快照。
- [x] 在协调器同一个 FIFO 边界完成比较、纯转移和操作登记，锁外分发效果。只在首轮条件创建或明确替换时用 offer。异步回执比对操作和行程摘要，不重用当前界面快照。失配不清新状态。
- [x] 重跑测试，断言同版本双提交恰有一次成功，迟到事件不改版本且不产生效果。保留非导航 DM 测试。提交 `feat(navigation): serialize adopted turns and effects`。

### T05 · 拆分服务端解析和来源适配

**文件**　`D/+NavigationQuery.java`、`D/+PlaceResolver.java`、`D/+RoutePlanner.java`、`D/+NavigationQueries.java`、`P/NavigationToolFacade.java`、`P/NavigationCapability.java`、`P/DeepSeekPlaceSearch.java`、`P/AmapRoutePreview.java`、`D/test/+NavigationQueriesTest.java`、`P/test/NavigationToolFacadeTest.java`。

**接口**　`NavigationQueries.resolve(NavigationQuery): Resolution` 消费已核对原话的目的和约束。`PlaceResolver.search(StopQuery): PlaceResult` 返回候选或缺失，`RoutePlanner.preview(PlanQuery): PlanResult` 明示来源、有效期与是否可执行。两者不得返回启动命令。旧工具仍使用已安装的 `ToolCapability.Binding`。

- [x] 用两个假查询源跑同一 G05。显式传偏好与省略时必须都得到三站、NAVIGATE 和硬约束。另测“只看看”“少走高速”“别走高速”、相同站去重以及补第二站。
- [x] 执行 `S> :capability-navigation:test --tests "*NavigationToolFacadeTest"`。复现带偏好多站被拒。保留原始对照。
- [x] 把标准化和排序约束放入查询用例，原话与工具字段只合并一次，冲突无法判断就澄清。来源层负责参数、限额、证据映射和超时。旧接口按模式转换。对用户说的“别走”不能只保存软偏好。
- [x] 运行 `S> :navigation-domain:test :capability-navigation:test :app:test --tests "*NavigationInjectionBoundaryTest"`。原有检索金标准保留，8/9 工具可见性稳定，不引入第二次地点查询。提交 `refactor(navigation): separate trusted queries from source adapters`。

### T06 · 网关、模型与评测共用提议生成

**文件**　`S/+NavigationTurnService.java`、`S/BusinessBackendConfig.java`、`E/EvaluationRunner.java`、`G/{VoiceGatewayHandler,GatewayNavigationGuards,GatewayTextEndpoint,GatewayRoutePreviewEndpoint}.java`、`J(speech-classic,speechclassic)/ClassicOnlineSpeechProvider.java`、`J(speech-qwen-omni,speechqwenomni)/QwenOmniSpeechProvider.java`、`J(llm,llm)/DeepSeekLlmProvider.java`。测试在 `G/test/VoiceGatewayHandlerTest.java`、`E/test/EvaluationParityTest.java` 及同包 `QwenOmniSpeechProviderTest.java`。

**接口**　`NavigationTurnService.finish(AdoptableTurn, TrustedResolution): NavigationProposal` 只读可信调用记录。应用层向模型适配器注入参数转换与结果映射，网关按不可变的本连接协商结果选择编码器。评测运行至同一最终下行。

- [ ] 测普通与流式 G01、G09，伪造模型 source、候选或 navigate，未协商预览，文字沿用上一音频引用，以及 Omni 首批 24,000 字节早于工具到达。
- [ ] 执行 `S> :gateway:test :speech-qwen-omni:test :app:test --tests "*EvaluationParityTest"`，证明旧评测止于模型结果或流式门禁不一致。
- [ ] 接入 T05，禁止新模式经过 `NavigationDialogService.complete` 的直达转换。实现连接能力交集、同一提议编码器及 T02 只读查询路由。将不透明 queryRef 绑定会话、请求摘要、来源修订与有效期，REFINE 只返回受影响的站，过期须重新展示。接入 T10 前，所有需要复核的决策返回 UNAVAILABLE。普通和流式结果均不混发动作。首批拒绝无法延迟业务播报的 Omni 直出协商。旧端查询只回文本。
- [ ] 重跑并执行 `S> :llm:test :speech-classic:test`。两后端各跑一遍，不能协商时也要得到显式降级结果。新模式旧导航写入次数为 0。提交 `feat(gateway): publish trusted proposals through one turn service`。

### T07 · 统一语音、文字、点击与旧消息

**文件**　`C/common/{GatewayProtocolSender,GatewayBusinessSpeechChannel,GatewayBusinessTextChannel}.kt`、`C/gatewayclient/GatewayClient.kt`、`A/navigation/+NavigationWireAdapter.kt`、`A/MainViewModel.kt`、`B/navigation/{AppDialogueManager,NavigationExecutor,NavigationSession}.kt`、`AutoVoice/business/api/src/main/kotlin/com/autovoice/business/BusinessHandler.kt`、`AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/ResponseDispatcher.kt`、`A/test/+NavigationInputParityTest.kt`。

**接口**　`NavigationWireAdapter.decode(frame, input: InputSnapshot): TripEvent`。C 只理解协议，A 映射成领域事件，DM 经现有 business API 提交获胜轮。按钮使用展示时的身份，语音用 SpeechStart，文字用发送时刻。

- [ ] 同一候选分别通过语音、文字、点击选择 B，切换会话后再发送一次。覆盖“不要去第二个”、引述、翻译、X01/X02、在途与草稿并存、旧消息携带途经点。
- [ ] 运行 `A> :app:testOpenDebugUnitTest --tests "*NavigationInputParityTest"`，先观察文字上下文缺失或旧直达绕过提交点。
- [ ] 传递 T02 上下文，移除各入口对导航的独立抢答。旧 choose、draft、navigate 只转换为同一任务的候选或草稿。引用、来源或约束无法证明时拒绝。业务开关只允许测试环境启用新路径。
- [ ] 重跑并执行 `A> :common:test :business:test verifyBusinessBoundary verifyCommunicationBoundary`。各输入的目标 ID、版本推进和效果一致，测试替换为按键事件无需改 K。提交 `refactor(android): admit all navigation input through one use case`。

### T08 · 地址、坐标和路线可执行性

**文件**　`B/navigation/{SavedNavigationPlaceStore,NavigationMapPort}.kt`、`A/navigation/{SavedNavigationCommandRouter,NavigationDraftNormalization,NavigationRuntime}.kt`、`A/ui/SavedNavigationPlaces.kt`、`C/gatewayclient/NavigationRoutePreview.kt`、`A/test/NavigationDraftNormalizationTest.kt`、`A/test/navigation/SavedNavigationIntegrationTest.kt`。

**接口**　`prepareTrip(snapshot: TripSnapshot, consent: CoordinateConsent?): Preparation` 返回本地准备完成、需授权、需重新确认或不支持。地址值绑定本地版本，计划引用绑定来源、计划和路径 ID、约束与有效期。

- [ ] 写混合 WGS84/GCJ02、转换时修改“家”、撤回授权、缺少本地转换、软偏好不能满足硬约束、Web 路线 ID 交给 SDK 等失败用例。
- [ ] 执行 `A> :app:testOpenDebugUnitTest --tests "*NavigationDraftNormalizationTest" --tests "*SavedNavigationIntegrationTest"`，预期旧路径无法证明外发授权或复用正确计划。
- [ ] 本地优先，异步前后校验地址版本。网关坐标发送须独立的用途授权。相同输入转换一次，不能靠隐式预览重复算路。对硬约束只接受可证明的路线，否则请用户显式修改条件并重新确认。
- [ ] 重跑，拒绝外发时网关坐标请求 0，预览与失效计划启动 0。提交 `feat(navigation): bind address consent and route evidence to the trip`。

### T09 · 地图唯一执行器与迟到回执

**文件**　`B/navigation/{NavigationMapPort,NavigationRouteSession,NavigationExecutor,NavigationActionResult}.kt`、`B/navigation/+NavigationEffects.kt`、`A/navigation/{NavigationRuntime,NavigationOperationTracker,AndroidNavigationMap}.kt`、`AutoVoice/app/src/amap/kotlin/com/autovoice/app/navigation/AmapNavigationMap.kt`、`A/test/navigation/NavigationRuntimeTest.kt`、`B/test/navigation/NavigationMapPortContractTest.kt`。

**接口**　`NavigationEffects.dispatch(operationId: String, effect: TripEffect)` 是唯一物理启动入口。地图端口增加 `reconcile(start: MapStart): MapObservation`，返回未启动、已在途或未知。保留原 `MapTripIdentity` 作为停止对象。

- [ ] 注入可暂停地图。模拟启动超时、用户请求停止、下一趟尝试启动、迟到两次 Started、原请求失败、重建和其他行程回执。另测 URI 返回成功与失败。
- [ ] 执行 `A> :business:test --tests "*NavigationMapPortContractTest" :app:testOpenDebugUnitTest --tests "*NavigationRuntimeTest"`。旧接口无法核对未知状态或误记 PENDING。
- [ ] 仅消费一次已登记授权。把状态分为处理中、已交接、已在途、失败和未知。保存未决操作身份与停止请求，重建不恢复授权。已发起的停止按标识核对，旧反馈不改新草稿。
- [ ] 重跑。迟到重复成功只停止原行程一次，失败时不停止。未知时没有新启动。新增第二个假地图实现通过相同契约。提交 `feat(navigation): reconcile one map start and its stop request`。

### T10 · 属性和补能在执行前复核

**文件**　`D/{NavigationAttributeVerifier,ChargingPlanningKernel,NavigationBusinessPolicy,NavigationAttributeDialogue,NavigationChargingDialogue}.java`、`D/+EvidenceVerifier.java`、`S/BusinessBackendConfig.java`、`J(business-dialogue,businessdialogue)/BusinessDialogueService.java`、`K/TripDecision.kt`、`J(business-dialogue,businessdialogue)/test/NavigationRevalidatedExecutionTest.java`、`K/test/+TripEvidenceTest.kt`。

**接口**　`EvidenceVerifier.revalidate(QueryRef, TripDigest): EvidenceResult` 返回 VALID、CHANGED、EXPIRED 或 UNAVAILABLE。服务端检查其持有的候选、来源版本和证据，设备再次比对本地完整行程、剩余站点和在途身份。查询引用绑定会话和期限，不传保存地址值。

- [ ] 同一候选复核时改变营业条件、充电证据、车辆进度、剩余站点和来源版本，额外覆盖跨会话引用、复核中取消和同轮混发 NAVIGATE_TRIP。
- [ ] 执行 `S> :business-dialogue:test --tests "*NavigationRevalidatedExecutionTest"` 和 `A> :navigation-domain:test --tests "*TripEvidenceTest"`，旧协议无法满足新提议闭环。
- [ ] 复用既有验证器和补能计算，将旧补槽转换为不可变事实。受限行程只有 VALID 且内容一致才继续。不能复核时只给建议。既有业务通道对其它领域保持原样。
- [ ] 重跑并执行 `S> :navigation-domain:test :app:test --tests "*Navigation*AssemblyTest"`。任一相关变化后启动 0，重新展示并确认、复核有效后最多 1 次。提交 `feat(navigation): revalidate trip evidence before execution`。

### T11 · 用同一批实际下行做跨端验收

**文件**　`E/test/+NavigationWireReplayTest.java`、`A/test/navigation/+NavigationWireReplayTest.kt`、`shared/+verify-navigation-replay.mjs`、`.github/workflows/ci.yml`、`E/EvaluationRunner.java`、`J(skill-manager,skillmanager)/StudioReleaseGate.java`、同包测试 `StudioReleaseEvaluationTest.java`、`AutoVoiceServer/skill-manager-web/src/{Studio.tsx,Studio.test.tsx,types.ts}`。

**接口**　服务端测试将真实编码器生成的合成数据帧写入 `NAV_REPLAY_DIR/<backend>/<caseId>/<variant>/`。目录含 `frames.jsonl`、`expected.json` 及 `manifest.json`，后者记录提交、契约版本、后端、用例索引和文件 SHA-256。Kotlin 测试只读帧，经生产解码与任务路径生成 `effects.jsonl`。预期取自验收手册冻结的用例，不从实测结果生成。

- [x] 把 G01–G10、X01–X02 和验收手册的边界组参数化。用“额外调用一次天气”“候选被升级为 navigate”“缺一帧”“旧 SHA 配新报告”四个变异证明门禁能拦截。
- [x] 执行手册第 3 节命令。现有模型回放即使通过，缺最终下行或端侧效果仍须报证据不足。
- [x] 两个服务端后端分别产出夹具，Android CI 下载并校验清单，用 SDK 和 URI 两种记录器跑同一帧。客户端原有 CI 检查保留。Studio 展示单独的模型、协议与设备验证范围，缺少下游证据不能显示为已启动或整链通过。
- [x] 重跑门禁与 Studio 测试。用例必须有对应结果，重复、缺失、跳过、摘要不符均失败。不能协商的后端必须跑明确的降级用例。提交 `test(navigation): replay final gateway frames through Android`。

### T12 · 架构门禁、试点和回滚

**文件**　`AutoVoiceServer/build.gradle.kts`、`AutoVoice/build.gradle.kts`、`AutoVoiceServer/app/src/main/resources/application.yml`、`S/BusinessBackendConfig.java`、`G/VoiceGatewayHandler.java`、`J(telemetry,telemetry)/NavigationStatistics.java`、同包测试 `NavigationStatisticsTest.java`、`B/test/navigation/NavigationBusinessBoundaryTest.kt`、`S/test/+NavigationRolloutTest.java`。

**接口**　新增服务端配置 `autovoice.navigation.proposal-enabled`，默认 false。开关仅参与下次握手，协商结果绑定连接。记录匿名用例、版本、效果与回执类别。成功率分母分别是请求、有效授权、实际启动提交，不能混用。

- [x] 增加开关中途变化、回滚时有未提交草稿和已启动地图的场景。人为增加领域对 SDK 的引用、在 UI 直接启动、在 skill-mcp 引入导航域，分别验证门禁能失败。
- [x] 执行 `A> verifyBusinessBoundary verifyCommunicationBoundary :business:test` 及 `S> verifyServerModuleBoundaries :telemetry:test :app:test --tests "*NavigationRolloutTest"`，记录依赖泄漏或回滚断言失败。
- [x] 传递依赖图和物理启动调用点检查已启用。兼容服务端在 DEV 完成停用、重连与恢复。两种客户端的 JVM 回放已分别保存，详见[验收记录](../../qa/navigation-unification-acceptance.md#6-收尾记录)。
- [ ] 静止设备分别验证 SDK 与仅 URI 两种构建，留存真实回滚前后在途状态与未提交草稿回执。一次未授权启动、错站、强约束丢失或重复调用均立即停止扩量。真实灰度仅在发布任务中操作。

### T13 · 删除旧所有权与通用层业务依赖

**文件**　`D/{NavigationDialogService,NavigationCandidateReplies,NavigationSelectionStore,InMemoryNavigationSelectionStore,NavigationBusinessPolicy,NavigationRequestContext}.java`、`X/{ToolCapability,RuntimeManifest,NavigationTrace}.java`、`S/{BusinessBackendConfig,BusinessToolAssembly}.java`、`J(skill-manager,skillmanager)/RuntimeManifestClient.java`、`B/navigation/{NavigationSession,NavigationTripDraft,NavigationExecutor}.kt`、`AutoVoiceServer/{llm,speech-qwen-omni,navigation-domain}/build.gradle.kts`、两端根构建文件与 `shared/protocol.md`。同步迁移依赖这些类型的调用方和对应测试。

**接口**　新模式旧状态写入从 T06 起为 0。最后一个受支持旧端退出、连续一个完整发布周期旧导航协商为 0 且回滚演练成功，才删除旧适配器。非导航 `BusinessTaskStore` 和地图物理会话继续存在。

- [x] 测试可替换第二个来源、按键和地图实现，禁止修改 T03 的转移规则。断言 K 只依赖 Kotlin 标准库，D 主代码只依赖 JDK，模型和工具注册表不依赖 D。
- [x] 在旧实现上运行两端边界任务，记录 D 到 agent-loop、contracts、Jackson 等剩余依赖，逐一找出消费者。
- [x] 旧 Reply/JSON 映射隔离在兼容模块。通用追踪、能力描述与清单 v2 已迁移。位置提示词移入导航能力模块，通用契约与 agent-loop 纳入源码检查。四组原始提示词摘要与迁移前一致。
- [ ] 退役条件满足后删除旧协议的远端单点消费、端侧草稿和按名称直达路径。保留有价值的历史测试输入，转到新端口。
- [ ] 在无旧适配器的构建跑完整验收。门禁红灯注入可重复，所有受支持组合通过。旧版本仍有使用量时保留兼容层并注明数据，不能把本项记为完成。提交 `refactor(navigation): retire legacy ownership and domain leaks`。

## 完成定义

每项产生测试输出、对应提交与回退边界。T01–T11 通过只代表可进入设备验收。T12 必须拿到真机和回滚记录才可全量。T13 单独验收。若 T12 已通过而 T13 条件未到，状态应写“新架构已上线，旧兼容层待退役”。

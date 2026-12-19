# 基于《车载语音统一 DM 设计方案》与 `origin/dev`（`d91974a6`）的架构再评估

> 保留下文评估基线。新提交的差距重新对照模块现况检查。 参见 [当前架构入口](../../current-architecture.md)、[AutoVoice 统一 DM 架构优化方案、实施蓝图与验收标准](2026-12-18-unified-dm-optimization.md)。

- **评估基线**：`origin/dev` @ `d91974a68d0491c7a8a90cdc708448ecca5d1f4f`（2026-12-18，PR #228）
- **对标蓝图**：《车载语音统一 DM 设计方案》
- **方法**：直接核验 `origin/dev` 源码树（端侧 23 个 Gradle 模块、服务端 22 个模块、`shared/` 契约与回放脚本），不依赖过时评审文档；同时对标检查设计方案本身存在的内部冲突与落地风险。

---

## 1. 总体判断

**结论：`origin/dev` 在骨架方向上与《统一 DM 设计方案》高度一致（约完成单通道底座的 55%~60%），但当前正处在“单业务特化扩张”向“统一 DM 平台化”跨越的临界点。**

过去一周 `origin/dev` 已经自发向目标方案迈出了非常扎实的一步：
- 已抽出通用任务协调原型 `TaskDialogueCoordinator<T>`（含 `TaskIdentity / revision / generation / InputExpectation / TaskStatus / TaskEndReason` 与锁外 FIFO 效果排空）；
- 已落地 `ContextCoordinator` + `BusinessContextProvider`（每轮 `freeze(turnId)` 冻结上下文快照、隔离可选摘要异常）；
- 导航域已跑通“云端只出 `ProposalReply` + 端侧纯状态函数 `decide(state, event)` + `TripEffect` 派发 + `shared/navigation-replay-cases.json` 回放验证”；
- 服务端已进一步拆分 `:capability-navigation`、`:navigation-model`、`:climate-domain`、`:nlu-gateway`、`:content-safety`。

但与此同时，**新加的业务（新闻播报、行程攻略、高德多途经点编辑、4 音区模拟 DOA）正在反向侵蚀 DM 内核的纯净度**——表现为：业务状态漏进 `DialogueStateMachine`、领域分支散落在 `ResponseDispatcher`、导航独享任务协调器、音区切换直接暴力重置全局交互。

> [!IMPORTANT]
> **核心建议**：不需要推翻重写，但**必须先完成“单通道 DM 内核收口（内核三件套归位 + 效果值对象化 + 身份收敛）”**，再接多意图与多路并行；否则每多接一个带多轮/流式的业务（如新闻、攻略、电话、日程），`:dm` 和 `AppVoiceAssembly` 都会继续膨胀。

---

## 2. 逐维对标矩阵（目标方案 vs `origin/dev@d91974a6`）

| 能力维度 | 统一 DM 目标方案 | `origin/dev` 现状（源码实证） | 匹配度 | 关键差距 |
| --- | --- | --- | :---: | --- |
| **语义只提议 / 仲裁不拥轮** | NLU/LLM/Arbiter 只产出候选资格，DM 是唯一状态权威 | `OnDeviceRaceArbiter`、`CandidateCoordinator`、`TurnAdmissionGate`、`ConversationController` 边界清晰，且有编译期 boundary 检查守住 | 🟢 85% | 仲裁器虚拟时间未注入（`:engine` 仍缺 `coroutines-test`） |
| **交互 5 态 + 轮次准入** | `DORMANT / LISTENING / PROCESSING / RESPONDING / SPEAKING`，VAD 不抢轮 | `DialogueStateMachine.kt` 5 态完全一致，`TurnAdmissionGate` 严格区分 capture 与 ASR/语义准入 | 🟢 90% | `awaitingNews: Boolean` 业务字段漏进了 `DialogueSnapshot` 与状态机 |
| **统一身份体系（§3.1）** | `sessionId + recordId + taskId + revision`（`planId = recordId`）+ 统一 `IdentityGuard` | `interactionId / turnId / captureId / pendingTurnId / listenWindowGeneration / generation / sessionEpoch / utteranceId / segmentId / requestId` 并存 | 🟡 45% | 无统一 `IdentityGuard`；`NavigationTaskUseCase` 甚至把 `turnId` 塞进了 `TaskIdentity.interactionId` |
| **通用任务模型（§3.3）** | DM 内核拥有 `TaskCoordinator`（每通道最多 1 个活跃任务 + `DomainContext` + `InputExpectation`） | `TaskDialogueCoordinator<T>` 已实现，但**放在 `:business` 且仅被 `NavigationTaskUseCase` 私有 `new`**；新闻/攻略各自另建会话机 | 🟡 50% | 任务协调未回归 `:dm` 内核，非导航多轮/长任务无法复用 |
| **状态与不可变效果分离（§3.4, §5）** | 迁移只产不可变 `Effect`，`EffectBus` 锁外执行并回流 `EffectApplied/Rejected/Deferred` | `ConversationController` 与 `TaskDialogueCoordinator` 已有锁外 FIFO 闭包队列，但 `VoiceBusinessService` / `ResponseDispatcher` 仍直调 `TtsOutput / BusinessHandler / NewsOutput / EngineDialoguePort` | 🟡 50% | 缺统一 `Effect` 值对象、缺 `EffectBus` 与统一回执回流 |
| **导航二轮确认 / 选择（§4.5）** | 标准化 `DialogAct` → 无状态 `DialogActResolver` → `TaskCoordinator` + `DomainPolicy` | `NavigationTaskUseCase` + `TripState/TripEvent/TripEffect` + `PresentedChoices` 已具备极强的防旧/并发单胜者语义 | 🟢 75% | `NavigationInputController` 位于 `:app`，耦合了 `CandidateAnswer` 正则解析、UI 投影、本地命令路由 |
| **多意图与计划执行（§4.1）** | DM 持有 `PlanRef` + 任务关联；独立 `IntentPlanExecutor` 管顺序/游标/失败策略/TTS 抑制 | 完全空白；端云协议与执行均是单轮单 `Intent`，且 `ActionExecutionGateway` 按 `turnId` 锁死每轮只准执行 1 次 | 🔴 0% | 缺 `MultiIntentProposal / PlanRef / IntentPlanExecutor`，且 `ActionExecutionGateway` 幂等键会阻断多意图 |
| **多路并行与资源仲裁（§4.2）** | `ChannelManager`（`SINGLE / MULTI` 开关）+ 每通道独立 DM + `ResourceArbiter(resourceKey)` | 全局单 `VoiceBusinessService` + 单 `ConversationController`；`doa` 变更时直接 `endInteraction()` 抢占重置 | 🔴 15% | 现有 `doa` 行为与“并行不抢占”相反；无 `ResourceArbiter` 与 `TaskScope` |
| **领域插件化与能力目录（§4.4）** | `DomainAdapterRegistry`（Filter/Normalize/Policy/Executor/Receipt），DM 无领域分支 | `DefaultBusinessHandler` 硬编码 `when (OperationId)`；`ResponseDispatcher` 含 `news / climate / navigation` 领域特判；`BusinessRouter` 已定义但未真正启用 | 🟡 35% | 缺 `operations.json` 单一事实源与真正插件化注册 |
| **上下文与记忆（§6）** | 外部 `ContextStore` 提供只读快照；`context_publish / context_close` 身份匹配 | `ContextCoordinator` 已落地每轮冻结快照 + 3 轮历史；但仍放在 `:dm` 内部，云端仅导航有专用上下文协议 | 🟢 70% | 尚未抽象出通用的任务级 `context_publish / context_close` 协议 |
| **数据与评测闭环（§9）** | 事件/效果带 `eventId / effectId` + 完整身份，支持全链路回放与门禁 | 导航域已落地 `navigation-replay-cases.json` + `verify-navigation-replay.mjs`，端侧遥测已补 `elapsedRealtime` 单调时钟 | 🟡 55% | 遥测尚未覆盖通用 `eventId / effectId / taskId / revision`；缺跨端协议符合性测试 |

---

## 3. 七个关键结构断层（基于 `origin/dev` 源码实证）

### Gap 1｜DM 内核被劈成两半，且业务细节已开始回流污染 `:dm`（P0）

- **事实**：
  1. 目标方案要求 DM 内核 = **对话控制 + 任务协调 + 身份守卫**，但在 `origin/dev` 上，`TaskDialogueCoordinator<T>` 落在 `AutoVoice/business/src/main/kotlin/com/autovoice/voicebusiness/dialog/TaskDialogueCoordinator.kt`，且仅在 `NavigationTaskUseCase` 内部私有实例化（`private val tasks = TaskDialogueCoordinator(...)`）。
  2. 结果是 `:dm` 看不到活跃任务，导致两类反模式同时出现：
     - **反模式 A（业务态倒灌进交互状态机）**：`DialogueSnapshot` 新增了 `awaitingNews: Boolean`，`DialogueStateMachine` 新增了 `newsWaiting(turnId, waiting)`，`VoiceBusinessService` 新增了 `beginNews()` / `dismissNews()` 与 `20_000L` 新闻专属超时；
     - **反模式 B（领域特判散落在分发器）**：`ResponseDispatcher.kt` 里同时硬编码了 `navigation`（`dispatchNavigation` + `execute()` 显式拒绝 `intent.domain == "navigation"`）、`news`（`domain == "news" && intent == "read_briefing"`）、`climate`（`domain == "climate" && intent == "apply"` 取端侧 `speakText`）、`conversation`（`dispatchRealtime` 仅放行 `domain == "conversation"`）。
- **风险**：照这个趋势，下一个长流式或二轮确认业务（如电话选联系人、日程确认、股票卡片）要么继续往 `DialogueSnapshot` 塞 `awaitingXxx`，要么像导航/攻略/新闻一样在 `:business` 里各写一套互不相通的状态机。

### Gap 2｜身份体系尚未收口，且出现语义混用（P0）

- **事实**：
  - 同一条语音轮次在 `origin/dev` 上同时使用 `recordId`（Engine API）、`turnId`（DM / Business / Telemetry）、`captureId`（ConversationController）、`utteranceId` / `segmentId` / `requestId`（Gateway 协议）。
  - 会话级身份同时存在 `interactionId`、`listenWindowGeneration`（`DialogueStateMachine`）、`generation`（`TaskDialogueCoordinator`）、`sessionEpoch`（`NavigationTaskUseCase`）。
  - **最典型的混用**：`TaskDialogueCoordinator.commit()` 第 1047 行直接把 `turnId` 填进了 `TaskIdentity.interactionId`（`TaskIdentity(turnId, freshId(generation + 1), nextRevision)`），使得 `TaskIdentity.interactionId` 实际承载的是首轮 `turnId` 而非 `DialogueSnapshot.interactionId`。
- **风险**：一旦引入多轮跨 `recordId` 任务或断线/新唤醒边界校验，“字段名叫 `interactionId`、实际值却是 `turnId`”会成为极隐蔽的串轮温床。

### Gap 3｜效果尚未值对象化，DM 与外部副作用紧耦合（P0）

- **事实**：
  - 值得肯定的是，`ConversationController` 和 `TaskDialogueCoordinator` 都已经实现了正确的并发模式：**锁内做状态迁移、锁外 FIFO 排空效果队列**；`NavigationTaskUseCase` 甚至已经把输出建模为纯值对象 `TripEffect`。
  - 但顶层 `VoiceBusinessService` 与 `ResponseDispatcher` 依然直接持有 `TtsOutput`、`BusinessHandler`、`NewsOutput`、`EngineDialoguePort` 并直接调方法；`AppVoiceAssembly.create()` 需要手工接线 15+ 个回调。
- **风险**：没有不可变 `Effect` 和统一 `EffectBus`，就无法在外部挂载统一的 **资源仲裁（`ResourceArbiter`）**、**影子模式（Shadow Mode，屏蔽写效果只比对决策）** 和 **全链路效果回执/回放**。

### Gap 4｜`ActionExecutionGateway` 幂等粒度与多意图直接冲突（P1）

- **事实**：
  - `origin/dev` 上 `ActionExecutionGateway.kt` 以 `turnId` 为唯一集合键（`claimedTurns: LinkedHashSet<String>`），同一 `turnId` 第二次调用 `execute(turnId)` 直接返回 `DUPLICATE`。
  - 这在单意图时代是优雅的防重护栏，但在《统一 DM 设计方案》§4.1 多意图场景下（一轮说话产生多个 `ExecuteBusiness` 动作），**第 2 个意图会被直接拦截**。
- **对策**：迁移到多意图前，必须将幂等键从 `turnId` 升级为 **`effectId`**（或 `(recordId, itemId)`），由 DM / `IntentPlanExecutor` 为每个动作分配唯一 `effectId`。

### Gap 5｜多路并行尚未起步，当前音区（DOA）语义与目标方案相反（P1）

- **事实**：
  - `VoiceBusinessService.kt`（第 94 行、第 145~152 行）在检测到 `event.doa != lastInputZone` 时，主动调用 `adoptedInput?.endInteraction()` 并 `conversation.onWake(zone)` 覆盖当前交互——这是**全局单实例抢占式切换**。
  - `AppVoiceAssembly` 仅创建 1 个 `VoiceBusinessService`、1 个 `NavigationRuntime`、1 个 `TtsPlaybackOutput`，无 `ChannelManager` / `ChannelRouter` / `ResourceArbiter`。
- **评估**：在当前手机/单路车机验证阶段，单通道是务实的；但要避免把“切音区就 `endInteraction()`”的抢占逻辑写死在 DM 内核里——这类路由/生命周期决策应上移到 `ChannelManager / ChannelRouter`，DM 内核只管理“单个通道的会话”。

### Gap 6｜`:app` 层承担了过重的导航解析与编排逻辑（P1）

- **事实**：
  - `NavigationInputController.kt` 位于 `:app`，内部集成了 `CandidateAnswer` 正则解析器（解析“第几个”“还有哪些”“确认”“取消”）、输入冻结、UI 面板生成、保存地点路由与地图退出逻辑。
  - 对比方案 §4.5：文本/UI 到 `DialogAct / TaskCommand` 的解析应归属策略层的无状态 `DialogActResolver`，而不是耦合在 `:app` 控制器里。
  - 另外，`NavigationRuntime.kt` 已引入 `AndroidMapStartJournal`（持久化 `PendingMapStart` 防重启重放），这与方案 §1.2“DM 不做持久化任务恢复”**并不冲突**，正好对应方案 §12“业务执行侧保留自己的执行回执与幂等”，值得在架构文档中显式划清界线。

### Gap 7｜服务端仍是聚合大类 + 端侧测试确定性未补齐（P1）

- **事实**：
  - `VoiceGatewayHandler.java` 在 `origin/dev` 上为 **1489 行**（相比上周 1548 行仅微降），仍承担握手、配额、PCM 缓冲、轮次槽、下行预算、文本/TTS/新闻/攻略/导航端点分发。
  - `AutoVoice/engine/build.gradle.kts` 仍未引入 `coroutines-test`，`OnDeviceRaceArbiter` 仍自建 `Dispatchers.Default` 作用域并读 `System.nanoTime()`，虚拟时间确定性测试尚未落地。

---

## 4. 反向审视：《统一 DM 设计方案》本身的 4 处矛盾与避坑点

在落地前，建议先修正方案文档自身的 4 处细节，避免开发过程中引入新的概念漂移：

> [!WARNING]
> **1. 身份命名全篇未收敛（最容易引发返工）**
> - 方案 §3.1 明确声明：*“只保留 `sessionId + recordId + taskId + revision`，`interactionId / turnId / captureId / utteranceId / requestId / epoch / connectionEpoch / configEpoch / generation / timerGeneration` 不再单独存在。”*
> - 但 **§3.3、§4.1、§4.2、§4.6、§4.7.2、§5、§6、§7、§11** 仍通篇沿用旧名称（`interactionId`、`turnId`、`epoch`、`configEpoch`、`connectionEpoch`、`generation`、`timerGeneration`）。
> - **建议**：先统一全篇词表——`sessionId`（会话，断线/重连/模式切换即重建）、`recordId`（单轮话语）、`taskId + revision`（任务与版本，覆盖定时器防旧）、`eventId / effectId`（事件与效果去重/回执）。彻底删掉其余别名。

> [!NOTE]
> **2. `planId = recordId` 在多轮追问时要注意区分 `originRecordId` 与当前 `recordId`**
> - 方案 §3.1 规定 `planId` 直接复用触发计划的 `recordId`（例如 `R1`）。
> - 但在 §4.1 “导航去机场、打电话给张三”场景下，第 1 项追问时用户回答产生 `R2`，第 2 项追问产生 `R3`。此时 `PlanRef.planId` 仍是 `R1`，而当前轮是 `R2 / R3`。校验逻辑必须用 **`sessionId + planId`** 校验计划归属，绝不能把 `planId` 和“当前 `recordId`”画等号。

> [!NOTE]
> **3. 流式长输出任务（新闻播报、行程攻略）需要被正式纳入通用任务模型**
> - 方案 §3.3 目前主要以“导航选点 / 确认”举例（`WAITING_INPUT` → `EXECUTING`），而 `origin/dev` 已经多了两类真实高频业务：**流式生成+播报型任务**（`NewsBriefingSession`、`TravelGuideSession`）。
> - 它们在“等待首包 / 流式生成中 / 可随时打断关闭”的生命周期上，如果不能归入通用 `TaskStatus`（或显式建模为 `STREAMING / EXECUTING` 任务，而非往 `DialogueSnapshot` 塞 `awaitingNews` 布尔位），`:dm` 还是会被迫不断打补丁。

> [!TIP]
> **4. 不要一次性把多路并行、资源仲裁和多意图执行器全铺开**
> - 当前 `origin/dev` 刚在导航、Skill 平台、新闻、攻略上形成真实闭环，如果直接按 §8 一次新造 15 个模块，迁移期回归成本极高。
> - 应先在**单通道内**把 DM 内核三件套 + `Effect` 边界立住，再增量叠加 `IntentPlanExecutor` 和 `ChannelManager / ResourceArbiter`。

---

## 5. 分阶段演进路线（基于 `origin/dev` 的务实落地顺序）

```mermaid
flowchart LR
    S1["阶段 1：DM 内核收口<br/>(单通道，1~2周)"] --> S2["阶段 2：效果总线与插件化<br/>(消除领域硬编码，1~2周)"]
    S2 --> S3["阶段 3：多意图计划<br/>(PlanRef + IntentPlanExecutor)"]
    S3 --> S4["阶段 4：多路并行与资源仲裁<br/>(ChannelManager + ResourceArbiter)"]
```

### 阶段 1：DM 内核收口与身份统一（收益最高、改动最可控）
1. **把 `TaskDialogueCoordinator` 从 `:business` 移回 `:dm`**，作为 DM 内核三大组件之一（与 `ConversationController`、`IdentityGuard` 同处 `:dm`）。
2. **收口身份体系**：
   - 修复 `TaskIdentity` 混用 `turnId` 当 `interactionId` 的问题，统一为 `sessionId + recordId + taskId + revision`；
   - 抽出独立的 `IdentityGuard`，集中拦截旧 session / 旧 record / 旧 task / 旧 revision / 旧定时器 / 旧播放回调，并统一记录拒绝原因到遥测。
3. **清理泄露进 `:dm` 的业务特判**：
   - 移除 `DialogueSnapshot.awaitingNews` 和 `DialogueStateMachine.newsWaiting()`，将新闻/攻略的等待与流式阶段收口到通用任务（`EXECUTING`）或效果回执；
   - 补齐 `:engine` 的 `coroutines-test` 与双仲裁器虚拟时间注入（锁死核心时序回归）。

### 阶段 2：不可变 `Effect` + `EffectBus` + 领域插件注册
1. **将 `ResponseDispatcher` 与 `VoiceBusinessService` 的副作用数据化**：
   - DM 迁移统一产出不可变 `Effect`（`Speak / PresentTask / SetListeningPolicy / PublishContext / ExecuteBusiness / EndTask`），由外部 `EffectBus` 分发给 `TtsOutput`、`BusinessHandler`、UI、Gateway；
   - 异步执行结果统一封装为 `EffectApplied / EffectRejected / EffectDeferred`（携带 `effectId + sessionId + taskId + revision`）回流 DM。
2. **消除 `ResponseDispatcher` 与 `DefaultBusinessHandler` 的领域分支**：
   - 启用 `DomainAdapterRegistry`（基于已有 `BusinessRouter` 演进），导航、车控、新闻、攻略均作为插件注册；
   - 将 `NavigationInputController` 中的 `CandidateAnswer` 解析下沉为无状态 `DialogActResolver`；
   - 建立 `shared/contracts/operations.json` 单一事实源 + CI 一致性校验。
3. **升级幂等键**：将 `ActionExecutionGateway` 幂等键从 `turnId` 改为 `effectId`，为多意图铺路。

### 阶段 3：多意图计划（`PlanRef` + `IntentPlanExecutor`）
1. 协议与语义层增加 `MultiIntentProposal`（意图清单 + 对话需求 + 执行策略）。
2. 在 DM 对话控制状态中增加最小 `PlanRef(planId = originRecordId, sessionId)`，在任务上增加 `originPlanId / originItemId`。
3. 在执行层实现独立 `IntentPlanExecutor`（顺序游标、冲突策略、失败继续/终止、TTS 抑制合并），遇需对话项发 `PlanNeedsDialogue` 交回 DM `TaskCoordinator` 串行追问。

### 阶段 4：多路并行对话与共享资源仲裁（按车型配置开关）
1. 抽出 `ChannelManager`（`SINGLE_CHANNEL` 默认 / `MULTI_CHANNEL` 按车型与能力开关）与 `ChannelRouter`；把目前 `VoiceBusinessService` 里“切 `doa` 直接 `endInteraction()`”的逻辑移出 DM 内核。
2. 在 `EffectBus` 前置 `ResourceArbiter`，按 `resourceKey`（`audio.tts.<zone>` / `ui.main` / `vehicle.<domain>.<zone>` / `nav.main`）做租约与优先级仲裁，冲突以 `Rejected / Deferred` 回流原通道 DM。
3. 增加 `TaskScope(CHANNEL | VEHICLE)` 与 `VehicleCommandCoordinator` 支持跨音区引用（“我也要”）与全局停止命令。

---

## 6. 建议立刻确认的 3 个架构决策

1. **文档词表**：是否立即把《统一 DM 设计方案》中残留的 `interactionId / turnId / epoch / generation` 全部统一为 §3.1 的 `sessionId / recordId / taskId / revision / eventId / effectId`？
2. **阶段 1 切入点**：是否先启动 **阶段 1（`TaskDialogueCoordinator` 归位 `:dm` + 统一 `IdentityGuard` + 清理 `awaitingNews` 等领域泄露 + 身份收敛）**，作为后续 `EffectBus`、多意图和多路并行的底座？
3. **长流式业务归属**：新闻播报（`NewsBriefingSession`）和行程攻略（`TravelGuideSession`）是否正式纳入统一 DM 的 `Task` 模型（允许业务声明“流式生成型任务”），避免以后每加一个流式卡片都在 `:dm` 或 `:business` 里另造状态机？

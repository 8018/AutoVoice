# AutoVoice 统一 DM 架构优化方案、实施蓝图与验收标准

> 本方案描述目标和验收条件。核对差距时沿用评估基准，当前职责以代码为准。 参见 [基于《车载语音统一 DM 设计方案》与 origin/dev（d91974a6）的架构再评估](2026-12-18-unified-dm-gap-assessment.md)、[当前架构入口](../../current-architecture.md)。

- **评估与实施基线**：`origin/dev` @ `d91974a6`（2026-12-18，PR #228）
- **范围裁定**：聚焦**单通道、单意图**的统一 DM 内核收口与全链路工程治理；**本期明确不做多意图计划执行与多音区并发对话**，但为二者保留两条零成本扩展缝（DM 会话无全局单例 + 不可变 `DmEffect` 外置分发）。
- **模块门禁约束**：全量满足现有 Gradle 解析期边界检查（`verifyEngineBoundary`、`verifyBusinessBoundary`、`verifyCommunicationBoundary`、`verifyTtsBoundary`、`verifyServerModuleBoundaries`）。

---

## 1. 目标架构（瘦身定版）

### 1.1 一句话核心原则

- **DM 内核只管三件事**：**对话控制**（5 态交互 + 轮次准入）、**任务协调**（单活跃任务 + 期望 + `ver` + 终态）、**身份守卫**（统一前置校验）。
- **语义只提议、仲裁只给资格**：ASR / NLU / LLM / 仲裁器不持有当前轮、不直接执行副作用；是否采纳、执行什么、何时收口完全由 DM 决定。
- **状态与效果彻底分离**：DM 在原子状态迁移内只产出不可变 `DmEffect` 值对象；锁外由单一 `EffectDispatcher` 执行业务、TTS、UI 与云上下文，异步结果携带身份回流 DM。
- **业务全插件化**：DM 内核禁止出现 `navigation` / `news` / `climate` / `travel` 等任何领域字段或条件分支。

### 1.2 极简身份体系（2 个 ID + 1 个局部整数）

> **铁律：全系统跨模块与跨协议主键只保留 2 个 ID：`sessionId` 和 `recordId`；彻底砍掉 `taskId` / `planId` / `eventId` / `effectId` / `interactionId` / `turnId` / `captureId` / `utteranceId` / `requestId` / `epoch` / `connectionEpoch` / `configEpoch` / `generation` / `timerGeneration`。**

| 标识 | 类型 | 作用域与生成时机 | 用途与替代关系 |
| --- | --- | --- | --- |
| **`sessionId`** | `String`（UUID） | 一次连续语音交互。唤醒、显式文本提交、新交互入口生成；新唤醒 / 断线重连 / 退后台 / 进闲聊 / 配置切换时重建 | 会话级归属、旧会话事件整批作废；替代 `interactionId / sessionEpoch / connectionEpoch / configEpoch` |
| **`recordId`** | `String`（UUID） | 一句话 / 一轮。引擎在打开 capture 或文本提交时生成，追问二轮换新 `recordId` 但复用当前 `sessionId` | 全链路主键：ASR → NLU/LLM → 仲裁 → DM → 业务幂等（`ActionExecutionGateway`）→ TTS → 遥测；替代 `turnId / captureId / utteranceId / requestId`；**同时直接作为本轮所创建任务的身份（`originRecordId`）** |
| **`ver`** | `Int`（局部整数，从 1 递增） | 仅存在于**当前活跃任务**内部，每次任务状态变化 / 期望变更 / 定时器重置时 `+1` | 拦截同一任务内的旧 UI 点击、旧定时器、旧异步算路/检索回执、以及语音与点击并发选择；替代 `revision / generation / listenWindowGeneration / timerGeneration`；**不透传到 ASR / LLM / TTS 主链** |

**身份守卫（`IdentityGuard`）统一校验顺序**：
1. 会话事件：`sessionId == currentSessionId`（不匹配 → `no-op` 并记原因 `STALE_SESSION`）
2. 轮次/播报事件：`sessionId` 匹配且 `recordId == currentRecordId`（或当前待准入 `captureRecordId`）（不匹配 → `no-op` 并记 `STALE_RECORD`）
3. 任务/UI 点击/定时器/任务异步回执：`sessionId` 匹配、`originRecordId == activeTask.originRecordId`、`ver == activeTask.ver`、且任务状态匹配预期（不匹配 → `no-op` 并记 `STALE_TASK_VER` / `INVALID_TASK_STATE`）

### 1.3 分层与模块依赖（严格通过 `verifyBusinessBoundary`）

`origin/dev` 的 `verifyBusinessBoundary` 强制规定：**`:dm` 只能依赖 `:business:api`，且 `:business` 严禁依赖 `:dm`**。因此采用标准依赖倒置，不打破任何既有边界：

```mermaid
flowchart TB
    subgraph Engine["引擎层 (:engine / :engine:android)"]
        E1["Capture / Wake / VAD / ASR / NLU"]
        E2["OnDeviceRaceArbiter (虚拟时间可注入)"]
    end

    subgraph Api[":business:api (纯契约，零实现依赖)"]
        A1["SessionKey / TaskKey(sessionId, originRecordId, ver)"]
        A2["TaskStatus / InputExpectation / TaskEndReason"]
        A3["DialogAct / DomainTaskPolicy / DomainAdapter / DmEffect"]
    end

    subgraph DM[":dm (唯一状态权威，零领域分支)"]
        D1["IdentityGuard (统一前置校验)"]
        D2["ConversationController (5态 + 准入)"]
        D3["TaskCoordinator (统一单活跃任务 + ver)"]
        D4["VoiceBusinessService (聚合入口，仅产 DmEffect)"]
    end

    subgraph Biz[":business & :navigation-domain (业务插件)"]
        B1["DialogActResolver (无状态解析)"]
        B2["DomainAdapterRegistry (导航/车控/新闻/攻略/闲聊)"]
        B3["ActionExecutionGateway (按 recordId 幂等)"]
    end

    subgraph Out[":app & :tts (效果适配与输出)"]
        O1["EffectDispatcher (锁外执行 DmEffect + 回流回执)"]
        O2["ContextCoordinator (外部只读上下文快照)"]
        O3["TTS / UI / NavigationRuntime / Gateway"]
    end

    Engine -->|"Proposal / Capture / AsrEvent (带 recordId)"| DM
    DM -.->|依赖接口| Api
    Biz -.->|实现插件接口| Api
    DM -->|"不可变 DmEffect"| O1
    O1 --> Biz
    O1 --> O3
    Biz -->|"EffectReceipt / TaskEvent (带 sessionId, recordId, ver)"| DM
    O3 -->|"Playback / UI / Timer / Disconnect"| DM
    O2 -.->|"只读 ContextSnapshot"| DM
```

### 1.4 明确的非目标与保留的 2 条扩展缝

- **本期不做（严禁过度设计）**：
  - 不做多意图计划（无 `PlanRef`、`MultiIntentProposal`、`IntentPlanExecutor`、`itemIndex`）；
  - 不做多音区并行对话（无 `ChannelManager`、`ChannelRouter`、`ResourceArbiter`、`VehicleCommandCoordinator`、`TaskScope`）；
  - 不做 DM 对话任务持久化恢复（断线/重启归零，不重放写动作；外部物理导航的 `AndroidMapStartJournal` 属于业务执行侧自身防重回执，不进入 DM）；
  - 不推翻手动构造器注入，不引入 DI 框架。
- **为未来保留的 2 条零成本扩展缝**：
  1. **DM 无静态单例**：所有会话状态严格归属实例；当前 `VoiceBusinessService` 里“切 `doa` 强制 `endInteraction()`”的策略外移至接入层，未来做多音区时只需按通道 `new` 多个 DM 实例。
  2. **DM 只产出不可变 `DmEffect`**：未来要接入 `ResourceArbiter`（多路共享资源仲裁）或 `IntentPlanExecutor`（多意图顺序执行），只需在外部 `EffectDispatcher` 中插入拦截/编排层，**DM 内核代码零改动**。

---

## 2. 分阶段实施蓝图（4 个可独立合入 `dev` 的 PR）

每个阶段独立开分支、独立过全量 CI 并合入 `dev`，保证主线始终可构建、可装机验证。

---

### 阶段 1（PR-1）：DM 内核归位、身份收敛与清除领域泄露

**目标**：建立纯净的 `:dm` 三件套（对话控制 + 任务协调 + 身份守卫），彻底统一身份为 `sessionId + recordId + ver`，消除 `awaitingNews` 与 `TaskIdentity.interactionId = turnId` 等已暴露的污染与混用。

#### 具体改动清单

1. **契约下沉至 `:business:api`**（满足 `verifyBusinessBoundary`）：
   - 新增 `AutoVoice/business/api/src/main/kotlin/com/autovoice/business/TaskContracts.kt`：
     - `TaskKey(val sessionId: String, val originRecordId: String, val ver: Int)`
     - `TaskStatus { WAITING_INPUT, EXECUTING }`（流式长任务如新闻播报、行程攻略统一归入 `EXECUTING`，允许随时取消/替换）
     - `InputExpectation(val kind: String, val listenWindowMs: Long)`
     - `TaskEndReason { COMPLETED, FAILED, CANCELLED, EXPIRED, REPLACED, ABORTED }`
     - `TaskEnd(val key: TaskKey, val reason: TaskEndReason)`
     - `DialogueTask<T : Any>(val key: TaskKey, val domain: String, val status: TaskStatus, val expectation: InputExpectation?, val context: T)`
     - `GuardRejection(val reason: GuardRejectionReason, val sessionId: String?, val recordId: String?, val ver: Int?)`
2. **DM 内核三件套归位 `:dm`**：
   - 新增 `AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/dialog/IdentityGuard.kt`：
     - 提供 `checkSession`、`checkRecord`、`checkPlayback`、`checkTask` 四个纯校验方法，拒绝时输出结构化 `GuardRejection` 供遥测上报（绝不静默吞错）。
   - 将 `TaskDialogueCoordinator.kt` 从 `AutoVoice/business/...` 迁移并重命名为 `AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/dialog/TaskCoordinator.kt`：
     - 由 `VoiceBusinessService` 唯一持有（不再由 `NavigationTaskUseCase` 私有 `new`）；
     - 删除冗余 `generation` 字段，统一以 `TaskKey(sessionId, originRecordId, ver)` 校验（`ver` 单调递增覆盖原 `revision` + `generation` + `timerGeneration`）；
     - 彻底修复原 `commit()` 把 `turnId` 误填进 `interactionId` 的缺陷——`sessionId` 必须取自 `DialogueSnapshot.sessionId`。
3. **身份词表收敛与净化 `DialogueStateMachine` / `ConversationController`**：
   - `DialogueSnapshot` 字段收敛为：`state`、`sessionId`、`recordId`、`followUpOriginRecordId`、`doa`（删掉 `interactionId`、`turnId`、`listenWindowGeneration`、`awaitingNews`）。
   - `DialogueStateMachine` 删除 `newsWaiting()`；`VoiceBusinessService` 删除 `beginNews()` / `dismissNews()` 与 `20_000L` 新闻专属超时分支——新闻与行程攻略统一通过 `TaskCoordinator` 的 `EXECUTING` 任务与通用超时/取消机制管理。
   - `VoiceBusinessService` 中“切 `doa` 触发 `endInteraction()`”的策略外移至接入回调（`AppVoiceSession` / `MainViewModel`），DM 内核不再写音区抢占策略。
4. **外移 `ContextCoordinator`**：
   - 将 `ContextCoordinator.kt` 从 `:dm` 移至 `:business`（或 `:common`），DM 仅通过只读快照函数 `() -> Map<String, Any>` 读取上下文，不持有历史记录。

---

### 阶段 2（PR-2）：不可变 `DmEffect`、领域插件化与操作目录单一事实源

**目标**：让 DM 不再直接调用 `TtsOutput` / `BusinessHandler` / `NewsOutput`，消除 `ResponseDispatcher` 与 `DefaultBusinessHandler` 中的领域硬编码，落地 `operations.json` 单一事实源。

#### 具体改动清单

1. **定义不可变 `DmEffect` 与外部 `EffectDispatcher`**：
   - 在 `:business:api` 定义密封接口 `DmEffect`：
     - `Speak(sessionId, recordId, text / audioReply)`
     - `PresentTask(key: TaskKey, domain, payload)`
     - `SetListeningPolicy(sessionId, recordId, route: MicrophoneRoute)`
     - `PublishContext(key: TaskKey, contextPayload)` / `CloseContext(key: TaskKey)`
     - `ExecuteBusiness(sessionId, recordId, intent, taskKey: TaskKey?)`
     - `EndTask(end: TaskEnd)`
     - `StopPlayback(sessionId, reason)`
   - 重构 `VoiceBusinessService` 与 `ResponseDispatcher`：状态迁移只生成 `List<DmEffect>`，经锁外 FIFO 队列交给外部 `EffectDispatcher` 执行；执行结果（`BusinessCompleted / Failed`、`PlaybackStarted / Ended / Failed`）作为标准事件带回 `(sessionId, recordId, ver?)` 驱动下一跳。
2. **领域插件注册表（`DomainAdapterRegistry`）**：
   - 在 `:business:api` 定义统一插件契约 `DomainAdapter`（含 `domain`、`claim/normalize`、`DomainTaskPolicy`、`execute`），替代当前硬编码 `when (OperationId)`。
   - 将 **车控（climate / window）**、**导航（navigation）**、**新闻（news）**、**行程攻略（travel）**、**闲聊控制（conversation）** 各自封装为独立 `DomainAdapter` 注册进 `DomainAdapterRegistry`。
   - **彻底清空 `ResponseDispatcher` 中 4 处领域硬编码**（`intent.domain == "navigation"`、`news/read_briefing`、`climate/apply`、`conversation`）。
3. **无状态 `DialogActResolver` 从 `:app` 下沉至 `:business`**：
   - 将 `AutoVoice/app/.../NavigationInputController.kt` 中的 `CandidateAnswer` 正则与二轮指令映射抽离为无状态 `DialogActResolver`（支持 `SELECT / CONFIRM / DENY / CANCEL / DISMISS / REPEAT / NEW_REQUEST`），不持有任务状态、不校验 `ver`；最终校验与状态推进只发生在 `:dm` 的 `TaskCoordinator`。
   - `NavigationInputController` 瘦身为纯 UI 视图绑定与点击事件转发器。
4. **操作目录单一事实源（`shared/contracts/operations.json`）**：
   - 新增 `shared/contracts/operations.json`，集中声明每个合法动作的 `operationId`、`domain`、`intent`、`priorityClass`（端/云仲裁白名单）、`slotsSchema`、`speakTemplateKey`。
   - 新增 `shared/verify-operations-consistency.mjs` 并接入 `.github/workflows/ci.yml`：自动校验端侧 `OperationId.kt` / `LocalCommandRules`、云端 `VehicleAgentTools.java` / `SpeakTexts.java` / 仲裁白名单集合与 `operations.json` 完全一致，漂移即红。

---

### 阶段 3（PR-3）：高杠杆测试确定性（虚拟时间仲裁 + 跨端协议符合性）

**目标**：彻底补齐架构评估中指出的两个最高风险测试断层——双仲裁器墙钟盲区与跨端协议漂移盲区。

#### 具体改动清单

1. **端侧 `OnDeviceRaceArbiter` 注入虚拟时间**：
   - `AutoVoice/engine/build.gradle.kts` 增加 `testImplementation(libs.coroutines.test)`。
   - `OnDeviceRaceArbiter` 构造器支持注入 `dispatcher: CoroutineDispatcher = Dispatchers.Default` 与 `monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }`（默认值保持生产零变化）；内部所有截止时间判断统一读 `monotonicMs()` 替代写死的 `System.nanoTime()`。
   - 重写 `OnDeviceRaceArbiterTest` 使用 `runTest` + `StandardTestDispatcher` + `advanceTimeBy`，使用生产真实窗口值（`cloudWaitMs = 2000` / `3000`、`pendingWaitMs = 50_000`），新增确定性边界用例：
     - 云端恰好在 `cloudWaitMs - 1`、`cloudWaitMs`、`cloudWaitMs + 1` 到达；
     - `pending` 延长与本地超时同刻到达；
     - 高优先级本地命令与云端同时入队；
     - 同一 `recordId` 重复输出严格受单输出账本拦截。
2. **服务端 `RaceArbiter` 注入虚拟调度器**：
   - 在 `AutoVoiceServer/arbitration` 中抽出轻量 `ArbiterScheduler` 接口（生产实现包装 `ScheduledExecutorService`，测试实现用可控虚拟时钟队列 + 复用 `contracts/src/testFixtures` 中的 `TestClock`）。
   - 重写 `RaceArbiterTest`，清除所有 `Thread.sleep` 与真实 300~1000ms 等待，精准锁死“离线空调优选 vs LLM 宽限期边界”与“队列溢出显式失败”。
3. **跨端协议符合性回归（CI 必跑）**：
   - 基于 `shared/protocol.md` 新增自动化协议剧本测试（启动真实 Spring Boot `VoiceGatewayHandler` 随机端口，运行 Node 协议符合性客户端覆盖 `hello / ready / text_request / audio_start-end / travel_start / news_start / cancel_turn / navigation_proposal`），并将录制到的真实服务端下行帧喂给 Android `GatewayBridge` / `GatewaySharedContractTest` 校验。

---

### 阶段 4（PR-4）：服务端网关拆解与通用任务上下文协议

**目标**：把 `VoiceGatewayHandler`（1489 行）按已画好的职责缝拆解到可维护规模，并补齐通用任务上下文同步与遥测单调排序。

#### 具体改动清单

1. **拆分 `VoiceGatewayHandler.java`（1489 行 → `< 450` 行）**：
   - 将现有已存在的组件彻底接管调用点，拆出独立协作者：
     - `GatewayHandshakeHandler`（鉴权、hello 截止、能力协商、连接恢复）
     - `GatewayTurnCoordinator`（轮次槽、`TurnOutputPermit`、取消、排空闸门）
     - `GatewayStreamEndpoint`（`travel_start`、`news_start`、`document_stream`、`news_stream` 统一流式端点）
   - `VoiceGatewayHandler` 仅保留 WebSocket 生命周期与帧路由，构造参数收敛至 `≤ 6` 个；对应 `VoiceGatewayHandlerTest` 按职责拆分，消除 13 参手工构造重复。
2. **统一任务上下文协议与遥测身份**：
   - 协议补齐通用 `context_publish / context_close`（携带 `sessionId + originRecordId + ver`），断线自动清除，不再只为导航维护特化字段；
   - 端云遥测事件统一携带 `sessionId + recordId + seq`（每轮单调序号），解决时间线因端云双时钟偏移导致的“结果早于原因”乱序问题。

---

## 3. 验收标准（Machine-Verifiable Acceptance Criteria）

每一项标准都必须能由**第三方在干净环境用命令直接复现红/绿**，不接受口头声称。

### 3.1 架构不变量与静态门禁（CI 自动强制）

| 编号 | 验收项 | 可执行校验方式 | 通过判据 |
| --- | --- | --- | --- |
| **AC-ARCH-1** | 端侧模块边界零越界 | `cd AutoVoice && ./gradlew verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary` | 退出码 `0`；`:dm` 编译类路径中业务依赖仅为 `:business:api`，`:business` 零依赖 `:dm` |
| **AC-ARCH-2** | 服务端模块边界零越界 | `cd AutoVoiceServer && ./gradlew verifyServerModuleBoundaries` | 退出码 `0` |
| **AC-ARCH-3** | `:dm` 内核零领域硬编码 | 静态扫描 `AutoVoice/dm/src/main/**` | 不含 `"navigation"`、`"news"`、`"climate"`、`"travel"`、`awaitingNews`、`newsWaiting` 字符串/标识符（0 命中） |
| **AC-ARCH-4** | `:dm` 内核零旧身份别名 | 静态扫描 `AutoVoice/dm/src/main/**` | `DialogueSnapshot` 与 `TaskCoordinator` 中 `interactionId`、`turnId`、`listenWindowGeneration`、`taskId`、`planId`、`effectId` 出现次数为 `0`（仅存 `sessionId / recordId / ver`） |
| **AC-ARCH-5** | 操作目录单一事实源一致 | `node shared/verify-operations-consistency.mjs` | 端侧 `OperationId` / 规则、云端 `VehicleAgentTools` / `SpeakTexts` / 仲裁白名单与 `shared/contracts/operations.json` 集合 100% 一致 |
| **AC-ARCH-6** | `VoiceGatewayHandler` 瘦身达标 | 统计 `VoiceGatewayHandler.java` 行数与构造器参数数 | 源码 `< 450` 行，主构造器参数 `≤ 6` 个 |

### 3.2 并发、时序与防旧不变量（8 大竞态场景 100% 自动化覆盖）

必须在 `:dm` 与 `:business` 单元测试中具备具名用例，逐条锁定：

| 编号 | 竞态 / 异常场景 | 预期 DM 行为（断言标准） |
| --- | --- | --- |
| **AC-RACE-1** | 新唤醒后迟到的旧 ASR / NLU / 云端语义 | `IdentityGuard` 因 `sessionId` 不匹配拒绝（记 `STALE_SESSION`），不触发状态迁移，产出 `0` 个 `DmEffect` |
| **AC-RACE-2** | 同一 `sessionId` 内上一轮 `recordId` 迟到的最终语义 | `IdentityGuard` 因 `recordId` 不匹配拒绝（记 `STALE_RECORD`），不覆盖当前轮，不播报不执行 |
| **AC-RACE-3** | 旧候选列表的 UI 点击或语音“选第二个” | `TaskKey.ver` 已递增，`IdentityGuard` 拒绝（记 `STALE_TASK_VER`），不误选新列表 |
| **AC-RACE-4** | UI 点击与语音在同一毫秒并发选择同一候选 | 原子迁移下仅首个请求将 `ver` 推进并转 `EXECUTING`，第二个请求被拒绝，业务动作仅执行 **1 次** |
| **AC-RACE-5** | 旧任务定时器 / 旧追问窗口定时器超时 | 定时器回调携带 `(sessionId, originRecordId, ver)`，`ver` 或 `sessionId` 不匹配时直接忽略，不关闭新任务 |
| **AC-RACE-6** | 旧播报的 `PlaybackEnded / PlaybackFailed` 回调 | 回调 `recordId` 不等于当前播报 `recordId`，直接忽略，不将新轮打回 `LISTENING` |
| **AC-RACE-7** | 断线（`ConnectionLost`）、退后台、进闲聊 | 立即以 `ABORTED / CANCELLED` 结束活跃任务（终态 `EndTask` 仅发布 **1 次**），关闭上下文，重建/清空 `sessionId`，不重放、不补执行 |
| **AC-RACE-8** | 导航二轮越界/歧义选择（如只有 3 个候选却说“第 5 个”） | 保持 `WAITING_INPUT`、不替换既有候选、发出澄清 `Speak` 与监听重置、`ver` 递增 |

### 3.3 业务回归与流式长任务验收

| 编号 | 验收项 | 通过判据 |
| --- | --- | --- |
| **AC-BIZ-1** | 导航二轮全链路回放 | `node shared/verify-navigation-replay.mjs` 100% 通过；首轮选点 → 二轮 `SELECT / CONFIRM / CANCEL / REPEAT` → 地图派发全通 |
| **AC-BIZ-2** | 新闻播报 & 行程攻略归入通用任务 | 均通过 `TaskCoordinator` 的 `EXECUTING` 生命周期管理；支持随时新唤醒/退出打断并释放下游流，超时后自动收敛且不再依赖 `DialogueSnapshot.awaitingNews` |
| **AC-BIZ-3** | 动作幂等 | 同一 `recordId` 重复触发 `ExecuteBusiness`，`ActionExecutionGateway` 严格拦截返回 `DUPLICATE`，车控/导航仅执行 1 次 |
| **AC-BIZ-4** | 扩展成本实测 | 以新增一个模拟业务动作（如 `seat.heat_on`）为基准验证：无需修改 `:dm` 内核与 `ResponseDispatcher` 任何一行代码 |

### 3.4 可测试性与跨端契约门禁

| 编号 | 验收项 | 可执行校验方式 | 通过判据 |
| --- | --- | --- | --- |
| **AC-TEST-1** | 双仲裁器零墙钟依赖 | 扫描 `OnDeviceRaceArbiterTest.kt`、`RaceArbiterTest.java` | `Thread.sleep` 与真实墙钟 `delay` 出现次数为 **`0`**；使用生产超时值（`2000ms` / `50000ms` / `1500ms`）在 `< 500ms` 内确定性跑完 |
| **AC-TEST-2** | 跨端协议符合性 | CI 新增协议符合性 job + `shared/validate-fixtures.mjs` | 真实 Spring Boot 网关全剧本通过；人为篡改一个下行字段名或错误码时该 job 必红 |
| **AC-TEST-3** | 既有全量 CI 零退化 | 全部 6 项必选 CI 检查 + 覆盖率门禁（服务端 ≥ 75%，`:dm`/`:engine`/`:business` ≥ 70%） | 100% 全绿，无新增 flaky test |
| **AC-OBS-1** | 遥测时间线因果有序 | 抽检一轮完整对话事件序列（含端侧与云端） | 所有事件携带同一 `sessionId + recordId` 及单调 `seq`，不出现“TTS 命中早于云端仲裁”的因果倒置 |

### 3.5 性能与稳定性底线

- **DM 内部状态决策 P95**（不含 ASR / LLM / 业务 IO / TTS 耗时）：`< 5ms`（JVM 基准压测）；
- **内存有界性**：单会话连续运行 1,000 轮对话（含异常/打断/超时），`ContextCoordinator` 历史与 `ActionExecutionGateway` 幂等集严格受上限约束（≤ 64 轮），无泄漏；
- **影子/灰度安全**（如有需要）：接入 `EffectDispatcher` 的空实现即可运行影子比对，不写业务、不发播报。

---

## 4. 风险与回滚策略

| 风险 | 缓解措施 | 回滚方式 |
| --- | --- | --- |
| PR-1 重命名 `interactionId/turnId → sessionId/recordId` 涉及面较广 | 先在内部保留短期兼容构造器/typealias，单 PR 内完成全部调用点与测试迁移后即刻删除，不留双套字段 | 单 PR 粒度 `git revert`，不影响服务端协议兼容 |
| 导航多途经点编辑与高德回执逻辑复杂 | 阶段 1 仅迁移 `TaskCoordinator` 所有权与 `TaskKey`，不改动 `:navigation-domain` 的纯状态机 `decide(state, event)`，并以 `verify-navigation-replay.mjs` 保底 | 导航领域纯函数零改动，风险隔离在适配边界 |
| `ResponseDispatcher` 拆解为 `DmEffect` 影响现有播报时序 | 保持 `ConversationController` 与 `TaskCoordinator` 现有的“锁内迁移 + 锁外 FIFO 排空”语义不变，只把闭包替换成具名 `DmEffect` | 按 PR-2 独立回滚 |

---

## 5. 下一步确认

请审阅上述 **瘦身定版方案（2 ID + 1 局部整数、单通道单意图、4 阶段 PR 拆分与可机器验收标准）**。确认无误后，请直接点击 **Proceed** 或回复我，我将基于最新 `origin/dev` 新拉分支启动 **阶段 1（PR-1：DM 内核归位 + 身份收敛 + 清除 `awaitingNews` 等领域泄露）**。

# DM 状态机审查、上下文管理与模块边界设计

> 本页的测试附件链接指向[本地证据索引](../../99-archive/references/local-evidence.md)，可查原始路径和校验信息。附件未随 Git 分发。

> 区分实际模块归属与统一 DM 的目标方案，保留历史评估基线。 参见 [当前架构入口](../../current-architecture.md)、[AutoVoice 统一 DM 架构优化方案、实施蓝图与验收标准](../plans/2026-12-18-unified-dm-optimization.md)。

日期：2026-12-02。状态：设计草案与代码审查；未实施功能修复、未部署。延续用户“先不要实施”，配合 [统一 Engine / DOA 设计](2026-11-23-simulated-doa-design.md)。

## 1. 已确认方向与本轮范围

- Engine 独立封装录音、唤醒、DOA 准入、端云 ASR/NLU 和仲裁，外部只使用统一能力接口。
- DM 位于 Engine 外；TTS 独立；通信也独立，CloudAsrEngine/CloudNluEngine 使用通信能力。
- PGS 从首版接口完整支持，不因当前 SDK 无过程结果而省略。
- startRecognition(doa) 按区开启，startRecognition(0) 非法；stopRecognition(0) 停止全部识别。
- 模拟 DOA 1～4，默认 1；切区必须重新唤醒并开始独立新对话，不恢复旧区上下文。
- 导航仍展示候选并要求明确选择/确认；旧九月文档中的自动选最近地点规则已被十一月政策替代。

本轮检查实际五态状态机、ConversationController、任务协调器、BusinessDialogueController、NavigationSession、AppDialogueManager、VoiceBusinessService、ResponseDispatcher、MainViewModel 以及业务远端通道，并抽查服务端 BusinessTaskStore/BusinessDialogueService 的上下文身份。没有把历史文档的已完成状态当作当前代码验证。

## 2. 审查结果与证据强度

### 2.1 可保留的基础

- 现有交互五态为 DORMANT / LISTENING / PROCESSING / RESPONDING / SPEAKING；任务状态另行管理，不应把导航等待、选点等业务状态塞入交互枚举。
- VAD/capture 不是业务新轮证据；ASR 话语成立或有效最终语义才准入。DORMANT 不会被普通迟到识别证据唤醒。
- ConversationController 校验 turnId，续听窗口有 listenWindowGeneration；TaskDialogueCoordinator 使用 task identity/revision 和原子 claim，已有旧结果及点击/语音竞争保护。
- 云端业务请求存在冻结 BusinessDialogueInput、baseRevision、expectationId、proposalId 和 connection generation 的机制；服务端准备、stage、采用分离。这些机制应收敛整合而不是推倒重写。

### 2.2 已复现的两个模块级缺陷

使用当前四个生产源文件重新编译，没有使用旧 build/classes，也没有参考实现替身。诊断入口：[run-probe.ps1](../../99-archive/references/local-evidence.md#ev-057)。

本轮证据：[输出](../../99-archive/references/local-evidence.md#ev-054)、[源码 SHA256](../../99-archive/references/local-evidence.md#ev-055)。

| 编号 | 位置与触发 | 观察结果 | 修复设计方向 |
| --- | --- | --- | --- |
| DM-A01 | ConversationController.kt:110；已准入但未收尾的 LISTENING 轮，调用 onFollowUpExpired(interactionId) 不带 expected | 先清 admission/capture，再由底层状态机拒绝关闭活跃轮；留下 turnId，但 onInputFinalized 返回 false，无法正常进入 PROCESSING | 先原子校验完整窗口和空闲条件，再做任何清理；明确区分用户取消与窗口到期事件 |
| DM-A02 | ConversationController.kt:264；onWake 先发 pending=false 回调，该观察者抛异常 | 状态已为 LISTENING，后续 onState 留在队列，已发布状态数为 0；没有下一次调用就不会继续分发 | 单个观察者失败不能阻塞后续关键效果；建立明确的效果异常隔离和终态处理 |

现有四个测试类中 30 个普通 @Test 方法直接调用通过，两个补充契约断言失败，诊断退出码为 1。该入口不是 Gradle/JUnit 引擎全套执行，不支持推广为整个 DM/Android 验收通过。DM-A01 的无 expected 调用确实存在于 MainViewModel 关闭候选入口；真机事件交错尚未执行。DM-A02 使用故障注入验证异常路径，未声称已在用户设备发生。

### 2.3 已确认的职责混杂与待验证风险

1. MainViewModel.kt:304～368、573～602、649 附近同时准备业务 UI 动作、执行草稿解析/路线准备、调用业务 controller 和向多个状态拥有者分发结果。它不是纯 UI 投影，存在绕过单一 DM 入口的路径。
2. AppDialogueManager 位于 navigation 包，直接创建 NavigationSession/NavigationExecutor，并实现 draftCommand 的文本规则。通用对话调度与导航策略尚未分离。
3. NavigationSession 与 BusinessDialogueController 各自拥有 TaskDialogueCoordinator，通过 closeLegacy / legacy_replaced 回调相互结束任务。迁移期间已有互斥保护，但不是同一个原子活动任务槽；并发替换与效果失败需要集成测试，不能仅凭两个独立锁认定互斥完备。
4. 旧导航 UI 的 selectCandidate 在处理点击时读取最新 snapshot 再填 task/revision；dismissSelection 也可不带预期身份。新业务 UI 已携带 ref。旧 UI 缺少“用户看见的版本”这一输入，必须统一为带版本的事件。是否造成错误执行受 candidateId 唯一性及下游校验影响，本轮未宣称已复现错误导航。
5. BusinessDialogueController.emit 在其状态锁内调用 sendEvent；executeOnce 的有效性校验和锁外 execute 之间存在并发切换窗口。需要明确串行提交边界；这里记录为结构风险，不把未运行的并发交错当已复现故障。
6. 当前身份包含 interaction、turn、task、revision 和 connection generation，但尚无完整 DOA/source epoch 契约；仅按音区编号判断不足以防止 1→2→1 的旧结果复活。
7. 当前 VoiceBusinessService 主要管理阶段超时；历史文档写有 60 秒全交互上限，代码与部分长播报测试并不等价。本次确认采用阶段超时，历史 60 秒全交互上限不适用。

## 3. 推荐结构与方案取舍

推荐一个 DialogueManager 门面，内部组合交互状态、任务状态和上下文存储，经一个串行事件入口处理。复用现有状态机及身份校验逻辑，逐步迁移职责。

另外两个方案不推荐：只给当前多处调用包一层门面，不能解决原子性和上下文多写者；把所有交互、业务任务、设备状态合成大状态机，会形成状态组合膨胀。这里保留交互与任务两个正交维度，单一调度入口及唯一活动任务拥有者。

```text
UI/ViewModel ── UserEvent(显示时的身份/版本) ──> DialogueManager
UI/ViewModel <── 只读 DialogueViewState ────── DialogueManager
                                                  │
                  ┌───────────────────────────────┼─────────────────────┐
                  ▼                               ▼                     ▼
           VoiceEngine API                  BusinessPort             TTS API
                  │                               │                     │
     ASR/NLU代理、唤醒、采集、仲裁         领域策略/查询/执行/实际状态      合成/缓存/播放
                  │                               │                     │
        语音远端适配器                     业务远端适配器          TTS远端适配器
                  └───────────────────────────────┼─────────────────────┘
                                                  ▼
                                      独立通信模块公共端口
                                   连接、鉴权、传输、订阅、代次
                                                  ▼
                                                云端
```

模块之间传递中立 DTO、不可变事件和结果；业务运行时状态可另行发布只读业务视图给 UI，不能因此允许 UI 直接修改 DM 或执行待确认动作。

## 4. DM 状态模型与事件处理

### 4.1 交互五态保持稳定

| 状态 | 含义与主要入口 | 离开条件 |
| --- | --- | --- |
| DORMANT | 没有有效语音交互授权 | 有效唤醒或显式用户输入；迟到 ASR/NLU 不创建授权 |
| LISTENING | 等待输入，或已准入且尚未收尾的输入；用 activeTurn 区分 | 已准入输入收尾→PROCESSING；有效最终语义可按既有策略准入并进入 RESPONDING；空闲窗口到期/显式结束→DORMANT |
| PROCESSING | 已提交输入等待理解/处理 | 当前有效语义采用→RESPONDING；失败/超时按任务策略收口 |
| RESPONDING | 已决定输出，正在准备或等待播放 | 真实 PlaybackStarted→SPEAKING；无输出/准备失败→按任务期待返回 LISTENING 或结束 |
| SPEAKING | TTS 确认正在播放 | 同一 outputId 的结束/失败→按任务期待返回 LISTENING 或结束；有效新轮按打断策略切换 |

最终细化需保证每个失败、取消、无输出和超时都有终态。输出身份使用 outputId，不把多个播放片段的结束都当作整个逻辑回复结束。正在采集、通信连接是否可用分别由 Engine/通信模块拥有，不再另造同义“对话状态”。

### 4.2 任务状态独立

DM 只有一个活动对话任务槽，管理 taskId、revision、domain、期望输入和处理阶段。可保留 WAITING_INPUT / WAITING_RESULT / EXECUTING 等任务阶段，终态移出活动槽并发布结束原因。业务长任务不等于对话任务：导航已开始后，导航业务运行时继续存在，DM 可以结束对话。

旧导航与新业务协议作为领域适配策略挂到同一个任务槽，迁移期间通过同一入口选择唯一拥有者，不再用两个 controller 相互 close 来维持双状态。

### 4.3 一个串行入口，状态与效果分开

建议公开 `dispatch(DialogueEvent)` 与只读状态流。事件包括 Wake、InputOpened、SpeechEstablished、InputFinalized、SemanticResult、UserSelect/Confirm/Dismiss、PlaybackEvent、BusinessCompleted、TimerExpired、SourceChanged、TransportChanged、HostLifecycle。

1. 在串行处理域校验作用域、身份、版本和期限，转换状态，形成不可变效果。
2. UI/监听通知、Engine 命令、TTS、业务查询和网络发送不在状态锁中执行。观察者抛错记入错误出口，不能阻断后续清理和状态发布。
3. 异步完成重新作为事件进入同一入口，不能直接修改当前任务或 ViewModel。
4. 为业务执行明确“授权提交”线性化点：事件域校验后提交有界执行队列/命令槽，切区与提交有确定先后；提交前失效则拒绝。提交后外部动作可能已经发生，不能宣称取消可撤回。
5. commandId/effectId 用于去重，结果仍按原任务归属记账；设备实际状态更新不因当前对话换了而丢弃，但不能重开旧对话或重复执行。
6. 事件和效果队列有界。过载必须显式失效受影响请求/会话；取消、切区、断线不能静默丢弃，也不能无界排队。

### 4.4 超时与显式结束分开

- ListeningWindowExpired 必须携带 interactionId、windowId、deadline；仅在该窗口仍空闲时生效。先校验，再同时清理准入和状态。
- UserDismiss/EndInteraction 为明确用户事件，携带任务/对话身份，可以按策略取消处理中或播报中的旧对话，不借用“续听到期”接口。
- 阶段期限在阶段进入时固定，重复 pending/PGS/UI 重绘不续期。计时使用单调时钟，触发事件后复查身份和期限。
- 连续对话没有总体超时。输入、处理、播报和续听使用各自的阶段期限；累计对话时长不触发结束。

## 5. 上下文模型：分层拥有、冻结输入、校验采用

不设计一个供各模块任意写的全局 Context Map。建议明确以下拥有者：

| 上下文 | 唯一拥有者 | 内容 | 生命周期 |
| --- | --- | --- | --- |
| InteractionContext | DM | interactionId、doa、输入授权作用域、模式、上下文版本、活动任务引用 | 唤醒/显式输入创建；切区、退出等使旧作用域失效 |
| TurnContext | DM 的请求登记；Engine 持有冻结副本 | requestId、inputId、原始作用域、任务版本、上下文快照引用 | 请求准入时冻结；终态后按有界策略保留去重证据 |
| TaskContext | DM 管任务身份/期待；领域策略提供类型化不可变数据 | taskId、revision、domain、expectationId、候选/槽位快照引用、期限 | 采用提议才更新；替换/关闭后不能被旧结果复活 |
| DialogueMemory | DM 上下文策略；本地/远端存储实现 | 已采用的用户轮、回复、摘要及记忆版本 | 按交互作用域隔离；切区新会话不继承旧话题 |
| BusinessRuntime | 业务模块 | 实际导航路线/状态、已保存地点、设备执行结果 | 独立于对话，切区不停止现有导航或删除持久数据 |
| TransportContext | 通信模块 | 已认证连接身份、connectionEpoch、通道/订阅、请求传输状态 | 连接建立/断开；不能充当对话唤醒或业务执行授权 |
| UiState | ViewModel | 上述只读投影及纯展示状态，例如展开/滚动 | 页面生命周期；不作为 NLU/执行的上下文权威 |

逻辑上 TaskContext 唯一写者是 DM 的领域策略提交入口，业务模块不直接写 DM 存储；候选内容可以引用业务提供的不可变快照，不在多处维护独立可变列表。

### 5.1 每轮输入冻结与结果采用

DM 在请求启动前生成不可变 InputContext，关联 interaction/scope、任务引用及 revision、memoryVersion、必要业务事实快照。Engine 绑定后再准入音频或提交文本，不能先上传再读取“最新任务”。公共接口可用预先绑定的不可变作用域句柄保持 startRecognition(doa) 签名；具体握手必须明确成功后才允许输入，调用顺序不能依赖偶然线程时序。

CloudAsrEngine 仅消费识别所需音区、语言等；CloudNluEngine 取得语义理解所需上下文。位置、路线状态等通过业务端口按请求快照提供，不让 Engine 反向读取 ViewModel。

结果只能提出修改：DM 复查 scope、requestId、活动任务身份、baseRevision、expectationId 和期限；当前结果采用后才更新任务/记忆并产生效果。上下文改变后旧结果不得覆盖新版本。UI 选择和语音选择最终进入同一采用/确认入口。

### 5.2 端云上下文一致性

- 区分本地 interactionId、远端 businessTaskId、transport sessionId，维护明确映射。现有端云 businessRevision 各有职责，不能简单删除为一个全局自增数。
- 采用确认需要 `eventId + taskId + baseRevision + proposalId` 等精确身份，保留现有 ADOPT/SELECT/CONFIRM/CLOSE/EXECUTION_RESULT 机制。客户端采用并不等于服务端已经确认；未确认依赖必须等待有序提交保证或得到明确 ADOPTION_PENDING。
- 云端接到请求时只使用请求固定的上下文版本，不回退到连接里最近候选。服务端缺上下文或版本不符时明确失败，不用旧列表补全。
- 当前服务端任务按 owner/session/connection generation 归属；目标协议增加请求级逻辑 conversationId，隔离候选、任务、模型历史和摘要。该 ID 由 DM 创建，与现有 interactionId 建立一一映射（优先复用同一值，不再增加独立变化的身份），不等同于物理连接 sessionId 或单轮 requestId。
- 每次新对话创建全新 conversationId；同一连续对话的多轮请求共享该 ID。服务端在已认证主体/设备的归属范围内，按该 ID 查找或原子创建上下文，绝不回退到同连接最近对话；客户端不能靠指定他人的 ID 访问其上下文。请求与响应完整关联 conversationId/requestId，异步任务绑定创建时的身份。
- 新对话不等待旧上下文删除或远端取消确认。旧上下文可以通过 CLOSE/TTL 后续回收，清理失败不得把旧状态带入新 ID，也不阻塞使用新 ID 的请求。此项是目标协议设计，不能假定当前服务端已经实现。
- 是否支持此隔离契约在连接能力协商/版本兼容中判断，无需每次切区另做“隔离确认”。不支持或拒绝契约的云端路由明确不可用，不退回旧全局上下文；本地能力仍按其独立可用性运行。本地识别不能被旧云端清理等待阻塞。
- 通信重连不自动恢复旧唤醒授权、待确认任务或动作，不重放音频。语音相关失败按 Engine 请求收口；业务事件失败由业务端口反馈 DM，而不是让通信模块直接清业务状态。

### 5.3 DOA 切换与记忆清理

先在 DM 事件域撤销旧输入/执行授权并提升交互作用域，再发 stopRecognition(0)、取消旧作用域请求、终止旧助手回答、清理待确认任务和旧对话记忆；保留业务运行时。新声源等待有效唤醒后创建新交互。

旧请求远端取消失败也不能恢复本地授权；新云端请求需具备新的逻辑隔离身份。1→2→1 永远是三个周期。文本入口默认沿用当前有效业务交互的独立输入策略；切区后文本也不得携带旧任务/记忆，不通过 doa=0 表示文字。

新流程不设置“等待云端清理/切区确认”阶段。完成本地旧授权失效后，新区正常等待唤醒；有效唤醒后绑定新 conversationId，开启相应音区识别。云端失败按普通能力降级/请求失败处理，不能恢复旧上下文。本地授权隔离本身失败时保持未唤醒并报告错误。

### 5.4 记忆内容与容量

- DM 为每轮请求分别记录是否已收到仲裁后的有效 NLU。当前会话、本轮 ASR 在 NLU 之前到达时可更新该轮文本；NLU 到达后冻结，随后收到的该轮 ASR 丢弃。先后以 DM 串行事件处理顺序为准。旧轮 NLU 不关闭新轮的更新窗口。
- 只把最终采用的输入和输出写入正式对话记忆；PGS 属临时展示，同一轮最终识别可以修订临时文本，候选失败和被淘汰回复不形成事实。回复记录区分已采用、已展示、已播放及被打断，不能把未播完的内容当作用户已经听完。
- 执行动作只有业务回执确认后才记为成功；UNKNOWN 保持未确定，不把“已发请求”写成“已经导航”。
- 最近轮数、文本量、摘要大小、候选数量、在途请求及去重记录均有上限/TTL；具体值在实现计划依据现有约束给出，不增加无限历史。
- 删除对话只删除该作用域的会话记忆及待确认状态；长期保存地点等显式持久业务数据由业务模块管理。

## 6. DM、业务和 UI 的接口边界

### DM

负责交互生命周期、当前输入授权、任务槽、对话上下文、期待回答、超时/打断策略、结果采用和效果调度。依赖 Engine API、TTS API、BusinessPort/DomainPolicy；不依赖 Compose、Activity、地图 SDK 或具体通信实现。

### 业务

提供领域策略、查询、参数校验、候选及计划构建、命令执行和业务真实状态。NavigationDialoguePolicy 解释导航语义/本地快捷指令、产生领域提议；NavigationExecutor 操作地图能力。诸如草稿文本规则、路线归一化、已保存地点处理移出 MainViewModel 和通用 DM。

业务按域注册，例如 climate/window/navigation；每个操作有稳定 operationId，执行实例另有 invocationId。域声明参数 schema、可用条件及确认策略，DM 管理补槽、选择、二轮确认的任务身份和生命周期。完整结构见 [业务域与操作设计](2026-12-02-business-domain-operations-design.md)。当前 NAVIGATE 专用执行载荷需演进为通用域操作契约，不能把导航字段作为所有业务的共同参数。

建议 BusinessPort 输出 QueryResult / TaskProposal / ExecutionResult，命令携带 commandId 和关联任务身份。业务结果不能直接调用 TTS 或改 UI；DM 决定对话反馈，业务运行时独立更新实际设备状态。领域校验/设备限制不能因已获 DM 授权而省略。

### UI / ViewModel

展示只读 DialogueViewState 与 BusinessViewState，发送用户事件；仅拥有展示状态，不解析业务命令、不持有任务期限、不自行判定是否唤醒、不直接执行导航或取消云请求。

选择/确认/关闭事件必须携带用户看到的 `interactionId + taskId + revision + candidateSetId/candidateId` 或不透明版本化 UI ref。DM 处理时校验该身份；不允许读取当前 snapshot 给旧点击补新版本。语音和 UI 都走同一执行授权和去重路径，UI 点击不需要伪造 ASR。

例：新候选替换旧候选后，旧页面的“第二个”点击只应得到 STALE 并刷新视图，不能被解释成新列表第二项。ViewModel 不应调用 navigationExecutor 或 engine.conversation。

## 7. 独立通信模块边界

通信能力不是 Engine 的内部模块。推荐沿用既有 gateway-client/message-dispatch 能力，收敛为独立公共通信端口；命名与 Gradle 组织待计划确定。

| 层 | 负责 | 不负责 |
| --- | --- | --- |
| 通信核心 | 连接、鉴权、心跳/重连、文本/二进制传输、通用请求关联、订阅注销、队列上限及连接状态 | ASR 文本含义、NLU 仲裁、DM 状态、导航确认或 TTS 播放策略 |
| Engine 的语音协议适配 | audio_start/chunk/end、ASR/NLU 请求及事件语义、共享单次音频上行 | 拥有全局连接、清理其他消费者资源 |
| 业务远端适配 | 业务上下文发布、采用/选择/关闭/回执协议，对外实现 BusinessDialogueRemotePort | 音频上传、直接调用 UI、替 DM 做对话授权 |
| TTS 远端适配 | 合成请求和音频响应映射 | ASR、候选仲裁和业务执行 |

宿主组合根创建通信模块并把公开能力注入各消费者。Engine.release 只取消自己的请求、注销监听及释放连接租约；业务/TTS 的请求不受影响。通信模块不知道“当前 DOA 已被唤醒”，只报告传输事实；识别及业务动作失败由对应能力模块翻译。

DM 与 Engine 之间仍完全通过统一 Engine API；DM 的业务远端协作通过 BusinessPort，与 Engine 并列使用通信基础设施，不需要借道 CloudNluEngine 发送业务确认。

## 8. 验证设计与剩余工作

仅 DM-A01/02 已做模块级补充复现，30 个普通现有测试方法的直接调用通过。下面是未来验收要求，均未绑定/未执行，不能当作新功能通过：

- 状态正常路径：唤醒、输入成立、输入结束、语义、准备、真实播放、结束、续听；语义早到、无输出、播放失败分别闭环。
- 异常：观察者抛错、发送阻塞/失败、队列过载、取消失败、服务端上下文缺失，必须收口且不遗留授权。
- 时序：旧窗口到期与新输入竞争；关闭 UI 与 ASR 收尾竞争；音区切换与业务提交竞争；同区 stop/start；旧播放结束不能关闭新输出。
- 上下文：PGS 修订不写正式记忆；候选替换后旧序号/点击失效；新文本及 1→2→1 不带旧任务；服务端同物理连接不同逻辑 scope 互不读取记忆。
- 远端隔离：旧 CLOSE 超时/丢失不阻塞新 conversationId；新旧请求交错仍按原 ID 访问候选和模型记忆；缺 ID/不支持协议/跨主体 ID 必须明确拒绝，不能回退最近对话。
- 边界：UI 不直接调用执行器，DM 不依赖厂商/通信实现，Engine 不拥有通信或 TTS；独立模块编译和真实接线测试。
- 业务：显式候选确认、语音/点击首个有效授权仅提交一次；回执丢失不重做；已导航时切区保留实际导航。

修复实施前将这些用例追加到版本化 acceptance/architecture catalogue，绑定实际模块先观察失败，再改生产代码。每批仍需离线 QA、dev 完整 text/route/voice/statistics 门禁；触及采集/端点/打断时加 Android ASR 比较。此次未部署，也未运行这些完整门禁或真机/驾驶验收。

尚待设计收敛：完整 Engine 上下文握手签名、远端逻辑 scope 协议及迁移兼容。上述方案是建议，未将用户对大方向的确认解释为对所有具体签名/策略的确认。

独立设计核对曾指出“云端隔离未确认时是否允许本地继续”的表述冲突。随后方案改为新 conversationId 隔离、旧上下文异步回收，移除每次切区等待清理确认的流程。当前仍是供用户审阅的设计提案，不代表该协议已经实施或已完成验证。

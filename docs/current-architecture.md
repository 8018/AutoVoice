# 当前架构入口

本页记录当前客户端代码边界；它不代表 `main` 已合并或生产环境已部署。实际发布状态以对应 CI 和部署记录为准。

## 边界

`audio-frontend` 处理信号与 VAD；本地/云端 ASR 负责文本与话语成立，NLU 负责语义。端侧仲裁器是常驻候选流水线，只决定每个 turn 是否已输出及候选优先级；`ConversationController` 才判断是否为当前轮。`VoiceEngine` 负责这些边界的编排，采用后的语义交给 `BusinessHandler`。

DM 通过 `:business:api` 的 `BusinessHandler.handle(BusinessCommand)` 执行已采纳的语义。`turnId` 标识本轮执行，`operationId` 标识稳定的业务动作，例如 `climate.set_temperature`、`window.power_on`、`navigation.select`。本地语义、云端语义和导航候选点击共用业务入口。`:business` 负责分派、重复执行保护、车控状态以及导航任务校验；App 提供拉起高德与刷新界面的回调。

`AppDialogueManager` 负责导航任务、候选选择、延时聆听 revision、后台及连接变化的任务收口，并拥有进入/退出闲聊域的业务决定；`MainViewModel` 只转发事件并投影状态。`RecordingCoordinator` 的锁域标记只决定麦克风路由，`GatewayRealtimeChatChannel` 的 desired/ready 与 generation 只表示上游传输事实。普通会话状态仍由 `ConversationController` 管理，导航多轮状态仍由 `NavigationSession` 管理，三者不是同一个状态机。

`GatewayClient` 仅负责连接与原始消息，依赖 `GatewaySocketTransport`；`OkHttpGatewaySocketTransport` 封装实际 WebSocket，Retrofit 只用于 REST 遥测。`GatewayProtocolSender` 负责编码上行；`GatewayBridge` 负责按类型分发下行、请求槽与音频流关联，不再构造 ASR/NLU 引擎。`CloudAsrEngine`、`CloudNluEngine` 作为 VoiceEngine 云端候选链的模块向桥注册各自的消息类型，并与本地模块共用 `AsrEngine` / `NluEngine<Result>` 契约。云端两个模块共享一次音频上行；ASR 增量与最终识别经过 Engine 的识别仲裁，NLU 候选经过 Engine 的语义仲裁。DM 通过 `:engine:api` 接收结果并管理对话状态。`GatewayTtsTransport` 单独管理 TTS 请求超时；`GatewayNavigationContextChannel` 管导航上下文发布和缺失反馈；`GatewayRealtimeChatChannel` 管闲聊连接、重连和输出代次。它们复用同一 WebSocket。闲聊输出使用 `RealtimePlaybackToken(generation,responseId)`，不伪造普通 turnId。新版端云协议还回显 `chatId`，客户端拒绝带旧 `chatId` 的迟到回复；旧服务端不回显时仍走兼容路径，不保证同等隔离。

`GatewayBusinessSpeechChannel` 管普通业务话语的分块上传、回复槽与取消/提交；`GatewayCloudRunner` 仅装配共享连接及这些业务通道。普通话语传输失败后结束本轮，不重放 PCM。普通业务与闲聊通道不共享轮次状态。

服务端 `VoiceGatewayHandler` 保留握手、连接配额、普通音频轮次和下行接线；`GatewayTtsEndpoint` 单独负责 TTS 请求的长度限制、有界线程池、合成、下行预算及错误回复。二者共享同一 `GatewayDownlink`，不增加 WebSocket 连接。

`TtsOutput` 内部持有合成、缓存、播放身份。业务输出与播放完成分开：未请求播放的业务结果通过 `onOutputSkipped` 从 RESPONDING 进入延时聆听，播放结果则由 TTS 生命周期驱动。

## 当前约束

- 断线结束当前操作；不重放音频、不补执行，不使用持久化动作账本保证恢复。
- 导航上下文随任务身份撤销；重连不恢复待选任务。
- 真机、真实 SDK、付费模型与故障/容量场景仍需单独验收，不可把单测通过等同于生产发布。
- `GatewayBridge` 和服务端 `VoiceGatewayHandler` 仍是下行分发/服务端普通音频接线聚合点；进一步拆分需保持协议兼容并分批验收。

# 当前架构入口

本页记录当前客户端代码边界；它不代表 `main` 已合并或生产环境已部署。实际发布状态以对应 CI 和部署记录为准。

## 边界

`audio-frontend` 处理信号与 VAD；本地/云端 ASR 负责文本与话语成立，NLU 负责语义。端侧仲裁器是常驻候选流水线，只决定每个 turn 是否已输出及候选优先级；`ConversationController` 才判断是否为当前轮。`VoiceEngine` 负责这些边界的编排，采用后的语义交给 `BusinessHandler`。

DM 通过 `:business:api` 的 `BusinessHandler.handle(BusinessCommand)` 执行已采纳的语义。`turnId` 标识本轮执行，`operationId` 标识稳定的业务动作，例如 `climate.set_temperature`、`window.power_on`、`navigation.select`。本地语义、云端语义和导航候选点击共用业务入口。`:business` 负责分派、重复执行保护、车控状态以及导航任务校验；App 提供拉起高德与刷新界面的回调。

导航域管理候选任务、版本校验、选择与取消。App 将界面事件交给业务；DM 根据已接受的取消及对应交互决定是否结束追问。`TravelGuideSession` 管理旅行指南的任务身份、文档拼接、长度上限和结束状态。界面展示业务发布的快照，网关适配层负责传递流消息。Engine 的 `:engine:audio-frontend` 持有 Android 录音驱动、预置 PCM 输入和 `RecordingCapture` 采集接口。Engine 的 `MicrophoneRouter` 将共享麦克风分配给唤醒、普通录音、追问监听和实时对话。DM 的 `RecordingSession` 根据会话状态和追问窗口代次给出路由，并处理采集失败、退后台和退出实时对话。App 装配两者并转发权限和生命周期事件。`GatewayRealtimeChatChannel` 的 desired/ready 与 generation 只表示上游传输事实。普通会话状态仍由 `ConversationController` 管理，导航多轮状态仍由 `NavigationSession` 管理，三者不是同一个状态机。

`:common` 管理网关 WebSocket、消息分发、请求关联和遥测上传。遥测事件按轮聚合后进入有界队列，JSON 和音频分别调度；App 提供生命周期、时钟和日志。App 向引擎提供识别租约工厂和遥测写入接口。`GatewayRecognitionRuntime` 将同一租约的 `SpeechCommunication` 交给 `CloudAsrEngine` 和 `CloudNluEngine`。关闭租约只撤销本代等待和订阅，应用仍持有共享连接。两个代理只依赖 `:common:api` 的类型化事件与音频请求接口。ASR 订阅识别文本和话语成立事件，NLU 发起共享请求、接收语义回复并订阅 pending、回复文本和决策事件。一轮录音共用一次音频上行。网关协议解析和回复槽匹配在通信侧完成，识别与语义仲裁在 Engine 内完成。DM 通过 `:engine:api` 接收采用后的结果。

`:tts` 的 `GatewayTtsSynthesizer` 单独管理 TTS 请求超时；`GatewayNavigationContextChannel` 管导航上下文发布和缺失反馈；`GatewayRealtimeChatChannel` 管闲聊连接、重连和输出代次。它们复用同一 WebSocket。闲聊输出使用 `RealtimePlaybackToken(generation,responseId)`，不伪造普通 turnId。新版端云协议还回显 `chatId`，客户端拒绝带旧 `chatId` 的迟到回复；旧服务端不回显时仍走兼容路径，不保证同等隔离。

`GatewayBusinessSpeechChannel` 管普通业务话语的分块上传、回复槽与取消/提交；`GatewayCloudRunner` 仅装配共享连接及这些业务通道。普通话语传输失败后结束本轮，不重放 PCM。普通业务与闲聊通道不共享轮次状态。

服务端 `VoiceGatewayHandler` 保留握手、连接配额、普通音频轮次和下行接线；`GatewayTtsEndpoint` 单独负责 TTS 请求的长度限制、有界线程池、合成、下行预算及错误回复。二者共享同一 `GatewayDownlink`，不增加 WebSocket 连接。

DM 通过 `:tts:api` 的 `TtsOutput` 发起文本播报、音频播放、流式播放和停止。`:tts` 负责合成请求、缓存、播放身份与中断，`:tts:android` 负责 MediaPlayer、AudioTrack 及 Open 渠道的回声参考输出。App 装配渠道驱动并订阅播放事件。业务输出与播放完成分开：未请求播放的业务结果通过 `onOutputSkipped` 从 RESPONDING 进入延时聆听，播放结果则由 TTS 生命周期驱动。

## 客户端模块所有权

| 环节 | 状态归属与 App 接线 |
| --- | --- |
| 语音输入 | Engine 的 `RecognitionInput` 管理音区准入、采集标识、VAD 事件和实时输入代次。渠道的 `LocalEngineAssembly.createRoute` 将本地 ASR 和 NLU 绑定为 `LocalSpeechRoute`。App 连接平台事件、日志和遥测。 |
| 回复字幕 | Engine 的 `ReplyCaptionArbiter` 按 turnId 缓存累计回复文本，云端语义被采纳后放行。DM 校验当前轮，再通知 UI。ASR 转写和 PGS 走各自的事件路径。 |
| 网关与识别 | `:common` 持有网关会话、业务音频上传、文本请求、实时闲聊通道以及断线通知。Engine 的云 ASR/NLU 使用通信接口匹配识别请求，App 连接业务和界面回调。 |
| 播报 | `TtsOutput.speaking` 提供统一播放状态，App 将它接到打断检测。TTS 按播放身份处理结束、停止与替换。 |
| 能力展示 | Engine 根据组件健康、设备验证、采集路径和云路由计算功能可用性。App 获取权限变化，映射中文提示与 UI 控件。 |
| 定位与车况 | `:common:android` 获取手机定位并按单调时钟和精度筛选。App 提供权限检查、前台刷新和状态提示。`:business` 定义车辆坐标、可空电量百分比及校验，车控命令经业务入口执行。 |

## 当前约束

- 断线结束当前操作；不重放音频、不补执行，不使用持久化动作账本保证恢复。
- 导航上下文随任务身份撤销；重连不恢复待选任务。
- 真机、真实 SDK、付费模型与故障/容量场景仍需单独验收，不可把单测通过等同于生产发布。
- `GatewayBridge` 和服务端 `VoiceGatewayHandler` 仍是下行分发/服务端普通音频接线聚合点；进一步拆分需保持协议兼容并分批验收。

## 关联设计与适用范围

音频经过采集、前端处理和 VAD 后，端侧识别或云端通道产生候选，经过轮次准入和仲裁后交给业务执行或播报。旧草图中的 VLA、多模态和大模型路径是备选形态，是否装配应查目标构建。

来源：[AutoVoice](99-archive/sources/实现方式.md)

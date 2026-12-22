# AutoVoice 闲聊模式实施与验收方案

本文用于开发交接。远端 dev 基线为 5fab1596，保留分支 codex/chat-languages 为 03322857。当前手机和 dev 网关已回退。所有改动、阈值与试部署均为建议，本文不授权发布。

## 一、先明确要交付的行为

用户说“进入闲聊模式”后，应能判断系统正在连接、已可说话还是连接失败。只有实时通道可用且采集已启动，才能显示“正在听”。闲聊中不执行车控和导航。退出、失败或助手被关闭后立即结束采集并恢复普通指令。普通业务沿用现有规则、DeepSeek、业务工具和独立 TTS。保留 Classic 默认值，通过独立能力开关组合实时闲聊。既有 Omni 混合配置只用于对比复现。

## 二、证据与缺口

| 证据 | 能证明的结论 | 还需要验证 |
|---|---|---|
| 23:56:01，4394071f，准确转写“进入闲聊模式”，llm 返回 text，浮窗为“小麦” | Classic 普通回答给出进入的假象。构建时 VOICE_BACKEND=omni 未启用 Spring 运行时配置 | 两种后端都要覆盖进入、否定、引用和能力不可用 |
| 00:00:58，2dfea256，执行 conversation/enter_chat，浮窗“闲聊模式｜正在听” | 运行时切换 Omni 后，业务控制意图与界面切换成功 | 没有模型会话已就绪、有效上行或首包播放的充分证据 |
| 00:01:05.393 恢复唤醒，随后 9ac087f4、5328c91a 为 batch_fallback，并出现 Qwen HTTP 日志 | 要排查实时退出后普通请求走错链路 | 不能据此断定哪条超时触发，或仅凭 batch_fallback 断定会话残留 |
| Classic 下 7bf9f3a7 日语播放完成，2e391f69 泰文合成 32 字节、手机 16 帧，播放失败 | 普通 TTS 有独立故障，文字正确也可能没有可听音频 | 未验证日语发音质量及实时日、泰、韩效果，不推断具体供应商根因 |

### 需要分别验证的代码机制

- BusinessBackendConfig.java、ClassicBackendConfig.java、OmniBackendConfig.java 决定装配。两种后端共用 DeepSeek 业务模型。HybridBusinessChatSpeechProvider.route 负责入口匹配，未覆盖“陪我聊会儿天”“陪我聊天”。本次 Classic 失败即使完全匹配也无法走该入口。
- AssistantScreen.kt 的 LaunchedEffect + AssistantWindowController.kt 的 LISTEN 超时关闭浮窗。WakeMonitoringController.detachWindow → MainViewModel.endAssistantInput 会退出闲聊。GatewayBridge.awaitChatReady 等待网关，QwenOmniRealtimeChatProvider.awaitConnected 等待上游连接。三处均有 8 秒预算，开始时点不同。
- QwenOmniRealtimeChatProvider.onOpen 发送 session.update 即解除等待。RealtimeChatBridge.open 随即可能发送 chat_ready。GatewayRealtimeChatChannel 仅在 ready 后发送音频。现有 chatMode 标志无法证明这些步骤已经完成。
- HybridBusinessChatSpeechProvider.openRealtimeChat 包装的 sink 漏转发 onUserTranscript，接口默认空实现。chatSessions 按 sessionId 保存，关闭实时连接和清除业务标记没有统一完成。普通请求可能被引到 HTTP Qwen。必须复现同一逻辑会话的路由，避免把不同时刻的连接混为一谈。
- 保留分支只改了 6 个文件，涉及展示、提示词及其测试。可复用其多语言规则与展示文案，不能直接作为完整修复交付。

## 三、建议架构

保留 autovoice.speech.backend=classic。新增 autovoice.chat.realtime.enabled，默认 false，仅对 Classic 组合生效。旧 Omni + 新开关同时启用时启动校验拒绝冲突并给出明确错误。保留旧 Omni 契约，避免扩大本轮变更。若需以后支持旧 Omni 长期运行，应另行处理其 HTTP 回退与清理策略。

原因有二。ClassicOnlineSpeechProvider.defersBusinessSpeech() 返回 true，旧 Hybrid 沿用接口默认 false。GatewayHandshakeHandler 和 GatewayNavigationGuards 据此协商导航提案，NavigationTurnAssemblyTest 已明确预期差异。AppConfig 取配置与 provider 超时下限的较大值，旧 Hybrid 透传 Qwen 的 45 秒下限，会改变默认 15 秒的业务安全预算。直接全局启用旧 Omni 不能保证原业务行为。

推荐通过 GatewayOptions 向 GatewayConnection 单独注入 RealtimeChatProvider。未注入时保留对旧 Omni 的 instanceof 分支。Classic 仍处理普通语音和文字。入口只产生切换意图，连接生命周期由 RealtimeChatBridge 和客户端通道管理，普通请求的分流不读取持久闲聊标记。

| 阶段 | 界面和输入 | 退出条件 |
|---|---|---|
| 普通 | 原助手。准确命中口令后检查能力 | 不支持则明确提示，禁止返回已进入 |
| 连接中 | 显示“闲聊模式 · 正在连接”，不显示正在听。未就绪音频不跨代发送 | 模型就绪与本地采集成功后进入可用态。失败提示重试并回到普通 |
| 可用 | 持续显示模式与正在听、正在回复等阶段。提示如何切换语言和退出 | 语音退出、手动关闭、权限撤销、锁屏或独立闲置到期 |
| 结束中 | 撤销发送与播放权限，释放采集和会话 | 当前代只结束一次，恢复普通唤醒。晚到响应不得复活会话 |

不增加无限监听。建议初始连接总预算 10 秒，子步骤共享剩余时间。可用后连续静默 30 秒自动退出，播报期间暂停静默倒计时，播报结束重新计时。该数值为产品试验建议，实施时以单调时钟、边界用例及实测确定。保留普通模式原超时。建议新能力的首版断线即结束并明示用户重新进入，若保留现有一次重连，必须在同一截止时间内重新授权，单独验证旧代隔离及语言偏好处理。

## 四、执行任务与依赖

下列新增名称均为建议。先完成 A 并冻结协议和退出行为，B、C、D 可并行。E 与 C 共用 QwenOmniRealtimeChatProvider，由同一负责人串行修改，语言样本可提前并行准备。F 等 B、C、D、E 联调，G 依赖 A 至 F。H 独立处理普通 TTS。

### A　基线、复现与观测

- 用 dev 建干净工作树，以 03322857 为参考。先写失败用例，再移植必要的展示和提示词；保留分支原样。
- 联合 GatewayConnection、RealtimeChatBridge、GatewayRealtimeChatChannel、RecognitionInput 与浮窗记录入口识别、意图执行、开始、上游打开、会话配置确认、chat_ready、首份有效音频、首包播放、退出与清理。关联脱敏会话、入口 turnId 或 recordId、chatId、连接代次、相对耗时、帧数与终止原因。禁止记录密钥、原始 PCM 或完整用户对话。
- 分别复现普通 LISTEN 超时、等待 chat_ready 超时和上游连接超时。单次测试只延迟一个阶段。旧版留存失败证据，新版必须能区分各阶段。采集成功、模式选中和通道可用分别记账。
- 固化 Classic 对照数据，覆盖语音流、批量回退、文字、导航协商、车控、旅游讲解、取消和安全拒答。记录 provider 调用、响应类型、业务动作、超时预算和连接事件。

### B　普通业务与闲聊入口

- app 的 BusinessBackendConfig、ClassicBackendConfig、AppConfig 负责装配。保留 ClassicOnlineSpeechProvider 作为唯一普通 OnlineSpeechProvider。新增可选 ChatEntryPolicy 与 GatewayOptions 的实时 provider 注入点，避免复制整个业务接口。开关关闭时不创建上游客户端。校验模型配置与密钥存在性，日志只输出后端、功能开关及可用性。
- 在 ClassicOnlineSpeechProvider.completeFromText 的统一安全检查之后、普通业务模型之前，增加可选的闲聊控制识别。保留既有退出、取消和安全检查的优先级。语音流与批量使用同一规则。建议首版文字只能提示使用语音进入，不能直接打开麦克风。能力关闭或客户端不支持时给出明确反馈。命中口令但能力关闭时也须走确定性提示，入口识别不能随开关一并关闭。首版将进入与选语言分两句验收；若支持“用日语陪我聊天”等复合口令，需将偏好显式带入首次配置。
- 清理标点和空白，按完整句式支持“进入闲聊”“进入闲聊模式”“陪我聊会天”“陪我聊会儿天”“陪我聊天”“陪我聊聊天”“我们聊聊天吧”。拒绝“不要进入闲聊”“怎么进入闲聊模式”“把‘进入闲聊模式’翻译成日语”等。导航候选、确认中遇到切换请求，建议先提示完成或取消原任务，禁止隐式确认或静默丢弃。
- 扩展 SpeechBackendSelectionTest、NavigationTurnAssemblyTest、NavigationWireReplayTest 的测试矩阵，新增 Classic 开关开、关两组。保留旧 Omni 已有预期，全程验证一次业务动作至多执行一次。

### C　实时协议和服务端资源

- contracts、gateway、speech-qwen-omni 共同定义实时开始的授权和终结。由 GatewayTurnCoordinator 在入口意图最终胜出并交付当前连接时建立一次性短期许可，绑定身份、逻辑会话、连接和入口轮次。严禁仅凭 sessionId 放行。未消费许可在后续普通业务轮被采纳、超时、断线、取代、取消时清理。
- VoiceGatewayHandler、GatewayConnection、RealtimeChatBridge 按 shared/protocol.md §3.7 校验 chat_start/finish 的 sessionId、chatId 与当前代，重复开始幂等。对旧版无 chatId 的兼容按协商版本处理，新协议拒绝缺失或错误标识。迟到的旧代 close、error、二进制音频和工具调用都不能影响新会话。
- QwenOmniRealtimeChatProvider 检查 session.update 发送结果，根据供应商实际确认事件或等价可用信号放行 chat_ready。先用测试环境验证真实事件顺序。仅 WebSocket 打开不得视为成功。连接失败、配置拒绝、无确认、麦克风失败、退出工具、主动关闭、断线均必须回收上游并通知客户端。转发 onUserTranscript 的部分和最终结果，各一次，不重复拼接。
- 新路径普通音频永远按 Classic 处理。实时期间拒绝并发的普通业务输入，结束后同一逻辑会话的下一条车控必须走普通业务。不得用旧 chatSessions 标志把它送到 HTTP Qwen。

### D　手机状态、采集和退出

- ChatModeController 持有模式意图。GatewayRealtimeChatChannel、GatewayBridge 经 RecognitionInput 和引擎回调上报当前代的连接、就绪、失败、结束。MicrophoneRouter 上报采集成功或拒绝。MainViewModel 与 VoiceUiReducer 汇总，防止旧的录音快照覆盖会话终态。对话状态和物理就绪应各有唯一来源。
- AssistantScreen、AssistantWindowController、VoiceScreen 区分普通阶段与闲聊生命周期。两种主页和浮窗均可见标识，连接中不能显示“正在听”，闲聊时隐藏无效的“说完了”“继续说”。退出和失败后清除标识，恢复按钮与普通超时。手动关闭、返回、锁屏和权限撤销必须立即停止录音。
- WakeMonitoringController.detachWindow、MainViewModel.endAssistantInput、RecognitionInput.finishRealtimeChat 共用幂等结束路径。关闭先撤销本地输出与输入，再尽力发送 chat_finish。断线由网关兜底。未就绪前说话给出可重试提示，禁止事后重放到其他轮。
- 扩展 ChatModeControllerTest、ChatEpochTest、GatewayRealtimeChatChannelTest、WakeMonitoringControllerTest、AssistantScreenTest、VoiceScreenTest。用虚拟时间验证普通 LISTEN、连接等待和闲聊静默边界；同时测试采集失败、退出早于 ready、旧代回包、播报中打断和二次进入。

### E　实时语言与退出工具

- 复用保留分支对 QwenOmniRealtimeChatProvider 的语言规则，保留动态提示、语音格式及退出工具。默认跟随当轮语音，明确指定语言持续至切换、恢复跟随或退出。单句翻译不改变偏好。语种不明时沿用已选或最近明确语言，首次无依据用中文。新会话不继承旧偏好。
- 首版先验证提示词方案。若跨轮丢失偏好，保留失败样本并将确定性语言状态列入补救方案。不得仅靠匹配提示词字符串宣称多语言可用。
- QwenOmniRealtimeChatProviderTest 增加真实 WebSocket 测试端模拟。覆盖转写、音频、字幕、退出工具、无声工具响应、旧回复被打断时清理 exitRequested。工具事件必须绑定当前响应，引用“退出闲聊”或翻译退出语句不能直接结束。

### F　集成与回归

| 编号 | 方法 | 通过条件 |
|---|---|---|
| F1 装配与入口 | Spring 配置矩阵，流式 ASR、批量 ASR、文字分别回放 B 的样本 | 正例全部命中一次，反例零误入。未启用不调 Qwen、不假报成功。旧客户端无能力时给可理解提示 |
| F2 业务等价 | 同一固定输入及模拟依赖，比较 Classic 原版、开关关、开关开。包含导航多轮选点、车控、打断、文档流、安全检查、撤销 | 导航协商、动作、工具次数、超时和取消语义一致；普通语音与文字不调 Qwen。旧 Omni 测试保持原预期 |
| F3 连接与故障 | VoiceGatewayHandlerTest、新增 RealtimeChatBridgeTest，用真实本地 WS 串起网关与假上游。模拟握手成功但不确认、拒绝配置、首包前断开、连接中关闭 | 仅配置就绪后发送一次 ready；超时有明确原因，所有路径终止后活动连接和许可归零。失败后下一条普通命令成功 |
| F4 并发与隔离 | 两个身份复用逻辑 sessionId，旧 finish 晚到，新旧建立交错，连接替换，旧工具回调，连续进退 100 次 | 禁止串话、复活、重复动作。许可、连接和采集回到基线。上行 16 kHz、下行 24 kHz，均为单声道 PCM s16le。普通输入与实时裸 PCM 不交叉消费 |
| F5 真机状态 | PHB110 开启默认助手。进入后静默 12 秒再说话，播报中打断，分别用退出口令、关闭、锁屏和断网结束 | 12 秒时仍可说话，超过闲置预算按规定退出。每次恢复普通唤醒，下一条普通指令不走 HTTP Qwen。无残留播放或录音 |
| F6 真机语言 | 每种目标语言日、泰、韩各跑 3 个独立会话。每次两轮追问，再做单次翻译、恢复跟随、切回中文、退出。另做同会话连续中→日→泰→韩→英→中 | 所有规定样本逐条通过，保留脱敏时间线、回复字幕、首包与播放结果、人工听辨。单条错语、空音频、提前退出或车控误执行均需记录并复测。人工听辨缺失标为未验 |

F3 和 F4 使用可控事件屏障，避免以随机 sleep 判断先后。F5 和 F6 分别验收 UI、有效上行、上游响应及可听播放，任何单一证据不代表全链路通过。抽样轮数是本次建议的验收量，不能据此推算线上可靠性。

### G　发布与回滚

- 开发完成后以同一提交构建 APK、网关，记录 SHA 和摘要。经另行授权才进行隔离试验或 dev 试部署。试部署前备份原 APK、网关及运行配置，核对无其他在途发布。先验开关关闭的业务基线，再给测试设备开启能力。无设备级隔离时用隔离实例，避免影响共享 dev。
- 运行时回读 Classic 和实时开关，核对入口执行、模型确认、首包和业务回归。单看健康检查或构建变量不算通过。保留每项通过、失败、未验及证据位置。
- 遇到跨会话污染、退出后继续采集、导航退化、误动作、持续无声或无法恢复普通业务，立即停止试验。先关闭独立开关并重启验证，必要时恢复网关和 APK 备份，校验摘要、连接、普通命令及导航。未通过 F1–F6 或回滚演练前不建议合入。

### H　普通泰语 TTS 独立排查

对照 AliyunTtsProvider 与 TtsPlayer，按整轮评估，不能按单个小分包拒收，也不能误伤零音频退出工具。固定复现句和已知正常对照，按语言、音色、缓存命中与否比较供应商返回、服务端解码、下发字节、手机采样参数与实播帧。定位是哪一步从正常音频变成了 16 帧；仅凭 32 字节无法断定根因。明确失败要及时结束并给出可理解反馈，不能把不可听片段当合成成功或写入有效缓存。验收覆盖泰语可听性、中英日对照与不支持语种的失败提示。普通 TTS 单独结项，不得用于替代实时语音验收。


# Classic 实时闲聊首版接口约定

本约定细化 [实施计划](plan.md) 的 A–F 交接与 [语音协议 §3.7](../../shared/protocol.md#37-realtime-闲聊上行)。基线为 `5fab1596`，`03322857` 只作展示和语言规则参考。以下是实现与验收要求，真实上游事件、真机采集和听辨需单独取证。

## 装配与入口

| 运行时配置 | B 提供的普通业务与实时能力 | C 的兼容行为 |
| --- | --- | --- |
| Classic，`autovoice.chat.realtime.enabled=false`（默认） | Classic，识别入口并明确提示未启用，不创建实时客户端 | 不声明能力，不接受直接开始 |
| Classic，开 | Classic，单独注入 `RealtimeChatProvider`，启动校验密钥和模型 | 只向协商成功的连接交付入口动作 |
| Omni，关 | 沿用原混合后端，独立注入值为空 | 保留 `online instanceof RealtimeChatProvider` 旧路径，兼容无 chatId 的旧端 |
| Omni，开 | 明确报配置冲突，启动失败 | 无连接 |

- B 修改 app、speech-classic 和 `GatewayOptions`，新增同名 builder 方法与可空访问器 `realtimeChatProvider()`，默认 null。用 `QwenOmniRealtimeChatProvider` 的实例方法引用 `qwenRealtime::open` 适配现有接口。C 负责其余 gateway 代码。Classic 保持 `defersBusinessSpeech()`、导航协商、业务安全预算与独立 TTS，普通请求不查闲聊标记。
- B 在安全检查及退出、取消规则之后、普通模型之前按计划 B 的整句样本处理流式与批量语音。命中且可用只返回非流式 `reply`，`kind=action`，`conversation/enter_chat`，不承诺已连接。文字提示用语音，导航候选或确认待办提示先完成或取消，均保留原任务。先进入，再另说目标语言。反例沿用普通业务。
- D 在首次 `hello.capabilities` 提供 `realtime_chat_v1`。C 仅在独立 provider 非空且客户端提供时回显到 `ready.capabilities`，按连接冻结。未协商的 Classic 入口由 C 在最终交付前改为升级提示（`kind=text`，带 text 和 speakText，清除动作），不签发许可。旧 Omni 不要求新能力。

## 一次进入与退出

1. C 仅为当前连接胜出的语音入口签发一次许可。以 `TurnCompletion` 最终入口回复写成功（`OutboundFrame.Result.WRITTEN`）为准，复核身份、连接代次、逻辑会话及入口 `TurnRef`。不得在识别或排队时放行。许可自写出起 10 秒有效，下一普通轮被采纳、取消、取代、断线或到期即作废。串行处理写回执与紧随的开始请求。
2. D 执行入口后在原连接发送 `chat_start {sessionId, chatId}`。sessionId 取握手 ready，chatId 为每次新生成的 UUID。C 验证两者并原子消费许可。同代连接中或已就绪重复开始幂等，异代开始不得替换当前代。缺标识、错会话、无许可均拒绝。新协议的 `chat_finish` 同样校验两者，迟到或重复结束不影响当前代。
3. C 调用 `openRealtimeChat(context, sink)`。E 保持 `open(context, sink)` 签名，检查 `session.update` 发送结果，收到本连接配置确认后才返回。以 `session.updated` 做本地模拟，真实事件顺序待实测。仅握手、`session.created` 或写成功均不放行。上游连接与确认合计最多 8 秒，失败、超时、中断均关闭并抛错，运行中异常通过 `onSessionClosed` 通知一次。C 只向仍有效的代发一次 `chat_ready {sessionId, chatId}`。提前退出取消打开任务，晚返回的会话立即关闭。
4. 连接中及可用时 C 拒绝并发普通语音、文字（业务错误 `BUSY`）。裸 PCM 依赖有序连接，双方在发送和消费处检查当前代，未 ready 的音频直接丢弃。上行 16 kHz、下行 24 kHz，均单声道 PCM s16le。播放时继续采集，`chat_speech_started` 截断旧播放。新协议所有闲聊 JSON 回包带同一 chatId，D 还须匹配连接代次，仅旧协议容忍无标识回包。
5. E 将输入转写预览和终稿分别透传一次，字幕按快照更新。提示保留动态配置，默认跟随当轮语音，明确指定后持续至切换、恢复跟随或退出。单句翻译不改偏好，语种不明沿用已选或最近明确语言，首次无依据用中文。新会话重置。只允许当前有效响应的 `exit_chat` 工具触发退出，打断时清除旧工具状态。无声退出仍下发成对的 `audio_reply_start/end`，末帧带 `conversation/exit_chat`，确保送达后回收，禁止车控和导航。
6. C 通过现有 `error` 回报 `CHAT_UNSUPPORTED`、`CHAT_CONNECT_FAILED`、`CHAT_STREAM_FAILED` 或 `CHAT_STREAM_CLOSED`，请求有合法 chatId 时回显该值，缺失标识不借用当前值。D 对本代错误或断线提示重新进入，不自动重连。关闭、退出、锁屏、权限撤销、超时、失败统一先撤销本代输出和输入，停止采集、播放，再尽力 `chat_finish`。两端幂等清理，恢复普通唤醒，同 sessionId 下一轮只走 Classic。

## 客户端与验收证据

D 以 `ChatModeController` 表示选择意图。执行入口起按单调时钟共享 10 秒连接预算，主页与浮窗显示“正在连接”。仅当前代 ready 且采集成功才显示“正在听”。闲聊期间停用普通 LISTEN 超时并隐藏普通按钮。可用后静默 30 秒退出，用户开口重计，播放期间暂停，播完重计。持续收到静音 PCM 不算开口。终态拒收迟到回调。

B–E 分段记录入口命中、动作交付与执行、开始、上游打开和确认、ready、采集成功、首份有效上行、首包播放、退出及清理。用脱敏会话、入口 recordId 或 turnId、chatId、连接代次串联，附相对耗时、帧数与终止原因。禁止记录密钥、凭据、原始音频及完整对话。

F 按计划 F1–F6 验证。分别延迟普通 LISTEN、客户端等待 ready、上游确认，每次只延迟一处。用可控屏障验证晚到事件与连续进退 100 次后许可、会话、采集归零。对照 Classic 开关两组和旧 Omni，保留业务动作次数与超时证据。模拟确认、实机可听性、日泰韩偏好分项报告，缺项标未验。

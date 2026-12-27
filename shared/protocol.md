# AutoVoice 端云网关协议（Gateway Protocol）

> 适用范围：端侧 AutoVoice（Android / Kotlin）与云端 AutoVoiceServer（Java）之间的实时语音交互。
>
> 权威性约定：消息的**结构与字段**以 `shared/contracts/gateway-messages.schema.json` 为准；字段的**语义、编解码与时序**以本文件为准。示例 JSON 与 `shared/fixtures/` 下的 fixture 文件保持一致（测试直接引用同一批文件）。

三路语义归一见 [NLU 结果协议](nlu-result.md)。候选对象用于内部适配，当前 WebSocket 帧保持不变。

## 1. 传输层

- 传输协议：**WebSocket**（生产建议 wss://，本地 demo 可用 ws://）。
- 帧类型分两种，二者在一条连接上混合使用：

  | 帧类型 | 方向 | 内容 | 编码 |
  | --- | --- | --- | --- |
  | 文本帧 | 双向 | 一条 JSON 消息（统一信封 `{"type": "...", "payload": {...}}`） | UTF-8 |
  | 二进制帧 | 客户端 → 服务端 | 用户输入的 PCM 裸音频数据 | **S16LE（16-bit 有符号小端）、16000 Hz、单声道** |
  | 二进制帧 | 服务端 → 客户端 | S2S 模型输出的 PCM 音频块 | 参数由紧邻其前的 `audio_reply_start` 声明（当前为 S16LE、24000 Hz、单声道） |

- 业务域音频二进制帧只允许出现在 `audio_start` 与 `audio_end` 之间；闲聊域则允许在 `chat_ready` 之后持续发送，直到 `chat_finish`。建议每帧承载 20ms 音频（16000 Hz × 2 字节 × 0.02s = **640 字节**）。
- 文本帧一帧一条消息：不允许多条消息拼进同一帧，也不允许一条消息拆成多帧。

## 2. 消息总览

统一信封：`{"type": "<消息类型>", "payload": { ... }}`（`type` 与对象类型的 `payload`
均必填，`type` 取值见下表）。

| type | 方向 | 作用 |
| --- | --- | --- |
| `hello` | 客户端 → 服务端 | 连接建立后的握手，声明客户端与协议版本 |
| `audio_start` | 客户端 → 服务端 | 声明一段录音流开始（采样率/声道/编码） |
| `audio_end` | 客户端 → 服务端 | 声明录音流结束（附时长） |
| `text_request` | 客户端 → 服务端 | 显式文本输入；需 `ready.capabilities` 含 `text_recognition_v1` |
| `turn_commit` | 客户端 → 服务端 | ASR 或有效语义确认候选采集已经成为业务轮 |
| `cancel_turn` | 客户端 → 服务端 | 显式作废该轮输出（兼容消息；只关闭闸门，不取消候选） |
| `chat_start` | 客户端 → 服务端 | 进入锁域后建立 Qwen Realtime 长会话 |
| `chat_ready` | 服务端 → 客户端 | Realtime 上游已建立，可开始连续发送 PCM |
| `chat_finish` | 客户端 → 服务端 | 结束 Realtime 会话并恢复业务域 |
| `chat_speech_started` | 服务端 → 客户端 | Qwen semantic VAD 检出用户开口；停止旧播报但不断上行 |
| `ready` | 服务端 → 客户端 | 握手成功，服务端就绪 |
| `decision` | 服务端 → 客户端 | 决策日志事件：本次请求由谁仲裁、走哪条路线及原因 |
| `asr_partial` | 服务端 → 客户端 | 云端 ASR 的中间识别结果（流式） |
| `asr_turn_started` | 服务端 → 客户端 | ASR/AEC 话语成立通知，单独收到不推进网关业务轮 |
| `reply_partial` | 服务端 → 客户端 | 模型回答文本累计快照，音频播放期间增量上屏 |
| `document_stream` | 服务端 → 客户端 | 已采用的行程攻略任务的 Markdown 增量 |
| `news_start` | 客户端 → 服务端 | 协商 news_stream_v1 和 markdown_reply 后，仅已采用 news/read_briefing 的当前轮发送 segmentId、utteranceId |
| `news_stream` | 服务端 → 客户端 | 同一双 ID，seq 从 0 连续递增，start 后追加 delta.text，complete.text 全文对账并播一次 speakText，error 终止且不播残文。最多 4096 UTF-16 单元。不支持时沿用完整回复 |
| `travel_start` | 客户端 → 服务端 | 端侧仲裁及业务 DM 采用 `travel/plan_guide` 后启动检索生成 |
| `pending` | 服务端 → 客户端 | LLM 处理中占位：中间通知（可选，0..1 次） |
| `turn_terminal` | 服务端 → 客户端 | 仅协商 `turn_terminal_v1` 后，结束精确关联的等待或中止内容流（§4.10） |
| `reply` | 服务端 → 客户端 | 最终回复（文本 / 动作意图；**TTS 解耦后不再携带音频**） |
| `audio_reply_start` | 服务端 → 客户端 | S2S 流式回复开始；后续二进制帧属于该回复 |
| `audio_reply_end` | 服务端 → 客户端 | S2S 流式回复结束，附最终文本/意图（若有） |
| `tts_request` | 客户端 → 服务端 | 独立 TTS 请求：按文本合成播报音频（§3.4） |
| `tts_response` | 服务端 → 客户端 | TTS 合成结果：音频数据（§4.6） |
| `navigation_route_preview` | 客户端 → 服务端 | 导航路径预览请求（按任务/候选或行程草稿请求路线预览） |
| `navigation_route_preview_result` | 服务端 → 客户端 | 导航路径预览结果或错误回执 |
| `navigation_query` | 客户端 → 服务端 | 细化查询或复核行程证据，要求 navigation_proposal_v1 |
| `navigation_query_result` | 服务端 → 客户端 | 只读查询结果，回显请求身份 |
| `dialogue_event` | 客户端 → 服务端 | 通用业务多轮对话状态事件（`business_dialogue_v1`） |
| `dialogue_event_result` | 服务端 → 客户端 | 业务多轮对话事件受理/拒绝回执 |
| `context_publish` | 客户端 → 服务端 | 协商 `task_context_v1` 后发布通用任务上下文（`sessionId + originRecordId + ver`） |
| `context_close` | 客户端 → 服务端 | 关闭同一任务上下文；保留版本 tombstone，旧版本不可复活 |
| `error` | 服务端 → 客户端 | 错误通知 |
| `bye` | 服务端 → 客户端 | 服务端主动结束会话 |

### 2.1 兼容与校验规则

- 消息方向、必填字段和类型由 `shared/contracts/gateway-messages.schema.json` 定义；
  intent 统一引用 `shared/contracts/intent.schema.json`，不在 reply 分支复制结构。
- 接收端允许未知扩展字段，发送端只发送当前版本声明的字段。缺失必填字段或字段类型错误时，
  服务端拒绝消息；客户端不执行无法解析的回复。
- `source` 是可选诊断字段。旧服务端未发送时，Android 映射为
  `protocol.unspecified`。该值不参与业务路由、仲裁优先级或当前轮判断。
- `segmentId`、`utteranceId` 是否必填由具体消息定义。兼容字段可以缺失，
  但接收端不得使用虚构 ID 绕过当前轮校验。
- 共享 fixture 同时进入 Schema、Java 网关 codec 和 Kotlin 客户端测试；
  `fixtures/invalid` 保存应被拒绝的负例。
- `ready.capabilities` 为服务端实际支持的可选能力列表；旧服务端缺失时视为空列表，客户端不得尝试 `text_request`。

## 3. 客户端 → 服务端消息

### 3.0 text_request（text_recognition_v1）

仅在 `ready.capabilities` 包含 `text_recognition_v1` 时发送。消息示例见
`shared/fixtures/gateway-text-request.json`。`requestId` 是一次输入的稳定身份，
`utteranceId` 用于现有轮次准入，`segmentId` 用于 `cancel_turn` 与回复关联；
三个 ID 都必填，长度 1–128，只允许字母、数字、下划线和连字符。
`text` 必须为非空、最多 2000 字符；`sessionId`、`language` 必须与当前
`ready` 一致；`inputSource` 固定为 `text`，当前仅支持 `contextVersion=1`
和空 `context`。不支持的上下文版本或字段明确报错，不静默丢弃。

文本输入不发送 `audio_start`、`audio_end` 或 PCM，也不产生
`asr_turn_started` / `asr_partial`。网关受理后进入与音频共用的每连接
处理槽（一个执行中、一个排队）；有效文本直接作为新输入证据，旧轮输出权限
按现有轮次准入规则撤销。最终 `reply` 或 `error` 同时回显 `segmentId`
和 `requestId`；可用 `cancel_turn(segmentId)` 拒绝未完成结果。
同一物理连接代次内，已受理且尚未提交终态的相同输入元组按重传合并。
文本元组为 `utteranceId + segmentId + requestId`，语音 `audio_start` 为
`utteranceId + segmentId`，各项均须提供。以首次受理的输入为准，重传不更新内容、
不重置录音或截止时间、不再次执行业务，也不单独返回错误。录制、排队、处理以及
终态等待写入均属在途，写线程取得终态发送权后结束。此约定不支持重发 PCM。
缺少可信标识的坏信封不得沿用上一段的标识。准入拒绝保留原错误码。若错误的
关联字段会命中同代在途等待（语音按 `segmentId`，文本按 `segmentId + requestId`，
即使 `utteranceId` 不同），仅发送会话级 `error`，省略分段和请求 ID，不结算原等待。
不同话语占用同一在途语音分段时拒绝新开始帧，返回会话级 `DUPLICATE_TURN`。
被拒绝的开始帧封住原录音，保留已收 PCM 供 `audio_end` 处理，后续无标识 PCM
在新开始帧获准前丢弃。可区分的拒绝仍回显新尝试的标识。
其他重复 `requestId`（含不同分段、提交后或重连）在短期去重窗口内向新尝试返回
`DUPLICATE_REQUEST`，不重放旧回复。已完成语音重发返回 `DUPLICATE_TURN`。
排队满返回 `BUSY`。断开连接即关闭输出权限，客户端不得自动重试文本或音频。
文本只调用支持文本的在线后端，不伪造离线音频候选或云端 ASR 决策。

### 3.1 hello

连接建立后客户端发送的第一条消息。服务端未收到合法 `hello` 前不处理后续音频。

```json
{
  "type": "hello",
  "payload": {
    "client": "autovoice-android",
    "protocolVersion": "1.1",
    "sessionId": "demo-1"
  }
}
```

上例沿用 `shared/fixtures/gateway-hello.json` 的 1.1 格式。支持行程草稿的 Android 客户端发送 1.2。

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `client` | string | 客户端标识，如 `autovoice-android` |
| `protocolVersion` | string | 1.1 支持独立 TTS，导航由能力协商决定，版本号不授予启动权限 |
| `capabilities` | string[]（可选） | 路线预览需声明 `navigation_route_preview`。客户端仅在当次 `ready` 也包含该能力时发送预览请求 |
| `sessionId` | string（可选） | 会话 ID，本会话内所有消息复用。**服务端权威**：客户端不预生成（首次连接可不携带，由服务端创建并在 `ready` 中回传采纳值）；重连时回带最近一次 `ready` 的值以恢复 Skills/MCP 上下文；携带时服务端优先采纳，未登记的会话自动创建 |
| `resumeToken` | string（可选，D02a） | 会话恢复凭据，由 `ready` 签发、独立于可展示的 `sessionId`。网关 `auth-enabled` 时恢复既有会话必须同时携带 `sessionId` + `resumeToken`：跨设备/凭据错误 → `error(SESSION_RECOVER_DENIED)` + 关闭；会话过期 → `error(SESSION_EXPIRED)` + 关闭（客户端清除本地会话上下文后不带 `sessionId` 重连即可新建）。凭据不写入任何日志/遥测。鉴权未启用时忽略本字段（裸连兼容路径） |
| `deviceId` | string（可选） | 设备标识（多设备加固 M1/M5）。网关 `auth-enabled` 时**必填**（与 `authToken` 一同校验），未启用鉴权时携带亦无副作用 |
| `authToken` | string（可选） | 设备令牌，与 `deviceId` 配对（服务器 `AUTOVOICE_GATEWAY_AUTH_DEVICES` 设备表）。鉴权失败 → `error(BAD_AUTH)` + 连接关闭（4001） |

#### 鉴权与连接准入（多设备加固）

启用邀请制（`autovoice.invite.enabled`）时，以下规则取代静态设备表校验。

- 每条 WSS 连接只接受一次 `hello`。使用服务端登记的 `deviceId` 和新申请的一次性票据 `authToken`，不得把凭据放入 URL。握手前发送业务帧或重复握手会关闭连接。
- 网关先验票，再按成员申请连接名额。恢复时还需同时匹配成员、设备、授权版本和 `resumeToken`。无主会话不能恢复。找不到历史会话时创建新会话，过期时返回 `sessionState=reset`。
- 票据过期不切断已认证连接。握手失败可返回 `BAD_AUTH`、`DEVICE_REVOKED`、`TOO_MANY_CONNECTIONS` 或 `SESSION_RECOVER_DENIED`。活动连接的设备被撤销、用量超限或授权服务不可用时，以 4001 关闭，原因分别为 `DEVICE_REVOKED`、`QUOTA_EXCEEDED`、`ACCESS_UNAVAILABLE`。重连必须重新取票。
- 普通语音与闲聊在同一连接累计 PCM16 输入，每 32 字节计 1 毫秒，余数向上取整。语音轮次、文字、闲聊、新闻、旅行、对话事件、导航查询及预览、独立 TTS 每次准入预扣 1 个模型预算单位。闲聊每 60 秒续扣。预算单位用于限流，不代表供应商账单金额。

未启用邀请制的自建网关可开启设备鉴权（`autovoice.gateway.auth-enabled`）：

- **鉴权开启**：`hello` 须携带合法 `deviceId` + `authToken`（与设备表精确匹配，常量时间比较）。
  失败 → `error`（code `BAD_AUTH`）+ `close(4001)`，**不注册会话**；
  成功 → 正常 `ready`，`deviceId` 记入服务端日志。
- **连接上限**（`max-connections`，默认 32）：超限新连接直接 `close(4001)`（不注册、不发 `error`）。
- 未开启鉴权时，老 hello（无凭据字段）行为不变。

### 3.1a.1 turn_context_v1 与 navigation_edit_v1

双方在 hello/ready 协商 `turn_context_v1` 后，`audio_start` 和 `text_request` 可附带同级的 `turnContext`。设备在输入开始时按 turnId 固定摘要，同轮重用，音频分片不再附加。语音、文字的共享样例见 [audio](fixtures/gateway-turn-context-audio.json) 和 [text](fixtures/gateway-turn-context-text.json)。

| 字段 | 含义 |
| --- | --- |
| turnId | 必须与本请求 utteranceId 一致 |
| focus | 可选，当前期待用户回答的业务名 |
| domains | 按业务名组织的字符串键值摘要。空对象有效。导航状态 ACTIVE 表示存在行程引用。应用内改路需核实进度。source 为 EXTERNAL_HANDOFF 时仅表示最近交给外部高德的路线，须由用户核对剩余站序并确认后重新发起，不能据此推断导航状态或执行停止操作 |
| history | 最多五组 user 和 assistant 文本。当前 Android 保留十轮，选择最近三轮，禁止附带模型角色或工具调用 |

对象上限 4096 UTF-8 字节。Android 对无活动业务和常规活动业务分别以 300 和 2048 字节为目标，优先裁掉最早的完整对话。最后一轮仍可在硬上限内保留，避免截断后改变指代。客户端省略不合法或超长的可选摘要，服务端拒绝越权或非法输入。网关将本轮摘要绑定到独立 SessionContext，经过内容过滤再把允许的数据放到本轮输入之前。存在新摘要时不再重复注入 requestMemory。服务端不根据摘要推定已确认、候选选中或执行成功。连接重建重新协商，不回放输入。导航原有 navigationContext 的 turnId、base、expectationId 仍独立验证。

导航拥有焦点时，允许摘要携带字符串 `draftRevision`（零或最多 18 位无前导零的正整数）。它只能提示草稿变化。服务端按本轮标识、导航焦点和待答问题识别序号、纠正和确认等端侧回答，避免重复地点查询。云端 NLU 的外部接口仍只接收当前话语。真实行程、操作记录、音区、地图候选和授权留在设备上。音区切换或显式退出撤销旧交互，不停止实际导航。

`navigation_edit_v1` 同时依赖 `turn_context_v1` 和 `navigation_proposal_v1`。只有能延迟播报且支持可信查询的连接才宣告。新增、替换站点时复用单站查询提议，设备按照原始话语、当时展示的问题和当前路线版本解析编辑对象。提交前仍复核新增地点对应的 queryRef 和 evidenceRefs。删除、纠正、撤销及确认不由云端直接执行。仅 URI 地图没有实际行程证明，不能执行行中修改。

### 3.1a.2 task_context_v1（通用任务上下文）

客户端在 `hello` 的 `capabilities` 中声明 `task_context_v1` 且服务端在 `ready` 回显后，才可发送 `context_publish` / `context_close`。未协商时服务端返回 `UNSUPPORTED_CAPABILITY`。

- `context_publish` payload 仅允许 `sessionId`、`originRecordId`、`ver`、`domain`、`context`：标识为 `sessionId + originRecordId + ver`；`originRecordId` 匹配 `[A-Za-z0-9_-]{1,128}`；`ver` 为正整数；`domain` 为领域标签；`context` 必须为 JSON 对象，紧凑 UTF-8 序列化后不超过 4096 字节。`sessionId` 必须与当前连接一致，否则返回 `BAD_SESSION`。
- `context_close` payload 为同一 `sessionId + originRecordId + ver`，可选 `reason`。关闭未知上下文可接受并记录 tombstone；同一 `originRecordId` 的发布/关闭版本必须严格递增（关闭可等于已存版本），较小版本返回 `STALE_CONTEXT`；重复/旧 `publish` 不改变已存状态。
- 成功受理不单独下发成功回执；校验失败使用现有 `error` 消息（`UNSUPPORTED_CAPABILITY`、`BAD_SESSION`、`INVALID_REQUEST`、`STALE_CONTEXT`）。上下文仅属于当前连接，断线自动清空，不跨连接恢复。

### 3.1b navigation_proposal_v1（按连接协商）

只有 hello 和 ready 同时声明该能力时才能进入新导航模式。服务端在第一次握手时检查 `autovoice.navigation.proposal-enabled`、已绑定的查询能力和后端能否延迟业务播报。开关变化只影响新连接。调试包和正式包都声明该能力。未协商的在线目的地查询只返回文字。客户端拒绝云端导航动作，服务端不再保存候选选择会话。设备只通过当前任务的候选展示、用户确认和证据复核发起导航。文字和预览仍各自需要其原有能力。

- audio_start、text_request 中的 navigationContext 含 turnId 和显式 base。首轮 base 为 null，继续轮必须带 taskId、正整数 revision、interactionId 组成的 base，以及本次期待输入的 expectationId。禁止混入 taskDialogVersion、旧选择字段或 businessContext。发话时冻结引用，旧轮结果不得覆盖新列表。`refine-<revision>` 标识正在补充缺站，此轮不触发整程查点。设备采纳输入后仅对相应站点调用 REFINE。
- reply 的 kind 为 navigation，或使用 audio_reply_end。两者携带相同的 navigationProposal，不得同时携带 intent、动作标识、模型播报或业务指令。仅允许 RESOLVED 结果，回显 turnId 和 base。设备采用后生成提示。purpose 与 preferences、requirements 独立，均不构成执行授权。
- stops 为 1–5 个有序站点，stopId 在本次行程内唯一。每站只给出 candidates、savedRef 或 missing 其中之一。候选 1–3 个，id 在本站内唯一，point 明示 crs、lat、lon。savedRef 只表示 home 或 work，不含本机地址。
- navigation_query 和 navigation_query_result 携带 sessionId、operationId、navigationContext、queryRef 和 action。REFINE 带受影响站点与补充描述，REVALIDATE 带站点、候选和证据引用。VALID 需要返回对应的 resolution 或 evidenceRefs。CHANGED、EXPIRED、UNAVAILABLE 均不得启动。查询引用的会话、版本、期限由用例层复核。
- REVALIDATE 的 stopIds、candidateIds、evidenceRefs 等长，按下标一一对应。stopId 在行程中唯一，多个站可以复用同一候选及证据。返回证据顺序与请求一致。
- navigation_route_preview 及返回帧在新模式下也带同一份继续轮 navigationContext。任何回执都必须先比对任务版本与待处理操作。协议适配器本身既不采用提议，也不修改任务。

结构与反例分别见 `shared/contracts/gateway-messages.schema.json` 和 `shared/fixtures/{,invalid/}gateway-navigation-proposal-*.json`。

### 3.2 audio_start

一段录音流开始前声明流参数。业务域客户端在 VAD `SpeechStart` 时立即发出该帧（包含约
300ms 前卷音频），此后边录边持续发送二进制音频帧（PCM S16LE，16 kHz，单声道），直到
有效语音结束后发送 `audio_end`。VAD 误报或最终未形成有效语音段时发送 `cancel_turn`，不提交语义处理。

```json
{
  "type": "audio_start",
  "payload": {
    "sessionId": "demo-1",
    "sampleRate": 16000,
    "channels": 1,
    "encoding": "pcm_s16le",
    "segmentId": "seg-1",
    "latitude": 30.2741,
    "longitude": 120.1551
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sessionId` | string | 会话 ID |
| `sampleRate` | integer | 采样率，固定 `16000` |
| `channels` | integer | 声道数，固定 `1` |
| `encoding` | string | 编码，固定 `"pcm_s16le"` |
| `segmentId` | string（可选） | 每轮话语的唯一 ID（客户端生成，如 UUID）。demo 单连接多轮往返时，服务端无法凭 `sessionId` 区分话语，客户端需以此关联 `reply` / `error`（服务端原样回显） |
| `utteranceId` | string（可选） | 链路追踪 ID（端侧每轮 UUID）；服务端决策/插桩事件回带该值；缺省时服务端回退 `u-N` 自增 |
| `attempt` | integer（可选） | 兼容字段；当前客户端固定为 0，断线后不重发音频 |
| `latitude` | number（可选） | 当前车辆纬度；定位授权且系统已有最近定位时发送，用于周边 POI 检索 |
| `longitude` | number（可选） | 当前车辆经度；与 `latitude` 成对发送；缺失时服务端退化为普通关键词检索 |

> **关联语义**：`segmentId` 由客户端生成、每轮话语唯一、不重复使用。服务端收到后记录为该话语的标识，
> 在随后的 `pending`、`reply` 与 `error` payload 中原样回显（未携带时下行省略该字段）。客户端据此丢弃
> 上一轮的迟到 `pending` / `reply` / `error`，避免串话。与在途请求无法区分的准入拒绝按上述会话级错误处理。服务端侧字段：见 §4.4 / §4.5 / §4.8。

### 3.3 audio_end

一段录音流的结束标记。服务端收到后停止接收音频并开始产出结果。

```json
{
  "type": "audio_end",
  "payload": {
    "sessionId": "demo-1",
    "durationMs": 2340
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sessionId` | string | 会话 ID |
| `durationMs` | integer | 本段录音时长（毫秒） |

> **异步处理（多设备加固 M2）**：服务端收到 `audio_end` 后立即返回，识别/仲裁/回复在
> 连接专用线程异步进行（`decision` → `reply` 时序不变，见 §5）。每连接允许一个处理中轮和
> 一个候选等待段。新的 `audio_start` 只建立候选，不会作废旧轮；按 §3.6 确认新轮后，旧轮输出才被拦截。候选队列已满时返回 `BUSY`，连接保持开放。
>
> **流式 ASR 与降级**：支持流式能力的在线链路从首个二进制帧起持续送入 ASR，并可在
> `audio_end` 之前返回独立的 `asr_turn_started`（至多一次）和 `asr_partial`；`audio_end` 只负责收口并启动 NLU/LLM。流式 ASR
> 异常时，服务端使用本轮已缓冲 PCM 做一次批式识别降级，不要求客户端重传。

### 3.4 tts_request

客户端在 hello 中声明 `tts_pcm_v1` 且 ready 确认后，可带 `stream=true` 和独立的 `segmentId` 请求流式合成。网关逐帧返回 `tts_response`，使用相同的 `segmentId`。每帧含 `mime=audio/pcm`、从 0 连续递增的 `seq`、布尔值 `last` 和 `dataBase64`。音频为 16 kHz 单声道有符号 16 位小端 PCM，每帧最多 16384 字节，最后单独发送空数据的 `last=true` 帧。错误、超时或缺帧时丢弃残缺缓存，禁止从头重播。以播放器实际播完为延时聆听起点。未协商时沿用下方整段响应。

**TTS 解耦（v1.1）**：播报音频由客户端按文本**另行请求**，与话语的识别/仲裁完全解耦——
设备收到 `reply` 后执行 `intent`（若为 action），再按回复文本发 `tts_request` 获取音频播放。
服务端合成失败走 `error`（code `TTS_FAILED`），**不关闭连接**。

**端侧缓存优先（架构变更）**：客户端发 `tts_request` 前先查**本地 TTS 缓存**（key =
播报文本，磁盘保存 `sha256(text).audio` 和 `sha256(text).mime`，并兼容读取旧版
`sha256(text).wav`）；命中直接播放**不发** `tts_request`（telemetry 记
`tts_cache_check` → `tts_cache_hit`），未命中才发送（记 `tts_cache_miss`），收到
`tts_response` 音频后写入缓存。服务端无缓存层，`tts_cache_*` 事件全部由客户端记录。

```json
{
  "type": "tts_request",
  "payload": {
    "text": "好的，空调已打开",
    "segmentId": "tts-1"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `text` | string（必填） | 待合成文本（UTF-8，即 reply 的 `speakText` / `text`） |
| `segmentId` | string（可选） | 客户端生成的对账 ID；非空时在 `tts_response` 与失败 `error` 中原样回显 |
| `utteranceId` | string（可选） | 透传到 TTS 服务的链路追踪 ID |

### 3.5 cancel_turn

显式作废轮次时可发送（正常端侧/云端仲裁胜出不再发送）。服务端仅在 `segmentId` 与当前处理轮一致时
立即收敛该轮云端仲裁并释放处理槽（**拦截而非取消**：不打断在途的在线模型调用，其结果在
仲裁器/音频门丢弃），并拦截该轮迟到的流式音频、`reply` 与 `error`；不影响同连接的下一轮。
`audio_start` 本身不表示新业务轮成立，因此不会作废在途轮。

```json
{
  "type": "cancel_turn",
  "payload": { "segmentId": "seg-1", "reason": "local_won" }
}
```

### 3.6 turn_commit

端侧 ASR 发出话语成立事件，或有效最终语义确认候选后，发送
`turn_commit {segmentId, utteranceId}`。网关以合法提交或有效 final ASR 确认语音候选。
单独发出 `asr_turn_started` 只通知话语成立，不撤销前轮。文本通过校验并获接纳后可直接确认。
只有顺序更晚且已取得名额的业务轮可取代前轮。重复确认幂等，迟到、未知或已结束的提交不得重新登记或撤权。

### 3.7 Realtime 闲聊上行

业务链识别到“陪我聊会天”并下发 `conversation/enter_chat` 后，客户端发送
`chat_start {sessionId, chatId}`（`chatId` 是每次建立长会话时新生成的 UUID）。服务端连接
`qwen3.5-omni-plus-realtime` 并回 `chat_ready {sessionId, chatId}`；从此客户端
把 16kHz/mono/PCM s16le 麦克风块持续作为二进制帧上送，不经过端侧 ASR/NLU、本地命令识别、
云端 ASR 或空调语义仲裁，也不按本地 VAD 切段。播放模型回答期间仍继续上送。

退出时发送 `chat_finish {sessionId, chatId}`；服务端同时支持 Realtime 模型的 `exit_chat` Function Call，
其 `conversation/exit_chat` 意图会使客户端自动发送 `chat_finish`。

服务端在该长会话产生的 `chat_speech_started`、闲聊 ASR/回复字幕、
`audio_reply_start`/`audio_reply_end` 和 `CHAT_*` 错误中回显同一 `chatId`。
客户端只处理与当前 `chatId` 匹配的带标识消息；服务端在会话结束或被新会话替换后
丢弃旧上游回调，旧 `chat_finish` 不得关闭新会话。为兼容旧端，`chatId` 暂为可选：
旧服务端不回显时客户端接受无标识消息，因而不能保证跨会话的迟到消息隔离；
升级顺序应先服务端后客户端，稳定后可将该字段收紧为必填。

#### Classic 独立闲聊能力

客户端在首次 `hello.capabilities` 声明 `realtime_chat_v1`，启用独立闲聊的网关在
`ready.capabilities` 回显。该能力与导航提案独立协商，不改变业务模型及超时预算。
上文的可选标识兼容仅适用于旧路径。独立闲聊要求开始和结束的 `sessionId` 与握手一致，
且每次新会话使用独立的 `chatId`。同代重复开始不重复建立连接，过期结束不能影响当前代。

只有最终交付的语音入口动作可授权一次开始，许可 10 秒过期，连接关闭或后续业务轮取代时失效。
连接中及已就绪时不并行接纳普通语音或文字，避免裸 PCM 归属歧义。上游配置得到确认后才发送
`chat_ready`。本代连接失败、超时或断线时终止本次会话，恢复普通指令。重新进入须重新获得许可。

### 3.8 端云退出当前对话

端侧离线命令识别支持“退出”“退出对话”“结束对话”“退出当前对话”“结束当前对话”。命中后
产出 `conversation/exit_dialogue`，与车窗硬规则命令一样立即进入端侧仲裁 FIFO；先入队即胜出，
不等待云端返回。业务处理器收到胜出语义后停止当前播报、清除待选择的导航任务、退出闲聊模式，
并把本地会话状态机复位到待唤醒态。仲裁器不取消端侧或云端生产者，迟到结果由复位后的会话准入
检查拦截。该意图只退出语音对话，不关闭 Android 应用。

云端规则 NLU 同样识别以上指令及“退出/结束（当前）会话”；在线 ASR 的最终文本先过会话控制
NLU，命中后返回 action reply，不调用业务 LLM 或导航解析。
LLM 通过内置 `exit_dialogue` 工具输出相同意图，不直接修改端侧状态，不把“退出导航”等业务命令
当作退出对话。自定义业务提示词不会移除已启用工具对应的会话控制约束。

端侧本地、云端识别仍并发运行。本地退出不延迟入队，通常先胜出；若云端退出先通过仲裁，
也走同一个会话准入和业务退出入口，不为等待本地而增加额外延迟。退出后关闭延时聆听并恢复
唤醒监听；退出前排队、退出后才执行的延时聆听检测回调不得重新开启录音。

锁定闲聊域仍使用既有 `exit_chat` 协议；该模式不向端侧命令识别送音频，不承诺本地退出优先。

## 4. 服务端 → 客户端消息

### 4.1 ready

`hello` 校验通过后由服务端发送，表示网关就绪、可开始录音。

```json
{
  "type": "ready",
  "payload": {
    "sessionId": "demo-1",
    "language": "zh-CN",
    "protocolVersion": "1.0",
    "resumeToken": "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
    "serverTime": 1786716679554
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sessionId` | string | 会话 ID |
| `language` | string | 识别与回复语言，如 `"zh-CN"` |
| `protocolVersion` | string | 服务端采纳的协议版本 |
| `sessionState` | string（D15a） | 服务端明确的恢复结果：`new`（新建会话）/ `resumed`（既有会话已恢复）/ `reset`（原会话已过期/失效，服务端已重建）。客户端据此决定是否清理本地状态：仅 `reset` 或候选失效时清待选列表，正常恢复保留 |
| `resumeToken` | string（D02a） | 会话恢复凭据（独立于 sessionId）。客户端重连恢复时在 `hello` 中与 `sessionId` 一同回带；不得写入日志/遥测。旧客户端忽略该字段 |
| `serverTime` | number（可选） | 服务端墙钟毫秒（`System.currentTimeMillis()`）。客户端可据此估算设备与服务端的时钟偏移（offset ≈ serverTime + RTT/2 − 本地时刻），用于 telemetry 事件统一换算服务器时钟；旧客户端忽略该字段 |

### 4.2 decision（决策日志事件）

一段录音完成并经过仲裁后，服务端**必须**发送一条 `decision` 作为决策日志事件，客户端侧同样记录本会话的仲裁结果，保证两端日志一致。字段定义见第 6 节。

```json
{
  "type": "decision",
  "payload": {
    "arbiter": "on-device",
    "route": "local",
    "reason": "cloud_timeout_use_local",
    "utteranceId": "u-1",
    "timestampMs": 1723104000000
  }
}
```

### 4.3 asr_turn_started / asr_partial

ASR 有两个相互独立的输出。`asr_turn_started` 只表示 ASR/AEC 已确认有效新话语，同一
ASR 会话至多发送一次；客户端只据此确认 ASR 话语成立，网关业务准入见 §3.6，不得根据文本长度、
partial/final 或内容自行推断。TTS 回声和识别稳定性属于 ASR/AEC 内部职责。

```json
{
  "type": "asr_turn_started",
  "payload": { "segmentId": "seg-001" }
}
```

`asr_partial` 只负责识别框展示和 NLU 输入，不隐含新轮成立：

云端 ASR 的流式中间结果，可在录音过程中持续下发（PGS 每帧一条）；`isFinal` 为 `true`
表示该 utterance 的最终识别文本。该消息独立于 NLU 和语义仲裁：只要属于当前 segment，
客户端就立即更新识别框。

```json
{
  "type": "asr_partial",
  "payload": {
    "segmentId": "seg-1",
    "text": "空调调到二十四",
    "isFinal": false
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `segmentId` | string | 当前录音段 ID，用于丢弃上一轮迟到结果 |
| `text` | string | 当前已识别文本 |
| `isFinal` | boolean | 是否为最终结果 |
| `chat` | boolean（可选） | `true` 表示来自 S2S 闲聊域输入转写；不依赖业务域 `segmentId` |

### 4.3.1 reply_partial

模型回答文本的累计快照。S2S 后端在解析 `delta.content` 时持续发送；服务端先经过云端
语义仲裁门，客户端再缓存至端侧仲裁确认云端胜出，随后与音频同步上屏，不必等待
`audio_reply_end`。最终 `reply`/`audio_reply_end.speakText` 仍可覆盖收口。

```json
{
  "type": "reply_partial",
  "payload": {
    "segmentId": "seg-1",
    "text": "Sure, I can help",
    "isFinal": false
  }
}
```

### 4.4 reply

行程攻略先用普通 `reply.kind=action` 下发 `intent.domain=travel`、
`intent.intent=plan_guide`，播报文本为“正在生成…”。必填槽位为 `city`（string，非空白，最多 30 个 Unicode 码点）
和 `days`（类型标签 `number`，值必须为 1–3 的整数，允许 `2.0`，拒绝 `1.9` 和字符串 `"2"`）。
用户泛问未指定天数时，模型应显式填写 1，缺失天数的工具调用或业务标志无效。
客户端经过端侧仲裁、当前轮校验和业务执行边界后打开生成中弹窗，并发送
`travel_start {segmentId,utteranceId}`。服务端只接受本连接已下发且输出许可仍有效的业务标志。
随后逐帧发送 `document_stream {segmentId,utteranceId,format:"text/markdown",
operation:"start"|"delta"|"complete"|"error",text,speakText?}`。`delta.text` 是已审核的 Markdown 增量。
可选 `delta.speakText` 是同段已审核的朗读稿。客户端只按当前任务顺序播报该字段，不自行朗读原始 Markdown。
`complete` 允许已入队的内容播完。`error` 立即终止当前任务、清空待播内容并丢弃晚到帧。两个终态都不再次参与语义仲裁。
新有效轮次准入或 `cancel_turn` 撤销旧轮输出并尽力取消搜索/模型 HTTP 调用。

最终的回复，按 `kind` 分两种形态（**TTS 解耦（v1.1）：下行只携带语义，不再携带音频**——
播报音频由客户端按回复文本另发 `tts_request` 获取，见 §3.4 / §4.6）：

- `action`：动作意图回复，携带结构化 `intent`（可执行动作 + 槽位）与 `speakText`。
- `text`：纯文本回复（闲聊 / 兜底 / 降级），**`text` 与 `speakText` 同带**（客户端对 `kind=text`
  强读 `text` 字段，缺失会丢回复）。

> **下行收敛（网关）**：云端网关按语义产出 `action` / `text` 两形态；`asrText`（识别文本，
> 供客户端云端胜出时写入识别区）非空时附带；`segmentId`（§3.2）
> 非空时原样回显；`intent` 为 null 时省略字段（不发送 null）。**协议层不再下发 `kind=audio`**
> （音频见 `tts_response`；客户端对 `audio` 的解析保留为防御分支）。

`reply/action`（与 `shared/fixtures/gateway-reply-action.json` 一致）：

```json
{
  "type": "reply",
  "payload": {
    "kind": "action",
    "intent": {
      "schemaVersion": "1.0",
      "domain": "climate",
      "intent": "set_temperature",
      "slots": {
        "temperature": { "type": "number", "value": 24 },
        "zone": { "type": "enum", "value": "driver" }
      },
      "confidence": 0.95,
      "source": "llm.deepseek"
    },
    "speakText": "好的，空调温度已调到24度",
    "asrText": "把空调调到二十四度",
    "segmentId": "seg-1"
  }
}
```

`reply/text`：

```json
{
  "type": "reply",
  "payload": {
    "kind": "text",
    "text": "今天天气不错",
    "speakText": "今天天气不错",
    "asrText": "今天天气怎么样",
    "segmentId": "seg-1"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `kind` | string（必填） | `action` / `text` |
| `text` | string | 仅 `text`：回复文本（客户端强读；与 `speakText` 同带） |
| `speakText` | string | 供 TTS 朗读的文本（`action` 与 `text` 均必填） |
| `intent` | object | `action` 必填；字段见下 |
| `asrText` | string（可选） | 识别文本（ASR 结果） |
| `segmentId` | string（可选） | 回显对应 `audio_start` 携带的 `segmentId`（§3.2）；未携带时省略 |

`intent` 对象字段（与 `shared/contracts/intent.schema.json` 一致）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | string | 固定 `"1.0"` |
| `domain` | string | 领域，如 `climate` |
| `intent` | string | 意图名，如 `set_temperature` |
| `slots` | object | 槽位表：`{"<槽名>": {"type": "number|enum|string|boolean", "value": ..., "unit": "可选"}}` |
| `confidence` | number | 置信度，0 ~ 1 |
| `source` | string（可选） | 诊断来源，如 `nlu.iflytek.api`、`llm.deepseek`；缺失时映射为 `protocol.unspecified`，不参与业务判断 |
| `rawSemantic` | string | 可选：上游原始语义 JSON 原文，用于排查 |

### 4.5 error

处理失败时发送，随消息附错误码与人类可读说明。多数 `error` 发送后连接由服务端关闭（或跟随 `bye`）；
**例外：`TTS_FAILED`（§3.4 独立 TTS 链路失败）不关闭连接**，客户端可重试或稍后继续其他请求。

```json
{
  "type": "error",
  "payload": {
    "sessionId": "demo-1",
    "code": "ASR_FAILED",
    "message": "云端语音识别服务不可用",
    "segmentId": "seg-1"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sessionId` | string | 会话 ID（已握手时） |
| `code` | string | 机器可读错误码（`BAD_HELLO` / `BAD_AUTH`（鉴权失败，随后 4001 关闭） / `SESSION_RECOVER_DENIED`（跨设备或恢复凭据无效，随后关闭；D02a） / `SESSION_EXPIRED`（会话过期，随后关闭；不带 sessionId 重连即可新建；D02a） / `BUSY`（上一段话语处理中，不关连接） / `ASR_FAILED` / `LLM_FAILED` / `TTS_FAILED` / `INTERNAL`） |
| `message` | string | 人类可读错误说明 |
| `segmentId` | string（可选） | 回显当前话语的 `segmentId`（§3.2，`tts_request` 失败时回显其 `segmentId`）。未携带时省略。准入拒绝若会误关联在途等待，同时省略 `segmentId` 和 `requestId`。端侧据此丢弃他轮迟到的 `error` |

### 4.6 tts_response

`tts_request` 的合成结果。音频数据随消息一次下发（不分帧）；服务端有缓存时命中直接回放
（本地日志 `TTS cache HIT`）。

```json
{
  "type": "tts_response",
  "payload": {
    "mime": "audio/wav",
    "dataBase64": "UklGRiQAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YQAAAAA=",
    "text": "好的，空调已打开",
    "segmentId": "tts-1"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `mime` | string（必填） | 媒体类型，如 `audio/wav` |
| `dataBase64` | string（必填） | 音频数据的 Base64 编码 |
| `text` | string（可选） | 回显请求文本（客户端按话语对账） |
| `segmentId` | string（可选） | 回显 `tts_request` 携带的 `segmentId`（§3.4）；未携带时省略 |

### 4.7 bye

服务端主动结束会话（正常完成一轮对话、收到 `error` 后、或空闲超时）时发送，随后关闭连接。客户端不应再发送任何消息。

```json
{
  "type": "bye",
  "payload": {
    "sessionId": "demo-1",
    "reason": "session_complete"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `sessionId` | string | 会话 ID |
| `reason` | string | 结束原因，如 `session_complete` / `idle_timeout` / `error` |

### 4.8 pending（LLM 处理中占位）

LLM 工具循环（多轮工具调用）耗时可能超过端侧本地等待窗口，端侧会静默超时走本地兜底。
服务端在**RexUniNLU 未命中空调控制、且 LLM 尚未完成**时，先下发一条 `pending` 占位消息，告知端侧
"云端仍在处理中"，端侧据此显示处理中状态，业务等待硬截止保持不变。

```json
{
  "type": "pending",
  "payload": {
    "segmentId": "seg-1",
    "text": "正在处理，请稍候"
  }
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `segmentId` | string（可选） | 回显 `audio_start` 携带的 `segmentId`（§3.2）；未携带时省略 |
| `text` | string（可选） | 处理中文案（端侧可忽略，使用自身固定文案） |

语义约束：

- **占位消息不等于最终结果**：按 §4.10 精确关联正常终帧或控制帧。断连按代退出，未协商时仍需本地截止兜底。
- **至多一次**：每轮话语服务端至多下发一条 `pending`（NLU 回调仅触发一次，且 LLM 已完成时跳过）。
- **空调控制优先**：RexUniNLU 命中空调控制时直接胜出，**不下发** `pending`（后续 LLM 结果被拦截）。
- 端侧收到后可更新 UI 和交互等待提示，不延长业务硬截止，**不执行、不播报**；迟到（本地已收敛）的 `pending` 按 §3.2 对账丢弃。

### 4.9 audio_reply_start / 二进制音频块 / audio_reply_end

该三段由 S2S 后端产生。业务域首轮的 `audio_reply_start` 参与端侧仲裁；Realtime 闲聊回答携带
`chat=true`，不依赖普通话语 reply slot，也不再进入端侧或云端仲裁。
新版 Realtime 闲聊帧同时携带 `chatId`，普通业务域 S2S 帧不需要该字段。
随后零到多个 WebSocket 二进制帧是同一 `segmentId` 的 PCM，最后以 `audio_reply_end` 收敛。
文本帧与二进制帧共用连接，因此同一连接同一时刻只允许一个活动的下行音频流。

```json
{
  "type": "audio_reply_start",
  "payload": {
    "segmentId": "seg-1",
    "mime": "audio/pcm",
    "sampleRate": 24000,
    "channels": 1,
    "encoding": "pcm_s16le"
  }
}
```

```json
{
  "type": "audio_reply_end",
  "payload": {
    "segmentId": "seg-1",
    "speakText": "Sure, the window is open.",
    "asrText": "Could you open the window?"
  }
}
```

`audio_reply_end.asrText` 是旁路 ASR 产生的用户原话最终快照，用于校正/收口；首次及中间
识别展示走不受仲裁阻塞的 `asr_partial`；新话语成立只看独立的 `asr_turn_started`。
Omni 回答音频与旁路 ASR 仍并发生成，但首个 `audio_reply_start`/音频块需经过有限字幕门：
从首音频事件起最多等待旁路 ASR 800ms；ASR 先完成时必须发送 `asr_turn_started` 和
`asr_partial` 后再放行音频，
超时则优先放行音频。该门只缓存输出，不取消 Qwen、ASR 或任一仲裁候选。

Qwen 工具可用轮还必须经过服务端的**输出类型仲裁**：首段音频最多缓存 500ms
（24kHz/S16LE/mono 为 24000B）。窗口内出现 `tool_calls` 时工具通道胜出，该模型轮产生的
中间文本和音频全部丢弃，执行工具后只允许后续最终回答下行；累计到 500ms 仍无工具调用时
音频通道胜出并开始流式下行，此后同轮迟到的 `tool_calls` 必须丢弃，不能撤回已提交音频或
触发 `ONLINE_STREAM_ABORTED`。因此一轮模型输出对客户端始终表现为“工具”或“回答音频”之一，
不会出现两者混合。

Realtime 闲聊使用 Qwen `semantic_vad`。收到上游 `input_audio_buffer.speech_started` 后，网关下发
`chat_speech_started`，端侧立即截断当前 AudioTrack；麦克风采集和 PCM 上送均不停止。服务端不发送
`response.cancel`，旧回答剩余音频在输出门丢弃，后续新回答仍复用同一 Realtime 会话。

`audio_reply_end.intent` 可选，结构与 `reply/action.intent` 相同。音频不绕过 TTS 架构：端侧把 PCM
块交给 TTS 模块新增的流式音频入口，由其统一负责 AudioTrack 播放、停止和 telemetry；它不再做文本合成。

云端仲裁门先于 S2S **回答字幕、音频和语义**下行；`asr_turn_started` 与 `asr_partial` 是明确的例外。同一输入音频从
一开始便并发交给空调离线识别、旁路 ASR 和 S2S；空调离线命中则丢弃缓存的 S2S 回答，但不取消在线
请求，也不拦截 ASR 展示。未命中/失败才按原顺序放行 S2S 回答。这里的“未命中才放行”不是
“未命中才上传/调用模型”。

### 4.10 turn_terminal（可选下行，默认关闭）

每条物理连接以首次 `hello.payload.capabilities` 中的 `turn_terminal_v1` 申请能力。
服务端支持且开关开启时，才可在对应 `ready.payload.capabilities` 数组中回显该值。
双方确认后本代生效，重复 hello 不改变结果。单边声明、能力缺失或开关关闭时禁止发送。
重连即使复用 sessionId 也要重新协商。网关忽略客户端伪造的下行事件。

- [语音样本](fixtures/gateway-turn-terminal-voice.json)原样回显 `utteranceId` 和 `segmentId`。
  [文本样本](fixtures/gateway-turn-terminal-text.json)还必须回显独立的 `requestId`，不可假设它等于 `utteranceId`。
  所有 ID 均为非空白字符串。payload 只含关联 ID 和 `reason`，不含正文、位置、音频或诊断信息。
- 接收端先核对本地物理连接代次，再按登记的完整元组匹配。代次不写入消息。缺失或错配、重复、迟到均不命中其他等待。
  新端同代不复用完整元组。旧端在去重窗口后复用时无法区分，旧音频缺少标识时不得猜测关联或发送控制帧。
- `reason` 仅取 `SUPERSEDED`（新轮正式取代）、`CANCELLED`（显式取消，不回送取消）、
  `TIMED_OUT`（到期且无合法兜底）或 `DISCARDED`（已接纳后明确丢弃）。未接纳沿用 BUSY 或输入错误。
- 每个业务等待只结算一次。正常 `reply`、关联 `error`、携带结果的 `audio_reply_end` 与控制终态互斥。
  未提交写入的旧结果可转为同一请求的控制终态。提交后不再补发，写失败走断连。
  流头已兑现结果时，控制帧只可中止仍开放的对应内容流。旧端沿用原流边界，无法确认二进制归属时断连。
  断连只清理本代，重连不自动重放。无终帧时依靠本地取代或截止回收，旧端可能残留等待。

## 5. 时序（连接 → 录音段 → 结果）

一轮完整对话（单段录音）：

```
客户端 (AutoVoice)                                  服务端 (AutoVoiceServer)
     │                                                    │
     │ 1. 建立 WebSocket 连接                             │
     │ ─────────────────────────────────────────────────► │
     │ 2. 文本帧 hello                                    │
     │ ─────────────────────────────────────────────────► │
     │ 3. 文本帧 ready                                    │
     │ ◄───────────────────────────────────────────────── │
     │ 4. 文本帧 audio_start                              │
     │ ─────────────────────────────────────────────────► │
     │ 5. 二进制帧 PCM（S16LE / 16 kHz / 单声道，可多帧）  │
     │ ─────────────────────────────────────────────────► │
     │      （并行）asr_turn_started（0..1 次）            │
     │ ◄───────────────────────────────────────────────── │
     │      （并行）文本帧 asr_partial（0..n 次）          │
     │ ◄───────────────────────────────────────────────── │
     │ 6. 文本帧 audio_end                                │
     │ ─────────────────────────────────────────────────► │
     │ 6a. 文本帧 pending（LLM 处理中占位，可选，0..1 次）  │
     │ ◄───────────────────────────────────────────────── │
     │ 7. 文本帧 decision（决策日志事件，必发）            │
     │ ◄───────────────────────────────────────────────── │
     │ 8. 文本帧 reply（action | text，无音频）            │
     │ ◄───────────────────────────────────────────────── │
     │ 9. 文本帧 bye（服务端关闭连接）                     │
     │ ◄───────────────────────────────────────────────── │
```

S2S 编译变体的结果阶段替换为：

```
同一份输入音频 ─┬─► 云端空调离线识别 ─┐
                 └─► S2S 模型流式生成 ──┴─► 云端仲裁门（空调离线优先）
                                                   │ 未命中才放行输出
客户端本地车窗识别 ────────────────────────────────┼─► 端侧仲裁门（车窗本地优先）
                                                   │ 云端胜出
                                                   ▼
                         audio_reply_start → 二进制 PCM(0..n) → audio_reply_end
                                                   │
                                                   ▼
                                      TTS 模块 AudioTrack 播放入口
```

要点：

1. **连接**：客户端发起 WS 连接 → 发 `hello`；服务端校验后回 `ready`。`ready` 之前客户端不得发送音频帧。
2. **录音段**：客户端发 `audio_start`（携带 PCM 参数）→ 连续发送二进制音频帧 → 发 `audio_end`。录音期间服务端可持续下发 `asr_partial`。
3. **结果**：服务端完成 ASR / 仲裁 / 回复生成后，先发 `decision`（日志事件，两端对齐），再发最终 `reply`，最后 `bye` 关闭连接。可选步骤：RexUniNLU 未命中空调控制且 LLM 尚未完成时，在 `decision` 前先发 `pending`（LLM 处理中占位，至多一次），端侧据此更新等待提示（§4.8）。
4. **TTS 解耦（v1.1）**：设备收到 `reply` 后（action 先执行 `intent`），按 `speakText` 另发
   `tts_request` 获取播报音频——该请求与话语的识别/仲裁**完全独立**，可随时发起（任意轮之间）：
   `tts_request` → `tts_response`；合成失败 → `error`（`TTS_FAILED`，不关连接）。
5. 异常路径：任意阶段失败，服务端发 `error`（随后 `bye`）或直接 `bye`（`TTS_FAILED` 除外，见 §4.5）。
6. **两级仲裁彼此独立**：云端只比较“空调离线 vs 在线模型”；端侧只比较“本地车窗 vs 云端最终候选”。两边候选均从录音开始并发计算，仲裁只拦截输出；任一候选胜出都不取消输家，迟到结果只记 lost/intercepted。
7. **barge-in**：播报中的按键、离线唤醒或经 AEC 后的连续有效人声会立即停止旧音频并创建新 `utteranceId`；开放式打断保留触发前约 384ms PCM，避免 VAD 确认窗口吞掉话首。旧轮计算自然完成，但其文本、音频、intent 与工具结果必须经最新轮闸门拦截。设备不能启用系统 AEC 时必须降级为按键/唤醒词打断，禁止直接用扬声器回灌 PCM 触发普通 VAD。

### 5.1 链路追踪（telemetry）

链路追踪与 WS 协议消息**独立**：端侧每轮事件（`utterance_start` / `vad` / `local_asr` /
`device_arbiter` / `device_arbiter_pending` / `execute` / `tts_request` / `tts_play`）经 HTTP `POST /api/telemetry/round`
上报（**非 WS 协议消息**）；服务端插桩事件（`cloud_asr` / `offline_pool` / `llm` /
`cloud_arbiter` / `cloud_arbiter_pending` / `tts_request` / `tts_cache` / `tts_synth`）落同库；查询 API 与面板地址
`/telemetry/`。上报为**尽力而为**：失败或禁用不影响业务。

## 6. 决策日志事件（decision）规范

`decision` 是**日志事件**而非业务结果：它记录“本次请求由谁仲裁（`arbiter`）、最终走了哪条路线（`route`）、为什么（`reason`）”，用于两端日志对账与调优。

```json
{
  "type": "decision",
  "payload": {
    "arbiter": "on-device",
    "route": "local",
    "reason": "cloud_timeout_use_local",
    "utteranceId": "u-1",
    "timestampMs": 1723104000000
  }
}
```

| 字段 | 类型 | 取值 | 说明 |
| --- | --- | --- | --- |
| `arbiter` | string | `on-device` / `cloud` | 由谁完成最终仲裁（端侧本地仲裁 or 云端仲裁） |
| `route` | string | `local` / `cloud` / `nlu-traditional` / `llm` | 最终采用的回复路线 |
| `reason` | string | 见下表 | 作出该决策的原因 |
| `utteranceId` | string | 任意字符串 | 本次话语（请求）的唯一 ID |
| `timestampMs` | integer | 毫秒时间戳 | 决策发生时刻 |

### 6.1 云端仲裁（arbiter = `cloud`）的 reason 取值

云端在收到同一份在线 ASR 最终文本后，并行调用 RexUniNLU 和既有业务链。
LLM 先返回时，最多等待 450 ms（`nlu-grace-ms`）。NLU 先拒识或超时则立即释放 LLM 结果。
为兼容现有路由枚举，RexUniNLU 沿用 `nlu-traditional`。

| reason | 含义 |
| --- | --- |
| `nlu_won` | 通过校验的空调指令立即胜出（`nlu-traditional`） |
| `llm_reply` | LLM 胜出：NLU 未命中或等待超时（`llm`） |
| `safety_timeout` | 安全超时兜底：整体处理超时，采用当时已产生的可用结果 |
| `asr_failed_fallback` | ASR 识别失败（或识别结果为空），走兜底话术（`cloud`） |
| `arbitration_failed_fallback` | 仲裁调用异常，走兜底话术（`cloud`） |

### 6.2 端侧仲裁（arbiter = `on-device`）的 reason 取值

| reason | 含义 |
| --- | --- |
| `cloud_won` | 云端结果先于本地结果到达且可用，采用云端（`cloud`） |
| `cloud_timeout_use_local` | 云端结果超时未到，采用本地结果（`local`） |
| `both_failed` | 两侧均失败，无可用结果（`route` 记录最后尝试的路线） |
| `cloud_unreachable` | 云端不可达（断网 / 握手失败），直接采用本地（`local`） |

> 与 `route` 的对应关系：`nlu_won` → `nlu-traditional`；`llm_reply` → `llm`；`cloud_won` → `cloud`；`cloud_timeout_use_local` / `cloud_unreachable` → `local`。

## 7. 消息字段与 schema / fixtures 的对应

- 消息信封、`type` 枚举与 payload 字段定义：`shared/contracts/gateway-messages.schema.json`。
- `reply` 中 `intent` 的结构：`shared/contracts/intent.schema.json`。
- 端侧与云端语音链路的配置项：`shared/contracts/config.schema.json`。
- 端云网关的 JSON 示例可直接复用 `shared/fixtures/gateway-*.json`；端云两侧的契约测试直接把这些 fixture 挂进 classpath（见两个模块的 `sourceSets.test.resources.srcDir("../../shared/fixtures")`）。
## 空调域（Intent 1.0）

在线 ASR 最终文本并发交给 RexUniNLU 和业务模型。云端空调动作使用
`climate.apply`，`slots.actions` 是字符串槽，内容按 [动作协议](contracts/climate-actions.schema.json)
解析，参见 [复合示例](fixtures/climate-apply.json)。端侧按序原子提交，再用设备反馈播报。
未指定区位时按同步状态调节。指定单区取消同步，both 恢复同步。温度和风量均为整数，
绝对值越界整批拒绝，增量在设备能力范围内截断。query 不修改设备设置。

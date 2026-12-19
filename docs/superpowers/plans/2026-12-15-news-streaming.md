# 飞飞新闻真流式二期 Implementation Plan

> 本期覆盖新闻流分片、结束与旧轮取消。界面逐字动画独立验证。 参见 [飞飞长文本打字机一期 Implementation Plan](2026-12-15-long-text-typewriter.md)、[飞飞长文本上屏 · 节点验证与放行表](../../qa/long-text-typewriter-2026-12-15.md)。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在新闻检索完成且回答获准后立即生成可见正文，缩短第一条新闻的等待时间，保持一次搜索、一次最终生成、一次播报。

**Architecture:** 以一次空槽业务动作完成仲裁，在同一连接内确认启动。新闻专用流承载有序增量与最终口播稿，一期控件负责可见节奏。服务端与 Android 分开发布，双端确认后才开启。

**Tech Stack:** Java 21、Spring WebSocket、OkHttp / MockWebServer、Jackson、Kotlin、协程、JUnit 5、JSON Schema / Ajv。

**Spec:** [上屏设计](../specs/2026-12-15-long-text-typewriter-design.md) · [一期 A1～A5](2026-12-15-long-text-typewriter.md) · [验证表](../../qa/long-text-typewriter-2026-12-15.md)

## Global Constraints

- 本文为拟新增协议。既有 `reply_partial` 是累计字幕，`document_stream` 是攻略增量。两者不更改，不复用既有 `travel_start`。
- 启用条件为双方均支持 `news_stream_v1`、`markdown_reply` 且服务端和 APK 开关均打开。默认关闭。旧端只收现有完整 `reply.kind=text`。
- 首轮单次成功搜索且有来源时才能进入专用流，沿用既有新闻最多三条、来源和日期要求。无工具权限的最终生成只能产生内容，不执行模型返回的动作。不得在 UI、遥测或日志写入中间工具载荷、原始坐标、链接地址或密钥。
- 一个任务绑定同一连接、会话、utteranceId 和 segmentId。启动前最多等 5 s，启动后服务端生成最长 18 s，客户端等待最长 20 s。每篇上限 4,096 个 UTF-16 单元，超限按错误收口。均为本次拟定参数。
- 下列命令从相应模块根目录运行。B1～B3 可在一期独立上线后保持关闭；B4 复用 A1～A5。

## Review Focus

1. B1 旧端、新端重连或缺任一能力位，只走整包，握手不能沿用旧连接能力。
2. B2 搜索被复合指令调用、缺位置、结果为空或工具失败，不能误启动新闻生成或重复检索。
3. B3 流式 ASR 早于网关工作线程启动，文本入口又有独立仲裁。两条链都不能在端侧确认前泄漏正文。
4. B4 新指令发生在最后一帧到达和 TTS 入队之间，旧新闻不能开口；乱序、重复完成和断线不重播。
5. B5 生成 17.9 秒再准备音频 12 秒，不能消耗同一个 25 秒超时预算，播报 15 秒以上仍允许打断。

---

## 文件与协议

服务端路径 `S(模块,包)` 展开为 `AutoVoiceServer/模块/src/main/java/com/autovoice/server/包/`，以下 `S(gateway)` 等同名包省略第二参数。Android 路径 `K(模块,包)` 为 `AutoVoice/模块/src/main/kotlin/com/autovoice/包/`。测试将 `/main/` 替换为 `/test/`。下表类各用同名 Java/Kotlin 文件。

| 节点 | 新增文件 | 修改文件 |
|---|---|---|
| B1 契约 | shared/fixtures 下的正常、异常样例 | shared/protocol.md、contracts/gateway-messages.schema.json、contracts/intent.schema.json、validate-fixtures.mjs |
| B2 冻结新闻来源与最终生成 | S(contracts)/NewsGeneration、NewsSlot，S(llm)/NewsStreamGenerator | S(llm)/DeepSeekLlmProvider |
| B3 放行与取消 | S(gateway)/NewsStreamEndpoint | S(gateway)/GatewayCodec、GatewayOptions、VoiceGatewayHandler，S(app)/AppConfig，AutoVoiceServer/env.example |
| B4 端侧传输 | K(business,business)/NewsBriefingSession，K(business/api,business)/NewsOutput | K(common,gatewayclient)/GatewayClient、GatewayClientFactory，K(common,common)/GatewayProtocolSender、GatewayConnectionOwner，K(business/api,business)/OperationId，K(business,business)/DefaultBusinessHandler、BusinessGatewayBindings |
| B5 等待与播报 | K(dm,voicebusiness)/NewsPlaybackCoordinator | K(dm,voicebusiness)/VoiceBusinessService、ResponseDispatcher、ReplyPresentation、dialog/ConversationController、dialog/DialogueStateMachine；K(app,app)/ApplicationGatewayBindings、AppVoiceAssembly、MainViewModel、AssistantService，AutoVoice/app/build.gradle.kts |

### B1 · 固定线协议

**接口**　正常顺序为 `reply(action) → news_start → news_stream(start, delta+, complete)`。每条消息均使用现有 `type/payload` 信封，保留现有 `conversationId` 规则及文字请求 `requestId` 对账。其余字段如下。

| 方向 | 必填字段及约束 |
|---|---|
| 下行 `reply` | 现有动作信封，`intent.domain=news`、`intent.intent=read_briefing`、`slots={}`、`speakText="正在整理新闻"`。该文案仅作 UI 状态，不合成 |
| 上行 `news_start` | `utteranceId`、`segmentId` 非空，仅本连接已确认的任务可启动 |
| 下行 `news_stream` | `utteranceId`、`segmentId`、`seq`、`operation`、`text`。序号从 0 连续增加。`start` 为空，`delta` 为非空 Markdown 追加片段 |
| 下行终态 | `complete` 的 `text` 为完整 Markdown，另含非空 `speakText`；`error` 的 `text` 是可展示的错误文案。两个终态互斥。产生任务后即使启动失败也先发 start 再发 error。准入失效直接丢弃 |

- [ ] 在 `shared/fixtures/` 新增 `gateway-news-action.json`、`gateway-news-start.json` 及 `gateway-news-stream-{start,delta,complete,error}.json`，在 `invalid/` 添加缺 ID、负序号、空增量、完成缺口播稿、非法额外槽位样例。`npm.cmd test` 先确认未知消息被拒绝。
- [ ] 更新 B1 四个文件。把消息表、Schema 枚举、各分支的 required/额外字段策略对齐，独立校验新闻动作 intent。协议索引和正反样例均由 `validate-fixtures.mjs` 读取。
- [ ] 在 `shared/` 重跑 `npm.cmd test`，检查 `Schema validation passed` 且 fail 为 0。序号的跨帧连续性由 B3/B4 验证。
- [ ] 单独提交 `Define negotiated news briefing frames and fixtures`。

### B2 · 复用检索结果，不把工具循环直接改成流式

**接口**　`NewsSlot.prepare(NewsGeneration task): boolean` 限一次注册，`NewsGeneration.generate(Consumer<String> onDelta)` 阻塞到明确完成，`cancel()` 幂等取消 HTTP。通过当轮 `SessionContext.withAttr` 传递本地槽位对象，不序列化，不依赖跨请求全局表。

- [ ] 新建 S(llm) 测试 `NewsStreamGeneratorTest` 并扩展 `DeepSeekLlmProviderTest`。使用 MockWebServer 模拟首次工具调用和消息返回。断言 `assertEquals(1, searches.get())`、`assertEquals(0, finalCallsBeforeStart.get())`、`assertEquals(List.of("杭州","新闻"), deltas)`。空结果、缺城市、复合工具、重复轮次、`web` 一律走现有流程。
- [ ] 在 `AutoVoiceServer/` 运行 `.\gradlew.bat :llm:test --tests "*NewsStreamGeneratorTest" --tests "*DeepSeekLlmProviderTest" --tests "*DeepSeekLlmLoopTest"`，先检查关闭工具前没有可用的专用生成接口。
- [ ] 在 `terminalAfterTools` 保留导航逻辑优先。仅首轮一个已注册 `web_search` 结果、`error=false`、模式与参数一致且为 `news/local/city/international`、区域有城市、结果含合法标题、来源、日期及 URL 时准备任务。复制本次已验证资料和必要上下文，不能保留即将关闭的工具会话。注册成功才创建 `news/read_briefing` 并走原 `bindLlm`。
- [ ] 实现 `NewsStreamGenerator`。用已有模型、超时和客户端，`stream=true`、禁用思考、不提供工具。只读 `delta.content`，忽略思考字段，出现工具请求、无效数据、空稿、超额或 EOF 缺 `[DONE]` 则失败。首个安全片段立即传出。不得在模型通用 `callChat` 全局切换开关。
- [ ] 重跑 B2，额外验证 `assertEquals(1, finalCalls.get())`、取消时 HTTP 已停止、拒绝工具帧且不执行、无槽位时与旧回复一致。提交 `Prepare a cancellable news answer after successful search`。

### B3 · 网关按胜出结果放行

**接口**　`NewsStreamEndpoint` 每连接一个实例。`attach(context, permit): SessionContext` 注入当轮槽位，`arm(utteranceId, segmentId): boolean` 仅胜出标记下发前调用，`start(utteranceId, segmentId)` 原子启动，`cancel(utteranceId)` 与 `close()` 清理。运行在有界工作池，不阻塞连接消息线程。

- [ ] 增加 S(gateway) 的 `NewsStreamEndpointTest`、`GatewayCodecTest`、`VoiceGatewayHandlerTest` 用例。伪造未确认、未协商、错误连接、错误 segment、重复启动、NLU 或端侧胜出、关闭并重连。未授权时 `assertEquals(0, emitted.size())`，正常时 `assertEquals(List.of(0,1,2,3), seqs)`。
- [ ] 在 `AutoVoiceServer/` 运行 `.\gradlew.bat :gateway:test --tests "*NewsStreamEndpointTest" --tests "*GatewayCodecTest" --tests "*VoiceGatewayHandlerTest" --tests "*GatewayTextEndpointTest" --tests "*SegmentPipelineTest"`，预期新类型未识别。
- [ ] `AppConfig` 读取 `NEWS_STREAM_ENABLED=false`。协商成功才建立本轮槽。语音在 `online.openStream` 之前注入派生 context 并传递至批处理，文字在生成 `SegmentWork` 前注入。禁止将槽位存入长期 `st.ctx`。若文字请求排队被拒、流式 ASR 被取消或申请失败则同步清理。`processSegment` 经过既有仲裁及输出许可后，只有对应新闻动作可 arm。无槽位的标记拒绝并给静态失败提示。
- [ ] `GatewayCodec` 加类型和字段白名单。`news_start` 检查连接、双 ID、armed 状态与 `TurnOutputPermit`。每帧和终态都通过 `TurnOutputPermit.admit` 原子检查许可并顺序发送，终态用 `MarkdownSpeech.plain(full)` 构造。旧轮撤销、取消、关闭、超时、非新闻胜出均清槽并停止上游。线程池拒绝时发受控错误。
- [ ] 重跑 B3；模拟 5 s 未启动、18 s 超时、VAD、有效 ASR、新文字输入。断言旧轮后续帧 0、活动任务归零、单个完整终态、无第二个普通 reply。提交 `Gate news output on connection and accepted turn`。

### B4 · Android 独立接收新闻流

**接口**　`NewsOutput` 定义 `begin(turnId: String): Boolean`、`cancel(turnId: String)`，事件为 `Progress(turnId, markdown)`、`Ready(turnId, markdown, speakText)`、`Failed(turnId, message)`。`NewsBriefingSession` 按连接代次和双 ID 管理，注册先于发送，本节点默认不声明能力。

- [ ] 增加 K(business,business) 的 `NewsBriefingSessionTest`、K(common,gatewayclient) 的 `GatewayClientTest` 用例。发送 start/甲/乙/complete，断言 `assertEquals("甲乙", ready.markdown)`、`assertEquals(1, readyCount)`。在甲之后重复发送同序号的甲，仍应只拼接一次。缺序、错误全文、无许可、断线均不得发 Ready。
- [ ] 在 `AutoVoice/` 运行 `.\gradlew.bat :business:test --tests "*NewsBriefingSessionTest" :common:test --tests "*GatewayClientTest"`，先确认能力、操作和会话接口缺失。
- [ ] 新增 `NEWS_READ_BRIEFING("news.read_briefing")`，经原业务执行去重、空槽校验与当前轮确认后，用 `segmentForTurn` 对账，发送一次 `news_start`。验证文字和语音两种入口在动作收口后映射仍有效。没有有效映射直接失败。通过 `BusinessGatewayBindings` 的业务连接订阅 `news_stream`。同连接较早的重复帧丢弃，跳号、越界、全文不一致按失败收口，终态后拒绝所有迟到帧。旧连接能力和缓存不得带入重连。
- [ ] 重跑 B4，确认失效消息不更新视图，重复开始和重复完成不能产生第二次副作用。提交 `Receive admitted news frames on the business connection`。

### B5 · 单次播报、等待和端到端确认

**接口**　给 `ReplySource` 增加 `NEWS`，目标为 B4 事件里的累计正文。该来源从首个可见正文开始动画，不等满 60 字。`DialogueSnapshot.awaitingNews: Boolean = false` 只在当前轮 RESPONDING 有效。`ConversationController.finishNews(turnId: String): Boolean` 串行校验、清标记并刷新计时，只有一次调用能拿到播报权。

- [ ] 扩展 K(dm,voicebusiness) 的 `VoiceBusinessServiceTest`、`dialog/DialogueStateMachineTest`，K(app,app) 的 `ResponseDispatcherTest`、`AssistantWindowTest` 和 S(app) 的 `McpEndToEndGatewayTest`。断言 `assertEquals(0, speakBeforeComplete)`、`assertEquals(listOf(plainSpeech), spoken)`、`assertEquals(0, staleSpeakCalls)`。用虚拟时间覆盖 17.9 s 生成 + 12 s 准备 + 16 s 播放。
- [ ] 在 `AutoVoice/` 运行 `.\gradlew.bat -PuseIflytekStub=true :dm:test --tests "*VoiceBusinessServiceTest" --tests "*DialogueStateMachineTest" :app:testOpenDebugUnitTest --tests "*ResponseDispatcherTest" --tests "*AssistantWindowTest"`。预期旧动作会播报标记或提前超时。
- [ ] 当前轮获准时设置 `awaitingNews`，处理本地导航截获、失败、重复执行和无输出分支时同步清理。专用动作不得播放标记；Progress 更新 UI，不重置 20 s 等待。Ready 先核对本轮并清除等待，再按当前轮输出权限调用一次 `TtsOutput.speak`，恢复 `PlaybackTimeouts.RESPONSE_MS` 计时。将助手窗等待键同步切换到播放准备阶段。失败调用已有无输出收口。停止、关窗、超时、退出、新轮均撤销等待并清理，忽略迟到终态。
- [ ] 在 `AppVoiceAssembly` 串联 B4、B5 和一期组件。新增 APK 构建属性 `-PenableNewsStream=true`，默认关闭，通过连接创建链传递到 hello，ready 确认后才可发送。重跑上一条和 `AutoVoiceServer/` 的 `.\gradlew.bat :app:test --tests "*McpEndToEndGatewayTest"`。覆盖语音和文字、权限撤销、旧端兼容、暂停网络及连续两轮。
- [ ] 按验证表 V7～V10、R2 比较一期和二期，保留时间线与失败样本。独立提交 `Finish admitted news answers with one playback request`。无法证明首条正文更早时保持默认关闭。

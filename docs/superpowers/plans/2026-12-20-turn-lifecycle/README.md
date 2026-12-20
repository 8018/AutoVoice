# AutoVoice 轮次生命周期与网关隔离 Implementation Plan

> **供后续执行者使用**　自动化执行时按 `superpowers:executing-plans` 逐卡实施。仅在明确授权并行代理时选 `superpowers:subagent-driven-development`。勾选框用于开发跟踪，本次交付只做规划。

**目标**　新轮成立后，旧轮不能反向撤销新轮。每个等待都有可验证的出口，慢连接不能拖住其他连接，断连后旧回调不能重建资源。

**架构**　保留 DM 准入与端云两级仲裁。服务端按物理连接串行判定轮次所有权，端侧按请求独立收尾。业务回复、后台计算、内容流和外部动作分别跟踪。每个连接单独保序写入。

**技术栈**　Java 21、Spring WebSocket / Tomcat、Kotlin 协程、OkHttp、Gradle、JUnit、Node.js、JFR。测试使用真实回环传输配合可控上游，设备验证单列。

**开发交接**　[Codex 开发任务提示词](prompt.md)

**依据**　[基线证据摘要](baseline.md) · [protocol.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol.md) · [conversation-event-order.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/docs/conversation-event-order.md) · [测试与验收册](acceptance.md) · [任务分派表](tasks.csv) · [源文件索引](paths.md)

| 编号 | 状态 | 基线 | 负责角色 | 更新 |
|---|---|---|---|---|
| IMP-TURN-01 | 计划基线，进度见开发任务 | origin/dev @ `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd` | 端云技术负责人及集成 QA | 2026-12-20 |

计划编制时使用远端 dev 的提交逐文件核对。本地 dev 当时为 `7e1401c2`。两版 dev 在 Android、Server、shared 和 CI 范围排除 Markdown 后无差异。正式开工时保存当时的 origin/dev SHA 与本基线差异，若入口已变，先更新索引和失败用例。旧报告中的本地路径和实验结果只作基线证据。

## 全局约束

- 每卡一名主责，表中为建议角色。正式排期由指定协调人登记批次，按项目约定在独立 worktree 基于 origin/dev 开发。计划已存入从 origin/dev 新建的 `codex/turn-lifecycle` 分支。表中分卡分支用于并行分派，实际执行以任务授权为准。
- 不放宽“端侧两份文本预留，网关一处理加一候选”。不以 VAD、audio_start、收到 pending 或停止录音作为正式取代证据。保留同一业务轮的幂等重放、上下文安全和已录完语音等待。
- 现有协议仅对协商成功的连接扩展。T17 需要独立策略批准。T18–T21 分批交付，核心发布不依赖它们。模块数、LOC、提交文件数和固定历史用例总数均不作为验收条件。
- 使用单调时钟，日志和测试证据脱敏。新接口、开关、时限、压测档位与收益阈值均为本计划提案。已有实现用源码链接标出。新增类与对应测试沿用所在包，索引列出目标路径。
- 每项变更附基线失败、修复后通过、原测试回归、风险与回退。已有架构和覆盖率门禁保持原值。涉及真实车辆的动作通过隔离接收器验证，禁止在实车上制造危险动作。

## 评审先看这五处

| 事故窗口 | 要证明的行为 | 负责卡与测试 |
|---|---|---|
| 旧 A 的提交到达时 B 正处理 | 已完成的 A 无权撤销 B，即使连接字段仍指向 A | T03/T04 · TURN-02、03 |
| text 已预留但未发出，或录音已收完还没被准入 | 保留当前轮的预留，未准入候选不被全局清理 | T07/T08 · WAIT-02、06 |
| 旧 socket 已将帧放进共享缓冲，随后重连 | 新连接不接收旧帧，旧关闭通知不会吞掉新连接 | T06 · WAIT-04 |
| 普通回复已排队，随后发生正式撤权 | 写前可拦截，已写出的结果在端侧仍需确认执行资格 | T09/T13 · TURN-08、IO-03 |
| 首次 send 阻塞且无下一帧，断连后 TTS 才返回 | 独立看门狗隔离，旧回调不能重建 writer | T11–T14 · IO-04、06 |

## 一、分派与合入顺序

**首批实际交付链**　T01 → 并行开发 → T10 与 T13 汇合 → T14 → T22 → 经发布授权后 T23。阶段编号表示工作范围，排期采用下表和各卡的直接前置。T22 为候选验收，同一规则也适用于后续独立批次。

| 波次 | 可以同时进行 | 必须等待的依赖及可以交接的结果 |
|---|---|---|
| 0 | T01 | 对齐身份、截止、状态和匿名记录，冻结测试夹具格式 |
| 1 | T02 回环、T03 准入内核、T05 协议、T06 连接代次、T11 写入器内核 | 仅依赖 T01。使用固定样本和伪传输，先不争用装配文件 |
| 2 | T04 服务端接入、T07 端侧通道、T15 计算测量 | 分别等 T02+03、T05+06、T02。T15 只读网关，测量结果进入 T16 |
| 3 | T08 引擎与 DM、T09 服务端终态、T16 决策 | 分别等 T02+07、T04+05、T15。T08 可先在旧云上验证回收 |
| 4 | T10 兼容性联调与 T12→T13 下行接入 | T10 等 T08+09，T12 等 T09+11。T10 独占录制和校验器，T13 只消费。两线合流后重跑 |
| 5 | T14 压测 → T22 集成 | T10+13 都通过方可启动最终压测。T16 不阻塞此链 |
| 6 | T23 核心发布，与 T18、T19、T20、T21 独立分支开发并行 | 均基于已验收的 T22 快照。T17 另需 T16 明确批准。后续批次单独验收和发布，不混入核心候选 |

**同文件排队规则**

1. 网关 A 在 T04→T09 独占 GatewayConnection、GatewayTurnCoordinator、GatewayHandshakeHandler、GatewayDownlink 和配置入口的相关改动，完成后交给网关 B 做 T12→T13。T11 只增新组件。VoiceGatewayHandler 保持小型装配器，沿用 [GatewayArchitectureTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayArchitectureTest.java) 的限制。
2. 端通信按 T06→T07 交付收发和连接代次，T08 再接引擎。T08 可提前编写 DM 对照用例。T05 同一提交交付 schema、GatewayCodec 与夹具，冻结样本，T07、T09 可以用样本分别实现。T10 最后接入真实录制。
3. T17 与 T21 若均执行，共享 RaceArbiter、SegmentPipeline 的改动先 T17 后 T21。若 T17 尚未获批则直接做 T21，以后 T17 基于新版本重放。T18、T19 只改各自类和测试，不共改 Gradle 白名单。T20 与云端导航分别开发，共用最终 82 例回放。
4. T02 负责联调脚本，T14 继承。每个开发者只提交自己任务涉及的测试与实现，禁止多条线同时改黄金帧或同一验收报告。开发并行不代表可同时上线。

## 二、冻结给端云开发的契约

### 2.1 轮次所有权

**旧轮反向撤销例子**　语音 A 已回复，文本 B 正处理。此时再送一次 A 原来的 turn_commit。旧实现通过“最近录音”校验后，无条件撤销不同 ID 的 processing。入口见 [GatewayTurnCoordinator.java 295–321](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java#L295-L321)。修复要求 B 与不重放时完全等价。不能只清空最近录音字段，迟到的 ASR 和排队回调也要通过同一判定。

- 物理连接各自持有 epoch，端云独立生成，无需数值相等。连接内用 `utteranceId + segmentId` 定位语音，文本另验 `requestId`。禁止假定文本 requestId 永远等于 utteranceId。历史无 segment 的音频走旧兼容路径，内部使用不可混淆的本地句柄，不凭缺失 ID 撤销其他轮。
- 首次有效注册分配单调 order。相同业务轮的新分段复用业务顺序，拥有独立分段句柄。已完成、未知、已关闭、代次不符、过期句柄的确认没有副作用。新端在同一物理连接内不复用完整关联元组，服务端按现有去重窗口维护有界终态记录。自然过期后仍不得用单独 commit 重新注册。同代、同完整元组在去重窗口过后被旧端重复使用时，线上帧本身无法区分两次请求，这一限制写入兼容说明。
- 在同一个同步域内验证身份、容量和证据，处理已确认的重复情况，比较最大已确认序号。仅当 `order > highWater` 时推进并撤销更小序号的许可。删除某轮记录不得重置 highWater。每个回调携带创建时的精确句柄，不能从当前状态重新猜测。
- 新语音确认可能早于 audio_end，先原子预留一个可承载该轮的名额，若不足则拒绝该候选且保持前轮。文本先完整校验再原子准入。语音准入证据沿用合法 turn_commit 或有效 final ASR，安全拦截仍走既有安全处理。仅存在 asr_turn_started 的现状与协议措辞需要在 T05 写清。
- 锁内只修改状态、标记撤权、取得一次性动作。锁外唤醒 future、清理流、通知 provider、投递出站帧。异步 cleanup 必须 compare-and-remove 原对象。对旧轮重复的完成、清理或回调均可安全重入。

| 所有者 | 开始 | 结束及不能联动的事情 |
|---|---|---|
| DM 业务轮 | onTurnAdmitted 正式确认 | 取代后撤掉旧轮可见效果，任务/提案/已提交外部动作仍按各自 ID 结算 |
| 端侧等待 | 文本预留、语音提交或流式上传 | 一次性归还预留、槽、计时器和 job。显式取消才沿原路径决定上行取消。正常流头交接后的流还要单独关闭 |
| 服务端轮次 | 接受有效输入并登记 | 候选和处理名额按精确对象归还。已回复可能仍保有新闻或旅行的输出许可 |
| 业务内容流 | stream start 或内容订阅 | end、撤权、断连或本流的上限。聊天、独立 TTS 与其他 Lease 不随本轮清空 |
| 模型或工具 | 提交到执行器 | 工作线程和外部调用实际退出才释放资源。future 已完成、已撤权或客户端不再等待不能证明资源释放 |
| writer | 接入时显式登记 | 断开先失效再注销。排队帧当场清理，在途写退出后归还最后一笔预算 |

### 2.2 协议增量与终态

拟用 `hello.payload.capabilities` 申请 `turn_terminal_v1`，`ready.payload.capabilities` 回显后生效。每次握手独立冻结。关联信息仅回显现有 ID，不发送用户文本、地点、PCM 或诊断堆栈。以下为合法文本例。

```json
{"type":"turn_terminal","payload":{"utteranceId":"u-A","segmentId":"text-A","requestId":"r-A","reason":"SUPERSEDED"}}
```

| 触发 | 正在等待业务结果时的结果 | 客户端动作 |
|---|---|---|
| 正常成功、关联错误、导航提案 | 复用 reply、error 或含提案的 audio_reply_end。流头建立内容流 | 按精确身份结算，不补发控制帧。已交付流头仍需尾帧或中止 |
| 正式被新轮取代 | SUPERSEDED | 仅退役旧等待、旧内容和过时效果，不反馈本次为识别失败 |
| 显式取消 | CANCELLED | 关闭匹配对象，不回送第二次取消 |
| 服务端到期 | 优先使用已有合法兜底回复，无其他结果时 TIMED_OUT | 仍为当前轮时走一次既定超时语义，过期对象静默清理 |
| 已接纳但无有效结果且有明确丢弃原因 | DISCARDED | 精确清理，记录内部原因。协议错误仍返回原有 error |
| 未接纳、断连、未协商 | 未接纳沿用 BUSY/输入错误。断连本地结束本代。未协商不发新帧 | 本地准入和独立截止兜底。不因重连重新执行文本或车辆指令 |

**并发判定点**　选择结果、提交写入和实际写毕分开记录。未写的旧回复可以失效并由同一令牌转换为控制终态。普通内容受输出许可限制，控制终态只校验该代和精确未结算请求。写入一旦已提交，禁止再补第二个终态，失败走断连。已发流头后若中断，协商端可用精确控制帧终止尚未完成的内容流，不再完成一次业务等待。旧端沿用合法流边界，无法保证二进制归属时断连。端侧对已在途的旧帧仍需二次校验。

### 2.3 时限与容量

| 层次 | 现状 | 拟执行规则 |
|---|---|---|
| DM 与播报 | [VoiceBusinessService.kt 641–682](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/VoiceBusinessService.kt#L641-L682) 的普通计时默认 10s、流式响应 20s、外部流 60s，普通响应有 PlaybackTimeouts，播放状态另管 | 不调产品窗口。验证处理态确实退出后迟到回复不复活，单独记录超过交互窗口的有效请求比例，交由产品判定是否调交互时长 |
| 端仲裁 | [OnDeviceRaceArbiter.kt 255–262](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/arbiter/OnDeviceRaceArbiter.kt#L255-L262) 的 50s 作用于持有的本地候选 | 不依赖它清理文本槽。文本在得到结果前可能还没开启仲裁 |
| 云处理 | [AppConfig.java 364–367](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/main/java/com/autovoice/server/app/AppConfig.java#L364-L367) 选配置与 provider 最小值的较大者，默认配置 15s，[QwenOmniSpeechProvider.java 243–245](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/QwenOmniSpeechProvider.java#L243-L245) 为 45s。[GatewayTextEndpoint.java 98–107](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTextEndpoint.java#L98-L107) 另有 45s 保护 | 从文本接纳、语音 audio_end 入队按单调时钟计。保留各路径较短的现有有效期限，文本总保护 45s。排队、同步前置及异步等待合用剩余预算，定时器可独立终结，出队不得重置 |
| 端侧业务等待 | 旧文本可能在 [GatewayBusinessTextChannel.kt 21–51](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessTextChannel.kt#L21-L51) 长期挂起 | 初始提议 60s 硬上限。文本从 commitText 含等 ready，非流语音从 submitTurn，流式输入从 finishStreamingTurn。录音期间仍按采集寿命。pending 不续期。若已知取代、断连或主动退出，立即收尾，目标 ≤1s |
| 内容流 | 流头可先兑现 Reply，尾帧可能包含提案 | 流头移交后单独设无进展上限，建议 20s。仅有效内容可刷新。尾帧承载结果且仍欠业务结果时，原 60s 截止继续生效。独立长音频播放沿用播放器策略 |
| 网关下行 | [GatewayDownlink.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java) 默认 4 MiB、10s | 新 writer 同时限制编码后字节与 256 帧，含在途。10s 从帧入队到写出上限，较短配置优先。看门狗不依赖下一次发送。禁止在两层缓冲里分别占满 4 MiB |

60s 是兜底清理建议，无法承诺每条长请求均能在当前 DM 窗口内展示。各端时钟独立计时。开工时以真实握手、网络与上游分布验证余量，超过硬预算需明确失败并回收。采样上报端云耗时分项，避免用不同机器的绝对时间相减。

### 任务索引

| 任务 | 主责 | 等待 | 类型 |
|---|---|---|---|
| [T01](#t01) 锁定轮次语义与可观测字段 | 架构＋端云 QA | 无 | 基础 |
| [T02](#t02) 把基线实验变为可断言的回归 | 联调 QA | T01 | 基础 |
| [T03](#t03) 实现连接内的单调准入与占位 | 网关 A | T01 | 准入 |
| [T04](#t04) 接入语音、文本、撤权和副作用门禁 | 网关 A | T02 + T03 | 准入 |
| [T05](#t05) 冻结可协商终态及双向夹具 | 协议 | T01 | 协议 |
| [T06](#t06) 按物理连接代次隔离收发 | 端通信 | T01 | 客户端 |
| [T07](#t07) 收敛请求槽、上传与流的生命周期 | 端通信 | T05 + T06 | 客户端 |
| [T08](#t08) 接通 DM 正式准入和引擎回收 | 端引擎＋DM | T02 + T07 | 客户端 |
| [T09](#t09) 实现服务端唯一终态和排队预算 | 网关 A | T04 + T05 | 准入 |
| [T10](#t10) 打通能力协商和四格兼容 | 协议＋联调 QA | T08 + T09 | 协议 |
| [T11](#t11) 有界串行写入器和独立看门狗 | 网关 B | T01 | 下行 |
| [T12](#t12) 绑定连接注册、关闭与 TTS 预算 | 网关 B | T09 + T11 | 下行 |
| [T13](#t13) 切换所有下行并验证发送时的许可 | 网关 B | T12 | 下行 |
| [T14](#t14) 验证慢连接、断连和堆保留 | 性能 QA | T10 + T13 | 下行 |
| [T15](#t15) 分事件核算落败后的实际工作 | 推理平台 | T02 | 资源 |
| [T16](#t16) 按证据决定是否改变取消策略 | 架构＋推理负责人 | T15 | 资源 |
| [T17](#t17) 只对获批场景实施定向取消 | 推理平台 | T16 + T22 | 资源（条件） |
| [T18](#t18) 将城市词典和匹配移入导航域 | 云导航 | T22 | 边界 |
| [T19](#t19) 把技能路由实现移到消费模块 | 技能平台 | T22 | 边界 |
| [T20](#t20) 提取途中编辑与预览授权纯规则 | 端导航 | T22 | 边界 |
| [T21](#t21) 生成操作标识与优先级集合 | 端云契约 | T22 | 边界 |
| [T22](#t22) 同一 SHA 集成验收与双端构建 | 集成 QA | T14 | 发布 |
| [T23](#t23) 按条件灰度、演练回退并交付记录 | 发布负责人 | T22 | 发布 |

## 三、逐卡实施

每卡从验收册选列出的场景，先跑失败断言或行为对照，再按勾选项开发，最后跑卡内命令组。**已存在**的文件可点到基线，**拟新增**的接口表示预期输入、输出与责任，不表示 dev 已提供。相对路径均从仓库根开始。

## 阶段 1　锁定证据与测量口径

<a id="t01"></a>

### T01　锁定轮次语义与可观测字段

**主责**　架构＋端云 QA　｜　**前置**　无　｜　**建议分支**　`codex/turn-contract`

**模块与文件**　端云契约、QA，文档和测试夹具。读 [protocol.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol.md) `3.0/3.5/3.6/4.8/5、[conversation-event-order.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/docs/conversation-event-order.md)、[04-implementation-contract.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/docs/telemetry-v2/04-implementation-contract.md)。拟新增 `docs/qa/turn-lifecycle-acceptance.md`、`tools/qa/turn-lifecycle/scenarios.json`、同目录 `scenarios.test.mjs`。

**接口与约束**　冻结本计划的身份元组、状态表和 TC 编号。测试记录 `Trace(event, epoch, turnHash, segmentHash, requestHash?, order, reason?, monoNs, bytes?)`。生产指标只保留低基数来源、后端、原因和结果。

**测试位置**　scenarios.test.mjs（新增）。

**执行**　[BASE-01](acceptance.md#base-01)　｜　命令组 `BASE`

- [ ] 先用重复终态、负余额、跨代送达三份反例，在 scenarios.test.mjs 内校验对账器会失败。
- [ ] 按 2.1 状态表为每个资源标明申请、释放和唯一负责人。固定伪时钟、随机种子、帧屏障和证据目录。
- [ ] 确认端云均可识别同一组匿名用例。若要新增生产遥测字段，单独走现有 schema 与生成检查，本卡只落测试记录。
- [ ] **验收**　有错的三份记录均能定位到具体轮次和事件，正常记录零差额。协议和客户端负责人确认 ID、截止点、兼容口径后即可拆线。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t02"></a>

### T02　把基线实验变为可断言的回归

**主责**　联调 QA　｜　**前置**　[T01](#t01)　｜　**建议分支**　`codex/turn-harness`

**模块与文件**　跨端 QA，真实本机 WebSocket。参考[仓库外基线材料](baseline.md)中的 `Audit.kt`、`Pool.java` 和 `reproduce.ps1`。拟在 `tools/qa/turn-lifecycle/` 新增 `run.ps1`、`TurnLifecycleIT.kt`、`PoolIT.java`、`review.gradle`。复用 [EndToEndGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/EndToEndGatewayTest.java) 的应用装配，保持两个 Gradle 根相互独立。

**接口与约束**　`run.ps1 -ServerRef <sha> -ClientRef <sha> -Backend classic|omni -Suite smoke|compat|load|pool -Out <dir> [-Cases <id列表>]`。从传入提交构建，输出 JUnit XML、匿名帧时序和资源快照。

**测试位置**　TurnLifecycleIT.kt、PoolIT.java（新增），[EndToEndGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/EndToEndGatewayTest.java)、[MultiDeviceGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/MultiDeviceGatewayTest.java)。

**执行**　[BASE-02](acceptance.md#base-02)、[ML-01](acceptance.md#ml-01)　｜　命令组 `LAB`

- [ ] 先按固定基线还原故障，保留基线结果与预期差异。用屏障替代定长休眠，用显式断言替代日志目测。
- [ ] 启动回环 Tomcat、生产 handler、OkHttp 和 Kotlin 通道，控制 ASR、模型、TTS 及慢写。分开启动基线和候选，记录实际 provider 类。
- [ ] 把仅供诊断的反射计数改成测试适配器快照，并保留黑盒断言。保留基线适配器供新旧混跑。固定故障场景在修复前按需运行，各修复 PR 同步将对应断言纳入必跑。
- [ ] **验收**　在固定基线，双文本泄漏、旧提交、PCM、慢写、断连重插五组修复断言均按预期失败，对照组通过。模型池实验只刻画现状。禁止以吞异常、永远跳过或固定旧类名制造绿灯。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 2　服务端准入顺序与旧轮隔离

<a id="t03"></a>

### T03　实现连接内的单调准入与占位

**主责**　网关 A　｜　**前置**　[T01](#t01)　｜　**建议分支**　`codex/turn-admission`

**模块与文件**　云 :gateway，纯状态机。[ConnectionTurnCoordinator.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/ConnectionTurnCoordinator.java)、[TurnOutputPermit.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnOutputPermit.java)。同包新增 `TurnAdmission.java`、`TurnRef.java`。测试在对应 test 包。

**接口与约束**　拟定 `TurnRef(long epoch, String utteranceId, String segmentId, String requestId, long order)`，语音 requestId 可空。`register(Identity) → Registration`，`offerAndConfirm(Work, Evidence) → Transition`，`confirm(TurnRef, Evidence) → Transition`，`finish(TurnRef, Outcome) → Transition`。Transition 包含判定、应释放的精确对象和锁外动作。

**测试位置**　新增 TurnAdmissionTest.java，[ConnectionTurnCoordinatorTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/ConnectionTurnCoordinatorTest.java)、[TurnOutputPermitTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/TurnOutputPermitTest.java)。

**执行**　[TURN-01](acceptance.md#turn-01)、[TURN-03](acceptance.md#turn-03)、[TURN-04](acceptance.md#turn-04)、[TURN-05](acceptance.md#turn-05)、[TURN-09](acceptance.md#turn-09)　｜　命令组 `SV`

- [ ] 先写模型测试，验证旧令牌在任意重排下都不能推进或降低已确认序号。
- [ ] 每代一个锁保护候选、一个 processing、一个 queued、最大已确认序号及许可。注册只分配序号，正式确认才推进。删除记录不重置最大值。
- [ ] 语音在 audio_end 前确认时原子预占容量，结束时转交同一名额。满额、空证据、重复、身份不匹配均不动旧许可。重复业务 ID 的另一段保留既有去重分支。
- [ ] 将 revoke 拆为锁内一次标记与锁外唤醒，后者才可完成 future、调用 provider 或派发动作。
- [ ] **验收**　10 万步固定种子模型与实现逐步一致。容量不超限，最大序号单调，合法重复转移副作用为零。未改线上入口。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t04"></a>

### T04　接入语音、文本、撤权和副作用门禁

**主责**　网关 A　｜　**前置**　[T02](#t02) + [T03](#t03)　｜　**建议分支**　`codex/turn-turn-guard`

**模块与文件**　云 :gateway，唯一准入入口。[GatewayConnection.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayConnection.java)、[GatewayTurnCoordinator.java 245–344](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java#L245-L344)、[GatewayInputContext.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayInputContext.java)、[GatewayDialogueEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDialogueEndpoint.java)、[GatewayStreamEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayStreamEndpoint.java)、[NewsStreamEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/NewsStreamEndpoint.java)、[TravelDocumentInterceptor.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TravelDocumentInterceptor.java)。涉及连接和许可的修改由网关 A 独占。

**接口与约束**　用 T03 的精确句柄替换 `commitCandidate` 中“最近一段或 ownsSegment”判断。`onAudioStart/onAudioEnd/onTextRequest/onTurnCommit/asrSink/onCancelTurn/processSegment` 和关闭都走同一个状态机。

**测试位置**　[VoiceGatewayHandlerTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)、[GatewayBusinessDialogueTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayBusinessDialogueTest.java)、[GatewayDialogueEndpointTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayDialogueEndpointTest.java)、[TravelDocumentInterceptorTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/TravelDocumentInterceptorTest.java)、[MultiDeviceGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/MultiDeviceGatewayTest.java)。

**执行**　[TURN-01](acceptance.md#turn-01)、[TURN-02](acceptance.md#turn-02)、[TURN-03](acceptance.md#turn-03)、[TURN-04](acceptance.md#turn-04)、[TURN-05](acceptance.md#turn-05)、[TURN-06](acceptance.md#turn-06)、[TURN-07](acceptance.md#turn-07)、[TURN-08](acceptance.md#turn-08)、[TURN-10](acceptance.md#turn-10)　｜　命令组 `SV,LAB`

- [ ] 先写原样重发 A 及旧 ASR 回调两个测试，验证前者在旧版误撤 B，记录后者对照结果。
- [ ] 在验证有效后注册，文本 offer 与准入原子化。保留带主体的请求去重及现有 TTL。BUSY 回滚暂存的 key、order、permit 和上下文。
- [ ] 处理超大/空音频、队列拒绝、取消、对话关闭、异常和执行器拒绝。按精确对象清理，旧 cleanup 不删新对象。去掉遍历和 processing 分支的重复 cancel，使用被撤轮自己的 ctx。
- [ ] 普通回复、导航、对话、旅游和新闻输出共享一次许可判定。旧轮已提交的业务事实保留，禁止新发旧动作。T13 再覆盖真正写入时的竞争。
- [ ] **验收**　重放旧 A 后 B 的回复恰好一次，撤权、取消和旧业务执行均为零。有效新轮仍能取代旧轮，旧输出及候选去重回归通过。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 3　端云终态与本地回收

<a id="t05"></a>

### T05　冻结可协商终态及双向夹具

**主责**　协议　｜　**前置**　[T01](#t01)　｜　**建议分支**　`codex/turn-wire`

**模块与文件**　shared 协议与云 :gateway 编解码。[protocol.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol.md)、[gateway-messages.schema.json](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/contracts/gateway-messages.schema.json)、[GatewayCodec.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayCodec.java)、[GatewayCodecTest.java 78–104](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayCodecTest.java#L78-L104)。遵循 [validate-fixtures.mjs 63–69](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/validate-fixtures.mjs#L63-L69)，合法样本放 `shared/fixtures/gateway-*.json`，反例放 `shared/fixtures/invalid/`。

**接口与约束**　拟增能力 `turn_terminal_v1` 与下行 `turn_terminal`，见 2.2。更新协议第 2 节消息表、schema type 枚举和 oneOf 分支，与 GatewayCodec.supportedTypes、输出字段白名单、必填项及标识与原因校验同卡交付。

**测试位置**　[GatewayCodecTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayCodecTest.java)（本卡必须通过）、[GatewaySharedContractTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewaySharedContractTest.kt)（T07 扩展）、shared 夹具校验。

**执行**　[WIRE-01](acceptance.md#wire-01)、[WIRE-02](acceptance.md#wire-02)、[WIRE-04](acceptance.md#wire-04)　｜　命令组 `SC,SV`

- [ ] 先写缺字段、未知原因、非法标识的拒绝夹具及成功样本，复现 schema 与现有类型不一致的失败。
- [ ] 同步类型、编解码和夹具，先让 supportedMessageTypesMatchSchemaEnum、decodesEverySharedGatewayFixture 和新类型往返测试通过。此卡不启用协商或发送。
- [ ] 为 pending 写明正常终帧与控制帧互斥、精确关联及断连退出。发布冻结样本，暂不将新场景加入 REQUIRED_SCENARIOS。
- [ ] **验收**　schema 校验、服务端类型一致性、全部合法夹具解码和原录制通过。文本缺 requestId、跨代等依赖上下文的错误由后续接收端场景拦截。未启用发送。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t06"></a>

### T06　按物理连接代次隔离收发

**主责**　端通信　｜　**前置**　[T01](#t01)　｜　**建议分支**　`codex/turn-epoch`

**模块与文件**　端 :common、:voice-core。[GatewayClient.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewayClient.kt)、[GatewayListener.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewayListener.kt)、[GatewaySocketTransport.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewaySocketTransport.kt)、[GatewayConnectionOwner.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayConnectionOwner.kt)、[GatewaySession.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewaySession.kt)、[Messages.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/voice-core/src/main/kotlin/com/autovoice/voicecore/Messages.kt)。同包新增 `ConnectionEpoch.kt`。

**接口与约束**　每次 transport.open 前生成本地单调 epoch，令 `GatewayListener` 持有不可变代次。拟增 `GatewayMessage.connectionEpoch: Long`（仅本地元数据，不序列化），`sendIfCurrent(epoch, frame): Boolean`、`onEpochClosed(epoch, cause)`。

**测试位置**　[GatewayClientTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewayClientTest.kt)、[GatewaySocketTransportTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewaySocketTransportTest.kt)、[ConnectionLossObserverTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/ConnectionLossObserverTest.kt)、[GatewayConnectionHealthTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/test/kotlin/com/autovoice/voiceengine/android/GatewayConnectionHealthTest.kt)。

**执行**　[TURN-07](acceptance.md#turn-07)、[WAIT-04](acceptance.md#wait-04)、[WAIT-09](acceptance.md#wait-09)　｜　命令组 `CL,APP`

- [ ] 重放旧 socket 的 ready、reply、binary、failure、closed，覆盖事件已进入缓冲区后重连。
- [ ] 取代旧 socket 时先封存旧代，写入绑定的 socket 实例。握手、接收入口、共享流实际消费和断开状态变更均校验代次。
- [ ] 关闭通知直接交给这一代等待注册表，独立于 tryEmit 的成功与否。保留各 Lease 的独立寿命，单个 Lease 退出不可清空其他调用者。
- [ ] **验收**　两代复用逻辑 sessionId 及相同业务 ID 时旧帧零命中，新连接仍 READY。缓冲区满也能唤醒全部旧等待。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t07"></a>

### T07　收敛请求槽、上传与流的生命周期

**主责**　端通信　｜　**前置**　[T05](#t05) + [T06](#t06)　｜　**建议分支**　`codex/turn-waits`

**模块与文件**　端 :common、:common:api、:app 测试。[GatewayBridge.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBridge.kt)、[GatewayBusinessTextChannel.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessTextChannel.kt)、[GatewayBusinessSpeechChannel.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessSpeechChannel.kt)、[GatewayProtocolSender.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayProtocolSender.kt)、[GatewaySpeechCommunication.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewaySpeechCommunication.kt)、[SpeechUpload.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/api/src/main/kotlin/com/autovoice/common/api/SpeechUpload.kt)，与 GatewayBridge 同包新增 `TurnWaitRegistry.kt`。沿用 T06 的 GatewayClient 新增受开关控制的 hello 能力。

**接口与约束**　拟增 `open(key, deadline): WaitHandle`、`settle(handle, outcome): Boolean`、`retire(ownerHandle, cause)`、`closeEpoch(epoch)`。handle 含精确对象与本地代次。文本保存独立的 requestId。内部退出原因 `Retired` 单独处理，保持成功返回 Reply。

**测试位置**　[GatewayBusinessTextChannelTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/GatewayBusinessTextChannelTest.kt)、[GatewayBusinessSpeechChannelTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/GatewayBusinessSpeechChannelTest.kt)、[GatewayBridgeTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/GatewayBridgeTest.kt)、[GatewayRealtimeChatChannelTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/GatewayRealtimeChatChannelTest.kt)、[GatewaySharedContractTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewaySharedContractTest.kt)，新增 TurnWaitRegistryTest.kt。

**执行**　[WAIT-01](acceptance.md#wait-01)、[WAIT-02](acceptance.md#wait-02)、[WAIT-03](acceptance.md#wait-03)、[WAIT-04](acceptance.md#wait-04)、[WAIT-05](acceptance.md#wait-05)、[WAIT-06](acceptance.md#wait-06)、[WAIT-07](acceptance.md#wait-07)、[WAIT-08](acceptance.md#wait-08)、[WIRE-01](acceptance.md#wire-01)　｜　命令组 `CL,APP`

- [ ] 先测纯文字、非流语音、已 finish 的 LiveUpload、流头已到尾帧缺失四个场景。
- [ ] 为 ensureReady 前建立有截止点的临时等待，ready 后绑定 epoch，发包前登记完整 key。发送失败、远端终态、超时、断连及正常回复竞争同一个一次性出口。
- [ ] 解析 T05 控制帧，精确关闭 deferred、计时器、流与映射。返回流头后把资源所有权交给流句柄，保留尾帧与导航提案。
- [ ] 本地退役不经过现有 CancellationException 触发的 cancel_turn 分支，不触发重连、重放或用户错误。显式用户取消仍用原路径。
- [ ] **验收**　所有抢占时序只完成一次。正常 TTS、聊天、新闻、旅行和另一条业务流保持独立。未协商也能依靠本地截止归还请求。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t08"></a>

### T08　接通 DM 正式准入和引擎回收

**主责**　端引擎＋DM　｜　**前置**　[T02](#t02) + [T07](#t07)　｜　**建议分支**　`codex/turn-retire`

**模块与文件**　端 :dm、:engine、:engine:android。[VoiceBusinessService.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/VoiceBusinessService.kt)、[ConversationController.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/dialog/ConversationController.kt)、[TurnAdmissionGate.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/dialog/TurnAdmissionGate.kt)、[CandidateCoordinator.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/request/CandidateCoordinator.kt)、[RecognitionInput.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/request/RecognitionInput.kt)、[VoiceGatewayPorts.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/request/VoiceGatewayPorts.kt)、[CloudSpeechRoute.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/cloud/CloudSpeechRoute.kt)、[CloudSpeechEngines.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/cloud/CloudSpeechEngines.kt)、[DefaultVoiceEngine.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/main/kotlin/com/autovoice/voiceengine/android/DefaultVoiceEngine.kt)、[SpeechPipeline.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/main/kotlin/com/autovoice/voiceengine/android/SpeechPipeline.kt)、[GatewayRecognitionRuntime.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/main/kotlin/com/autovoice/voiceengine/android/GatewayRecognitionRuntime.kt)。 关联执行验证 [EffectDispatcher.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/main/kotlin/com/autovoice/voicebusiness/effect/EffectDispatcher.kt) 和 [ActionExecutionGateway.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/business/src/main/kotlin/com/autovoice/business/ActionExecutionGateway.kt)，只在缺失当前 owner 校验时补对应门禁。

**接口与约束**　沿用 `VoiceEngine.confirmTurn(recordId)`。拟在 CandidateCoordinator 增 `retireConfirmed(previousOwner, cause)`，通过端口 `retireWait(ownerHandle, cause)` 传到 T07。按一次云提交分配 owner，云任务退出和确认事件用同一个同步边界。

**测试位置**　[CandidateCoordinatorTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/test/kotlin/com/autovoice/voiceengine/request/CandidateCoordinatorTest.kt)、[CloudSpeechEnginesTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/test/kotlin/com/autovoice/voiceengine/cloud/CloudSpeechEnginesTest.kt)、[VoiceBusinessServiceTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/test/kotlin/com/autovoice/voicebusiness/VoiceBusinessServiceTest.kt)、[ConversationControllerTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/test/kotlin/com/autovoice/voicebusiness/dialog/ConversationControllerTest.kt)、[VoiceEngineAdmissionBindingTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/test/kotlin/com/autovoice/voiceengine/android/VoiceEngineAdmissionBindingTest.kt)、[SpeechIntegrationTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/android/src/test/kotlin/com/autovoice/voiceengine/android/SpeechIntegrationTest.kt)、[OnDeviceRaceArbiterTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/src/test/kotlin/com/autovoice/voiceengine/arbiter/OnDeviceRaceArbiterTest.kt)、[EffectDispatcherTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/dm/src/test/kotlin/com/autovoice/voicebusiness/effect/EffectDispatcherTest.kt)、[ActionExecutionGatewayTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/business/src/test/kotlin/com/autovoice/business/ActionExecutionGatewayTest.kt)。

**执行**　[TURN-04](acceptance.md#turn-04)、[TURN-08](acceptance.md#turn-08)、[WAIT-01](acceptance.md#wait-01)、[WAIT-02](acceptance.md#wait-02)、[WAIT-03](acceptance.md#wait-03)、[WAIT-06](acceptance.md#wait-06)、[WAIT-07](acceptance.md#wait-07)、[WAIT-08](acceptance.md#wait-08)、[WAIT-09](acceptance.md#wait-09)　｜　命令组 `CL,APP,LAB`

- [ ] 先测 reserveText 后确认先于 commitText、正式准入后尚未启动云任务、已录完但未准入三种次序。
- [ ] 只在 DM 的 onTurnAdmitted 确认后交换上一已确认 ID。重复确认无副作用，失效 owner 禁止迟启动。保留本轮 commitStreamingTurn。
- [ ] 清理旧文本预留、云 job、turnSinks、上传和 PCM，支持已提交路径。保护尚未准入的已录完语音。清理局部 Job，不取消共享协程。
- [ ] 在 CandidateCoordinator 的结果回调、finally 和执行前复核精确 owner，防止旧回调打开新仲裁或清掉重用记录。静默退役跳过 onTextFailure、播报与动作。实际超时只按当前轮现有失败语义收尾，过期回调不得重新建立任务，DM 计时不自动改长。
- [ ] **验收**　正式取代后 1 秒内精确清退，1,000 次交错后无残留，下一条文本成功。引擎直驱与完整 DM 分别留证，VAD、stop 和同轮本地胜出不误退。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t09"></a>

### T09　实现服务端唯一终态和排队预算

**主责**　网关 A　｜　**前置**　[T04](#t04) + [T05](#t05)　｜　**建议分支**　`codex/turn-terminal`

**模块与文件**　云 :gateway、:app 配置。[VoiceGatewayHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/VoiceGatewayHandler.java)、[GatewayHandshakeHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayHandshakeHandler.java)、[GatewayConnection.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayConnection.java)、[GatewayOptions.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayOptions.java)、[GatewayTurnCoordinator.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[GatewayTextEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTextEndpoint.java)、[SegmentPipeline.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java)、[GatewayDownlink.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java)、[AppConfig.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/main/java/com/autovoice/server/app/AppConfig.java)。拟新增 `TurnCompletion.java`、`TurnDeadline.java`。

**接口与约束**　拟增 `trySelect(TurnRef, Outcome): boolean`、`remainingNanos()`、`sendTerminal(ref, reason)`。新能力受配置和首次 hello 双重门控。每个“等待回复”只有一个待发送结果，提交给下行后的处置遵循 T13。

**测试位置**　[GatewayCodecTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayCodecTest.java)、[GatewayTextEndpointTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayTextEndpointTest.java)、[VoiceGatewayHandlerTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)、[AppConfigGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/AppConfigGatewayTest.java)、[SegmentPipelineTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java)，新增 TurnCompletionTest.java。

**执行**　[TURN-10](acceptance.md#turn-10)、[WAIT-03](acceptance.md#wait-03)、[WAIT-05](acceptance.md#wait-05)、[WIRE-01](acceptance.md#wire-01)、[WIRE-02](acceptance.md#wire-02)、[WIRE-03](acceptance.md#wire-03)　｜　命令组 `SV,SC`

- [ ] 先写重复 hello、未协商、最终结果与撤权竞态、队列超时用例。
- [ ] 复用 T05 编解码器，沿用 handler 对客户端伪造下行事件的忽略策略，确认无状态变化。首次 hello 冻结交集。把入队时刻带入 SegmentWork，候选等待到期也要能唤醒，不等前一个任务完成。
- [ ] 转接在线/离线、stopWaiting、显式 cancel、空 PCM、拒绝、超时、处理异常。区分已回复后的内容撤权与未完成的请求。保留原有超时兜底回复。
- [ ] 协商后仅在缺少其他终帧时发控制帧。送达失败进入连接失败路径。未协商按旧协议走，不制造伪回复或伪错误。
- [ ] **验收**　排队消耗计入上限。每个已接收请求有一条可验证退出路径，reply/error/控制帧无重复，未协商时新帧数为零。T13 前在隔离集成测试中打开能力，合入时保持默认关闭。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t10"></a>

### T10　打通能力协商和四格兼容

**主责**　协议＋联调 QA　｜　**前置**　[T08](#t08) + [T09](#t09)　｜　**建议分支**　`codex/turn-compat`

**模块与文件**　协议联调，shared 与云 :gateway 测试。[GatewayProtocolConformanceTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayProtocolConformanceTest.java)、[protocol-conformance.mjs](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol-conformance.mjs)、[validate-protocol-conformance.mjs](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/validate-protocol-conformance.mjs)、`shared/fixtures/protocol/`、T02 的 compat 套件。

**接口与约束**　保留原 8 组录制和原取消样例。新增 `terminal-text-superseded`、`terminal-voice-cancelled`、`terminal-unnegotiated`，同步 REQUIRED_SCENARIOS、场景判定、篡改自测及黄金帧。

**测试位置**　[GatewayProtocolConformanceTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayProtocolConformanceTest.java)、TurnLifecycleIT.compat、[GatewaySharedContractTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewaySharedContractTest.kt)。

**执行**　[TURN-02](acceptance.md#turn-02)、[WAIT-01](acceptance.md#wait-01)、[WIRE-02](acceptance.md#wire-02)、[WIRE-03](acceptance.md#wire-03)、[WIRE-04](acceptance.md#wire-04)、[WIRE-05](acceptance.md#wire-05)　｜　命令组 `SC,LAB`

- [ ] 从真实 handler 重新录制，审查事件顺序后更新 fixture，禁止手写成功输出替代。
- [ ] 为错误 requestId、重复终态、未协商新帧增加篡改自测。跑新旧端云四格与协商关闭/重连。
- [ ] 将行为断言固定在 CI 所能执行的层，记录旧旧和旧端新云的剩余限制。T13 合入后 T14 再跑。
- [ ] **验收**　建议至少 11 组录制及 7 组篡改自测。四格按验收册预期判定，旧端无法保证自动回收的事实必须单列。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 4　慢写隔离与连接释放

<a id="t11"></a>

### T11　有界串行写入器和独立看门狗

**主责**　网关 B　｜　**前置**　[T01](#t01)　｜　**建议分支**　`codex/turn-writer`

**模块与文件**　云 :gateway，独立组件。与 [GatewayDownlink.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java) 同包新增 `ConnectionWriter.java`、`OutboundFrame.java`、`WriteWatchdog.java`，先用伪传输和注入时钟，暂不修改现有装配。

**接口与约束**　拟定 `tryEnqueue(OutboundFrame) → ACCEPTED / COALESCED / STALE / FULL / CLOSED`、`invalidate(cause)`、`snapshot()`。绑定唯一 epoch、单消费者、已编码字节长度、帧类别和结果回执。

**测试位置**　新增 ConnectionWriterTest.java、WriteWatchdogTest.java，[DownlinkBudgetTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/DownlinkBudgetTest.java)。

**执行**　[IO-01](acceptance.md#io-01)、[IO-02](acceptance.md#io-02)、[IO-03](acceptance.md#io-03)、[IO-04](acceptance.md#io-04)　｜　命令组 `SV`

- [ ] 写并发生产、乱序、单帧过大、队列满、写阻塞与关闭重入测试。
- [ ] 用专用虚拟线程顺序写，同一代永远只有一次实际 send 在途。帧数与字节双限制，含写入中的帧。拷贝可变缓冲，预留失败不复制大块内容。
- [ ] 只合并同轮且过时的 pending 或可替代 partial。关键帧无法入队则失败并异步关闭，二进制不得丢中间块。
- [ ] 独立看门狗处理队首等待和阻塞写，关闭走另一执行路径。直到 send 返回才释放在途字节，卡死时显式暴露未退出 writer。
- [ ] **验收**　满载不阻塞调用线程，含在途上限 256 帧且不超 4 MiB。超限、异常和关闭后无负账或双释放。单次写卡住也可触发超时。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t12"></a>

### T12　绑定连接注册、关闭与 TTS 预算

**主责**　网关 B　｜　**前置**　[T09](#t09) + [T11](#t11)　｜　**建议分支**　`codex/turn-lifetime`

**模块与文件**　云 :gateway，连接所有权。[GatewayDownlink.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java)、[GatewayConnection.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayConnection.java)、[GatewayHandshakeHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayHandshakeHandler.java)、[VoiceGatewayHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/VoiceGatewayHandler.java)、[GatewayTtsEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTtsEndpoint.java)、[DownlinkBudget.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/DownlinkBudget.java)。更新直接构造 downlink 的测试。

**接口与约束**　拟增 `register(session, epoch) → WriterHandle`、`lookup(handle)`、`release(handle, cause)`。admit 成功后、任何 ready 或业务发送前登记。准入前拒绝只关闭原 socket，无隐式登记。

**测试位置**　[VoiceGatewayHandlerTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)、[GatewayDialogueEndpointTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayDialogueEndpointTest.java)、[DownlinkBudgetTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/DownlinkBudgetTest.java)、[GatewayArchitectureTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayArchitectureTest.java)，新增 GatewayDownlinkLifecycleTest.java。

**执行**　[IO-02](acceptance.md#io-02)、[IO-04](acceptance.md#io-04)、[IO-05](acceptance.md#io-05)、[IO-06](acceptance.md#io-06)、[IO-08](acceptance.md#io-08)　｜　命令组 `SV,LAB`

- [ ] 先锁住 TTS 回调，断连使表归零后再放行。
- [ ] 删除发送侧 computeIfAbsent。回调捕获不可变 handle。超时、鉴权失败、传输失败、正常关闭和 shutdown 共用幂等注销，按值移除。
- [ ] 先失效再摘表，清队列并唤醒等待，锁外关闭 socket 和上游。普通/流式 TTS 统一由 writer 对编码后字节记账，消除同步 finally 提早释放和重复计费。
- [ ] 保留预算不足的显式错误。有空间时发送原协议错误，否则明确断连。握手失败在限时内送错误再关，避免把错误排入已注销通道。
- [ ] **验收**　成功、失败及流式 TTS 在迟到后登记数保持 0，关闭重复调用与单个 cancel 抛错不影响其他连接清理。handler 现有架构测试不放宽。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t13"></a>

### T13　切换所有下行并验证发送时的许可

**主责**　网关 B　｜　**前置**　[T12](#t12)　｜　**建议分支**　`codex/turn-dispatch`

**模块与文件**　云 :gateway，写入授权及线程隔离。[GatewayTurnCoordinator.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[GatewayStreamEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayStreamEndpoint.java)、[NewsStreamEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/NewsStreamEndpoint.java)、[TravelDocumentInterceptor.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TravelDocumentInterceptor.java)、[GatewayDialogueEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDialogueEndpoint.java)、[GatewayRoutePreviewEndpoint.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayRoutePreviewEndpoint.java)、[RealtimeChatBridge.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/RealtimeChatBridge.java)、[GatewayDownlink.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java)、[GatewayHandshakeHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayHandshakeHandler.java)、[TurnOutputPermit.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnOutputPermit.java)。

**接口与约束**　拟增 `claimForWrite(frame, epoch) → SEND / DROP_STALE / REPLACE_WITH_TERMINAL / FAIL_CONNECTION`。同一终态令牌串行执行 `select → claim → writeAck`。按轮次、聊天、TTS 或连接控制帧分别绑定所有权。

**测试位置**　新增 GatewayWriteOrderTest.java，[ArbiterSchedulerTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/ArbiterSchedulerTest.java)、[GatewayDialogueEndpointTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayDialogueEndpointTest.java)、[VoiceGatewayHandlerTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)、[GatewayProtocolConformanceTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayProtocolConformanceTest.java)。

**执行**　[TURN-08](acceptance.md#turn-08)、[WAIT-08](acceptance.md#wait-08)、[WIRE-04](acceptance.md#wire-04)、[IO-01](acceptance.md#io-01)、[IO-03](acceptance.md#io-03)、[IO-05](acceptance.md#io-05)、[IO-07](acceptance.md#io-07)、[IO-08](acceptance.md#io-08)　｜　命令组 `SV,SC,LAB`

- [ ] 先构造回复已排队、写前被撤权，以及二进制进行中被取代两种竞争。
- [ ] 所有发送调用改为非阻塞投递。仲裁计时器只发轻量事件，大块编码、实际 send/close、future 完成和业务锁等待离开调度线程。writer 独立于 connExecutor。
- [ ] 写前复核代次和业务权。未开写的旧业务帧作废，已协商且仍欠终态时改发关联控制帧。已开始写的字节不承诺撤回，端侧再验 owner。
- [ ] 二进制流按流独占。旧块和新流禁止交织，边界丢失则关连接。对话回执与提交保持顺序，禁止等写回执时持有 dialogueGate。
- [ ] **验收**　慢写未解除时健康连接完成。零跨代、零错流，关闭或过载均可解释全部终态。生产 sendMessage 调用点收敛到传输写入层，协议录制保持一致。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t14"></a>

### T14　验证慢连接、断连和堆保留

**主责**　性能 QA　｜　**前置**　[T10](#t10) + [T13](#t13)　｜　**建议分支**　`codex/turn-isolation`

**模块与文件**　性能 QA，联调验收。T02 的 `TurnLifecycleIT.kt`、`run.ps1`，拟增 `tools/qa/turn-lifecycle/load-profile.json`。用 T11 的 writer 快照与 T07 的等待快照。

**接口与约束**　固定 `load` 档，输出每次运行的端到端耗时、定时偏差、排队/写入时长、写入中和队列字节、活动 writer、断连原因、JFR 及堆引用摘要。

**测试位置**　TurnLifecycleIT.load、TurnLifecycleIT.compat、[MultiDeviceGatewayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/MultiDeviceGatewayTest.java)。

**执行**　[WAIT-07](acceptance.md#wait-07)、[WIRE-05](acceptance.md#wire-05)、[IO-01](acceptance.md#io-01)、[IO-04](acceptance.md#io-04)、[IO-06](acceptance.md#io-06)、[IO-07](acceptance.md#io-07)　｜　命令组 `LAB,SC,PERF`

- [ ] 先复验两个 sendPending 都卡住的旧版本对照。
- [ ] 同机同分布跑健康与受压组，覆盖 32 连接和 2 个慢端。执行 10,000 次断连及 1,000 次端侧替换，阻塞写单独验看门狗。
- [ ] 交叉核对线程转储、堆支配树、注册表与指标，重新跑四格兼容和协议录制。
- [ ] **验收**　达到验收册的隔离和资源门槛。即使发送表为零，若仍保留旧会话、写线程、PCM 或预算，仍判失败。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 5　评估落败计算的资源策略

<a id="t15"></a>

### T15　分事件核算落败后的实际工作

**主责**　推理平台　｜　**前置**　[T02](#t02)　｜　**建议分支**　`codex/turn-meter`

**模块与文件**　云 :llm、:speech-classic、:speech-qwen-omni、:arbitration 的测量。[DeepSeekLlmProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java)、[ClassicOnlineSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-classic/src/main/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProvider.java)、[HybridBusinessChatSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProvider.java)、[TurnIndex.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/TurnIndex.java)、[LocationContextEnricher.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/LocationContextEnricher.java)、[RaceArbiter.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/RaceArbiter.java)、[SegmentPipeline.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java)。T15 仅读取仲裁与网关，利用 T02 夹具关联，避免和 T09、T13 争写。

**接口与约束**　拟在测试或既有观测端口记录 `submitted / started / lost / cancelRequested / upstreamStopped / workerReleased / usedByConsumer`。区分排队取消、HTTP 终止、工具退出、工作线程释放。

**测试位置**　PoolIT.java、[DeepSeekLlmBudgetTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/llm/src/test/java/com/autovoice/server/llm/DeepSeekLlmBudgetTest.java)、[ClassicOnlineSpeechProviderTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-classic/src/test/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProviderTest.java)、[HybridBusinessChatSpeechProviderTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-qwen-omni/src/test/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProviderTest.java)、[RaceArbiterTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/RaceArbiterTest.java)、[SegmentPipelineTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java)。

**执行**　[ML-01](acceptance.md#ml-01)、[ML-02](acceptance.md#ml-02)、[ML-03](acceptance.md#ml-03)　｜　命令组 `ML,LAB`

- [ ] 还原 4 个 nlu_won 后第 5 个请求排队的对照。
- [ ] 分别覆盖 NLU 胜、设备本地胜、超时、显式取消、正式替代、断连和仍有消费者的工作。区分 provider.cancel 与结果 future 取消路径。
- [ ] 按验收册计算受益前提，记录诊断与输出等价性。不得提前修改取消分支、线程数或队列容量。
- [ ] **验收**　每类事件可匹配实际工作释放点，守恒账能闭合。无取消行为变化。不能以 future.isCancelled 代替底层退出。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t16"></a>

### T16　按证据决定是否改变取消策略

**主责**　架构＋推理负责人　｜　**前置**　[T15](#t15)　｜　**建议分支**　`codex/turn-decision`

**模块与文件**　架构决策，策略与测试约束。读 [protocol.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol.md) `5、[OnlineSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/OnlineSpeechProvider.java)、[SegmentPipelineTest.java 245–285](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java#L245-L285)、[RaceArbiterTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/RaceArbiterTest.java)。拟新增 `docs/decisions/turn-computation-cancellation.md`。

**接口与约束**　逐事件记录当前语义、资源成本、依赖消费者、允许取消的对象、期望诊断、不可逆动作、回退开关、签认人与时间。

**测试位置**　审查 T15 证据与原有测试名称、事件矩阵。

**执行**　[ML-02](acceptance.md#ml-02)、[ML-03](acceptance.md#ml-03)　｜　命令组 `ML`

- [ ] 基于 T15 列出保留原行为、只撤排队项、允许中止已执行工作的成本。
- [ ] 对每个事件明确批准或维持，禁止把 superseded、stopWaiting、nlu_won 和 safety_timeout 视为同一事件。
- [ ] 如无批准，关闭 T17 并保留原测试。若获批，先确定协议和原有保护测试应改的具体断言，再进入 T17。
- [ ] **验收**　形成可审计记录，明确执行 T17 的精确范围或决定维持现状。无决策时 T17 保持阻塞，核心链路照常交付。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t17"></a>

### T17　只对获批场景实施定向取消

**主责**　推理平台　｜　**前置**　[T16](#t16) + [T22](#t22)，T16 逐事件明确批准　｜　**建议分支**　`codex/turn-cancel`

**模块与文件**　条件工作，云推理和协议。仅修改 T16 授权的 [OnlineSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/OnlineSpeechProvider.java)、[ClassicOnlineSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-classic/src/main/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProvider.java)、[HybridBusinessChatSpeechProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProvider.java)、[DeepSeekLlmProvider.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java)、[LocationContextEnricher.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/LocationContextEnricher.java)、[TurnIndex.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/TurnIndex.java)、[SegmentPipeline.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java)、[RaceArbiter.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/RaceArbiter.java) 与 [protocol.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/protocol.md)。

**接口与约束**　拟用 `cancel(handle, reason) → NOT_OWNED / REQUESTED / ALREADY_DONE`。句柄绑定主体、会话和确切任务。取消请求与实际释放各记一次。

**测试位置**　T15 全组，[DeepSeekCloseTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/llm/src/test/java/com/autovoice/server/llm/DeepSeekCloseTest.java)、[TurnIndexTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/test/java/com/autovoice/server/contracts/TurnIndexTest.java)、[RaceArbiterDrainTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/RaceArbiterDrainTest.java)。

**执行**　[ML-04](acceptance.md#ml-04)、[ML-05](acceptance.md#ml-05)　｜　命令组 `ML,LAB,FULL,SC,NAV`

- [ ] 先更新获批事件的规范和保护测试，补未获批事件的负例。
- [ ] 仅处理独占且无后续消费者的任务。原子撤销队列项，处理登记前取消和阶段切换竞争。进行中 HTTP 使用真实可取消句柄。工具动作越过提交点后不做自动补偿。
- [ ] 按同负载跑策略开关 A/B。若收益不足或结果不同则保持关闭。重新执行 T22，独立交付。
- [ ] **验收**　符合 T16 和 ML-04/05。未授权的落败候选继续计算，其他连接和共享消费者零误伤。未获批时不实施本卡。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 6　按职责逐项收窄变更影响

<a id="t18"></a>

### T18　将城市词典和匹配移入导航域

**主责**　云导航　｜　**前置**　[T22](#t22)，独立候选重跑 T22　｜　**建议分支**　`codex/turn-city`

**模块与文件**　云 :contracts → :navigation-domain，:navigation-model、:capability-navigation。[NavigationCity.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/NavigationCity.java)、[prefecture-cities.txt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/resources/navigation/prefecture-cities.txt)、[NavigationModelPolicy.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/navigation-model/src/main/java/com/autovoice/server/navigation/NavigationModelPolicy.java)、[NavigationRequestContext.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/navigation-model/src/main/java/com/autovoice/server/navigation/NavigationRequestContext.java)、[NavigationToolFacade.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/capability-navigation/src/main/java/com/autovoice/server/navigationcap/NavigationToolFacade.java)、[NavigationCapability.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/capability-navigation/src/main/java/com/autovoice/server/navigationcap/NavigationCapability.java)。目标为 `AutoVoiceServer/navigation-domain/src/main/` 下 `java/com/autovoice/server/navigation/` 与 `resources/navigation/`。

**接口与约束**　搬迁实现及词典，第一步保持 `NavigationCity.PREFIX` 的匹配语义和分组。若存在对外兼容性需求，先用消费端适配，禁止 contracts 反向依赖。

**测试位置**　[NavigationCityTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/test/java/com/autovoice/server/contracts/NavigationCityTest.java)、[NavigationModelRequestTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/app/NavigationModelRequestTest.java)、[NavigationToolFacadeTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/capability-navigation/src/test/java/com/autovoice/server/navigationcap/NavigationToolFacadeTest.java)、导航回放。

**执行**　[DOM-01](acceptance.md#dom-01)　｜　命令组 `DOM,NAV,FULL`

- [ ] 先冻结词典命中、重名、短前缀、无命中、组号和资源加载测试。
- [ ] 移动类、资源和对应测试，更新所有调用点。验证打包后的 classpath 只有一个词典。
- [ ] 模拟一次匹配策略调整，检查受影响源文件与模块。
- [ ] **验收**　后续仅调整匹配策略无需改 contracts，导航域仍为纯 JDK，冻结用例结果不变。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t19"></a>

### T19　把技能路由实现移到消费模块

**主责**　技能平台　｜　**前置**　[T22](#t22)，独立候选重跑 T22　｜　**建议分支**　`codex/turn-skill`

**模块与文件**　云 :contracts → :skill-mcp，:skill-manager。[SkillRouter.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/SkillRouter.java)、[SkillRequestAssembler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/SkillRequestAssembler.java)、[McpSkillRegistry.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java)、[SkillManifestCompiler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillManifestCompiler.java)、[SkillPlatformEvaluation.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillPlatformEvaluation.java)、[SkillPlatformMigrator.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillPlatformMigrator.java)、[SkillPlatformService.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillPlatformService.java)。拟在 SkillRequestAssembler 同包新增 `SkillRoutingPolicy.java`。

**接口与约束**　将 `route(String, SkillRouter.Context) → SkillRouter.Decision` 与匹配规则迁入消费模块。公开数据、范围值及必要的稳定校验保留在 contracts。

**测试位置**　[SkillRouterTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/test/java/com/autovoice/server/contracts/SkillRouterTest.java)、[McpSkillRegistryTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-mcp/src/test/java/com/autovoice/server/skillmcp/McpSkillRegistryTest.java)、[SkillPlatformV1Test.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/test/java/com/autovoice/server/skillmanager/SkillPlatformV1Test.java)、[SkillPlatformReleaseTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/skill-manager/src/test/java/com/autovoice/server/skillmanager/SkillPlatformReleaseTest.java)。

**执行**　[DOM-02](acceptance.md#dom-02)　｜　命令组 `DOM,FULL`

- [ ] 先固定系统、业务、澄清、聊天、无匹配和跨会话追问的输出。
- [ ] 核对直接、静态和反射使用点，切换调用方。skill-manager 已依赖 skill-mcp，禁止增加反向边。
- [ ] 将策略测试迁至消费模块，保留 contracts 的数据约束测试。
- [ ] **验收**　改变匹配优先级只动策略及其测试。管理平台评估、迁移和运行时对相同输入给出一致路由。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t20"></a>

### T20　提取途中编辑与预览授权纯规则

**主责**　端导航　｜　**前置**　[T22](#t22)，独立候选重跑 T22　｜　**建议分支**　`codex/turn-trip`

**模块与文件**　端 :app 导航 → 既有 :navigation-domain 纯 Kotlin。[InTripEditing.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/InTripEditing.kt)、[NavigationRuntime.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/NavigationRuntime.kt)，复用 [TripEditor.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/navigation-domain/src/main/kotlin/com/autovoice/navigation/TripEditor.kt)，拟在 `AutoVoice/navigation-domain/src/main/kotlin/com/autovoice/navigation/` 新增 `TripEditPolicy.kt`，对应 test 路径建 `TripEditPolicyTest.kt`。

**接口与约束**　拟增 `classify(text): EditIntent?`、`authorize(snapshot, current, selection): EditDecision`。只传业务值、草稿版本、预览 ID 与路线标识。平台对象留在 app。

**测试位置**　[InTripEditingTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/navigation/InTripEditingTest.kt)、[NavigationRuntimeTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/navigation/NavigationRuntimeTest.kt)、[TripEditorTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/navigation-domain/src/test/kotlin/com/autovoice/navigation/TripEditorTest.kt)、新增 TripEditPolicyTest.kt、[NavigationWireReplayTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/navigation/NavigationWireReplayTest.kt)。

**执行**　[DOM-03](acceptance.md#dom-03)　｜　命令组 `APP,NAV,FULL`

- [ ] 先固定前插、后插、删除后新增、同名点、过期草稿和重复点击。
- [ ] 仅迁移纯规则，app 保留 MapSearch、SDK、权限、绘制、协程与生命周期，执行前用当前版本再验授权。
- [ ] 两渠道比较原交互及动作次数，不向 JVM 模块引入 Android 或地图类型。
- [ ] **验收**　过期预览和重复确认零新增动作。合法路径一次，渠道结果一致，模块边界任务通过。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

<a id="t21"></a>

### T21　生成操作标识与优先级集合

**主责**　端云契约　｜　**前置**　[T22](#t22)，独立候选重跑 T22　｜　**建议分支**　`codex/turn-ops`

**模块与文件**　shared、端 :business:api / :voice-core、云 :contracts / :arbitration。[operations.json](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/contracts/operations.json)、[verify-operations-consistency.mjs](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/verify-operations-consistency.mjs)、[OperationId.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/business/api/src/main/kotlin/com/autovoice/business/OperationId.kt)、[Messages.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/voice-core/src/main/kotlin/com/autovoice/voicecore/Messages.kt)、[RaceArbiter.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/RaceArbiter.java)。核对 [LocalCommandRules.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/engine/local-command-rules/src/main/kotlin/com/autovoice/localcommandrules/LocalCommandRules.kt)、[VehicleAgentTools.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/VehicleAgentTools.java)、[SpeakTexts.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/SpeakTexts.java)、[SegmentPipeline.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java)。拟新增 `shared/generate-operations.mjs` 与 `shared/generate-operations.test.mjs`。

**接口与约束**　`node shared/generate-operations.mjs --check` 只比较，`--write` 更新指定标记区。输入为 catalog 的稳定标识、模块适用范围与 priorityClass。

**测试位置**　[OperationIdTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/business/api/src/test/kotlin/com/autovoice/business/OperationIdTest.kt)、[SpeakTextsTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/contracts/src/test/java/com/autovoice/server/contracts/SpeakTextsTest.java)、[RaceArbiterTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/RaceArbiterTest.java)、[SegmentPipelineTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java)、生成器测试。

**执行**　[DOM-04](acceptance.md#dom-04)　｜　命令组 `OPS,DOM,APP,FULL`

- [ ] 先固定 13 项及各模块原有子集，确认目录能表达成员关系。若缺映射则先显式补目录和校验。
- [ ] 先仅生成标识与优先级成员，保留枚举顺序和 from 映射。车控工具参数、话术、操作安全判断保持手写与独立校验。
- [ ] 在原一致性任务旁增加漂移检查和反向样例。与 T17 同改仲裁时按文件顺序合入，复跑 T22。
- [ ] **验收**　连续生成两次字节一致。篡改标识、端云优先级或删除业务子集均被 CI 拒绝，不得把 13 项全部强加给每个消费者。
- [ ] 在独立任务分支提交通过的测试与交付物，交接 SHA、证据、风险和回退办法。

## 阶段 7　同版验收、灰度与回退

<a id="t22"></a>

### T22　同一 SHA 集成验收与双端构建

**主责**　集成 QA　｜　**前置**　[T14](#t14)，T10 与 T13 集成后，T14 通过　｜　**建议分支**　`codex/turn-release`

**模块与文件**　集成交付，端云 QA。[ci.yml](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/.github/workflows/ci.yml)、[NavigationWireReplayTest.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/test/java/com/autovoice/server/evaluation/NavigationWireReplayTest.java)、[NavigationWireReplayTest.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/app/src/test/kotlin/com/autovoice/app/navigation/NavigationWireReplayTest.kt)、[verify-navigation-replay.mjs](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/shared/verify-navigation-replay.mjs)、[navigation-unification-acceptance.md](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/docs/qa/navigation-unification-acceptance.md)。报告使用随附验收模板。

**接口与约束**　固定同一候选 SHA、APK 哈希、服务端构建标识、schema 版本、后端、渠道、开关和设备。兼容矩阵额外固定老版本 SHA。

**测试位置**　验收册 FULL、SC、NAV、LAB 与发布检查。

**执行**　[WIRE-05](acceptance.md#wire-05)、[REL-01](acceptance.md#rel-01)、[REL-02](acceptance.md#rel-02)　｜　命令组 `FULL,SC,NAV,LAB`

- [ ] 先跑 T14，再跑端云全量门禁、真实 handler 录制和冻结回放。
- [ ] 对两后端与两渠道各执行端到端语音、文本、导航、车控与断连。使用隔离的动作接收器计数。
- [ ] 核验所有证据可追到同一候选提交。后续 T17–T21 每个交付批次重新跑本卡，无需捆在核心批次。
- [ ] **验收**　必测项全过，未执行与阻塞项单列并阻断对应放量。测试桩构建只证明编译与桩环境行为。
- [ ] 归档验收原始结果、未执行项、阻断项与结论。

<a id="t23"></a>

### T23　按条件灰度、演练回退并交付记录

**主责**　发布负责人　｜　**前置**　[T22](#t22)，取得实际发布授权　｜　**建议分支**　`codex/turn-rollout`

**模块与文件**　发布与回退，独立授权后执行。[deploy-dev.yml](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/.github/workflows/deploy-dev.yml)、[AppConfig.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/app/src/main/java/com/autovoice/server/app/AppConfig.java)、[GatewayClientFactory.kt](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewayClientFactory.kt)、[GatewayHandshakeHandler.java](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayHandshakeHandler.java)、T22 验收报告。此卡只列未来操作，当前不触发工作流。

**接口与约束**　提议端侧 offer、服务端 enable 两个能力开关，首次握手冻结。writer 由独立版本交付。R-3 使用独立默认关闭的开关。

**测试位置**　REL-01 至 REL-03，双端握手、重连与紧急回退演练。

**执行**　[REL-01](acceptance.md#rel-01)、[REL-02](acceptance.md#rel-02)、[REL-03](acceptance.md#rel-03)　｜　命令组 `ROLL`

- [ ] 先在隔离环境演练无新帧及恢复，核实回退后二进制身份。
- [ ] 按验收册从小流量到全量，每档比较新旧客户端的退出、延迟、旧动作和资源差额。
- [ ] 触发红线停止扩量，按故障域回退，保留客户端兜底。收集实际部署回执、SHA 和复测记录。
- [ ] **验收**　回退后无未知帧、无悬挂等待、无重复动作，运行版本与报告一致。有旧端存量时单列残余风险和退出条件。
- [ ] 归档验收原始结果、未执行项、阻断项与结论。

第二轮修复与核心范围冻结见 [封板实施计划](seal.md)。

T15–T21 的实际交付、T17 维持现状的决定及本轮 T22 复验见 [本地交接记录](../../../qa/turnpost.md)。

[后续 R01–R07 冻结范围与封板条件](closeout.md)

[S01–S06 后续修复范围与封板标准](final-gates.md)

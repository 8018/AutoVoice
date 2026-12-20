# 轮次生命周期修复实施计划

**目标**　以 codex/turn-lifecycle 的 a0ea0e00 为起点，在不改变同轮落败候选策略的前提下，保证合法输入可完成、无权输入无副作用、异步资源有唯一归属。

[原计划](README.md) · [命令、用例与负载](acceptance.md) · [交接规范](prompt.md) · [集成基准](../../../qa/turn-lifecycle-t22.md)

批次 turnfix。总控串行验收并合入本地集成分支。开发窗口各自从分派 SHA 建 codex/turnfix-任务小写字母，按依赖表启动，分支只交接。A/E、B/C、G/H/I 的同文件变更按方法分区，公共接口调整先通知总控。后续收到的共同基线必须包含全部前置。禁止推送、合入 dev、部署和修改真实环境。T15–T21 和 T23 继续保持原状态。

## 分派表

|任务|原评审编号|前置|交付|
|---|---|---|---|
|A 采集准入与流释放|01 07 12|计划提交|replaceCapture 先判定后交换。onAudioEnd/cancel/timeout 只取走自身输入。保留匿名快照及明确既有测试，分开验证授权行为。|
|B 物理连接与独立消费者|04 13|计划提交|聊天及独立消费者固定 epoch，GatewayBridge 仅改 chat、TTS 和内容区域。补回环与满缓冲实测。|
|C 文本关联及绝对截止|10 09|计划提交|GatewayBridge 只改业务等待和 replySlot。传输错误仍能按代清理。时钟从 owner 传到 wait，不能仅靠 delay。|
|D 写入预算与替换交接|11|计划提交|替换沿用最早入队时刻及原位置，提供可靠的写毕屏障，保留原限额和 Tomcat 剩余写预算。|
|E 上游精确取消与内存释放|05 06|计划提交|GatewayConnection 只改 processing 回调与 cancelProvider/Owner，GatewayTurnCoordinator 只改 providerOwners、claim 和处理时绑定。与 A 按方法分工。用实际 provider 配本地替身传输，禁止全局锁跨上游调用。|
|F 验收账本与故障注入|15|计划提交|独占 QA 工具，保留子集入口及旧版基线。补充真实观测和失败注入、固定 SHA 和必测矩阵，真实仲裁计时与端点探测可用测试侧装配。公布使用说明。|
|G 重复输入与唯一结果|02|A C D E|仅对同代相同在途元组幂等合并，保留其他重复尝试的协议错误，文档和正反录制同步。|
|H 最终识别与事件回执|03 08|A D E|仅改 asrSink 与 dialogue 路径。回执与提案分别判断资格，补导航接收器验证。|
|I 排空与历史状态验证|14 16|A D E|只改 drain 与对应计数/回执观察，保持健康入口兼容。16 只做可重复测量、混合模型与旧测试归属说明，无证据不改索引。|
|L 坏帧与在途请求的关联隔离|02|G|校验错误不能终止同段原等待。|
|J T14 双后端压力复验|全量|A B C D E F G H I L|对交付 SHA 按 T14 复跑双后端压力、慢写、堆/JFR、回收与计时证据。记录原始证据目录和失败项，发现问题立即反馈。|
|K T22 集成与兼容复验|全量|J|按 T22 对固定候选重跑本地全量、覆盖率、双后端与双渠道、导航、协议和四格兼容，逐项列出已知失败与未运行项。禁止部署及实车。|

## 每卡执行与验收

- [ ] 用 autovoice-dev 核对工作树、看板、前置 SHA，记录 working。下列文件为主责入口，可增对应模块专用测试及必需的内部适配，禁止无关改动。
- [ ] 先固定反例和无干扰对照，保存失败输出。并发测试用可控屏障或可注入时钟。生产保护不依赖测试钩子。验收观察真实帧与接收器，不能仅看 Map.size。
- [ ] 实施后记录 testing。JDK 21，在 AutoVoiceServer 跑 ./gradlew.bat :gateway:test，涉及 provider 时补相应模块 test。在 AutoVoice 跑 ./gradlew.bat --configure-on-demand :common:test :engine:test :dm:test -x :engine:jacocoTestReport -x :common:jacocoTestReport，按模块补 TTS 等。F 在工具目录运行 node --test scenarios.test.mjs 并实跑新增门禁。按[验收册](acceptance.md)补对应集成组。J/K 使用全量命令，真实设备和上游缺少执行条件时标明 NOT_RUN。
- [ ] 确认正常、撤权、旧版兼容及未协商对照。记录实际 SHA、命令、测试数量、日志位置、风险。git diff --check，通过后提交本卡并在干净工作树 ready。真实失败不得当作通过。
- [ ] 总控查变更、测试与看板登记 SHA，逐次 gate，按完整 SHA 本地集成。交叉回归失败退回原卡。仅在生产实现冻结后串行执行 J、K。代码变化需重跑受影响验证。

## A　采集准入与流释放

主责文件　[TurnAdmission](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnAdmission.java)、[GatewayTurnCoordinator](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[GatewayConnection](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayConnection.java)

测试与基准　[VoiceGatewayHandlerTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)、[TurnAdmissionTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/TurnAdmissionTest.java)

replaceCapture 先判定后交换。onAudioEnd/cancel/timeout 只取走自身输入。保留匿名快照及明确既有测试，分开验证授权行为。

### 01　拒绝旧开始帧却丢弃已确认录音｜成立

Probe 中 A 取消、B 收音并提前确认、重放 A、结束录音，依次得到 A CANCELLED、B DISCARDED、A DUPLICATE_TURN。`GatewayTurnCoordinator.java:205` 在注册前销毁采集。`TurnAdmission.java:147` 仍有录音时会拒绝新语音，简单调换两行还会破坏合法替换。原 TURN-02 的迟到 commit 修复仍有效。

**修复**　在同一次状态转换中预检身份、容量、是否准许替换，再交换采集所有者。失败保留 B 的上下文、缓冲、流和许可。锁外按被替换对象回收。旧协议二进制无分段标签，若拒绝后输入边界已无法判定，需明确停止接收或重建连接的规则，不能把后续未知 PCM 直接拼给 B。

**验收**　VoiceGatewayHandlerTest、TurnAdmissionTest，TURN-01/03/04/05。取消 A、处理中 A、已完成 A、容量满分别在 B 录制、已确认、已结束时重放，协商开关各测。可判定拒绝时 B 音频摘要与对照一致、撤权和误取消 0、执行及正常回复各 1。TTL 后无历史且无序号的同 ID 无法判旧，只能验证过期对象无权影响 B，不能承诺永久识别重放。

### 07　名额释放后采集仍存活｜成立，与 01 同批实施

Probe3 中文本完成后 recording=null，audioActive=true，流仍在，缓冲 32001 B，未 finish 或 cancel。开流中断连再返回，基线与候选均未释放该流。`TurnAdmission.java:163` 释放登记，`GatewayTurnCoordinator.java:546` 没有对等交接，`GatewayConnection.java:172` 只能看到已安装的流。后者用并发关闭模拟，实际容器时序需复测。

**修复**　采集对象持有 ref、PCM、流、trace 与上下文。按对象原子摘除，锁外释放一次，openStream 返回后条件安装。区分已移交处理、已撤权和旧匿名兼容路径。`GatewayTurnCoordinator.java:320` 的 reset 只重置长度，堆验收另查大缓冲是否仍被长期引用。

**验收**　VoiceGatewayHandlerTest、GatewayDownlinkLifecycleTest，TURN-10、IO-05。文本取代且无 audio_end、开流后关闭、创建失败、重复末帧、迟到返回均要求旧采集与未移交流归零、释放一次、新对象不受影响。同步执行 12 的历史对照。

### 12　释放和继续推理混用｜部分成立，禁止一刀切

Probe 与 old/Probe 的录音取消均为 finish=1、cancel=0。`ClassicOnlineSpeechProvider.java:95` 及 `HybridBusinessChatSpeechProvider.java:200` 的 finish 可能继续路由。`GatewayTurnCoordinator.java:543` 的排队超时和 593 的未获资格路径值得修正。探针只计流方法，未计真实模型提交。`VoiceGatewayHandlerTest.java:355` 明确要求匿名录音与文本交错后语音处理仍能看到冻结位置。`GatewayBusinessDialogueTest.java:304` 只验证 CLOSE 退槽与禁止迟到提案。

**修复**　分别规定停止等待、释放输入、禁止未启动的新工作、取消已启动任务。无处理资格的非兼容队列项走不启动推理的释放路径。匿名兼容场景保留原义或先评审协议与测试变更。匹配 CLOSE 单列授权检查。不得借此启动 T17 或改动同轮落败计算策略。

**验收**　Classic/Hybrid 真实实现加受控 ASR 与模型接收器，按取消原因记录流 finish/cancel、模型开始、工具提交、共享消费者和实际取消次数。未授权新增推理及工具调用 0，正常输入处理 1，匹配 CLOSE 不再输出，异任务和落败计算保持原约定。

## B　物理连接与独立消费者

主责文件　[GatewayRealtimeChatChannel](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayRealtimeChatChannel.kt)、[GatewaySession](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewaySession.kt)、[GatewayClient](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewayClient.kt)、[GatewayListener](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/gatewayclient/GatewayListener.kt)、[GatewayProtocolSender](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayProtocolSender.kt)、[GatewayTtsSynthesizer](../../../../AutoVoice/tts/src/main/kotlin/com/autovoice/tts/GatewayTtsSynthesizer.kt)、[GatewayBridge](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBridge.kt)

测试与基准　[GatewaySocketTransportTest](../../../../AutoVoice/common/src/test/kotlin/com/autovoice/gatewayclient/GatewaySocketTransportTest.kt)、[GatewayConnectionHealthTest](../../../../AutoVoice/engine/android/src/test/kotlin/com/autovoice/voiceengine/android/GatewayConnectionHealthTest.kt)

聊天及独立消费者固定 epoch，GatewayBridge 仅改 chat、TTS 和内容区域。补回环与满缓冲实测。

### 04　旧聊天 PCM 跨代｜成立

KProbe 的 epoch 1→2，旧业务等待已退出，lost 回调 0，新连接 chat_start 0、二进制发送 1。`GatewaySession.kt:53` 会抑制迟到通知，`GatewayRealtimeChatChannel.kt:102` 仍按 ready 发送，`GatewayProtocolSender.kt:185` 临时选当前连接。未实测混入新业务音频。

**修复**　聊天建立时固定 epoch、chatId 和实际发送对象。start、ready、PCM、finish 与清理全程校验同一所有者。关闭直接使其失效，异步诊断不负责资源归还。

**验收**　GatewaySocketTransportTest、GatewayConnectionHealthTest 加真实 Owner/Lease 组合，WAIT-04/08。延迟 lost、抢先重连、复用 session 和 ID、并行业务录音，旧 PCM 和 finish 进入新连接均为 0，新聊天仅在自身 ready 后发送，业务 PCM 摘要不变。

### 13　独立 TTS、内容及满缓冲｜源码缺口成立，阻塞后果待验证

`GatewayTtsSynthesizer.kt:47` 在 ready 前登记，`GatewayBridge.kt:232` 允许空 epoch，流式 listener 另有超时。`GatewayProtocolSender.kt:203` 在发送时选代，`GatewayListener.kt:45` 阻塞 emit。存在路径缺口，不能推断已串播、必然死锁或所有订阅失效。

**修复与验收**　T06/T07 的 WAIT-04/08 仍属核心。与 04 共用绑定流程，ready 后取精确句柄，再登记、订阅关闭并按原代发送。真实回环填满缓冲，分别注入远端关闭、本地主动关、快速重连、独立 TTS 与新闻旅行并发。记录最后读取、关闭检测、槽退出和线程退栈时间。旧代退出、错误交付 0、新代健康、各 Lease 独立且 PCM 顺序不变。若读取阻塞确实妨碍检测，再实施有界背压与独立失效机制。

## C　文本关联及绝对截止

主责文件　[TurnWaitRegistry](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/TurnWaitRegistry.kt)、[GatewayBridge](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBridge.kt)、[GatewayBusinessTextChannel](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessTextChannel.kt)、[GatewayBusinessSpeechChannel](../../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessSpeechChannel.kt)、[CandidateCoordinator](../../../../AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/request/CandidateCoordinator.kt)

测试与基准　[TurnWaitRegistryTest](../../../../AutoVoice/common/src/test/kotlin/com/autovoice/common/TurnWaitRegistryTest.kt)、[CandidateCoordinatorTest](../../../../AutoVoice/engine/src/test/kotlin/com/autovoice/voiceengine/request/CandidateCoordinatorTest.kt)

GatewayBridge 只改业务等待和 replySlot。传输错误仍能按代清理。时钟从 owner 传到 wait，不能仅靠 delay。

### 10　普通文本可被无关回复结算｜提至第一优先级

KProbe 两次生产文本调用均被提前结束，一次无 ID，一次只有 segment。`TurnWaitRegistry.kt:51` 只校验出现的字段，`GatewayBridge.kt:191` 允许回退。`GatewayBusinessDialogueTest.java:280` 证明独立对话 reply 合法缺少双 ID。该实验未直接证明真实对话消息已被误解析。控制终态另有校验。

**修复**　按登记的请求类型匹配。正式文本要求 epoch、segmentId、requestId 正确，若提供 utteranceId 也须一致。事件回复单独分流，传输故障按代关闭。历史 API 显式选择兼容。

**验收**　TurnWaitRegistryTest、GatewaySharedContractTest，WAIT-05、WIRE-01。单槽和双槽下，无 ID、缺一项、错项、旧代、独立事件均不得结算，随后合法 reply/error 各在独立用例中结算一次，历史 API 正常。

### 09　硬截止可被迟到成功越过｜成立

KProbe 创建约余 10ms 的 owner，真实等待 25ms 并暂停测试调度，succeed 返回 true。`TurnWaitRegistry.kt:124` 只在启动时算余量。`CandidateCoordinator.kt:277` 提交和候选实际启动之间还有窗口。前者验证了截止判定，后者未测实际滞留分布。

**修复**　注入单调时钟。文本 commit、批量 submit、流式 finish 建立绝对截止，提交后即安排独立回收。bind、发送、成功、流头交接、有效内容进度在状态转换内复验，now ≥ deadline 时超时胜出。定时任务负责唤醒。区分 60s 硬截止与 20s 内容无进展，流尾欠结果仍守原硬截止。

**验收**　TurnWaitRegistryTest、CandidateCoordinatorTest、DM 集成，WAIT-02/03/05/09。分别推进至 −1ms、0、+1ms，暂停定时回调、延迟启动、阻塞 ready、反复 pending、无尾及无效进度。过期成功和新发送 0、结算一次、调度恢复后槽及 job 清零。合法长文本 20s 后仍可完成。

## D　写入预算与替换交接

主责文件　[ConnectionWriter](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/ConnectionWriter.java)、[GatewayDownlink](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java)、[TurnCompletion](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnCompletion.java)、[OutboundFrame](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/OutboundFrame.java)

测试与基准　[ConnectionWriterTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/ConnectionWriterTest.java)、[SendBudgetTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SendBudgetTest.java)、[GatewayWriteOrderTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayWriteOrderTest.java)

替换沿用最早入队时刻及原位置，提供可靠的写毕屏障，保留原限额和 Tomcat 剩余写预算。

### 11　替换终态重新计时｜成立

BudgetProbe 在 t=0 入队原结果与 ACK，t=9s 转控制帧，t=11s 仍显示剩余 8s。`ConnectionWriter.java:86` 重设时间后插队，`ConnectionWriter.java:119` 只检查在途或队首。`TurnCompletion.java:190` 存在实际替换入口。伪钟证明预算错误，未实际测得 Tomcat 超时倍数或 ACK 丢失。

**修复**　替换继承原 admission 与 FIFO 位置，原子调整字节和帧计数。不可让替换中间态被看成排空。底层发送继续使用最早剩余预算。

**验收**　ConnectionWriterTest、SendBudgetTest、GatewayWriteOrderTest，IO-03/04。伪钟 9s 替换只剩 1s，10s 到期触发隔离，不依赖下一帧。真实 Tomcat 重放，超时后 1s 内摘表、5s 内写线程退栈，退栈前保留在途预算，之后归零。覆盖替换增大和同时关闭。

## E　上游精确取消与内存释放

主责文件　[GatewayConnection](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayConnection.java)、[GatewayTurnCoordinator](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[OnlineSpeechProvider](../../../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/OnlineSpeechProvider.java)、[HybridBusinessChatSpeechProvider](../../../../AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProvider.java)、[QwenOmniSpeechProvider](../../../../AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/QwenOmniSpeechProvider.java)、[ClassicOnlineSpeechProvider](../../../../AutoVoiceServer/speech-classic/src/main/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProvider.java)、[SegmentPipeline](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java)

测试与基准　[MultiDeviceGatewayTest](../../../../AutoVoiceServer/app/src/test/java/com/autovoice/server/app/MultiDeviceGatewayTest.java)、[SegmentPipelineTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java)

GatewayConnection 只改 processing 回调与 cancelProvider/Owner，GatewayTurnCoordinator 只改 providerOwners、claim 和处理时绑定。与 A 按方法分工。用实际 provider 配本地替身传输，禁止全局锁跨上游调用。

### 05　旧取消误伤新请求｜竞态成立，生产命中范围待证

Probe4 复现同 session 下 nextCancelledByOld=true。旧连接只发起采集，模拟 provider 仅用一个可变目标，不能据此声称真实后端必然取消新任务。`GatewayConnection.java:80` 的计数释放和实际取消分离。`HybridBusinessChatSpeechProvider.java:408` 会继续按 utterance 调聊天委托，`QwenOmniSpeechProvider.java:249` 按该键移除当前对象。真实风险有源码依据。

**修复**　登记上游操作时返回精确句柄，未登记者不按业务键盲取消。下游沿用原对象条件移除，关闭与迟到登记双向复验。禁止持全局锁调用 provider。仅收窄已有取消权。

**验收**　MultiDeviceGatewayTest、VoiceGatewayHandlerTest、Hybrid 与 Qwen 实际实现接本地受控传输，TURN-07/10。旧取消在查表前暂停、新登记后旧关闭两种顺序，另测旧任务已启动、仅采集、异主体同 ID、同轮不同段。新对象取消 0、回复 1，授权旧对象至多取消一次。

### 06　服务端 PCM 延长持有｜新增回归成立

Probe6 用只保留 future 的上游，取消、断连、上游完成三点 PCM 存活值，候选为真、真、假，基线全假。javap 确认 `GatewayConnection.java:143` 的仲裁事件 lambda 参数含 SegmentWork。持续时间受上游寿命影响，不足以证明永久泄漏。与 WAIT-07 的端侧旧协程分开记账。

**修复**　构造回调前提取轻量交付凭证，去掉对整个 work 的捕获。同时审查闭包隐式持有的连接、completion 和 PCM 缓冲，必要时终态注销回调或清空可断开的引用。保持落败候选自然完成。

**验收**　SegmentPipelineTest、网关隔离 JVM、T14。上游 future 持续挂起，取消、取代、超时、断连后等网关线程退出。用弱引用队列配合堆支配路径，旧工作 PCM 不再由网关保活，关闭连接无非必要持有。对照组主动持有时检测须报红。放行上游后诊断正常、无迟到输出。

## F　验收账本与故障注入

主责文件　`tools/qa/turn-lifecycle`

测试与基准　[scenarios.test.mjs](../../../../tools/qa/turn-lifecycle/scenarios.test.mjs)

独占 QA 工具，保留子集入口及旧版基线。补充真实观测和失败注入、固定 SHA 和必测矩阵，真实仲裁计时与端点探测可用测试侧装配。公布使用说明。

### 15　验收工具遗漏｜成立，门禁建设从第一批开始

`TurnLifecycleIT.kt:105` 用观察分段数推 order，按输入映射补关联，事件只登记部分终态，Hybrid 用 Classic 作为聊天委托，部分 DM 使用 FakeEngine。`run.ps1:157` 仅对四类记录自动对账，`Load.kt:221` 另调 1ms 探针。`GatewayWriteOrderTest.java:16` 等帧数归零，可能漏掉替换窗口。已有用例有直接核对 requestId 的断言，子集可运行本身合理。缺少完整性检查会影响签收，不能推断所有测试无效。

**修复与验收**　分开保存期望值与原始观测，记录真实 order、线上关联、错误和尾帧、写前提交、写毕、客户端结算、动作计数、资源取得与释放。以完成回执作屏障。按 SHA、后端、渠道、能力及适用用例固化清单。保留局部调试入口，完整验收缺项、重复项、错版本、意外跳过均失败。注入错 ID、丢 final、双终态、跨代 PCM、漏释放与漏用例，逐个验证返回非零。补真实 Owner/Lease 与实际 provider 装配，IO-08 对各关键端点逐类压满。CI 自动化可独立排期，签收前必须有可执行汇总。

## G　重复输入与唯一结果

主责文件　[GatewayTurnCoordinator](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[VoiceGatewayHandler](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/VoiceGatewayHandler.java)、[GatewayTextEndpoint](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTextEndpoint.java)、[TurnCompletion](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnCompletion.java)、[shared/protocol.md](../../../../shared/protocol.md)

测试与基准　[GatewayProtocolConformanceTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayProtocolConformanceTest.java)、[GatewayTextEndpointTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayTextEndpointTest.java)、[VoiceGatewayHandlerTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/VoiceGatewayHandlerTest.java)

仅对同代相同在途元组幂等合并，保留其他重复尝试的协议错误，文档和正反录制同步。

### 02　同一分段出现冲突结果｜语音成立，文本有协议冲突

Probe 挂起原语音后重发同段，基线只有 decision、reply，候选先出现 DUPLICATE_TURN。`GatewayTurnCoordinator.java:219` 直接送错，`GatewayBridge.kt:436` 可结束原等待。客户端实际结算可能仅一次，却先接受了错误。`GatewayTurnCoordinator.java:362` 的重复文本拒绝本身符合 `protocol.md:98`，同一元组的拒绝与原结果无法区分。坏信封误关联仅作扩展用例。

**修复**　入口先查同代已接纳元组。完全相同的在途重传合并到原请求，保留原结果，禁止重跑。文本须先明确协议例外并同步夹具，或引入经协商的尝试标识。不同 segment 的重复 requestId 仍向新尝试返回 DUPLICATE_REQUEST。无可信标识不得借用上一段。所有有效业务终态共用 `TurnCompletion.java:137` 的提交判定。

**验收**　VoiceGatewayHandlerTest、GatewayTextEndpointTest、GatewayProtocolConformanceTest、TurnWaitRegistryTest，TURN-06、WIRE-03。录制、处理、已排队、写前、写后重复，加入坏帧和不同 segment 对照。每个原等待有效终态、正确结算、执行业务各 1，拒绝不抢占，未协商控制帧 0。

## H　最终识别与事件回执

主责文件　[GatewayTurnCoordinator](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[GatewayDialogueEndpoint](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDialogueEndpoint.java)、[GatewayDownlink](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayDownlink.java)

测试与基准　[GatewayWriteOrderTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayWriteOrderTest.java)、[GatewayBusinessDialogueTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayBusinessDialogueTest.java)、[GatewayDialogueEndpointTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayDialogueEndpointTest.java)

仅改 asrSink 与 dialogue 路径。回执与提案分别判断资格，补导航接收器验证。

### 03　正常完成后丢最终 ASR｜成立

Probe2 用前帧阻塞 writer，final 与回复已入队，执行线程退出后放行，线上只有 pending、decision、reply。`GatewayTurnCoordinator.java:772` 在写前再次依赖活跃槽位。Classic 和 Hybrid 均能发 final。`ResponseDispatcher.kt:78` 明确限制回显文本的权限。可证明可信输入可能缺失，不能断言已误导航。

**修复**　回调产生时验证活跃身份，入队后绑定不可变 TurnRef 和交付许可。正常退槽不撤销已接纳 final，正式取代、取消、跨代和关闭仍拦截，禁止用模型回显补权限。

**验收**　GatewayWriteOrderTest、新增 GatewaySpeechCommunicationTest、导航输入接收器，TURN-08、IO-03。阻塞至处理退出，解除后先收到有效 final 再收到 reply，各一次。取消与取代组旧帧 0。选择、确认、结束各用独立样例，合法接收一次，旧动作执行 0，已提交动作总数保持 1。

### 08　已受理事件丢回执｜网关成立，业务影响有边界

Probe5 中 EXECUTION_RESULT 已进入端点，插入文本后回执从 1 降至 0，pending 两组均为 0。`GatewayTurnCoordinator.java:493` 与 `GatewayDialogueEndpoint.java:31` 将业务序号守卫同时用于回执和提案。仅对已协商该能力且上下文有效的通路成立。未证明正式客户端启用或动作重复。TURN-08 保护已提交事实，单靠它不能推出所有旧事件必须成功。

**修复**　以连接、会话、任务、eventId、revision 及适用的 commandId 验证回执。已受理事件返回一次真实结果，未受理的过期事件按协议显式拒绝。提案展示及新动作仍需最新许可。断连后禁止跨代补发。

**验收**　GatewayBusinessDialogueTest、GatewayDialogueEndpointTest。排队、端点提交、回执待写、外部动作已执行四点插入新轮。有效连接下应答 1、过时提案 0、已执行动作仍为 1，重复事件幂等。补 CLOSE、不同任务和断连对照。

## I　排空与历史状态验证

主责文件　[GatewayTurnCoordinator](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)、[VoiceGatewayHandler](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/VoiceGatewayHandler.java)、[ConnectionWriter](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/ConnectionWriter.java)、[TurnAdmission](../../../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnAdmission.java)

测试与基准　[TurnAdmissionTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/TurnAdmissionTest.java)、[GatewayDownlinkLifecycleTest](../../../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayDownlinkLifecycleTest.java)

只改 drain 与对应计数/回执观察，保持健康入口兼容。16 只做可重复测量、混合模型与旧测试归属说明，无证据不改索引。

### 14　网关提前报告排空｜局部成立，发布影响降级

Probe2 显示 drainComplete=true 时还有 5 帧、486 B、inFlight=true。`GatewayTurnCoordinator.java:116` 仅看处理计数与超时。`HealthController.java:53` 调用 ServiceReadiness，未找到生产调用直接依赖该网关判据。不能据此断言滚动发布已丢帧。

**修复与验收**　明确定义计算结束与可安全关闭的区别。将接纳中、排队、待写、在途、替换及回执纳入安全排空，强制超时单独标记。阻塞最后一帧时不得报安全完成，释放或明确失败后结束。上线前通过真实健康入口验证停接、排空、超时强退与回执记录。

### 16　维护与性能｜结构观察成立，性能瓶颈未证实

`TurnAdmission.java:125` 存在线性扫描，4096 条上限、两分钟 TTL。历史 ConnectionTurnCoordinator 测试不覆盖新入口。单次扫描、累计成本与真实尾延迟须分开。没有依据直接要求改索引或拆模块。

**修复与验收**　01/07 完成后检查旧类型引用，先迁移仍有价值的测试。单连接在 1、1024、4095、4096 条下测注册、确认、拒绝、清理 p95/p99、锁等待和堆峰值。第 4097 个不得挤出有效身份。增加文本和真实资源交错参考模型。只有测出预算超限再优化索引，保持原状态轨迹。

## J　T14 双后端压力复验

主责文件　`docs/qa/turn-repair-load.md`

测试与基准　[tools/qa/turn-lifecycle/run.ps1](../../../../tools/qa/turn-lifecycle/run.ps1)

对交付 SHA 按 T14 复跑双后端压力、慢写、堆/JFR、回收与计时证据。记录原始证据目录和失败项，发现问题立即反馈。



## K　T22 集成与兼容复验

主责文件　`docs/qa/turn-repair-integration.md`

测试与基准　[docs/qa/turn-lifecycle-t22.md](../../../../docs/qa/turn-lifecycle-t22.md)

按 T22 对固定候选重跑本地全量、覆盖率、双后端与双渠道、导航、协议和四格兼容，逐项列出已知失败与未运行项。禁止部署及实车。



## 复验与签收

- c6b9f134 到 47d58f9f 只改两份装配测试，后到 a0ea0e00 只增报告。异步等待 ready 保留首帧断言，未发现为通过测试删除核心检查的依据。历史压测和集成可追溯到同一生产实现，不能改记为最终 SHA 重新执行。
- T14 历史 120240 条样本，调度探针 p95/p99 最差增量 +1.7005/+0.2847ms。有效范围限该负载。复测按 IO-07 采集真实仲裁计划与执行时刻，32 健康对 30 健康加 2 慢连接，两后端各三对，增量 ≤20/50ms，健康请求无丢失、错序或超时增加。另保留 JFR、线程转储、最早写预算、队列峰值、未完成上游下的堆路径。
- T22 记录 Classic 507/507，Omni 1474 通过、3 跳过，Android 1630/1630。四格 52 项符合预期含 20 项旧问题。导航每渠道 82 例中 Omni 仅 1 例 legacy。Open 诊断包 productionVerified=false。REL-02 两后端 × 两渠道 ×（20 文本 + 20 语音）仍为 0/160，缺真实动作接收器计数。以上是历史记录，未在本次重跑。
- 全部 46 组用例仍按验收册管理。WAIT-07 原端侧样例与 06 服务端保留分列，TURN-08 回执和实际动作分列，WIRE-03 终态互斥与重复尝试语义分列。延期、条件未满足和未运行均不能计为通过。

## L　坏帧与在途请求的关联隔离

沿用 G 的接口和测试入口。补 G 的相邻反例。持有原请求时同段错误 session、错误格式、文本校验失败、冲突身份不能产生可结算原请求的关联错误。拒绝保留错误码，无法区分时用会话级错误，原等待与成功回复各一次。非冲突拒绝和重复 ID 不变。保留 PCM 边界。补服务端和客户端对照、协议说明。只改准入拒绝路径与专用测试。

## M　文本进度帧关联回归

前置 C、L。主责 TurnWaitRegistry、GatewayBridge、GatewaySpeechCommunication 与 TurnWaitRegistryTest。文本 pending 合法仅带 segmentId，不能套最终回复强制 requestId 的规则。单设非结算进度查询，精确 epoch 和 segment，存在的 ID 要匹配，检查过期和独立事件，不允许续期、误结算或弱化 reply/error/terminal。核查 reply_partial 与音频边界，禁止语音 ASR 误投文本。固定反例，单测并双后端运行 smoke 与新端新云 compat，直接验证 WAIT-01、TURN-02、WIRE-05，不改 LAB 断言。仅改相关端侧与测试。 修复后以新提交重新执行 J 的负载及 K 的集成验收。

## N　J 修复后重验

J 在 d6b16aa5 验出进度回归，旧轮次失败原样留证。N 在 M 合入后按 J 的范围、工具和门槛重跑全部压力组，替代旧 J 的候选签收。K 依赖 N。N 与 K 只提交验收文档，测试都以同一个冻结实现提交为准，记录被测与交付 SHA。

## K 外部证据补测

冻结 7bf6d4e1。三组可并行，独占各自目录，保留可重跑脚本与说明。只增加验证工具，不修改冻结生产代码、门禁或既有断言。每组按后端独立保存原始证据及摘要，交总控核对后补充 lab 清单。

- O TURN-07，`tools/qa/turn-lifecycle/turn07/`。用两设备同 utterance+segment、同设备换代复用 session 两组，在真实网关与双后端装配注入旧 ASR、旧 close、取消。断言其余主体与新代不被误撤、误取消，正常结果恰好一次，主体级文本去重有效。
- P TURN-08，`tools/qa/turn-lifecycle/turn08/`。用真实端云生产处理链与隔离的动作接收器做导航、车控或对话动作实验。在确认前、待写、已写未执行、已执行四点分别注入新轮，逐点断言旧输出无新增，旧动作计数 0/0/0/1，合法活跃轮恰好一次。不得仅靠自制许可判断或手填计数。两后端均实测。
- Q IO-01，`tools/qa/turn-lifecycle/io01/`。双后端运行 IO-01 真传输，两个 pending 阻塞后放行前取得包含虚拟线程的完整线程栈和健康连接结果。断言 gateway-arbiter 栈无发送关闭、争用业务锁或等待 writer，旧版700ms对照。保留每个栈原件与判定依据。

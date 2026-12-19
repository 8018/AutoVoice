# AutoVoice 语音架构执行计划

> 模块归属按当前代码核对。端口签名、录音路由和业务执行边界应分别验收。 参见 [当前架构入口](../../current-architecture.md)。

> 执行时使用 superpowers:executing-plans 或 superpowers:subagent-driven-development，按复选框跟踪实际结果。

**目标**：让语音输入、对话和业务执行通过独立模块协作，支持音区抢麦、端云识别修订及按域执行。

**架构**：端侧 Engine 对外提供能力接口，内部管理适配器、端云代理及仲裁。DM 管理会话、任务和反馈，业务域管理实际操作，通信与 TTS 独立。

**技术栈**：Kotlin、Android、端侧与服务端 Gradle 工程、Node/Python 验收工具。

**设计依据**：[Engine 与 DOA](../specs/2026-11-23-simulated-doa-design.md) · [DM 与上下文](../specs/2026-12-02-dm-context-boundaries-design.md) · [业务域与操作](../specs/2026-12-02-business-domain-operations-design.md)

## 批次规则

以下编号也是建议执行顺序。每项先核对当前分支已有实现，再把列出的正向、失败、边界、多轮场景绑定到实际模块。已有能力走回归验证，仅针对缺口观察有意义的失败后修改代码。新模块测试通过后还须证明正常产品入口已接通。每个影响导航的任务单独完成文末门禁，才能进入下一批。

重点审查五个交错场景：T2 的共享连接释放、T4 的同区旧录音回包、T5 的 ASR/NLU 同时到达、T6 的新旧对话共用连接、T8 的抢麦与业务入队竞争。

## 执行清单

- [x] **T1 修复 DM 两个已复现的状态问题**（无依赖）。入口为 voice-business 的 ConversationController.kt、DialogueStateMachine.kt。把 DM-A01/A02 诊断转为模块回归测试：过期续听计时器不能清除已准入输入；监听器抛错后仍能发布 LISTENING 并处理下一事件。分别观察失败、修复、回归，保留阶段超时，验证正常连续对话累计超过 60 秒仍可继续。

- [ ] **T2 接通统一 Engine 门面**（无依赖）。从 voice-engine-api 的 RecognitionControl.kt、TextInputPort.kt 以及 app/VoiceEngine.kt 接入现有宿主。覆盖初始化结果、幂等释放、录音启停、按区识别启停、可注销的唤醒/PGS/ASR/NLU 监听、文本注入和异步错误。将厂商装配及候选协调移入 Engine；用 app 的依赖和正常启动路径验证外部只需公开接口。模拟初始化失败、释放后晚回调；独立 TTS/业务的通信租约仍可工作。文本注入不启动采集或伪造 ASR。

- [ ] **T3 验证音区识别和共享采集**（依赖 T2）。在 RecognitionGate.kt、RecordingCoordinator.kt 绑定真实采集/上传路径。唤醒事件携带原始音区和唤醒词；startRecognition(n) 同周期重复调用幂等；startRecognition(0) 拒绝，stopRecognition(n) 仅停对应区，stopRecognition(0) 关闭全部识别并保留唤醒采集。验证停止后旧音频不能在重启后上传，以及已提交 NLU 请求经正常生命周期返回。执行设备 ASR 比较。

- [x] **T4 实现端云代理校验与识别仲裁**（依赖 T2、T3）。沿 voice-engine 的 CloudSpeechEngines.kt、CloudSpeechBridge.kt、CandidateCoordinator.kt 及现有对应测试接线。CloudAsrEngine 用原请求 (doa, recordId) 校验云端结果；CloudNluEngine 使用独立通信端口，同一份音频只上传一次。候选分别进入识别和语义仲裁。测试同会话换轮、抢麦后切回、错区、重复乱序、断网；仅 final 的 SDK 可直接上报，有 PGS 的 SDK 支持完整文本回改。本地 final 后仍可交付同轮有效云 ASR。PGS 多来源展示暂按设计提案验测，来源切换偏好仍可调整。

- [x] **T5 实现 DM 的本轮 ASR 更新截止点与上下文**（依赖 T1、T4）。在 ConversationController、VoiceBusinessService 的真实事件入口串行接收识别和语义事件。请求准入时冻结会话、录音轮次与任务版本；只将最终采用的内容写入记忆。测试本地 ASR → 云 ASR → NLU 时采用更新，及本地 ASR → NLU → 云 ASR 时丢弃更新；下一轮重新允许更新。PGS 仅更新临时文本。输出按 outputId 收尾，旧播放回调不能结束新播报。

- [x] **T6 隔离云端逻辑会话**（依赖 T2、T5）。改动 AutoVoiceServer 中实际请求路由/上下文存储及端侧 gateway-client、云代理的请求关联。在同一连接复用时，以认证主体/设备与 conversationId 隔离候选、任务和记忆，并以 requestId 关联回包。测试旧清理超时而新会话正常、缺少 ID、跨主体请求及旧协议兼容；不支持隔离时拒绝对应云路由。以实际 dev 端云交错请求验收。

- [x] **T7 建立业务域目录并迁移现有车控**（依赖 T2）。从 business-core 的 BusinessRouter、AppBusinessHandler.kt、MockVehicleState.kt 入手，为现有空调开关/调温、整体车窗开关建立稳定 operationId、参数校验、能力声明和设备端口；去掉业务对厂商槽位常量的依赖。普通操作参数完整即可执行，参数缺失可补问；本期不新增二轮确认流程。尚无确认能力时不得执行声明为危险的操作。测试未知 ID、非法参数、设备拒绝、模拟与真实能力分开报告。

- [x] **T8 统一 DM 任务槽及业务提交边界**（依赖 T1、T5、T7）。连接 TaskDialogueCoordinator.kt、BusinessDialogueController.kt 与业务执行入口。DM 完成校验并成功入队后固定 invocationId、目标、参数；业务按实例去重，区分接受、成功、失败和结果未知。强制交错验证：抢麦在入队前则零提交；在入队后、设备接收前抢麦，原操作仍执行一次，回执更新业务状态，旧反馈不在新区播报。再测语音与点击竞争、同 ID 异载荷、设备回执丢失。

- [x] **T9 将导航与 UI 接入通用业务协议**（依赖 T6、T8）。演进 BusinessDialogue.kt 的导航专用执行载荷，迁移 NavigationSession.kt、AppBusinessHandler.kt 与 MainViewModel.kt 的候选/执行逻辑。保留旧协议显式映射及既有产品行为；UI 展示状态并发送带任务版本的用户事件。以真实导航模块验证搜索、明确选择第二候选、旧列表点击失效、取消、迟到结果和已启动导航持续运行；禁止自动选择最近目的地执行。迁移前后覆盖存量导航用例。

- [ ] **T10 接通模拟 DOA 并完成跨模块验收**（依赖 T3–T9）。从页面和 MainViewModel 到 RecordingCoordinator、Engine、DM 和真实业务入口验证完整链路。四区单选默认 1，选择本身不唤醒；同区重复选择不打断，1→2→1 每次切换清空会话并要求重新唤醒。检查旧文本、云回包、候选和 TTS 不污染新会话，已入队车控和运行中的导航继续。加入 ENG-08：明确要求开窗时检查最终 ASR、胜出语义和结构化业务提交，采用关窗语义即判 bug。分别记录模拟、真机和真实麦克风证据。

## 每批执行与留证

1. 按 [导航测试先行计划](../../navigation-test-first-plan.md) 更新版本化 acceptance/architecture 目录，列出产品 ID、应有及禁止动作、证据层，保留 208 条原始表达及冻结基线。保存真实模块失败、修复后通过及未绑定项。
2. 在 AutoVoice 下按改动模块运行 Gradle 测试，例如 JVM 内核用 .\gradlew.bat :voice-engine:test。Android 宿主与 SDK 另跑对应变体和设备用例。适用批次按 [Android ASR 比较](../../navigation-open-asr-comparison.md) 全量执行，保存 APK 身份、原始与严格评分。
3. 每个导航相关批次执行下列门禁。dev 使用实际部署版本，统计脚本在 dev 运行；分别记录各通道结果、延迟和覆盖。失败则修复并重跑，缺少设备或凭证则标明具体阻塞。

~~~text
node --test tools/qa/tests/*.test.mjs
node tools/qa/navigation-cloud-text.mjs --release=<实际部署版本>
node tools/qa/navigation-route-benchmark.mjs --release=<实际部署版本>
python tools/qa/navigation-statistics-benchmark.py
node tools/qa/navigation-voice-benchmark.mjs --release=<实际部署版本>
~~~

2026-12-03：T1 已执行，见 [离线结果](../../qa/navigation-dm-review-runs/20261203-t1/offline.json) 与同目录 dev 各通道结果。dev 服务端版本为 5a94c3849b442ad03abbcccfc4dcc5c8b0f32a82；端侧 openDebug APK 已安装至开发模拟器，SHA-256 为 6bef730f74cccfe416033d5cfe1ea92695d2d56046053775f6ff9c31809e0185。T2 已开始。

截至 2026-12-03，本地与云端识别已接入同一 PGS/ASR 监听，DM 在本轮语义准入时冻结转写。副驾独立开启识别、通过 WebSocket 上传一份完整录音、停止后保留已提交 NLU 的用例已通过。参见 [DM 冻结回归](../../qa/navigation-dm-review-runs/20261203-dm-transcript-freeze/) 和 [副驾上传 dev 回归](../../qa/navigation-dm-review-runs/20261203-passenger-upload/)。

副驾上传版本的 [真机 Silero 评分](../../qa/navigation-asr-runs/2026-12-03T14-42-27.786Z-score.json) 为 SenseVoice 29/29、Zipformer 25/29。[原始解码评分](../../qa/navigation-asr-runs/2026-12-03T14-42-12.119Z-score.json) 分别为 27/29、25/29。两组严格门禁均未通过。模拟选区到真实唤醒的链路、服务端逻辑会话隔离、业务目录和统一任务生命周期仍待验收。

2026-12-03，dev 网关 `0319a535f34f04649e4f6fd4821541e52283d0ac` 已验证同连接切区、旧候选引用拒绝、迟到 CLOSE 和新任务采用。业务协议 v1 的 9 项及 v2 的 3 项全部通过，见 [跨会话协议结果](../../qa/navigation-dialogue-runs/2026-12-03T15-29-08.404Z-339a159.json)。

T8 的车控提交已接入 DM。抢麦与入队共用 DM 锁；入队后固定交互、操作实例及参数。执行端按实例关联设备回执，记录执行中、成功、设备拒绝和结果未知。车控端口保留最近 256 项记录，运行中和结果未知的记录不会因容量压力被淘汰。记录由应用内的车控端口使用，进程重启后的去重及真实车控设备尚未验收。见[实际模块回归](../../qa/navigation-dm-review-runs/20261203-business-submission/business-submission-offline.json)。DM 统一任务槽、导航 UI 迁移和真实麦克风切区仍待完成。

2026-12-04 更新。DM 已把导航候选与业务对话接入同一个任务槽，UI 的选择和取消携带所展示的任务身份。dev 网关 `8eb3a09bc55d7bc9c963f883ba54f77f25257ea9` 已验证新旧导航执行协议，测试手机通过精确选择第二候选和拒绝重复执行的业务控制器用例。见[任务身份回归](../../qa/navigation-dm-review-runs/20261203-candidate-ui-identity/)及[协议与设备证据](../../qa/navigation-dm-review-runs/20261203-business-operation-wire/)。

ENG-08 已复现两条冲突路径。本地适配器回调上报开窗、返回值却为关窗时，NLU 现在使用已发布的最终文本。在端云竞速中，已发布开窗 ASR 后收到云端关窗动作时，Engine 拦截冲突候选，匹配的本地开窗语义可胜出。[应用宿主回归](../../qa/navigation-dm-review-runs/20261204-eng08/eng08.xml)验证最终文本、公开语义事件和模拟车窗状态。流式回复结束时附带动作的路径尚待检查。当前 APK 的设备音频文件对照，原始解码为 SenseVoice 27/29、Zipformer 25/29，Silero 为 29/29、25/29。两组严格门禁仍未通过，见[原始解码](../../qa/navigation-asr-runs/2026-12-03T16-06-32.863Z-score.json)和[Silero](../../qa/navigation-asr-runs/2026-12-03T16-06-48.168Z-score.json)。真实麦克风抢麦和实车验收仍未完成。

2026-12-04，ENG-08 的流式收尾用例已在实际宿主复现并修复。云端流胜出时固定本轮最终识别；流结束回包携带相反动作时，拦截动作及其成功反馈。宿主测试先交付“关闭车窗”，播放完成后再交付“打开车窗”动作，模拟车窗保持关闭，DM 正常回到聆听。正常流式动作与提前播放完成的回归同时通过。见[宿主测试](../../qa/navigation-dm-review-runs/20261204-stream-end/voice-engine-host.xml)及[本批验收记录](../../qa/navigation-dm-review-runs/20261204-stream-end/)。

T2 宿主装配。MainViewModel 的首次启动、切换模式及播报打断判断已改为使用通道声明的宿主播放器能力。Open 使用通道驱动的播放事件，讯飞使用宿主播放器。两个构建变体均运行了 App 单元测试，见[本批验收](../../qa/navigation-dm-review-runs/20261204-playback-host/)。

T7 审核发现，空调缺少温度时业务已有提示语，现有业务测试的下一轮直接传入完整 set_temperature 命令。尚需把单独回答“24度”绑定到当前交互的补槽任务，通过 DM 正常输入验证，并覆盖其他音区抢麦后旧补槽失效。

2026-12-04，T7 已接通温度补问。业务结果 NEEDS_INPUT 携带所缺 temperature 槽位。DM 在导航、云端业务共用的任务槽保存原始操作，按交互及任务版本领取回答。应用宿主验证先追问再输入“26.5度”，在没有云端文本提供方时模拟车内温度确实从 24.0 变成 26.5。DM 用例验证独立语音回答“24度”及抢麦后旧任务失效。见[测试与 dev 验收](../../qa/navigation-dm-review-runs/20261204-temperature-answer/)。真实车辆与麦克风验证仍待完成。

2026-12-04，T5/T9 同轮最终识别修订。DM 把语义准入前的不同最终文本交给草稿准备逻辑，同轮一次性的准入效果仅触发一次。草稿在首次接受输入时冻结导航状态，修订文本可重新解释该状态；UI 随后展示的新候选不会成为旧输入的编辑目标。NLU 准入后到达的修订被丢弃。Open、讯飞及 DM 测试通过，测试手机上的排队编辑身份检查和网关选择用例通过。见[本批证据](../../qa/navigation-dm-review-runs/20261204-draft-transcript-revision/)。

2026-12-04，T5 端侧 DM 开始按交互保存已采用轮次。语音采集开始、显式文本准入时冻结该请求的记忆快照。PGS 与被拒绝的对话提案不会写入历史。采用普通语义时使用截止点前最后一次最终识别，并关联本轮实际回复；切区清除旧交互。当前容量上限为最近 16 轮，每侧文本最多 2048 个 UTF-16 单元。见[DM 与 dev 回归](../../qa/navigation-dm-review-runs/20261204-memory-snapshot/)。本批为端侧实现，云端模型尚未读取这份快照，导航提案的外部播报文本也尚待接入。

2026-12-04，导航提案及本地草稿的提示改走 DM 的当前轮播报入口，记忆中的回复与交给 TTS 的文本一致。先拒绝一项提案、再采用下一项时，下一轮的记忆仅含已采用轮及其实际提示。见[本批 DM、设备及 dev 记录](../../qa/navigation-dm-review-runs/20261204-proposal-memory/)。云模型使用冻结快照仍待接通。

2026-12-04，T5/T6 已接通请求级模型记忆。Android 在协商 `request_memory_v1` 后，将 DM 为该 requestId 冻结的版本与最近轮次随 audio_start 或 text_request 发送。网关同时检查 conversationId、requestId、版本及历史条目结构。语音和文本模型适配器按时间次序插入历史 user/assistant 消息，再加入当前输入。未协商的旧客户端继续按原协议通信。Android 限制历史正文在 48 KiB 以内，超出时保留最近的完整轮次。dev 部署为 `9ad4e1cb1c6f5dba2894e93af2c19d182d6bff2c`，测试手机通过真实 dev 文本回忆与业务候选选择回归；语音模型输入次序由实际适配器的录制 HTTP 请求验证。见[本批证据](../../qa/navigation-dm-review-runs/20261204-request-memory/)。

2026-12-04，T3/T10 真机验证。Open 调试版通过实际 MainViewModel、RecordingCoordinator 和录音器启动手动轮，重复选择 1 区保持录音，依次选 2、3、4、1 区后均回到 IDLE 且未录音。本用例在安全锁屏时直接调用页面绑定的方法；手指点击和真人唤醒尚待验收。真实扬声器／麦克风仅播报试验正常结束，零识别准入，没有保存环境语音。见[本批设备和 dev 证据](../../qa/navigation-dm-review-runs/20261204-device-acoustics/)。

设备 ASR 对照保留所有失败。Silero 下 SenseVoice 29/29、Zipformer 25/29。首轮 raw 的 Zipformer “第二个”合成重叠样例转写正确但用时 106628.68 ms，严格结果降至 24/29。充电保持唤醒的完整 raw 复跑该项 73.24 ms，Zipformer 25/29、SenseVoice 27/29，唤醒设置已恢复；两次结果不足以确定超时根因。[首次 raw](../../qa/navigation-asr-runs/2026-12-03T16-50-57.226Z-score.json)、[Silero](../../qa/navigation-asr-runs/2026-12-03T16-52-59.366Z-score.json)、[保持唤醒的 raw](../../qa/navigation-asr-runs/2026-12-03T16-55-19.172Z-score.json)。

2026-12-04，T4 的候选在实际交付前再次校验最终 ASR。先开窗、后修正为关窗的过期本地候选已通过 Engine 回归。Open/Iflytek 宿主单测、离线判定 64 项和 dev 全通道通过；文本 53 次、P95 2111 ms。新 APK 在 PHB110 上通过模拟音区切换。设备用例调用页面绑定入口，真人唤醒、双讲及实车执行仍待验收。见[本轮验收记录](../../qa/navigation-dm-review-runs/20261204-winner-recheck/)。

2026-12-04，T2 的 DM 事件绑定已迁入 voice-business。DM 通过公开 VoiceEngine 订阅关键词唤醒、PGS/ASR、胜出语义与文本失败，宿主关闭时统一注销。宿主仍负责创建 DM 并转交采集生命周期。两种 Android 变体单测、PHB110 模拟音区、64 项离线判定及 dev 全通道通过；文本 53 次、P95 1499 ms。见[DM 绑定验收](../../qa/navigation-dm-review-runs/20261204-dm-binding/)。

2026-12-04，宿主 createVoiceDialogueHost 统一提供 DM 构造与 TTS 播放回调，生产 VoiceEngineFactory 和 App 集成测试共用该装配。过渡适配器仍持有 DM 实例并直接调用采集生命周期。Open/Iflytek 单测、64 项离线判定、PHB110 启动及模拟音区回归和 dev 全通道已通过，文本 53 次、P95 2250 ms。见[宿主装配验收](../../qa/navigation-dm-review-runs/20261204-dialogue-host/)。

2026-12-04，T2 采集事件通过统一 Engine 接口同步交付。Engine 为录音开始分配 recordId，输入结束携带原请求的 recordId 和 doa。DM 在采集开始绑定录音身份，在输入结束通知自己的状态机；副驾真实宿主单测断言两个事件的身份和顺序。两个 Android 变体、PHB110 模拟音区、64 项离线判定与 dev 各通道已通过，文本 53 次、P95 1413 ms。真机 raw 的 Zipformer 25/29、SenseVoice 27/29。参见[采集事件验收](../../qa/navigation-dm-review-runs/20261204-capture-events/)。
本批 Silero 首次真机运行 600 秒超时，未取得检查点；进程已停止。保持 USB 充电亮屏后复测并恢复原设置，SenseVoice 29/29，Zipformer 25/29，四项转写不匹配。严格门禁未通过。见[首次超时](../../qa/navigation-asr-runs/2026-12-03T17-13-26.971Z-failure.json)和[复测评分](../../qa/navigation-asr-runs/2026-12-03T17-23-58.375Z-score.json)。

2026-12-04，T3/T10 在 RecordingCoordinator 复现并修复旧式前端的跨音区缓冲泄漏。先让主驾录音的 PCM、SpeechEnd 排队，再切副驾并开始手动录音，原实现触发断言 the next seat received the previous endpoint。每次录音独立订阅两个无 replay 的流，结束时注销；同一用例验证副驾未收到旧端点或旧音频。两个变体通过，PHB110 Open 包通过模拟四音区，dev 全套通过，文本 53 次、P95 2122 ms。严格 ASR 的 raw/Silero 分别为 Zipformer 25/29、25/29 和 SenseVoice 27/29、29/29。见[本批证据](../../qa/navigation-dm-review-runs/20261204-legacy-capture/)。

2026-12-04，T5/T7 复现同区补问串用：等待温度时执行开窗，随后单说 23 度，旧实现多提交一次调温。DM 现在在新业务动作成功后按输入绑定的任务身份结束旧的等待；已认领的答案仍按业务回执完成。模块回归、两个宿主变体、64 项离线判定、dev 全套和 PHB110 Open 模拟切区通过。文本 53 次、P95 1313 ms。见[补问替换验收](../../qa/navigation-dm-review-runs/20261204-temperature-replacement/)。

2026-12-04，T7 业务模块验收完成。VehicleOperation 定义五个操作 ID；VehicleInvocation 按端口声明校验操作、范围、单位与确认要求；MockVehicleState 实现五个操作。AppBusinessHandlerTest 在 Open、Iflytek 变体各通过 10 项，含未知 ID 不调用端口、设备拒绝、需要确认时禁止执行、去重、模拟和物理类型的回执区分。PHYSICAL 类型用注入的端口验证，实际装配为 SIMULATED。温度补问与替换见[DM 验收](../../qa/navigation-dm-review-runs/20261204-temperature-replacement/)。T2 的宿主边界和实车硬件验收仍单独跟踪。

2026-12-04，T6 会话隔离验收完成。端侧在同连接上发送主驾 CLOSE 后立即采用副驾任务，推进测试时钟 46 秒再投递旧回执，副驾后续输入仍绑定新任务。未协商隔离时，带 conversationId 的音频和文本在发送前被拒绝，旧协议请求可独立发送。Open/Iflytek 各 34 项端侧回归、45 项服务端测试均通过，覆盖设备归属、恢复、候选与请求隔离。dev 对话用例验证切区借用候选被拒绝、旧 CLOSE 迟到仍可采用副驾任务、缺少 ID、旧协议和请求记忆；全量文本 53 次，P95 2025 ms，其他通道通过。跨主体使用模块测试验证，dev 交错使用同设备同连接。见[本批验收](../../qa/navigation-dm-review-runs/20261204-scope-audit/)。

2026-12-04，T8 进程内提交边界验收完成。模块回归覆盖入队前抢麦拒绝、入队后冻结操作实例及参数、设备处理前切区后只执行一次、成功回执关联原轮次且新区无旧播报、语音与点击并发认领、同实例不同载荷和设备回执丢失。当前去重日志容量 256，终态记录可淘汰，结果未知和运行中记录保留。此批为 DM 与业务端口验证，实际车载设备与跨重启恢复单独跟踪。83 项模块测试、离线判定与 dev 全套通过，文本 53 次、P95 1257 ms。见[提交边界验收](../../qa/navigation-dm-review-runs/20261204-submission-audit/)。

2026-12-04，T9 模块与协议验收完成。核对 VoiceScreen → MainViewModel → AppDialogueManager/BusinessDialogueController 的选择和取消路径；旧列表的相同候选 ID 不能越过任务版本。135 项业务导航与任务回归及两个宿主各 15 项回归通过。PHB110 对 dev 明确协商 business_operation_v1，返回三个候选，选择前零提交，选中第二项后仅收到一次精确匹配的命令，重复选择被拒绝。设备用例调用业务控制器及记录型地图端口；触屏操作、真实地图 SDK 启动及驾驶验收分开记录。离线判定 64 项、dev 全套通过，文本 53 次、P95 1992 ms。见[导航业务验收](../../qa/navigation-dm-review-runs/20261204-navigation-ui-audit/)。

2026-12-04，T5 验收完成。临时录音曾覆盖已准入轮次的冻结记忆及温度补问；两个真实 DM 用例先复现丢失后通过。现在同时保留已准入请求和最新候选，候选未晋升时，原请求仍能提交采用的转写、回复并完成原任务。验证同轮替换播放后的旧完成回调、ASR/NLU 交错与跨音区清理。两种宿主变体、DM/Engine/TTS、64 项离线判定及 dev 全通道通过；文本 53 次、P95 1984 ms。PHB110 验证公共地标记忆传输和精确选择第二候选。见[上下文验收](../../qa/navigation-dm-review-runs/20261204-provisional-memory/)。

2026-12-04，T4 模块验收完成。云代理拒绝非字符串转写和非布尔 final/chat 标志；空白 final 结束该来源且不会占用最终文本，另一来源的有效 final 可以在前或后到达。格式错误转写、空云 final 覆盖开窗文本均先复现后修复。结合原请求音区与录音核验、单份 WebSocket 上传、PGS 修订与顺序、断网及 ENG08，Engine 43 项测试、两种宿主变体和 DM 通过。PHB110 Open 模拟音区、离线判定及 dev 全套通过，文本 53 次、P95 1092 ms。见[代理与仲裁证据](../../qa/navigation-dm-review-runs/20261204-asr-proxy/)。

2026-12-04，T2 的候选录音打开/取消已通过 Engine 协议发布，DM 自行处理准入及撤销。宿主用例验证重复 VAD 只开放一次、无 VAD 时先开放后最终提交、取消携带原音区且已提交输入不会收到取消。全量回归发现释放后本地回调向关闭队列提交抛异常；仲裁器现丢弃释放后的回调，保留运行中满队列的错误语义。最终两种宿主、Core/Engine/DM、离线判定、dev 全套及 PHB110 Open 模拟切区通过；文本 53 次、P95 1169 ms。严格 ASR 的 raw/Silero 下 Zipformer 均 25/29，SenseVoice 分别 27/29、29/29。见[本批验收](../../qa/navigation-dm-review-runs/20261204-candidate-events/)。

2026-12-04，T2 的公开句柄已由 voice-engine 的 DefaultVoiceEngine 实现。DM 通过同一公开句柄控制识别、订阅已接纳的文本和仲裁事件。文本生产端在通知 DM 后才放行云请求。Open、讯飞宿主及 Engine/DM 单测、65 项离线 QA、PHB110 模拟音区通过。最后一轮 dev 文本 53 项中 41 项失败，合成语音和多轮对话也未通过，路线和统计通过。dev 网关最近 15 分钟记录了 5 次 USER_DAILY_QUERY_OVER_LIMIT。恢复搜索配额后须重跑完整 dev 基准。

最终 APK 的严格 ASR 对比中，Zipformer 在 raw 和 Silero 下均错“下一页、上一页、都不是、结束导航”；SenseVoice 在 raw 下错静音和噪声，Silero 下 29/29。真人双讲仍待执行。见[本批构建、设备和 dev 证据](../../qa/navigation-dm-review-runs/20261204-engine-facade/)。

2026-12-04，按用户确认将地图基准延后，完成本批端侧拆分。MainViewModel 初始化取得公开 VoiceEngine 句柄；录音 PCM/VAD 转发由 Android 组合宿主绑定。DM 直接接收播放生命周期及业务 UI 操作。CloudAsrEngine 与 CloudNluEngine 已设为 voice-engine 的内部类型，由 CloudSpeechSession 通过通信端口订阅，释放时注销语音订阅。音频采集使用自己的 recordId，文本准入会撤销先前仍开放的录音。两个渠道单测、设备测试编译、67 项离线 QA 和 PHB110 模拟音区通过。

最终设备 APK 身份已核对。Open 生产渠道的固定公开音频 29/29 转写与回调通过，过期和撤销请求通过，识别调用 P95 为 72.4 ms。[生产路径设备结果](../../qa/navigation-dm-review-runs/20261204-decoder-capture/capture-host/production-asr.json)。独立解码对照仍保留失败：[raw](../../qa/navigation-asr-runs/2026-12-04T11-42-21.197Z-score.json) 为 25/29、27/29；[Silero](../../qa/navigation-asr-runs/2026-12-04T11-42-36.501Z-score.json) 为 25/29、29/29（依次为 Zipformer、SenseVoice）。Zipformer 的独立 beam 实验最好 28/29。19:39 的 dev 地点探针仍报 10044，完整地图基准待补跑。真人双讲单独验收。

2026-12-04，PHB110 真人在扬声器播报时说“第二个”。生产采集、端点、识别和打断链路报告 1 个候选、1 次解码、1 次准入，规范化转写与预期相符，播报终态 interrupted，无采集失败。[真人双讲记录](../../qa/navigation-dm-review-runs/20261204-human-doubletalk/instrumentation.txt)。该用例覆盖打断和识别；导航候选选择通过独立业务用例验收。

dev 地点搜索已切到 DeepSeek，完整基准结束后再次核对运行配置为 deepseek。文本全量 53 项，9 项普通通过、6 项边界通过、38 项失败，P95 6877 ms。路线和统计通过，合成语音及多轮对话未通过。20 分钟供应商诊断共 56 次调用，其中 20 次返回正数候选、2 次超时。[本轮搜索、通道评分与诊断](../../qa/navigation-dm-review-runs/20261204-deepseek-search/)。

# turnseal K 同版核心复验

被测提交 `b84afb974287423abcdda9712f237c01fbaee1cc`，分支 `codex/turnseal-k`，仅追加本报告。依据 [封板计划](../superpowers/plans/2026-12-20-turn-lifecycle/seal.md) 和 [首轮修复清单](../superpowers/plans/2026-12-20-turn-lifecycle/repairs.md)。本轮只在冻结实现执行永久回归中的正反例，未执行旧版或复用二审产物。

## 执行

工作树根目录，OpenJDK 21.0.2、Node 24.19.0，两个 Gradle 项目依次运行。未使用构建缓存。

```powershell
$env:JAVA_HOME="$HOME/.jdks/openjdk-21.0.2"
$env:ANDROID_HOME="$env:LOCALAPPDATA/Android/Sdk"
node --test --test-concurrency=1 tools/qa/turn-lifecycle/gate.test.mjs tools/qa/turn-lifecycle/scenarios.test.mjs
$flags='--offline --max-workers=2 --console=plain --no-build-cache --configure-on-demand -x jacocoTestReport'.Split(' ')
./AutoVoiceServer/gradlew.bat -p AutoVoiceServer @flags --continue :gateway:test :speech-classic:test :speech-qwen-omni:test :business-dialogue:test :app:test
./AutoVoice/gradlew.bat -p AutoVoice @flags --continue :common:test :engine:test :business:test
```

两次 Gradle 均成功，JUnit 共 1069 项，失败、错误、跳过均为 0。Node 另计 38/38，取消、跳过、待办均为 0。

|来源|模块及执行数|通过|
|---|---|---:|
|AutoVoiceServer|gateway 357、speech-classic 9、speech-qwen-omni 45、business-dialogue 84、app 276|771|
|AutoVoice JVM|common 113、engine 81、business 104|298|

服务端日志出现 McpTransport 异步关闭 ConnectException 警告，McpEndToEndGatewayTest 1/1 通过。未据此推断外部服务可用。

## 首轮 01–16 与新增保护

下列为整类执行数，含参数化展开。各行共享用例，不能按行求和。括号内为封板卡与二审编号。

|首轮|复验范围及正反例|测试与数量|
|---|---|---|
|01|排空、坏信封封存后保留原 PCM，合法替换与重传（A F01/F02）|CaptureBoundaryTest 44、CaptureLifecycleTest 9|
|02|在途重传合并、冲突拒绝不抢占原等待，重传不含 PCM|RetransmissionTest 3、AdmissionIsolationTest 6、TurnCompletionTest 1|
|03|流式与批量 final 相对顺序、空文本、隐藏、重复与撤权（B F03）|FinalOrderTest 8、SegmentPipelineTest 19|
|04|旧聊天开始与音频不能跨代|ChatEpochTest 1|
|05|精确取消、同键重连旧旅行不得误伤新操作（C F04）|ExactOperationTest 3、ProviderAuthorityTest 18 中 travelGW|
|06|未完成 future 强持有下 PCM 和关闭连接可回收，正常新闻仍交付（F F09）|PendingRetentionTest 10、NewsStreamEndpointTest 3|
|07|迟到开流释放、溢出、写失败、worker 取消、换代与回环清理（E F08）|CaptureLifecycleTest 9、TurnWaitRegistryTest 27、GatewayIsolationTest 3|
|08|回执和业务关闭分开验证，冲突、拒绝、重放不重复清理（D F06）|GatewaySpeechCommunicationTest 6、CloseCheckTest 7、GatewayBusinessDialogueTest 21、BusinessDialogueServiceTest 17、BusinessTaskStoreTest 19|
|09|计时器暂停后迟到成功拒绝，排队和音频接纳计入预算|TurnWaitRegistryTest 27、CandidateCoordinatorTest 28|
|10|严格文本结算，只有分段号的进度不续期、不结算|TurnWaitRegistryTest 27，含 strictTextCorrelation 和 segmentOnlyProgressReachesTextWithoutSettlingOrRenewingIt|
|11|替换终态保留写位置和最早预算|TerminalReplacementTest 4、ConnectionWriterTest 8、WriteWatchdogTest 4|
|12|finish 后撤权不追加阶段，正常 NLU 胜出不取消落败计算（C F05）|ProviderAuthorityTest 18，含 edge、ordinaryNluWinLeavesModelRunning，另有 CaptureLifecycleTest 9|
|13|额外慢观察者隔离，必需流阻塞退代后恢复，业务与 TTS 有序（E F10）|EpochLoopbackTest 2、GatewayIsolationTest 3|
|14|健康 HTTP 观察生成挂起、末帧回执和强制排空（H F07）|GatewayDrainTest 4、TravelDrainTest 9、GatewayHealthDrainTest 2|
|15|拒绝 57 行重复 FAIL、空包、零执行、跳过、失败、错版、跨后端复用和缺动作，合法共享报告仍待人工（G F11）|gate.test.mjs 与 scenarios.test.mjs 合计 38，含账本、负载和兼容负例|
|16|4096 容量、未过期身份去重、候选和混合模型|AdmissionHistoryTest 3，只判正确性，不推断生产性能|

## 证据与限制

本机 `%TEMP%/ts-k-b84afb97/`。HEAD.txt 记录版本，AutoVoiceServer.log、AutoVoice.log、对应 .exit 与 node.log 保留执行结果。表中八个模块名对应同名子目录，内含未经改写的 Gradle TEST-*.xml。suites.tsv 按模块、类、总数、失败、错误、跳过列出，cases.tsv 按模块、类、用例、结果列出。冻结提交下运行 `python "$env:TEMP/ts-k-b84afb97/check.py"` 可重核计数。summary.txt 为汇总。

- F09 的 news.javap 来自本轮 gateway 编译输出。attachNews 的 Consumer 捕获两个 WeakReference、会话上下文和输出许可，结合 PendingRetentionTest 中未完成 future、弱引用和迟到完成后发送数不变的断言复核。未另采堆转储。
- F11 对本轮 CaptureBoundaryTest 与 GatewayIsolationTest 的 XML 另用工具目录的 junit.py 读取，gateway-parser.json 与 common-parser.json 分别含 44 和 3 个执行名。此项只核实真实报告可解析。普通测试名没有完整 LAB 键，不能直接充当 LAB 签收清单。
- 覆盖仓内永久回归、受控上游和 WebSocket 回环。旅行旧式 void 接口只验证终态或撤权。未复跑二审独立夹具、未送达提案回滚、同连接双裸流、真实设备动作或生产上游。账本、注入与兼容矩阵归 I，负载及原 N 专项归 J。未执行完整 LAB、REL-02、覆盖率、APK、CI 或发布。

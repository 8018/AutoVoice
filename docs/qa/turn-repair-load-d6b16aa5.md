# 轮次修复 J · T14 双后端复验

**未通过 T14。** 两后端均为 IO-04、IO-06、IO-07 通过，WAIT-07 错误。两个 run.ps1 退出 2，gate.mjs load 退出 1（run failed），见 status.txt、gate.txt。兼容门禁也失败。本报告仅交接该版本失败证据，不能用于放行。M 后由 N 独立复验，禁止拼接不同候选目录。撤销本报告不影响运行代码。

候选端、云与工具均为 `d6b16aa5f7c592508caaa6598cfcd21107afbef6`（N），旧版为 `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`（O）。开跑时工作树干净，A–I、L 均在候选历史。原始目录 `%TEMP%\av-j-d6b16aa\` 留在本机，含进程身份、堆和合成流量，禁止随普通报告分发。下文路径相对此目录。

## 复跑方式

在候选 HEAD 上使用 Windows、PowerShell 7.7、OpenJDK 21.0.2、Node 24.19、Python 3.13、离线 Gradle 缓存和 Android SDK。每次改用新的空目录。两套 load 串行，同机另有回归任务。使用 127.0.0.1 Spring/Tomcat，Classic 和 HybridBusinessChatSpeechProvider，本地替身 ASR、LLM、TTS。真实外部服务、设备、实车均 NOT_RUN。

```powershell
$n = git rev-parse HEAD
$o = git rev-parse ea83ea0cfebedd1e3af518d1e9904a66980bd1cd
$q = 'tools/qa/turn-lifecycle'
$r = Join-Path $env:TEMP 'av-j-d6b16aa'
foreach ($b in 'classic','omni') {
    pwsh -NoProfile -File "$q/run.ps1" -Backend $b -Suite load -ServerRef $n -ClientRef $n -Out "$r/$b"
}
node "$q/gate.mjs" load $n "$r/classic" "$r/omni"
```

两目录各保留 run.json、load-profile.json、junit.xml、snapshots.json、exit.txt 及逐项原始文件，外层同名 txt 为构建和汇总日志。另用上述 run.ps1 对每个后端运行 smoke（OO、NN）与 compat（NN、NO、ON、OO），目录按 `套件-后端-云前8位[-端前8位]` 命名。compat 用 `node gate.mjs compat` 加候选 SHA 和八目录复核。

## 反例与兼容失败

按云、端顺序标识版本。原始证据见 control.txt、compat.txt、各目录 junit.xml、*.frames.json 和目录外同名 txt。

|每后端|结果|关键观测|
|---|---|---|
|smoke OO|5 对照通过、7 项预期红，退出 1|两条 sendPending 栈均卡住，健康请求放行前未完成，Classic/Omni 各 702/703 ms。WAIT-07 留 96000 B，IO-06 迟到回调后注册表回到 1|
|smoke NN|9 通过、3 错误，退出 2|IO-01 两条发送受阻期间健康请求已完成，分别 1/3 ms。WAIT-07 短例残留 0 B。WAIT-01-repair、TURN-02-control 和 repair 均 5000 ms 超时|
|compat NN、ON|各 7 错误，退出 2|WAIT-01 direct、dm，TURN-02 control、repair，WIRE-05 enabled、serverOff、clientOff 均 5000 ms 超时|
|compat NO、OO|各 6 项命中预期，退出 0|覆盖旧端，未运行 DM。旧版已知缺陷仍存在|

compat 合计 52 项中 28 错误，24 命中预期（含 18 个 KNOWN），门禁退出 1。四格结果随端版本变化，两后端一致。以 Classic NN 的 TURN-02-control.frames.json 为例，首轮语音完成后文本入站带 segmentHash、requestHash、turnHash，出站 pending 只有 segmentHash，随后停住。GatewayCodec:117 的 pending 字段仅 segmentId、text。GatewaySpeechCommunication:48 经 GatewayBridge:191 调 TurnWaitRegistry.find，后者第 61 行要求文本 requestId，合法进度被过滤，Peer.hold 等不到回调。已反馈总控。修复后需在新冻结 SHA 重跑，保留 reply、error、turn_terminal 的严格关联。

## IO-04 真慢写

每后端两条 4096 B 接收缓冲的慢读连接，各首帧占用 4000040 B。三份 IO-04-load.*.threads 各有两条 Tomcat WsRemoteEndpointImplServer.doWrite 栈。JFR 中 gateway-writer 的 vectoredOperation 等待见 .events。下表按设备 30、31 顺序，时间从实际入队算起。

|后端|TIMEOUT 摘表 ms|确认退栈 ms|JFR 等待 s|
|---|---|---|---|
|Classic|10015 / 10028|10019 / 10075|9.9999 / 9.9997|
|Omni|10029 / 10030|10076 / 10094|10.0003 / 10.0128|

均于 10 秒后 1 秒内摘表，15 秒内退栈。Classic 31 和 Omni 两条摘表时仍各占 1 帧、4000040 B，退栈后帧与字节才归零。重连屏障通过。125 秒后两端各 6 个跟踪对象存活 0，live.dom 仅命中 5 个由 SessionRegistry 支配的逻辑 SessionContext。最早预算另见 gateway/ 下 TerminalReplacementTest.oldestBudgetIncludesHandoffAndBlockedSend 和 SendBudgetTest，覆盖交接、阻塞、排队扣减和恢复原写限额。

## IO-06 断连与 WAIT-07 缺口

每后端 TTS 成功 3334、失败 3333、流式 3333 次，先断开再放行上游，注册表 1→0→0。每次检查 writer 退栈、预算和配额。第 5000 次放行前 15000 个跟踪对象中存活 3，放行后 0。收尾和 125 秒后均为 0/30000，注册、物理连接和配额均为 0。IO-06-load.live.dom 中各 1000 个逻辑 SessionContext 由 SessionRegistry 支配，无旧物理会话、writer、WriterHandle 或 PCM 尺寸数组。

双方 WAIT-07-load.err 均报 TimeoutCancellationException 5000 ms，仅有 idle 基线及中断前 JFR，无 quiet/live 堆和 TTL 结果。TurnLifecycleIT.kt:514 等待文本 pending 和上游，与 smoke 故障相符。load 关闭逐帧录制，异常栈缺业务行号，无法单独确认停点。各 1000 次语音、文本交错替换，2000 个作业回收与下一轮成功均未证实。短例与下述独立堆测试不能补齐此项。

## IO-07 仲裁和端到端

固定 512–1024 MiB 堆，A 为 32 健康，B 为 30 健康加 2 慢读，恒定观测 30 条。每后端 AB、BA、AB，逐组预热至少 60 秒，334 × 30 条。扣住 NLU，实际 RaceArbiter 的 1 ms grace 到期释放。对每条用 firedNs − dueNs 校验偏差，提交至有效回复计端到端。原始 IO-07-load.*.csv 按组汇总取最近秩，下表单位 ms，均按 p50/p95/p99 排列。

|组|仲裁偏差|端到端|
|---|---|---|
|classic 0A|1.1088/11.6451/14.7548|4.3123/15.0953/18.2200|
|classic 0B|1.2480/11.5799/13.7667|4.2231/14.8870/17.8516|
|classic 1A|1.2595/12.5345/13.5753|3.6398/15.1806/16.5415|
|classic 1B|1.1201/12.1590/15.1268|3.6185/14.9394/18.2640|
|classic 2A|1.1350/11.9257/13.8493|3.5613/14.5936/16.7126|
|classic 2B|1.1141/12.2655/15.1138|3.5277/14.8433/17.6216|
|omni 0A|1.1280/12.7202/14.9782|3.5614/15.4917/17.9332|
|omni 0B|1.2467/12.4907/14.9629|3.5999/15.1667/17.7740|
|omni 1A|1.1584/12.4177/15.5359|3.5177/15.3025/18.2775|
|omni 1B|1.0308/12.4805/14.9814|3.5578/15.2152/17.9271|
|omni 2A|1.2186/12.6682/14.4906|3.7010/15.1823/17.0226|
|omni 2B|1.1543/12.4417/14.1843|3.6136/15.1536/16.8738|

- Classic 各对 B−A 的仲裁 p95/p99 为 −0.0652/−0.9881、−0.3755/+1.5515、+0.3398/+1.2645 ms，Omni 为 −0.2295/−0.0153、+0.0628/−0.5545、−0.2265/−0.3063 ms。全部满足 20/50 ms。端到端最大增量 0.2497/1.7225 ms。
- 两套日志均通过 gate.mjs 导出的 verifyPerf 独立检查，见 verifyPerf.txt。外部 analyze.py 另查每设备 120–453 顺序。120240 条无缺样、重复键或逆序，客户端每连接含预热 454 个不同回复段，无错误或超时。逐组 CPU、GC 见 IO-07-load.log，进程 CPU 合计时间每组 7.125–14.579 s、GC 29–50 ms。Windows PDH 计数器告警，未推算整机利用率。
- 每组 writes.csv 有 20040 条。Classic 排队/写入峰值 34.0226/11.7678 ms，Omni 24.3319/13.5129 ms，两者写入中与排队字节各峰值 178 B。慢写单独看快照。每后端 JFR 各 6 次约 10 秒的慢写等待，无逾期对。关闭时均有 6/576 个跟踪对象、两缓存各 26430 项，注册、连接、配额已归零。125 秒后对象和缓存全部归零。
- classic.summary、omni.summary 汇总 .dom、.events 和 CSV。8 份 JFR 的 jdk.DataLoss 均为 0，包括两份中断录制。sha256.txt 列出两目录文件摘要。

## 未完成上游与回收对照

在独立 JVM 中用 JDI 观察原版 PendingRetentionTest 的 cancel、replace、timeout、disconnect。四项均通过。详见 cp.gradle、Inspect.java、pending.txt、pending-模式-行号.hprof 和同名 .dom。222 行保留强引用时四份堆各有一条 PCMsize ← HeldTurn。238 行上游 future 仍挂起、网关已关闭时，四份堆均无该尺寸数组、GatewayConnection、ConnectionWriter 或 WriterHandle。测试还以弱引用队列检查连接及 PCM，放行迟到结果后发送数不变。

外部 Heap.java 取自 av-t14-a121 的诊断，副本同时计入 32000 和 32001 字节（测试前置一个采样字节）。按显式 GC 根和强引用计算直接支配者，排除 Reference.referent，未建模 JVM 隐式边。未跑 24 小时逻辑会话过期。

## 回归

- AutoVoiceServer 下执行 `./gradlew.bat --offline --max-workers=2 --no-watch-fs -I "$r/cp.gradle" :gateway:test --rerun :arbitration:test :app:test --tests '*MultiDeviceGatewayTest' --tests '*EndToEndGatewayTest*' --tests '*AppConfigGatewayTest' verifyServerModuleBoundaries`。初始化脚本仅将测试 classpath 写入 JEVID 指向的证据目录。gateway 294、arbitration 39、app 10 全过，边界检查通过。reconnectRejectsCompletedTurnWithoutReplayingOrRunningPipelineTwice 和 audioEndWhileProcessingQueuesOneCandidate 本次均通过，未改变断言。见 server.txt、gateway/ 及各模块 build/test-results/test。
- AutoVoice 下执行 `./gradlew.bat --offline --max-workers=2 --configure-on-demand :common:test :engine:test :dm:test -x :engine:jacocoTestReport -x :common:jacocoTestReport --rerun-tasks`，103、81、79 全过。见 client.txt 和各模块 build/test-results/test。
- 按验收册 SC 重跑 GatewayProtocolConformanceTest，Gradle 限两个 worker。运行 shared/validate-protocol-conformance.mjs 与 shared/validate-fixtures.mjs，13 项录制一致，9 项篡改均拒绝，夹具通过。见 record.txt、sc.txt、fixtures.txt 和 AutoVoiceServer/gateway/build/protocol-recordings。

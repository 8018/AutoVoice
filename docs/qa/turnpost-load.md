# turnpost load 双后端集成复验

2026-12-20，T18–T21 冻结实现 `2f98cac439b31d989a596db212d79da18c681daf`，端、云、工具一致。codex/turnpost-load 仅交付本文。按 [T22](../../tools/qa/turn-lifecycle/README.md) 与 [turnseal J](turnseal-j.md) 复跑 T14/T22，**8 键全过**，另有 27 项专项通过。无失败、跳过或重跑。仅传两个常规目录的负对照因矩阵缺两端 IO-07 退出 1，见 missing.log。完整 gate.log 输出如下，退出 0。

```text
PASS load 2f98cac439b31d989a596db212d79da18c681daf 8
```

## 范围与复跑

Windows 本机，JDK 21.0.2，Gradle 离线、最多两个 worker，已配置 Android SDK 和 NDK 26.1.10909125。Spring WebSocket/Tomcat IPv4 回环，合成上游，堆 512–1024 MiB。后端分别为 ClassicOnlineSpeechProvider 与 HybridBusinessChatSpeechProvider。常规双端并行。FULL 重构建结束、compat 的 pool 退出后，确认无其他活跃 Java 构建，再串行跑性能。北京时间 Classic 18:17:33–18:27:11，Omni 18:27:11–18:36:31，前一进程退出后才启动后一进程，见 times.txt。

本机证据根目录 `%TEMP%/tp-load`。SHA.txt 与 manifest.csv 记录被测提交和原始文件 SHA-256。classic、omni、classic-perf、omni-perf 分别 3、3、1、1 项，均保留 run.json、load-profile.json、junit.xml、snapshots.json、exit.txt、逐项日志、直方图和 JFR。原始堆、CSV 和日志仅留本机。以下从冻结 HEAD 使用 PowerShell 7 复跑，另建空目录保留首轮证据。

```powershell
$sha = '2f98cac439b31d989a596db212d79da18c681daf'
$q = 'tools/qa/turn-lifecycle'
$r = Join-Path $env:TEMP ('tp-load-' + [guid]::NewGuid().ToString('N').Substring(0,8))
New-Item -ItemType Directory $r
'classic','omni' | ForEach-Object -Parallel {
    pwsh -NoProfile -File "$using:q/run.ps1" -ServerRef $using:sha -ClientRef $using:sha -Backend $_ -Suite load -Cases 'WAIT-07,IO-04,IO-06' -Out "$using:r/$_"
    if ($LASTEXITCODE) { throw "$_ failed" }
}
node "$q/gate.mjs" load $sha "$r/classic" "$r/omni"
if ($LASTEXITCODE -ne 1) { throw 'missing IO-07 control' }
# 确认其他重构建均已退出
foreach ($backend in 'classic','omni') {
    pwsh -NoProfile -File "$q/run.ps1" -ServerRef $sha -ClientRef $sha -Backend $backend -Suite load -Cases IO-07 -Out "$r/$backend-perf"
    if ($LASTEXITCODE) { throw "$backend failed" }
}
node "$q/gate.mjs" load $sha "$r/classic" "$r/omni" "$r/classic-perf" "$r/omni-perf"
```

## 回收与隔离

- WAIT-07 每端交错取代 1,000 条语音（各 32,000 B）和 1,000 条文本。2,000 个旧任务全部在 1 秒内 join，旧 PCM、等待槽与上传归零。关闭时 3 个跟踪对象均已回收，缓存由 [1000, 2] 降至静置后的 [0, 0]。两份 quiet 堆各仅见一个当前连接，无 32,000 B 数组。
- IO-04 每端两台慢读设备，接收缓冲 4,096 B，首帧阻塞。六份线程快照每份均有两条 writer 在 Tomcat doWrite，两条 arbiter 在 DelayedWorkQueue.take，见 threads.txt。健康连接屏障和重连通过。摘表时原因 TIMEOUT，仍计 1 帧、4,000,040 B，确认退出时 writerAlive=false，帧和字节归零。按设备 30 / 31 列出从首帧入队起的毫秒数。
- IO-06 每端 10,000 次 TTS 断连（成功 3,334、失败 3,333、流式 3,333），断连清表后再放行回调。中点、关闭、静置分别跟踪 15,000、30,000、30,000 个对象，存活均为零，注册、连接和配额归零。六份常规 live 堆均无 StandardWebSocketSession、GatewayConnection、ConnectionWriter，见 live.txt。

|后端|摘表，要求 10,000–11,000 ms|确认退出，限 15,000 ms|
|---|---|---|
|Classic|10023 / 10028|10072 / 10091|
|Omni|10030 / 10031|10093 / 10094|

复用 J 的仓库外 NHeapTest，已对照本版 PendingRetentionTest，仅改类名、增加两处 live 堆转储并复查 pending 未完成。取消、替换、超时、断连各测新闻开关两态。8 份 control 堆均见根对象 HeldTurn.control 指向 32,001 B 数组。8 份 pending 堆均见 pending 可达、control 为空，目标数组及旧连接和 writer 均消失，迟到完成未新增帧。见 heap-check.txt、heap-xml（10 项）和 budget-xml（17 项）。复跑须将证据目录的 probe、heap.gradle 与解析脚本复制到新目录，并同步修改探针转储路径和 Gradle 源目录。

```powershell
./AutoVoiceServer/gradlew.bat -p AutoVoiceServer --offline --max-workers=2 -I "$r/heap.gradle" :gateway:test --tests '*NHeapTest'
./AutoVoiceServer/gradlew.bat -p AutoVoiceServer --offline --max-workers=2 :gateway:test --tests '*TerminalReplacementTest' --tests '*WriteWatchdogTest' --tests '*SendBudgetTest' --tests '*ConnectionWriterTest'
python "$r/check.py" '*.hprof' '*/*.hprof'
python "$r/threads.py"
python "$r/perf.py"
java "$r/Stats.java" (Get-ChildItem "$r/*/*.jfr").FullName
```

## IO-07 性能

A 为 32 健康，B 为 30 健康加 2 慢读，固定观测前 30 台。每端 AB、BA、AB，每组预热 120 批至少 60 秒，采样 334 批。NLU 保持未完成，仲裁偏差取 1 ms grace 实际回调时间减计划时间，端到端取提交至有效结果。单位 ms，三元组为 p50 / p95 / p99，增量为同对 B 减 A 的 p95 / p99。

|后端与对号|A 仲裁|B 仲裁|仲裁增量|A 端到端|B 端到端|端到端增量|
|---|---|---|---|---|---|---|
|Classic 0|12.4570 / 13.1928 / 13.5717|11.5624 / 12.7111 / 13.3748|-0.4817 / -0.1969|14.9306 / 15.7172 / 18.0474|14.4797 / 15.7143 / 18.6094|-0.0029 / 0.5620|
|Classic 1|12.0245 / 12.9000 / 13.2266|11.9280 / 12.9306 / 13.3871|0.0306 / 0.1605|14.7016 / 15.7202 / 16.4043|14.5950 / 15.7659 / 16.7024|0.0457 / 0.2981|
|Classic 2|12.0444 / 12.9280 / 13.3714|12.0876 / 12.9220 / 13.2312|-0.0060 / -0.1402|14.7073 / 15.7213 / 25.4850|14.7066 / 15.6638 / 15.9758|-0.0575 / -9.5092|
|Omni 0|1.1231 / 11.5135 / 15.2211|1.2335 / 12.7743 / 14.9352|1.2608 / -0.2859|3.6354 / 14.7471 / 18.1057|3.7037 / 15.3399 / 17.6670|0.5928 / -0.4387|
|Omni 1|1.0192 / 12.3498 / 14.9961|1.0781 / 12.0264 / 15.2459|-0.3234 / 0.2498|3.3874 / 14.9470 / 17.9362|3.4176 / 14.4938 / 18.0322|-0.4532 / 0.0960|
|Omni 2|1.0386 / 12.4441 / 15.0745|1.2559 / 12.4791 / 14.1498|0.0350 / -0.9247|3.4436 / 14.9319 / 17.4091|3.6710 / 14.9800 / 16.6553|0.0481 / -0.7538|

仲裁 p95 / p99 最大增量 **+1.2608 / +0.2498 ms**，六对均低于 +20 / +50 ms 原门槛。端到端最大增量 +0.5928 / +0.5620 ms。Classic 第三对 A 的端到端 p99 达 25.4850 ms，B 较低，单对差值不能证明慢读改善性能。

两个 -perf 目录共 24 份 CSV。perf.py 逐行核对 firedNs − dueNs 和批次 120–453 × 设备 0–29，每组 10,020 个唯一组合，共 120,240 条，无缺样。每组 20,040 条写记录，activeBytes、queuedBytes 各列峰值均 178 B，排队和写入 p99 最大值分别为 1.4482、1.0531 ms，见 perf.txt。各组进程 CPU 8.796875–18.234375 秒，GC 30–54 ms。

IO-07 关闭时两端登记、连接、配额均为零，各仍有 6/576 个跟踪对象存活。Classic 两项缓存各 26,220，Omni 各 26,430。静置 125 秒后存活及缓存均归零。见 IO-07-load.log 和阶段直方图。jfr.txt 汇总八份 JFR，两个性能进程的仲裁线程均见 ThreadPark，均未记录 SocketWrite 或 JavaMonitorEnter，受 profile 事件阈值限制。

## 未执行与阻断

本卡无阻断。未测真实上游、设备或实车，REL-02 由总控单列。其余矩阵由相应任务交接，本结论仅覆盖本地 load 和上述专项。

# S06 双后端负载与资源回收

2026-12-20，端、云与回环工具统一使用 `b471289e58109e0d82f250493d15854edaa01849`。**load 8/8、专项 27/27 通过，缺项负例被拒。** [冻结条件](../superpowers/plans/2026-12-20-turn-lifecycle/final-gates.md)与[验收册](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)的阈值未改。

原始结果在 `%TEMP%/turns-sload`。SHA.txt 和 manifest.csv 分别记录受测提交和214 个文件的 SHA-256（排除 JVM 占用的 hsperfdata_Neo 和清单自身）。classic、omni、classic-perf、omni-perf 下保留 run.json、load-profile.json、junit.xml、exit.txt、snapshots.json、日志、JFR 和堆直方图。Windows、PowerShell 7、JDK 21.0.2、Android NDK 26.1.10909125，Gradle 离线最多两个 worker。Spring WebSocket / Tomcat IPv4 回环，合成上游，测试堆 512–1024 MiB。

## T14 常规与专项

两后端并行各过 WAIT-07、IO-04、IO-06。仅输入这两个目录时 gate 退出 1，missing.log 指出 Classic 和 Omni 各缺 IO-07。

- WAIT-07 每端交替替换语音、文本各 1,000 次，旧任务 2,000 个全部 join。旧 PCM、槽和上传归零。quiet 堆仅见当前连接，32,000 B 数组为零。关闭后 3 个跟踪对象全部释放，缓存从 [1000, 2] 降到静置时的 [0, 0]。
- IO-04 每端两台慢读设备，六份线程栈各有两个 writer 阻塞于 Tomcat doWrite、两个 arbiter 等待 DelayedWorkQueue.take。健康连接屏障与重连通过。四次 TIMEOUT 摘表时均有 1 帧、4,000,040 B 在途，确认退出时 writer 均已结束，帧和字节归零。下表为设备 30 / 31 自首帧入队起的耗时。
- IO-06 每端断连 10,000 次，先清表再释放成功、失败或流式 TTS 回调。中点 15,000 个、关闭及静置各 30,000 个跟踪对象均无存活，注册、连接、配额为零。live.txt 的六份常规 live 堆均未见 StandardWebSocketSession、GatewayConnection 或 ConnectionWriter。

|后端|摘表 10,000–11,000 ms|确认退出 ≤15,000 ms|
|---|---|---|
|Classic|10024 / 10027|10085 / 10074|
|Omni|10019 / 10019|10081 / 10081|

专项两次运行 `:gateway:test --no-build-cache`。heap-xml 中 NHeapTest 10 项，budget-xml 中 ConnectionWriterTest 8 项、SendBudgetTest 1 项、TerminalReplacementTest 和 WriteWatchdogTest 各 4 项，零失败、错误或跳过。外置探针对照冻结版 PendingRetentionTest 仅改类名、增加两处 live 转储及 pending 未完成复查。取消、替换、超时、断连各覆盖新闻开关两态。heap-check.txt 显示八份对照堆中根对象 HeldTurn.control 指向 32,001 B 数组。八份 pending 堆仍能到达 pending，control 已清空，目标数组、连接和 writer 均消失，迟到完成未新增帧。

## IO-07 串行采样

board.txt 记录 s06、scompat 已 ready，sfull 于 22:07:00 明确结束重构建。times.txt 记录北京时间 Classic 22:07:14–22:16:25，退出 0 后 Omni 22:16:25–22:25:28，退出 0。gate.status 为 0，gate.log 输出 `PASS load b471289e58109e0d82f250493d15854edaa01849 8`。

A 为 32 条健康连接，B 为 30 条健康加两条慢读，固定观察前 30 条。每端按 AB、BA、AB 运行，每组预热 120 批至少 60 秒，采样 334 批。NLU 保持未完成，仲裁偏差为 1 ms grace 回调实际时间减计划时间，端到端从提交计至首个有效结果。下表单位 ms，每组三值为 p50 / p95 / p99，增量为同对 B 减 A 的 p95 / p99。

|后端与对号|A 仲裁|B 仲裁|仲裁增量|A 端到端|B 端到端|端到端增量|
|---|---|---|---|---|---|---|
|Classic 0|0.9013 / 13.6559 / 14.8708|0.9448 / 13.6248 / 14.6208|-0.0311 / -0.2500|2.7518 / 15.5769 / 16.9780|2.7558 / 15.6103 / 16.7178|0.0334 / -0.2602|
|Classic 1|0.8461 / 13.5618 / 14.2226|0.8682 / 13.3677 / 13.9714|-0.1941 / -0.2512|2.6934 / 15.4874 / 16.6435|2.7669 / 15.2747 / 15.9742|-0.2127 / -0.6693|
|Classic 2|0.8792 / 13.3257 / 14.0365|0.9155 / 13.7258 / 14.7531|0.4001 / 0.7166|2.7483 / 15.1634 / 16.0585|2.8114 / 15.6514 / 16.5448|0.4880 / 0.4863|
|Omni 0|0.8350 / 13.1775 / 14.3160|0.8614 / 13.5174 / 13.9375|0.3399 / -0.3785|2.6669 / 15.1238 / 16.5615|2.7537 / 15.3804 / 15.9038|0.2566 / -0.6577|
|Omni 1|0.8423 / 13.2520 / 13.8301|0.8508 / 12.5552 / 13.7341|-0.6968 / -0.0960|2.6490 / 15.0999 / 15.8454|2.7398 / 14.4631 / 15.6786|-0.6368 / -0.1668|
|Omni 2|0.8772 / 12.8177 / 14.0480|0.8579 / 13.0274 / 13.8230|0.2097 / -0.2250|2.9447 / 14.8978 / 16.1477|2.7540 / 14.9318 / 15.7928|0.0340 / -0.3549|

六对仲裁偏差 p95 / p99 最大增量 **+0.4001 / +0.7166 ms**，低于 +20 / +50 ms。端到端最大增量 +0.4880 / +0.4863 ms。perf.py 从 24 份 CSV 核对 firedNs − dueNs 和批次 120–453 × 设备 0–29，各组 10,020 条唯一记录，共 120,240 条，无缺样。健康请求断言通过。

- perf.txt 每组 20,040 条写记录，排队和写入 p99 峰值分别为 0.5582 和 0.3504 ms，activeBytes 与 queuedBytes 峰值均为 178 B。
- IO-07-load.log 各组进程 CPU 6.53125–14.328125 秒，GC 18–42 ms。JVM 报 Windows PDH 索引解析警告，CPU 取进程计时。jfr.txt 汇总八份 JFR，仲裁线程均记录 ThreadPark，采集阈值内未见 SocketWrite 或 JavaMonitorEnter。
- 两端关闭时注册、连接、配额均归零，576 个跟踪对象各余 6 个，两项缓存各为 26,460。静置 125 秒后存活、缓存和物理连接均为零。IO-07 有阶段直方图，未生成 hprof，完整 live 堆分析仅覆盖常规和专项。

## 复核与范围

从冻结工作树根运行，配置上述 JDK、Android SDK 和 NDK。复跑时将证据目录顶层 ps1、py、Stats.java、SHA.txt、heap.gradle 和 probe 复制到新的空目录 $r，更新 heap.gradle 与 probe/NHeapTest.java 的输出根路径。仅复核门禁时将 $r 指向原证据目录，执行最后一行。

```powershell
pwsh -NoProfile -File "$r/regular.ps1"
pwsh -NoProfile -File "$r/special.ps1"
# 确认其余重构建结束后串行执行
pwsh -NoProfile -File "$r/serial.ps1"
node tools/qa/turn-lifecycle/gate.mjs load (Get-Content "$r/SHA.txt") "$r/classic" "$r/omni" "$r/classic-perf" "$r/omni-perf"
```

仅验本机隔离负载与回收。sfull 报告 Open 非桩缺三项原生库，发布仍受阻。本卡未验外部语料、历史数据、真实 LAB、REL-02 设备与实车、真实上游、远端 CI、自动部署、灰度回退或 T23 授权。

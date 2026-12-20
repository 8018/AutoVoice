# turnseal J 双后端压力与隔离回归

2026-12-20，端、云、工具均为 `b84afb974287423abcdda9712f237c01fbaee1cc`。在干净的 codex/turnseal-j 工作树启动。交付仅此文档，交付 SHA 见 turnseal 看板 j 或 `git log -1 --format=%H -- docs/qa/turnseal-j.md`。范围限 [N 的固定负载](turn-repair-load.md)，Windows 本机 Spring/Tomcat IPv4 回环，ClassicOnlineSpeechProvider 与 HybridBusinessChatSpeechProvider，合成上游，JDK 21.0.2，堆 512–1024 MiB。未测真实上游、设备、实车，不能据此签收完整 LAB 或发布。

## 复跑与原始证据

本机证据根目录 `%TEMP%\ts-j-b84afb97`。四个子目录各保留 run.json、load-profile.json、junit.xml、snapshots.json、exit.txt、逐项日志、JFR 和直方图。堆及原始日志仅留本机。复跑从上述被测 SHA 的仓库根目录使用 PowerShell 7，换新目录。常规按后端串行，性能采样也串行，前组结束压力后的 125 秒静置与下一组准备可重叠。Gradle 离线，最多两个 worker。

```powershell
$sha = 'b84afb974287423abcdda9712f237c01fbaee1cc'
$q = 'tools/qa/turn-lifecycle'
$r = Join-Path $env:TEMP ('ts-j-' + [guid]::NewGuid().ToString('N').Substring(0,8))
foreach ($suffix in '', '-perf') {
    $cases = if ($suffix) { 'IO-07' } else { 'WAIT-07,IO-04,IO-06' }
    foreach ($backend in 'classic','omni') {
        pwsh -NoProfile -File "$q/run.ps1" -ServerRef $sha -ClientRef $sha -Backend $backend -Suite load -Cases $cases -Out "$r/$backend$suffix"
        if ($LASTEXITCODE) { throw "$backend$suffix failed" }
    }
}
node "$q/gate.mjs" load $sha "$r/classic" "$r/omni"
if ($LASTEXITCODE -ne 1) { throw 'missing IO-07 control' }
node "$q/gate.mjs" load $sha "$r/classic" "$r/omni" "$r/classic-perf" "$r/omni-perf"
```

## WAIT-07 与未完成上游

两端各完成 v0，交错取代 1,000 条语音（每条 32,000 B）和 1,000 条文本，v1001 成功。各有 2,000 个旧任务在 1 秒内全部 join，旧 PCM、sink、上传、等待槽和文本请求均清空。关闭时三项跟踪对象无残留，文本与轮次缓存从 [1000, 2] 到静置后 [0, 0]。

从本版 PendingRetentionTest 生成仓库外 probe/NHeapTest.java，仅改类名并在解除 control 前、完成 pending 前分别转储 live heap，保留原断言并在转储后复查未完成。取消、替换、超时、断连各测新闻开关两态。8 份 *-control.hprof 均见 GC 根 HeldTurn.control 指向 32,001 B 数组，8 份 *-pending.hprof 均见 pending 仍可达、control 为空，32,001 B 数组、旧 GatewayConnection 和 ConnectionWriter 消失。迟到完成未新增帧。见 check.py、heap-check.txt、heap-xml。

## IO-04 真传输慢写

每端两条慢读连接，接收缓冲 4,096 B。首帧阻塞，无后续发送。各三份 IO-04-load.*.threads 都有两条 gateway-writer 在 Tomcat doWrite，两条 gateway-arbiter 在 DelayedWorkQueue.take，见 threads.txt。健康连接屏障及两台慢设备重连均通过。时间从首帧入队起算，按设备 30 / 31 排列。摘表时仍各计 1 帧、4,000,040 B，退栈后 writerAlive=false、帧与字节归零。

|后端|TIMEOUT 摘表 ms，限 10,000–11,000|退栈确认 ms，限 15,000|
|---|---|---|
|Classic|10028 / 10018|10075 / 10080|
|Omni|10024 / 10030|10087 / 10093|

专项覆盖最早入队预算、交接和阻塞扣时、写限额恢复、close 自身阻塞和同时超时竞争。以下两次分别通过 10 和 17 项，无跳过，见 heap.log、budget.log 及对应 *-xml。临时 heap.gradle 指向证据目录的 probe，复跑时须同步改用新的转储路径。

```powershell
./AutoVoiceServer/gradlew.bat -p AutoVoiceServer --offline --max-workers=2 -I "$r/heap.gradle" :gateway:test --tests '*NHeapTest'
./AutoVoiceServer/gradlew.bat -p AutoVoiceServer --offline --max-workers=2 :gateway:test --tests '*TerminalReplacementTest' --tests '*WriteWatchdogTest' --tests '*SendBudgetTest' --tests '*ConnectionWriterTest'
```

## IO-06 断连与回收

每端各 10,000 次 TTS，成功 3,334、失败 3,333、流式 3,333。每次先等上游进入，断连清表后放行迟到回调，核对登记 1→0→0、writer 退出、帧和字节归零、配额和活动任务归零。两端中点跟踪 15,000 个对象，结束及静置后各 30,000 个，三个时点存活均为 0。见 live.txt，两份 WAIT-07 quiet 堆各仅有当前连接且无 32,000 B 数组，六份常规 live 堆均无 StandardWebSocketSession、GatewayConnection 或 ConnectionWriter 实例，注册表无法强持有旧实例。

## IO-07 仲裁偏差与端到端耗时

A 为 32 健康，B 为 30 健康加 2 慢读。每端 AB、BA、AB，固定观测前 30 条。每组预热 120 批至少 60 秒，采样 334 批。NLU 未完成，实际 1 ms grace 到期回调时间减计划时间为仲裁偏差，提交至有效结果为端到端耗时。下表单位 ms，三元组为 p50 / p95 / p99，增量列为同对 B 减 A 的 p95 / p99。

|后端与对号|A 仲裁|B 仲裁|仲裁增量|A 端到端|B 端到端|端到端增量|
|---|---|---|---|---|---|---|
|Classic 0|1.1866 / 12.7644 / 14.8182|11.8864 / 12.8837 / 13.2963|0.1193 / -1.5219|3.6704 / 15.5138 / 19.2835|14.5655 / 15.6586 / 16.4249|0.1448 / -2.8586|
|Classic 1|11.8503 / 13.0237 / 13.5276|11.6862 / 12.8420 / 13.3451|-0.1817 / -0.1825|14.6060 / 15.7955 / 16.4654|14.3778 / 15.6179 / 17.0137|-0.1776 / 0.5483|
|Classic 2|12.3939 / 13.2115 / 13.5738|11.6109 / 12.8603 / 13.5187|-0.3512 / -0.0551|14.8118 / 15.7607 / 17.0314|14.4454 / 15.7511 / 16.7064|-0.0096 / -0.3250|
|Omni 0|1.2088 / 12.1172 / 14.8626|1.2269 / 12.4091 / 14.5307|0.2919 / -0.3319|3.7244 / 14.8500 / 17.6889|3.7382 / 15.1496 / 17.3247|0.2996 / -0.3642|
|Omni 1|1.1593 / 12.3455 / 14.6192|1.1955 / 12.0189 / 14.9355|-0.3266 / 0.3163|3.5050 / 14.9731 / 17.3917|3.5674 / 14.7296 / 17.6651|-0.2435 / 0.2734|
|Omni 2|1.2299 / 12.5943 / 15.0000|1.1629 / 12.6904 / 14.5742|0.0961 / -0.4258|3.5715 / 15.2712 / 17.4441|3.7503 / 15.3452 / 17.8258|0.0740 / 0.3817|

六对全部通过，仲裁 p95 / p99 最大增量 +0.2919 / +0.3163 ms，限值 +20 / +50 ms。Classic 首对仲裁 p50 增加 10.6998 ms，随后两对 A、B 中位数均在 11–13 ms，不能据此推断慢读是唯一原因。端到端 p95 / p99 最大增量 +0.2996 / +0.5483 ms。

perf.py 逐行复算 firedNs − dueNs，核对批次 120–453 与设备 0–29 的笛卡尔积，每组 10,020 条，共 120,240 条，无缺样。每设备串行提交，含预热共 454 个不同段号的回复，无报错、丢失、超时或观察到的错序。每组写记录 20,040 条，activeBytes 和 queuedBytes 各列峰值均 178 B，排队和写入 p99 最大值分别为 1.3675 和 1.0593 ms。慢帧采样前已进入发送，另见 slow 快照。原始 CSV 见两个 -perf 目录，复算见 perf.txt。

每组进程 CPU 7.90625–26.8125 秒，GC 31–64 ms，见 IO-07-load.log。关闭时两端登记、连接和配额已归零，各仍有 6/576 个跟踪对象存活，Classic 文本和轮次缓存各 26,220，Omni 各 26,430。静置后全部归零。Stats.java 汇总八份 JFR 至 jfr.txt，两端 IO-07 仲裁线程有 ThreadPark，均未记录 SocketWrite 或 JavaMonitorEnter，受 profile 事件阈值限制。

## 门禁结论

J 通过。四组分别 3、3、1、1 项，无失败、错误或跳过。负对照仅传 classic、omni，缺两端 IO-07，退出 1，见 missing.log。完整四目录退出 0，gate.log 为 `PASS load b84afb974287423abcdda9712f237c01fbaee1cc 8`。各次退出码见 status.txt。仅覆盖本卡 load 和专项，ledger、inject、compat 与其余集成回归由 I、K 分别交接。

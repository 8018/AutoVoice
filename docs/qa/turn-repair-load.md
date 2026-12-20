# T14 双后端压力复验（turnfix N）

2026-12-20，本机 Windows 回环。端、云、工具均冻结在 `7bf6d4e17f734e00fe63d209b4230eadcdc9063d`，含 M。分支 `codex/turnfix-n` 只交付本报告，交付提交见 turnfix 看板 n 的 ready SHA，可用 `git log -1 --format=%H -- docs/qa/turn-repair-load.md` 核对。旧 J 的失败证据留在原目录，本次未复用。smoke、四格兼容与集成门禁交 K。实车、设备堆、真实外部上游均为 NOT_RUN。

## 复跑与证据

原始目录 `C:\Users\Neo\AppData\Local\Temp\av-n-7bf6d4e`。以下路径相对此目录。使用全新目录复跑，在冻结 SHA 的 `tools/qa/turn-lifecycle` 下执行。JDK 21.0.2，Gradle 离线、最多 2 个 worker。按 README 拆组，先跑双端 WAIT-07，再测慢写和断连。两个 IO-07 按 Classic、Omni 顺序串行采样，前组完成采样后才允许下一组构建，静置可重叠。

```powershell
$sha = '7bf6d4e17f734e00fe63d209b4230eadcdc9063d'
$d = Join-Path $env:TEMP ("av-n-" + [guid]::NewGuid())
foreach ($b in 'classic','omni') {
    pwsh -File ./run.ps1 -ServerRef $sha -ClientRef $sha -Backend $b -Suite load -Cases WAIT-07,IO-04,IO-06 -Out "$d/$b"
    if ($LASTEXITCODE) { throw $b }
}
foreach ($b in 'classic','omni') {
    pwsh -File ./run.ps1 -ServerRef $sha -ClientRef $sha -Backend $b -Suite load -Cases IO-07 -Out "$d/$b-perf"
    if ($LASTEXITCODE) { throw $b }
}
node gate.mjs load $sha "$d/classic" "$d/omni" "$d/classic-perf" "$d/omni-perf"
```

各组保留 run.json、load-profile.json、junit.xml、snapshots.json、exit.txt 和逐项日志、JFR、直方图。堆与原始日志仅留本机。Spring/Tomcat 走 IPv4，ClassicOnlineSpeechProvider 和 HybridBusinessChatSpeechProvider 使用合成上游。JVM 堆 512–1024 MiB。

## WAIT-07 与服务端 06

- Classic 和 Omni 各先完成 v0，交错取代 1,000 条语音（各 32,000 B）和 1,000 条文本，最后 v1001 成功。每端只有两条正常回复，2,000 个旧 job 在 1 秒内全部 join，旧 PCM 存活 0 B，sink、upload、等待槽、textRequests 均空。两端 WAIT-07-load.quiet.hprof 各有一条当前连接，无 32,000 B 数组。关闭后登记、连接、配额与 3 个跟踪对象存活数均为零。文本及已完成轮次缓存从 [1000, 2] 到静置 125 秒后 [0, 0]。
- 单独验证上游未完成的情况。在仓库外复制 PendingRetentionTest 为 probe/NHeapTest.java，保留原断言，增加 live heap 转储。服务端目录运行 `./gradlew.bat --offline --max-workers=2 -I "$d/heap.gradle" :gateway:test --tests '*NHeapTest'`。取消、替换、超时、断连四组的 *-control.hprof 均见 GC 根 HeldTurn.control 指向 32,001 B（首字节加 32,000 B）。解除控制引用后，四份 *-pending.hprof 中 HeldTurn.pending 仍可达且经断言未完成，control 为空，32,001 B 数组、旧 GatewayConnection 和 ConnectionWriter 均消失。迟到完成未增加帧。见 heap-xml、check.py、heap-check.txt。

## IO-04 真传输慢写

每端两条连接停止读取，第一帧即阻塞，无后续写。各三份 IO-04-load.*.threads 均有两条 gateway-writer 进入 Tomcat 发送，两条 gateway-arbiter 在 DelayedWorkQueue.take，见 threads.txt。阻塞期间健康连接完成屏障，隔离后两个设备均能重连。以首帧 admitted 为零点，时限 10,000 ms。摘表时每条仍计 1 帧和 4,000,040 B，确认退栈时 writerAlive=false，帧及字节均为零。

| 后端 | 30 / 31 摘表 ms | 30 / 31 退栈确认 ms | 超过 11 s / 15 s 上限 |
|---|---|---|---|
| Classic | 10016 / 10027 | 10019 / 10089 | 0 / 0 |
| Omni | 10018 / 10031 | 10021 / 10093 | 0 / 0 |

## IO-06 断连与迟到回调

每端各 10,000 次，成功 3,334、失败 3,333、流式 3,333。每次等待 TTS 进入，再断连并等登记和连接清空，放行回调，核实登记 1→0→0、writer 退出、帧与字节为零、配额及活动任务为零。每端第 5,000 次后跟踪 15,000 个对象，结束后跟踪 30,000 个（物理会话、writer、连接），两点及静置后均存活 0。两端 IO-04、IO-06、WAIT-07 的六份 live.hprof 均无 StandardWebSocketSession、ConnectionWriter、GatewayConnection 实例，注册表无从强持有旧实例。

## IO-07 真实仲裁到期

A 为 32 健康，B 为 30 健康加 2 慢读，固定观测前 30 条。每端 AB、BA、AB，每组预热 120 批至少 60 秒，再采 334 批。NLU 保持未完成，以实际 1 ms grace 到期回调减计划时刻。每组 10,020 个唯一批次与设备组合，逐行核对 firedNs − dueNs。端到端从提交到有效结果。单位 ms，三元组为 p50 / p95 / p99，增量为同对 B 减 A 的 p95 / p99。原始 CSV 在 classic-perf 和 omni-perf，独立复算见 perf.py、perf.txt。

| 后端与对号 | A 仲裁 | B 仲裁 | 仲裁增量 | A 端到端 | B 端到端 | 端到端增量 |
|---|---|---|---|---|---|---|
| Classic 0 | 1.2991 / 12.4657 / 14.5653 | 1.1234 / 11.8988 / 14.8041 | -0.5669 / 0.2388 | 3.8352 / 15.3380 / 17.4311 | 3.6711 / 14.8157 / 17.4279 | -0.5223 / -0.0032 |
| Classic 1 | 1.2177 / 11.9830 / 13.8262 | 1.0943 / 12.0795 / 14.7483 | 0.0965 / 0.9221 | 3.6069 / 14.4591 / 16.5041 | 3.4895 / 14.8046 / 17.5372 | 0.3455 / 1.0331 |
| Classic 2 | 1.0772 / 11.1626 / 14.2154 | 1.0271 / 12.1050 / 14.6382 | 0.9424 / 0.4228 | 3.6357 / 13.8906 / 16.8132 | 3.4608 / 14.8777 / 17.4265 | 0.9871 / 0.6133 |
| Omni 0 | 1.1672 / 12.6908 / 14.8592 | 1.1774 / 12.5874 / 14.5773 | -0.1034 / -0.2819 | 3.6077 / 15.3256 / 17.8247 | 3.6247 / 15.1214 / 17.5079 | -0.2042 / -0.3168 |
| Omni 1 | 1.0419 / 12.3222 / 14.9551 | 1.2225 / 12.0287 / 14.2972 | -0.2935 / -0.6579 | 3.4982 / 14.8096 / 17.8793 | 3.6755 / 14.5717 / 17.1679 | -0.2379 / -0.7114 |
| Omni 2 | 1.2362 / 12.6125 / 14.6801 | 1.1277 / 12.1087 / 14.9107 | -0.5038 / 0.2306 | 3.6876 / 15.3014 / 17.2883 | 3.6089 / 14.7436 / 17.6463 | -0.5578 / 0.3580 |

六对均通过。120,240 条观测无缺样，每设备串行提交，含预热的 454 个回复均有不同段号，无报错、重复回复或超时，未见错序。Classic 仲裁增量最大 +0.9424 / +0.9221，Omni 为 −0.1034 / +0.2306，均低于 20 / 50。端到端增量最大 +0.9871 / +1.0331。每组 20,040 条写记录，activeBytes、queuedBytes 各列峰值均 178 B，排队与写入 p99 的组间最大值分别为 1.0482 和 0.7240 ms。慢帧在采样前已进入发送，单独见 slow 快照。仅适用于此固定负载。

每组进程 CPU 10.0625–18.421875 秒，GC 27–52 ms，逐组见 IO-07-load.log。两端关闭时登记、连接、配额已归零，跟踪对象仍各存活 6/576，文本和轮次缓存分别为 Classic 各 26,460、Omni 各 26,430，静置后全部为零。八份 JFR 统计见 Stats.java 和 jfr.txt。IO-07 仲裁线程记录到 park，未记录 SocketWrite 或 JavaMonitorEnter。JFR 有采集阈值，IO-04 的传输阻塞以线程栈和在途快照为证。Windows PDH 计数器告警见原日志，采用探针记录的 JVM 进程 CPU 和 GC。

## 门禁与回归

- 负对照只传 classic 和 omni 两目录，缺两项 IO-07，退出 1（missing.log）。完整四目录退出 0，gate.log 记录 `PASS load 7bf6d4e17f734e00fe63d209b4230eadcdc9063d 8`。各子集分别为 3、3、1、1 项，未跳过。
- AutoVoiceServer 运行 `./gradlew.bat --offline --max-workers=2 :gateway:test`，294 项通过，保留重连五帧断言。AutoVoice 运行 `./gradlew.bat --offline --max-workers=2 --rerun-tasks --configure-on-demand :common:test :engine:test :dm:test -x :engine:jacocoTestReport -x :common:jacocoTestReport`，104、81、79 项通过。独立堆探针 6 项通过。见 gateway.log、client-force.log、heap.log、unit.txt 及对应 gateway-xml、common-xml、engine-xml、dm-xml、heap-xml 目录。

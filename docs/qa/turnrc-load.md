# R07 · T14 / T22 双后端负载与回收

**本机 load 8/8、专项 27/27 通过，缺项负例按预期被拒。** gate.log 记录退出码 0 对应的输出 `PASS load 7f40dbb1b8b74a89a227af385ee6c110be03aa05 8`。

2026-12-20，客户端、服务端和测试工具均取自 `7f40dbb1b8b74a89a227af385ee6c110be03aa05`。按[验收册](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)和[回环工具](../../tools/qa/turn-lifecycle/README.md)执行。旧基线常规输出留在 %TEMP%/turnrc-load，未计入本次结果。

## 复核入口

本轮原始目录为 `%TEMP%/turnrc-loadb`。SHA.txt 记录冻结提交，manifest.csv 保存文件 SHA-256。classic、omni、classic-perf、omni-perf 各自包含 run.json、load-profile.json、junit.xml、snapshots.json、exit.txt、日志、JFR 和阶段堆直方图。Windows 本机 PowerShell 7、JDK 21.0.2、Gradle 离线且最多两个 worker，Android SDK 配 NDK 26.1.10909125。使用 Spring WebSocket / Tomcat IPv4 回环与合成上游，测试进程堆 512–1024 MiB。Classic 使用 ClassicOnlineSpeechProvider，Omni 使用 HybridBusinessChatSpeechProvider。

从冻结提交复跑时另建空目录，将证据目录顶层的 ps1、py、Stats.java、SHA.txt、heap.gradle 和 probe 复制过去，将 heap.gradle 和 probe/NHeapTest.java 中的绝对路径同步改为新目录（正斜线）。配置 JAVA_HOME、PATH、ANDROID_HOME、ANDROID_SDK_ROOT、ANDROID_NDK_HOME 后，从工作树根运行下列命令，$r 指向新目录。

```powershell
pwsh -NoProfile -File "$r/regular.ps1"
pwsh -NoProfile -File "$r/special.ps1"
# 等其他重构建退出后执行
pwsh -NoProfile -File "$r/serial.ps1"
node tools/qa/turn-lifecycle/gate.mjs load (Get-Content "$r/SHA.txt") "$r/classic" "$r/omni" "$r/classic-perf" "$r/omni-perf"
```

## 常规与专项

regular.ps1 并行调用 run.ps1，参数为 `-Suite load -Cases 'WAIT-07,IO-04,IO-06'`，两端各 3 项通过。仅传这两个目录给 gate 时退出 1，missing.log 精确指出两端 IO-07 缺项。

- WAIT-07 每端交替取代 1,000 次语音和 1,000 次文本，单份 PCM 为 32,000 B。2,000 个旧任务均已 join，旧 PCM、槽位和上传归零。quiet 堆只见当前连接，无 32,000 B 数组。关闭时跟踪的 3 个对象均释放，缓存从 [1000, 2] 降至静置后的 [0, 0]。
- IO-04 每端两台慢读设备，接收缓冲 4,096 B。threads.txt 中六份快照各有两个 writer 阻塞于 Tomcat doWrite，两个 arbiter 等待 DelayedWorkQueue.take。健康连接屏障与重连通过。下表按设备 30 / 31 给出首帧入队后的时间，单位 ms。四次均为 TIMEOUT，三次摘表快照仍计 1 帧、4,000,040 B，Omni 31 取快照时 writer 已退出且预算已清。最终四次均无存活 writer，帧和字节归零。
- IO-06 每端进行 10,000 次 TTS 断连，混合成功、失败和流式回调，先清表再放行。中点跟踪 15,000 个对象，关闭和静置各跟踪 30,000 个，存活、注册、连接、配额均为零。live.txt 中六份常规 live 堆均无 StandardWebSocketSession、GatewayConnection、ConnectionWriter。

|后端|摘表 10,000–11,000|确认退出 ≤15,000|
|---|---|---|
|Classic|10023 / 10015|10087 / 10016|
|Omni|10020 / 10029|10024 / 10030|

special.ps1 以 `:gateway:test --no-build-cache` 分两次运行，heap-xml 的 NHeapTest 10 项、budget-xml 的 TerminalReplacementTest、WriteWatchdogTest、SendBudgetTest、ConnectionWriterTest 合计 17 项，均通过且无跳过。外置 NHeapTest 与冻结版 PendingRetentionTest 对照，仅改名、增加两处 live 堆转储并再次断言 pending 未完成。取消、替换、超时、断连分别覆盖新闻开关两态。heap-check.txt 中八份 control 堆均有根对象 HeldTurn.control 指向 32,001 B 数组，八份 pending 堆中 pending 仍可达，control 为空，目标数组、连接和 writer 均已消失，迟到完成未新增帧。

## IO-07 串行性能

board.txt 记录 full 和 compat 均已结束重构建。北京时间 Classic 19:43:09–19:52:31，退出 0 后 Omni 19:52:31–20:01:57，退出 0，见 times.txt。serial.ps1 传入 `-Suite load -Cases IO-07`。A 为 32 健康连接，B 为 30 健康加 2 慢读，固定观察前 30 台，按 AB、BA、AB 执行。每组预热 120 批至少 60 秒，采样 334 批。NLU 保持未完成，仲裁偏差取 1 ms grace 回调实际时间减计划时间，端到端取提交至有效结果。

单位 ms。组内三值依次为 p50 / p95 / p99，增量为同对 B 减 A 的 p95 / p99。

|后端与对号|A 仲裁|B 仲裁|仲裁增量|A 端到端|B 端到端|端到端增量|
|---|---|---|---|---|---|---|
|Classic 0|1.1938 / 12.6457 / 14.7500|1.1191 / 11.2896 / 14.6911|-1.3561 / -0.0589|3.5100 / 15.1063 / 17.2801|3.5244 / 14.0726 / 17.4656|-1.0337 / 0.1855|
|Classic 1|1.1714 / 12.6788 / 14.8601|1.1668 / 13.0929 / 14.9648|0.4141 / 0.1047|3.6256 / 15.1701 / 17.4376|3.7038 / 15.5873 / 17.7624|0.4172 / 0.3248|
|Classic 2|1.2023 / 11.9376 / 13.4893|1.1426 / 12.7042 / 13.9875|0.7666 / 0.4982|3.5637 / 14.3230 / 16.0042|3.4911 / 15.1788 / 16.5193|0.8558 / 0.5151|
|Omni 0|1.1266 / 11.6687 / 12.8145|1.2075 / 11.9633 / 14.4024|0.2946 / 1.5879|3.7817 / 14.5709 / 16.3965|4.3912 / 15.7358 / 19.3720|1.1649 / 2.9755|
|Omni 1|1.1000 / 12.1800 / 14.9822|1.0641 / 12.4237 / 15.0337|0.2437 / 0.0515|3.4576 / 14.8474 / 17.4714|3.4698 / 15.1347 / 17.6726|0.2873 / 0.2012|
|Omni 2|11.9055 / 13.0800 / 14.2967|11.8817 / 13.0776 / 13.8876|-0.0024 / -0.4091|14.5596 / 16.0518 / 19.4208|14.5717 / 15.9484 / 18.0843|-0.1034 / -1.3365|

六对仲裁偏差 p95 / p99 最大增量 **+0.7666 / +1.5879 ms**，均低于 +20 / +50 ms。端到端最大增量 +1.1649 / +2.9755 ms。Omni 第三对 A、B 仲裁中位数均升至约 11.9 ms，绝对时延有波动，本次按同对增量判定。

perf.py 从 24 份 CSV 核对 firedNs − dueNs 与批次 120–453 × 设备 0–29，每组 10,020 条唯一记录，共 120,240 条，无缺样。健康请求断言均通过。每组 20,040 条写记录，排队和写入 p99 峰值分别为 1.7927 和 1.3834 ms。activeBytes 峰值 178 B，queuedBytes 在 Omni 0A 达 316 B，其他组峰值 178 B。详见 perf.txt。日志中各组 CPU 1.140625–21.140625 秒，GC 30–63 ms。jfr.txt 汇总八份 JFR，两个性能进程的仲裁线程均记录 ThreadPark，未见 SocketWrite 或 JavaMonitorEnter，受事件采集阈值限制。

两端关闭时注册、连接和配额均归零，576 个跟踪对象中各有 6 个仍存活，两项缓存 Classic 各 26,430、Omni 各 26,220。静置 125 秒后存活数及缓存都归零，见 IO-07-load.log、closed 和 ttl 直方图。IO-07 未生成 hprof，perf-live.txt 为空，完整 live 堆分析仅覆盖常规与专项。

## 边界

本卡无本地阻断。未验真实 LAB、REL-02 设备与实车、Open 非桩依赖、真实上游、远端 CI、灰度回退及 T23 授权。结果限于本机负载与回收，不构成生产签收。

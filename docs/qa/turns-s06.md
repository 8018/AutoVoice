# turns S06 冻结候选定向复验

2026-12-20，`codex/turns-s06` 仅测试 `b471289e58109e0d82f250493d15854edaa01849`。本次定向验收通过。报告提交只新增本文。原始证据均在 `%TEMP%/turns-s06`，下文路径相对于该目录。sha.txt 与 events/sha.txt 一致，ancestry.txt 中 S01、S02、S34、S05、S06a 五个提交的祖先检查均返回 0。

## T14 先行

Classic 57/57，其中网关生命周期、协调、排空、段处理、准入、完成与输出许可共 8 类 52 项。Classic 与 Omni 的 EndToEndGatewayTest、McpEndToEndGatewayTest、MultiDeviceGatewayTest 各过 2、1、2 项。见 classic/、omni/ 的 XML 与同名日志。后续 server/ 的 13 个模块共 1216/1216，模块边界通过。各轮均无失败、错误、跳过，counts.txt 按轮列出，重复执行不累加为独立覆盖。

## S01 匿名录音

server/app 的 AnonymousCaptureTest 19/19。16 格组合覆盖聊天或天气、纯批量或流启动失败、显式或匿名 ID、结束帧有无标识。取代后迟到和重复结束触发旧 ASR 0 次，未进入旧业务准备、模型或工具链，旧回复 0，Hybrid 会话与旅行待办为空，录音、处理和排队槽均释放。模型只收到“新的文本”和“继续”，各回复一次。另 3 项验证待处理文本未误撤销，替换与重连只识别新 PCM 一次。server/gateway 的 VoiceGatewayHandlerTest 91、CaptureLifecycleTest 9 和 server/speech-qwen-omni 的 HybridBusinessChatSpeechProviderTest 13 均通过，保留冻结位置及有效录音对照。

## S02 与 R01 逐阶段撤权

- server/app 的 MapStageGatewayTest 54/54。Classic、Hybrid 各跑位置 17 格及嵌套搜索 10 格。取消、取代、断连、截止先确认原操作拒绝 tryStart，再释放屏障。四线程占满时排队撤权后请求 0 次。WGS84 转换中撤权只发转换，正常为转换和逆编码各一次。无位置 0 次，GCJ 仅逆编码一次。撤权后缓存新增和旧模型调用均为 0。
- 嵌套请求核对同一授权实例。高德或 DeepSeek 搜索各启动一次，撤权后地理编码或提取为 0，正常各一次。旧轮外层请求撤权时 1 次，正常 2 次。旧回复 0，截止兜底 1，正常 1。新轮回复一次，owners、旅行待办、pending 与执行队列清空。server/capability-navigation 的 MapStageBoundaryTest 4/4 覆盖机场后缀、503 后续发送、城市查询后撤权及包装异常。
- ProviderAuthorityTest 48/48，XML 的 system-out 记录双后端屏障计数。按工具、HTTP、旧回复顺序，首个 HTTP 中或工具排队时取消、取代、断连为 0/1/0，工具已执行为 1/1/0。截止仅将回复变为 1。正常对照为 1/2/1，排队对照 2/2/1。新轮仅一次回复。RaceArbiterTest 36、RequestToolExecutorTest 14、DeepSeekLlmProviderTest 21、ExactOperationTest 4 等覆盖仲裁、并行读、超时与实例隔离。

## S03 与 S04 生效快照及来源

DOM-02 六模块共 690 项（contracts 127、navigation-domain 10、navigation-model 5、skill-mcp 83、capability-navigation 297、skill-manager 168）。server/skill-manager 的 SkillPlatformV1Test 39/39，含 21 个 migrationSnapshot 模式，使用临时 SQLite 与 FakeRuntime。

日期 v1 与天气 v3、天气 v1 与改写 v3 均按生效文本、范围和绑定初始化。冲突生效版阻断切换，歧义草稿只阻断候选。覆盖无新草稿、回滚、同号、示例差异、无关草稿、重复迁移。核对初始与生效清单、运行配置、预览、评估、追问、运行时路由及可见工具。

绑定 1 对目录 2 报 catalog_revision，连接时间失配报 stale_catalog，缺目录、换源、错误范围分别报 dangling_reference、changed_source、source_scope。非法生效来源无 active，失效草稿不扩权，试编译与候选阻断。合法 2/2 可映射平台工具 1，1/1 可映射平台工具 2。重复迁移诊断和清单一致。

## S05 新采与变异

meter.log、events/ 下四份 JSON 和 fresh.json 记录新采 63 次到达，拒绝 1、移出 1、自然完成 55、中止 6，含双后端主事件 20 行及队列、饱和与工具对照。工具进入 2746582300 ns，取消 2746601900，模型完成 2746631400，中断 2746704300，退出 2746722300。主动取消未强制 HTTP 和 worker 统一先后。

audit.log 10/10。negative.log 七份独立副本均退出 1 并定位字段。Classic STOP 的 modelDone 晚于 workerReleased 五秒，queue-2 和 tool 的 modelDone 分别改为提交时刻，另有同候选 RECEIVED、LOST 重复、消费清零、取消仍出 command。另按旧模板将取消事件同时改成允许输出、成功 future 和 command，三字段均报错，见 hybrid-CANCELLED.log 与 meter.exit。

history.hash 记录历史只读复算。avx15 的 63 项与 54 格逐字节一致，SHA-256 为 `31d3bee255965f2fb3d71c37c87670c366e1a06af2810a4b3851d3fd7c84fbb3`。turnrc-r07b 的 63 项亦一致，`db1d026df66730d07f5ec172110d12978d3e7bda2add7c3579abf646348150b3`。

## S06a 预算

复用 turns-s06a 的启动脚本与 concurrent.gradle。budget/ 六次独立测试进程均加载 JaCoCo，冷启日志含类初始化。300 ms 预算保持原值，进入前超时首工具 0 次，进入后超时确认首工具进入并被中断。两路均等待工作池退出并断言第二操作与目的地写入各 0 次。coldBefore、coldAfter 各 1/1，coldFull 6/6，pairFull 7/7。

下表来自两次独立配对日志的 BUDGET 方法起止时间（毫秒），每次 2/2。重叠取较早结束减较晚开始。

|日志|ExecutionBudgetTest|AgentLoopTest|重叠|
|---|---|---|---|
|parallelBefore|1797774992313–1797774992945|1797774992313–1797774992647|334 ms|
|parallelAfter|1797774995064–1797774995673|1797774995064–1797774995363|299 ms|

## 复核

在冻结 SHA 的仓库根使用 PowerShell 7、JDK 21.0.2、Android SDK 与 NDK 26.1.10909125。classic.cmd.txt、omni.cmd.txt、server.cmd.txt 记录 Gradle 离线双 worker 命令。复跑使用新目录保留本轮原件。

~~~powershell
$src="$env:TEMP/turns-s06"
$d=New-Item -Type Directory "$env:TEMP/turns-s06-$([guid]::NewGuid())"
New-Item -Type Directory "$d/budget"
Copy-Item "$src/*.ps1","$src/*.py","$src/*.mjs" $d
Copy-Item "$src/budget/*.ps1","$src/budget/concurrent.gradle" "$d/budget"
$env:JAVA_HOME="$HOME/.jdks/openjdk-21.0.2"
$env:ANDROID_HOME=$env:ANDROID_SDK_ROOT="$HOME/code/AutoVoice-handoff-20261114/toolchain/android-sdk"
$env:ANDROID_NDK_HOME="$env:ANDROID_HOME/ndk/26.1.10909125"
& "$d/t14.ps1"
& "$d/cards.ps1"
& "$d/history.ps1"
& "$d/events.ps1"
& "$d/budget.ps1"
python "$d/count.py"
~~~

仅隔离本机定向验收。全量、兼容与负载由其他卡交付。未验 Open 非桩原生库、外部语料、历史生效库、真实 LAB、REL-02、真实上游、远端 CI、自动部署、灰度回退及 T23 授权。未合并、推送或部署。

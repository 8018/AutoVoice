# turnrc R07 统一候选定向复验

2026-12-20，本机分支 `codex/turnrc-r07`，被测提交 `7f40dbb1b8b74a89a227af385ee6c110be03aa05`。报告提交仅追加本文。原始证据在 `%TEMP%/turnrc-r07b`，下文路径均相对此目录。逐卡运行 `git merge-base --is-ancestor` 均返回 0，见 ancestry.txt，按 R01 至 R06 排列。

## T14 与首轮阻断

旧候选 `c49bfa577d6095d580dddea8b511358a8f6dabed` 的 gateway 52 项通过，但 MultiDeviceGatewayTest 两项在默认和显式 Classic 均失败。第 108 行 asrText 为空，第 176 行缺 cloud_arbiter_received。原日志及 XML 在 `%TEMP%/turnrc-r07/{t14,t14classic}` 和同名 .log。旧版仅模拟三参 chat，未接入新增四参调用。总控重冻结前已停止后续 Android 验证。

新候选追加 6c3991d2，将三个网关场景类和 MeterIT 接入带阶段授权的调用。先跑 Classic 的捕获、下行生命周期、排空、段处理、准入、协调、完成和输出许可，8 类 52/52。再核对 EndToEndGatewayTest、McpEndToEndGatewayTest、MultiDeviceGatewayTest，Classic 和 Omni 分别 2+1+2 全过。见 classic/、omni/ 的 XML 和同名 .log。随机端口与临时数据库，未启动 T14 大负载。

## R01 正式撤权

server/ 共 298/298，其中 R01 280 项，R03/R06 共用 18 项。ProviderAuthorityTest 48 项的 XML 含屏障前后计数。Classic 和 Hybrid 在首个 HTTP 返回前取消、有效取代、断连均为 0 次工具、1 次 HTTP、0 条旧回复，正常对照为 1/2/1。工具已排队时撤权未启动工具，已执行工具后撤权保留该次执行且没有第二次 HTTP。截止时间用例保留仲裁兜底 1 条，模型未继续。另断言新轮仅回复一次、pending 和 owners 清空。相关模型、工具、预算、导航、仲裁及精确实例测试明细见 counts.txt，SegmentPipelineTest 20 项已计入 T14。

## R02 途中编辑

Open、Iflytek 各 127/127（编辑 73、运行时 49、草稿切换 5），领域层 21/21（TripEditor 17、TripEditPolicy 4）。见 app-testOpenDebugUnitTest/、app-testIflytekDebugUnitTest/、navigation-domain-test/。两渠道都跑了进度新鲜或过期与地点有效或无效四格。第 28 秒确认后延迟 2.1 秒，过期时地图适配器零提交、一次反馈。刷新后旧票失效，重新预览和确认只提交一次。包括迟到、重复、换行程、新草稿、驶过站点和确认失效。JVM 使用受控时钟与地图替身，显式 `-PuseIflytekStub=true`。

## R03 与 R06 同源迁移

SkillPlatformV1Test 18/18，含 12 项 migration。SQLite 同源迁移的 umbrella 第 3 版含日期且绑定 maps_weather 时为 weather，calendar 第 3 版为 datetime。核对重复迁移、候选与实际清单、预览、评估、路由及追问。server/ 下该类 XML 的 R03 输出含版本、摘要及判定明细。双工具正反序的生效技能均以 unmappable_active_skill 阻断，缺目录绑定为 dangling_reference，均有具体冲突及 409。歧义草稿只阻断候选，明确 chat 范围保留。未对已迁移历史库做修复。

## R04 端侧优先级

OPS 两组 30/30，连续两次生成均改动 0，git diff 为空。目录 13、业务 11、本地规则 4、端优先 4、云优先 6，见 ops.log、verify.log、write.log。voice-core-test/ 共 7/7，其中 DevicePriorityTest 的独立真值表覆盖跨域、未知、空槽和非空槽及 DeviceCandidate 转换，空槽 navigation.navigate 不能即时执行。

在导航、车窗隔离副本中，分别把辅助函数和生成段的逻辑与放宽为逻辑或。四次 verify 和四次 Kotlin 测试均退出 1。XML 显示 climate.stop_navigation 或 climate.power_on 被误判，分别由辅助函数断言及 priority 断言捕获。生成检查仅拒绝生成段两例，辅助函数在生成段外，靠独立检查捕获。见 results.log、navigation-* 与 window-* 的 diff、日志和 XML。


## R05 新事件与历史样本

- 本候选 `run.ps1 -Mode events` 退出 0，见 meter.log、events/sha.txt、events/ 下的 events、queue、saturation、tool 四份 JSON。新对账器退出 0，fresh.json 的 63 次到达中拒绝 1、移出 1、自然完成 55、中止 6。这里的 63 包含队列等对照，双后端主事件表共 20 行。
- 在新事件副本上独立注入两个负例。classic-CONSUMER 的 usedByConsumer 清零，hybrid-CANCELLED 保持 HTTP failed 却改为 outputAllowed=true、future=ok、output=command。两者均退出 1，日志按事件名定位上述字段，见 meter.exit 与对应同名 .log。Node 对账测试 7/7，见 audit.log。
- 用当前 audit.mjs 只读复算 `%TEMP%/avx15` 的 events、classic、hybrid，历史 SHA 为 95079e7a。63 次到达及 54 格报告与原 report.json 字节一致，SHA-256 为 `31d3bee255965f2fb3d71c37c87670c366e1a06af2810a4b3851d3fd7c84fbb3`，见 history.json、history.hash。未重采负载矩阵，未据此推断生产收益。

## 复核入口与范围

仓库根 PowerShell 7，JDK 21.0.2，Android SDK 位于 `$HOME/code/AutoVoice-handoff-20261114/toolchain/android-sdk`，NDK 26.1.10909125。Gradle 离线，最多两个 worker，定向任务使用 `--rerun`。所有正常 JUnit 用例均无跳过、失败或错误，见 counts.txt（总数、失败、错误、跳过）。

- all.ps1、cards.ps1 和 run.ps1 记录调度与归档。完整可执行命令见 classic.cmd.txt、omni.cmd.txt、server.cmd.txt、android.cmd.txt。前两次分别设置 `AUTOVOICE_SPEECH_BACKEND=classic` 和 `omni`，后两次移除该变量。
- node.ps1、mutate.mjs、negative.ps1 记录 OPS、历史复算和 Kotlin 注入。meter.ps1、mutate.py 记录新采与负例。复跑须另建空目录，将临时脚本复制到新目录，设置 `$d` 指向该目录并同步替换 mutate.mjs 中的 turnrc-r07b。保留原目录只读。

本卡仅签收上述定向项目。full、compat、load 与最终封板由总控另汇。真实 LAB、REL-02 设备矩阵、Open 非桩依赖、真实上游、远端 CI、灰度回退及 T23 授权均未验，不作为发布依据。

# 邀请制 Gate A 本地复验

本轮从交接提交 `c963216090dc76241233251df24edb756699b60d` 开始。范围见[封板计划](fix-plan.md)和[接口契约](contract.md)，[上轮记录](acceptance.md)仅作对照。所有数字来自本轮本地测试。业务测试只使用合成身份、回环服务、临时数据库、测试证书与替身供应商。

**本地 Gate A 通过。** 2026-12-22 在 codex/invite-access 核对 invite-fix 看板，F01 至 F10 全部 INCLUDED。十个任务分支的提交均为验收代码的祖先或其本身，工作树均干净。两个服务端矩阵与 Android 全量分别实跑 57、129、887 个 Gradle 任务。报告提交只增补本文件。

## 交接与验收

| 任务 | 开发基线 | 原提交 | 本地集成 | 验收依据 |
| --- | --- | --- | --- | --- |
| F01 | e2222ca4 | 66f711ee | 119c8eeb | 旧版正文保护断言失败。InviteModelStorageTest 的四次 HTTP 调用中，同一原始 ID 对应的两个成员和一次换机产生三个独立记录，旧设备迟到的 429 回原设备。匿名、原 ID 写入均为零。另验工具、网关与设备关联。 |
| F02 | e2222ca4 | a37644de | f6a866a3 | 旧版 TTS 等待首字节时撤销超过 5 秒，地图 503 重发绕过扣量。InviteGatewayTest、MapStageBoundaryTest 和 NavigationTurnAssemblyTest 检查首字节、音频中途、预览、启动竞争、超时重用 ID 和其他成员隔离。登记操作后才启动，取消底层调用，实际本机句柄归零。 |
| F02 回修 | a37644de | a668da05 | dd4d5ef8 | 首轮 Classic 的 EndToEndGatewayTest 仍模拟旧三参数 TTS 接口。四参数入口执行真实默认准入，再转到原合成替身。未改响应与超时断言，3 项端到端测试通过。 |
| F03 接口 | c9632160 | 4f99d075 | e2222ca4 | 总控契约 30989954。阶段校验、付费预扣、请求归属和取消分离，contracts 127 项与模块边界通过。 |
| F03 | 4f99d075 | f73279bd | 75ffe6da | e47df123 新增 PaidAdmissionTest 旧版 5 项全失败。修复后本地、单次、三轮的收件与两级增量分别为 0、1、3。最后一份并发仅一人通过。失效、写事务失败及站点耗尽零收件。503 自动重发被拦，已失败尝试计一，显式再试再扣一。换机和重开数据库保留用量。 |
| F03 回修 | f73279bd | b7e2270c | 8049b010 | 弱引用连接，保留不可变请求身份。回收或关闭后拒绝新操作，保留 F04 对旅行完成的判定。PendingRetentionTest 原 8 个失败全部恢复。 |
| F04 | e2222ca4 | c1f144d0 | 4af504c0 | TravelAdmissionTest 旧版 7 项中 6 项失败。首个请求未完成时追加 10 次顺序或 100 次并发重放，扣量 11、101 均降至 1，启动与定时器各 1，结束后定时器为零。TravelGuideServiceTest 覆盖额外搜索及生成独立准入、503 与拒绝。 |
| F05 | c9632160 | fb43891b | 2326eafb | 6792d1f3 实测重启后 401。修复后保持 Android 客户端运行，不发语音，事件 401 → 新令牌 200 → 新证明上传 200，SQLite 一条。8 路并发换证成功或失败均只请求一次令牌。覆盖 v1 round、events、v2、音频，拒绝不合规错误、二次恢复、跨代及撤回同意后重发。签名契约 77f83412。 |
| F06 | c9632160 | 4d6c4381 | 9d9b6eca | 旧版允许三种非空配置。TtsInviteConfigTest 验证三种误配均拒绝启动，空地址 Noop 合成成功且转发零，匿名写 401，旧模式模拟两次 401 不影响合成。独立 TTS 进程必须同步打开邀请开关并留空转发地址。 |
| F07 | 119c8eeb | b474ebbb | ac50c521 | 旧版 7 项失败。DeepSeekLlmProviderTest、GatewayBusinessDialogueTest、AsrTurnTraceTest 检查 HTTP、畸形 JSON、缺字段、供应商错误、故障回调、音频及新闻失败。完整异常链、日志、客户端错误、遥测中合成标记命中零，保留受控分类和状态。 |
| F07 回修 | b474ebbb | 62998e25 | efc23361 | 首轮 EvaluationParityTest 发现脱敏后超时分类丢失。重新创建带固定信息的超时异常，不保留原始原因或附加异常。评测和模型共 81 项通过，原分类断言不变。 |
| F07 二次回修 | 62998e25 | 9815e76e | 5ed03665 | 第二轮 Omni 的 StudioTest 检出工具名缺失。仅本地评测显式启用，取本次请求声明中匹配的成功工具名。失败、未声明、普通与邀请遥测均不记录。保留 Studio 原断言，补 3 类记录器 × 3 种执行结果。Studio 与模型 56 项通过。 |
| F08 | 8049b010 | 83a1070f | 86e8da5f | InviteJointWssTest 补齐实际 WSS、HTTP、SQLite 和网关生命周期联合对账。9 项覆盖进行中撤销、启动竞争、空闲、断线恢复、换机、额度耗尽、旅行重放和对照成员。 |
| F09 | ac50c521 | 2f07e915 | 859206ad | 原测试未验证模型和设备同库，旧合成事件缺 level 时 HTTP 200 仍可能零落库。InviteLoopbackTest 核验数据库行、身份和标记，另跑 TtsInviteConfigTest。 |
| F10 | 859206ad → efc23361 → 5ed03665 | 复验，无产品提交 | 5ed03665 | 前两轮暴露的 3 项回归分别回修。以下封板数字仅取第三轮，同一 SHA 在两个独立工作树分别执行。 |

F01 与 F03 的 Operations 构造冲突按方法合并。集成检查覆盖两组共 57 项。扩大到网关全量时，PendingRetentionTest 在取消、替换、超时、断连各含两种新闻开关的 8 项检测出连接保留。已由 F03 回修，最终两套网关均复跑。

## F10 同版结果

验收代码为 `5ed0366582198be630ca432d2fc284afae6411d3`。本文件单独提交，文档 SHA 可用 `git log -1 --format=%H -- docs/invite/fix-acceptance.md` 查询。三个矩阵有交叉用例，分列统计，不跨矩阵相加。

| 检查 | 通过 / 收集 | 跳过 | 证据 |
| --- | ---: | ---: | --- |
| Classic | 902 / 902 | 0 | speech-classic 11、gateway 390、app 501。JaCoCo 行覆盖 5372 / 5824，92.24%，门槛 75%。 |
| Omni | 1873 / 1876 | 3 | 模块边界、全量测试、统一 bootJar。JaCoCo 22 份报告，20597 / 23750，86.72%，门槛 75%。 |
| Android JVM 和双渠道 | 1576 / 1579 | 3 | 全量 XML 复计。三个条件用例均在下方启用输入单跑通过。 |
| Android 边界与原生工具 | 2 / 2，加 33 / 33 | 0 | 导航启动检查 2 项，Linux 原生工具 33 项。引擎、业务、通信、TTS 边界均通过。 |
| Android 与服务端联合补测 | 40 / 40 | 0 | InviteClient 5、InviteLoopback 1、TelemetryClient 23、TelemetryTransport 2、TelemetryUploadDispatcher 9。 |
| 导航回放 | 两渠道各 82 / 82 | 0 | Classic 81 组、Omni 1 组。Iflytek、Open 各自核验提交、帧和设备证据。校验器反向测试 1 / 1。 |

最终同版实跑项目均通过。Omni 未提供 SAFETY_CORPUS 外部语料，CorpusGateTest 条件用例跳过。未启用 VOICE_QUALITY_LOAD=1，QualityLoadTest 和 TelemetryV2LoadTest 各跳过一项专项压测。Android 常规任务不带服务端 JAR 与导航帧，所以跳过 InviteLoopbackTest 和两个渠道的 NavigationWireReplayTest，补测分别提供了所需输入。

- 原流程在两个后端分别覆盖 SqliteInviteStoreTest 5 项、InviteProofServiceTest 7 项、InviteStartupTest 1 项，含并发抢码、重复激活、回滚、授权版本、随机挑战与票据并发消费、重放、过期、换机和撤销。启用后缺配置、明文来源、空服务令牌、零额度和错误代理设置均启动失败。
- 两端分别通过 InviteGatewayTest 11 项、PendingRetentionTest 10 项、PaidAdmissionTest 5 项、TravelAdmissionTest 10 项、InviteModelStorageTest 1 项、EvaluationParityTest 32 项。Omni 另含 InviteTelemetryTest 5 项、TtsInviteConfigTest 5 项和 StudioTest 8 项。
- 9b5cc086 与 6e945139 对应同一 RealtimeChatWireTest.firstPcmSentOnChatReadySurvivesDelayedWriteReceipt。两端各跑一次，收到 chat_ready 立即发送首帧，故意延迟写回执，上游实收 1 次，PCM 内容完全一致。
- 统一包包含 speech-classic、speech-qwen-omni、llm、asr-gateway。app.jar 的 SHA-256 为 `c17785d550f29ef4df7ed737103e12a585da79496ec7055deabb85f3f660b309`。
- Android 行覆盖按 CI 顺序列出实测值与最低要求。核心 82.96% / 70%，对话及业务 76.54% / 70%，引擎 92.27% / 70%，应用 Iflytek 与 Open 各 80.75% / 75%，音频前端 81.83% / 70%，旧前端 77.49% / 70%，讯飞适配器 41.01% / 20%。
- 默认 Debug APK 均通过原生内容校验。逐条解压 Iflytek 173 项、Open 170 项，以 UTF-8、UTF-16LE、UTF-16BE 精确匹配已知旧团队 IP 和本机构建配置的网关、遥测、地图、语音六个键中 5 个不同的非空值，命中 0。仅比较字节并报告计数，未打印配置原值。不能排除未知凭据、拆分或变换编码。两个渠道的 Release 合并清单均为 usesCleartextTraffic=false。应用 Debug lint 各 0 错误、17 警告，涉及依赖、平台兼容性和权限等。构建另提示有 Gradle 9.0 不兼容的弃用功能。
- 复验过程曾遇到本机睡眠导致超时、结果目录占用及应用更新中断，恢复后隔离构建目录并对冲突任务串行重跑。早期测试夹具的 PCM、归属数据已修正。Windows 原生工具测试受符号链接权限和路径语义影响，采用与 CI 一致的 Linux 环境从同版源码重跑。未放宽超时、覆盖率和业务断言。

## 联合验收明细

### F08 撤销与预算

两套矩阵各跑 9 项 InviteJointWssTest。真实回环 WSS、Spring 网关、SQLite 与 HTTP 收件端。测试使用合成授权票据、预置旅行任务、受控导航适配器，真实模型客户端与远端 TTS 客户端连接本机替身。计时起点为撤销事务返回或换机激活返回，终点为观察到客户端关闭和本地释放。下表时间单位为毫秒，每格按“关闭 / 释放”列出。计数取每例结束时的累计值。

| 场景 | Classic | Omni | 成员 / 对照 / 站点 / HTTP 收件 |
| --- | ---: | ---: | ---: |
| 旅行追加 10 条 | 830 / 836 | 761 / 766 | 4 / 1 / 5 / 5 |
| 旅行追加 100 条 | 858 / 864 | 851 / 856 | 4 / 1 / 5 / 5 |
| 启动时撤销 | 3 / 9 | 7 / 7 | 0 / 1 / 1 / 1 |
| 空闲撤销 | 972 / 972 | 976 / 976 | 0 / 1 / 1 / 1 |
| 断线恢复后换机 | 978 / 979 | 975 / 975 | 1 / 1 / 2 / 2 |
| 导航响应挂起 | 939 / 944 | 946 / 953 | 1 / 1 / 2 / 2 |
| TTS 音频中断 | 935 / 942 | 943 / 948 | 1 / 1 / 2 / 2 |
| TTS 首字节前 | 945 / 950 | 945 / 950 | 1 / 1 / 2 / 2 |
| 最后一份额度后拒绝下一轮 | 额度关闭 | 额度关闭 | 4 / 1 / 5 / 5 |

前八例释放时受控调用、生产任务和句柄均为 0，恢复态已清除，拒绝迟到启动，另一成员仍可使用。余额场景先完成 3 轮，第二次对话用掉最后 1 份，工具后的请求没有发出，对照成员再用 1 份。旅行两例也先完成 3 轮，追加重放始终只产生 1 次新出站、1 次启动和 1 个定时器。并发竞争另由 TravelAdmissionTest 检查。

### F09 归属与恢复

Android JVM 客户端经临时证书 HTTPS/WSS 接入同版 app.jar，另用服务端测试类将模型流量限定在本机 HTTP。重启期间保持客户端运行，无语音即恢复，换证 1 次。未认证写入及重放入库均为 0。首次恢复事件 1 条。两个成员复用同一原始 ID，其中一人换机，共 3 组归属，每组各 1 条 vad、llm 和 cloud_arbiter_won。含首次恢复共 4 条 vad、3 条 llm。模型替身依次返回 429、200、200，失败帧、服务端日志和落库事件载荷中合成敏感标记命中均为 0。转发关闭另由 TtsInviteConfigTest 验证。

## 复验方法

Windows 11、OpenJDK 21.0.2、Gradle Wrapper 8.9、Node 24.19.0、Python 3.13.15。服务端与 Android 分别从 AutoVoiceServer、AutoVoice 执行。两个工作树使用相同提交、独立 build 目录，共用一个全新的本地导航证据目录。以下命令省略本地路径。设置 JAVA_HOME、ANDROID_HOME，Gradle 全程离线。

```powershell
# 服务端，Classic 在 F10 树，Omni 在集成树。两边设置 NAV_REPLAY_DIR 指向同一空目录。
$env:AUTOVOICE_SPEECH_BACKEND='classic'
.\gradlew.bat --offline --max-workers=3 --continue --rerun-tasks :speech-classic:test :gateway:test :app:test
$reports='speech-classic','gateway','app' | ForEach-Object { "$_/build/reports/jacoco/test/jacocoTestReport.xml" }
node ../shared/verify-jacoco-coverage.mjs 75 @reports

$env:AUTOVOICE_SPEECH_BACKEND='omni'
.\gradlew.bat --offline --max-workers=3 --continue --rerun-tasks verifyServerModuleBoundaries test :app:bootJar
node ../shared/verify-jacoco-coverage.mjs 75 .
jar tf app/build/libs/app.jar | Select-String '^BOOT-INF/lib/(speech-classic|speech-qwen-omni|llm|asr-gateway).jar$'

# Android 全量，在 F10 树使用默认编译桩，不设置跨工程和回放变量
.\gradlew.bat --offline --max-workers=3 --no-build-cache --rerun-tasks jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary androidDebugLint :app:processIflytekReleaseMainManifest :app:processOpenReleaseMainManifest -PuseIflytekStub=true
python -B tools/native/verify_apk.py iflytek-ci app/build/outputs/apk/iflytek/debug/app-iflytek-debug.apk
python -B tools/native/verify_apk.py open-ci app/build/outputs/apk/open/debug/app-open-debug.apk
# 在 WSL 的临时目录解包同版 tools/native 的 Git 归档，保留 LF
python3 -B -m unittest discover -s tools/native/tests

# Android 补测，在集成树。先生成同版 bootJar 和 app 测试类，详见 operations.md
$env:AUTOVOICE_LOCAL_INVITE_JAR=(Resolve-Path ../AutoVoiceServer/app/build/libs/app.jar).Path
.\gradlew.bat --offline --max-workers=2 :common:test --tests '*InviteLoopbackTest' --tests '*InviteClientTest' --tests '*TelemetryUploadDispatcherTest' --tests '*TelemetryClientTest' --tests '*TelemetryTransportTest' --rerun -x :common:jacocoTestReport -PuseIflytekStub=true

# 先复制一套仅含 manifest.json、expected.json、frames.jsonl 的原始证据。两个渠道各用一套。
$env:NAV_REPLAY_COMMIT=git rev-parse HEAD
node --test ../shared/verify-navigation-replay.test.mjs
.\gradlew.bat --offline --max-workers=2 :app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun -PuseIflytekStub=true
node ../shared/verify-navigation-replay.mjs "$env:NAV_REPLAY_DIR"
# 将 NAV_REPLAY_DIR 指向未回放的副本
.\gradlew.bat --offline --max-workers=2 :app:testOpenDebugUnitTest --tests '*NavigationWireReplayTest' --rerun -PuseIflytekStub=true
node ../shared/verify-navigation-replay.mjs "$env:NAV_REPLAY_DIR"
```

Android 八组覆盖以 [CI 的模块清单和原门槛](../../.github/workflows/ci.yml) 逐组调用 `node ../shared/verify-jacoco-coverage.mjs <门槛> <该组 XML...>`。跨工程补测与覆盖统计使用独立工作树，避免筛选测试覆盖全量报告。证据位置为对应模块 `build/test-results/`、`build/reports/jacoco/`、应用 `build/outputs/apk/`、`build/reports/lint-results-*` 和 `build/intermediates/merged_manifest/`。回环测试中只读取脱敏汇总。原始日志、数据库、证书和 APK 均不入库。

## 范围与遗留项

- 本地释放只证明受控调用已取消、任务已清理。不能保证外部服务停止计费。MCP 按调用边界计数，供应商内部重试和实付金额不可由预算单位推断。已预扣的失败和取消保留用量，真实费用阈值仍需另行校准。
- 保留首帧架构和既有候选策略。真实 SDK、真机、正式签名、生产 TLS 与代理、备份回滚、线上密钥与发布链均未验证。F11 和 F12 留待另行授权。本批没有合入 dev、推送、创建 PR、部署、访问现网、真实付费调用、换密、装机或发布。

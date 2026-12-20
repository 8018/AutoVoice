# turnrc full · R07 本地验收

2026-12-20 UTC+8 · `codex/turnrc-full` · [封板条件](../superpowers/plans/2026-12-20-turn-lifecycle/closeout.md) · [验收册 §5](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)

唯一被测提交 `7f40dbb1b8b74a89a227af385ee6c110be03aa05`。本报告单独提交。**本地全量复跑通过。带插桩的冷启动预算测试有时序风险，Open 非桩依赖仍阻断发布。** 证据根目录为本机 `%TEMP%/turnrc-full`，保留 SHA、同名 .cmd（提交、目录、参数）、.log、.exit、JUnit 和 JaCoCo XML、录制及包。使用 Windows、JDK 21.0.2、Node 24.19.0、npm 11.17.0、Android SDK（AutoVoice-handoff-20261114/toolchain/android-sdk）、NDK 26.1.10909125。Gradle 均使用 Wrapper 和 `--offline --max-workers=2 --no-watch-fs --no-build-cache`。全量测试与 lint 加 `--rerun-tasks --continue`。未调预算、断言或覆盖率门槛。

## 共享契约和本机 CI

复核入口为 aux.ps1、node.ps1、ci.sh，均在新目录运行。

- shared 下 `npm ci --offline`、`npm test` 通过。仓库根运行 `node shared/validate-fixtures.mjs`、`node shared/verify-operations-consistency.mjs`（操作 13 项，业务 11、端优先 4、云优先 6）、`node --test shared/generate-operations.test.mjs`（15/15）、`node shared/generate-operations.mjs --check`（零变动）。证据为 npmci、shared、fixtures、consistency、ops、generate。
- navtest 1/1，qa 含 scenarios 合计 29/29。catalog 的 268 项只校验定义。schema 通过，tel 4/4。
- 同 SHA 的 LF 归档在 WSL 执行 `python3 -B -m unittest discover -s tools/native/tests`，native 33/33。deploy 的 shell 语法、工作流、SKILL_MANAGER_URL、模拟分片上传与续传通过。未连接部署目标。
- nlu 6/7，缺离线模型跳过 test_real_cpu_model。dev 3/4，test_python36_online_backup 要求 Linux SQLite。跳过均未计通过。


## 服务端与真实 handler

AutoVoiceServer 内按表设置 AUTOVOICE_SPEECH_BACKEND。验收册 Classic 组为 `:speech-classic:test :gateway:test :app:test`，全模块为 `verifyServerModuleBoundaries test :app:bootJar`。每轮执行 `node ../shared/verify-jacoco-coverage.mjs 75 .`，见 server.ps1、extra.ps1、recheck.ps1 及 *-cov.log。统计由 count.py 汇总，顺序为通过 / 失败 / 跳过。

| 证据 | 后端和范围 | JUnit | 行覆盖率 |
|---|---|---|---|
| classic | Classic 验收册组 | 674 / 0 / 0 | 4521/4939，91.54% |
| omni | Omni 全模块 | 1666 / 0 / 3 | 19277/22391，86.09% |
| classicAll | Classic 追加全模块首跑 | 1745 / 1 / 3 | 失败模块未更新 XML，85.54% 混有旧报告，不采用 |
| classicAll2 | Classic 全模块复跑，独立 --project-cache-dir | 1746 / 0 / 3 | 19268/22391，86.05% |

全模块每轮跳过 CorpusGateTest 的外部语料（未提供 SAFETY_CORPUS）、QualityLoadTest 和 TelemetryV2LoadTest（未开 VOICE_QUALITY_LOAD）。Omni 与 Android lint 错开。Classic 复跑期间出现 McpTransport 异步关闭连接警告，见 classicAll2.log。

SC 独立执行 `:gateway:test --tests com.autovoice.server.gateway.GatewayProtocolConformanceTest --rerun`，1/1。仓库根执行 `node shared/validate-protocol-conformance.mjs AutoVoiceServer/gateway/build/protocol-recordings`，新录制 13/13，篡改拒绝 9/9。见 sc、protocol 和 protocol/。

## 预算组单列

工具链为 extra.ps1、diag.ps1、control.ps1，用 `:agent-loop:test --rerun` 加 `--tests '*.AgentLoopTest'`、`--tests '*.ExecutionBudgetTest'` 分别或共同选择。定向轮次设 omni。见同名日志和目录内 XML。以下失败均保留。

| 证据 | JaCoCo | 结果 |
|---|---|---|
| omni | 开 | 两类 6/6，AgentLoopTest 先执行，耗时 0.596 s |
| AgentLoopTest、ExecutionBudgetTest | 开 | 分别 1/1、4/5，前者 0.695 s |
| parallel | 开 | 5/6，parallel.gradle 起两个 Gradle executor，但方法时间无重叠，不计并发通过 |
| classicAll | 开 | 两类 5/6，预算用例先执行，随后 AgentLoopTest 0.004 s |
| classicAll2 | 开 | 两类 6/6，AgentLoopTest 先执行 0.621 s，串行工具超时用例 0.307 s |
| cold、single2、pair | 开 | 分别 4/5、4/5、5/6，冷启动跟踪、复跑、同进程双类 |
| concurrent | 开 | 5/6，两个方法同在 1797766278757 ms 开始，分别耗时 598、2360 ms |
| ctrl-bareAgent、ctrl-bareBudget | 关 | 分别 1/1、5/5，关键方法耗时 176、332 ms |
| ctrl-bareconcurrent | 关 | 6/6，两个方法同在 1797766328038 ms 开始，分别耗时 228、334 ms |
| ctrl-barecold | 关 | 跟踪复验 5/5 |

concurrent.gradle 与 control.gradle 用 JUnit 类并发、方法串行、固定并行度 2，起止见日志 BUDGET。后者仅在 agent-loop 测试任务禁用 JaCoCo 插桩，独立诊断不计覆盖率。最初 bare*.log 错把项目扩展当任务扩展，配置即失败，目录中的旧 XML 无效，修正后另存 ctrl-*。

AgentLoopTest:49–51 的 1000 ms 流程完成，返回 done、模型调用两次、工具结果 42。上表失败均为 ExecutionBudgetTest.serialToolTimeoutDoesNotStartNextOperation。105 行已捕获超时，106 行在 2 秒内没等到 get_place 的中断信号，**107 行零写入断言未执行**。通过轮次实际执行到 107 行，set_destination 写入数为 0。首轮失败本身不能证明发生写入。

用 `-Xlog:class+init=info:stdout:uptimemillis,tid` 观察进程内毫秒。cold.log 中 ExecutionBudget 于 1899 初始化，工作线程 14288 在 1952 初始化 AgentToolCall，2134 初始化其静态 ObjectMapper。主线程 2205 已触发 TimeoutException，工作线程到 2547 仍在初始化 Jackson SerializerFactoryConfig。AgentLoop:86 先构造调用再走 98 行执行器，300 ms 包括该冷启动开销，工具尚未进入等待就可能被取消。ctrl-barecold.log 对应时间为 1072、1083、1108、1377，SerializerFactoryConfig 在 1235 已初始化，1378 观察到 InterruptedException。两组原始断言和预算相同。证据支持插桩与类初始化顺序相关的时序风险，跟踪本身也有开销，不能据此量化线上延迟。

## 导航回放与 Android

- 服务端设 `NAV_REPLAY_COMMIT` 为冻结 SHA，`NAV_REPLAY_DIR` 指向新建空 nav。NavigationReplayCapture 使用真实 VoiceGatewayHandler，分别走 ClassicBackendConfig 和 OmniBackendConfig，受控 ASR、模型和动作依赖。SpeechBackendSelectionTest 检查 ClassicOnlineSpeechProvider 和 HybridBusinessChatSpeechProvider。录制 Classic 78 项 navigation_proposal_v1 加 3 项 legacy，Omni 1 项 legacy。check.py 校验 82 个索引键、manifest 提交和规范化索引摘要、frames.jsonl 与 expected.json 哈希。记录在 inputs.log 和 inputs.json。
- mobile.ps1、full.ps1 在 AutoVoice 下执行 `jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary -PuseIflytekStub=true`。android-ok 503 个任务执行成功，含 verifyNavigationLaunchBoundary。225 份 JUnit XML，1689/1689，零跳过。
- iflytek、open、focused 起始各有 246 个同源文件。用 `--init-script open.gradle` 仅对 Open 单测切换目录。两渠道 NavigationWireReplayTest 各 83/83，另以 `:app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun -PuseIflytekStub=true` 重跑 83/83（focusedXML）。`node ../shared/verify-navigation-replay.mjs <目录>` 三轮均 82/82 且提交号匹配，每份新增 82 个输出，输入未变。见 ok-*-verify、final-match。
- 额外全模块录制 navClassic、navClassic2 未替换冻结输入。artifacts.py 严格字节比较失败，每轮 67 份 frames 及对应 manifest 不同。compare.py 核对各自原始摘要与 expected，按每例首次出现顺序映射 UUID 和 64 位十六进制标识，保留重复引用、数组和帧顺序，忽略对象键顺序后各 81/81 一致。见 diff.py、compare.log。
- ok-cov1 至 ok-cov8 按 ci.yml 279–302 行运行。JVM 82.46%、业务 76.25%、引擎 92.44%（各 ≥70%），Iflytek 82.29%、Open 82.27%（各 ≥75%），前端 81.83%、旧前端 77.49%（各 ≥70%），适配器 41.01%（≥20%）。
- lint.ps1 运行 `androidDebugLint :app:processIflytekReleaseMainManifest :app:processOpenReleaseMainManifest -PuseIflytekStub=true`。688 个任务通过，Iflytek.xml、Open.xml 均含 `usesCleartextTraffic="false"`。

## 包与发布限制

prep.ps1 将同 SHA 的 AutoVoice、shared 归档至 r/，仅复制本机主仓忽略的 AIKit.aar 与 AIKit-wake.aar，源和副本 SHA-256 一致，见 vendor.txt。real.ps1 以 `:app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=false` 构建，362 个任务通过。对四包运行 `python -B tools/native/verify_apk.py <渠道>-<ci或real> <APK>`。见 ok-*-ci、iflytek-real、open-real。

三份 bootJar 均含 speech-classic、speech-qwen-omni、llm、asr-gateway，见 packages.txt。

| 文件 | SHA-256 | 结果 |
|---|---|---|
| app.jar | `07c2d0ea29a268a7899f00ec014d93705cea2acfd89a1bcdbc6041d1c3b2b4b3` | Omni 全量通过 |
| classic.jar | `48f1fe0a270d102e82669fbdeaa445c47ce2b04811b2d7c5db654fdaed78e5e0` | Classic 首轮已打包，测试失败 |
| classic2.jar | `5252e67de3c4557a6b11d2f8dcc6296173d177b5561a9302997a2617bc5342a8` | Classic 复跑通过 |
| iflytek-ci.apk | `b2a2fe7d27d91ec402f5269713b94a9cc18ae3a59843405fec77c7bbc440474d` | 布局通过 |
| iflytek-real.apk | `3469f4ff19ef721b35d220c3b60867398fa264add12f30805ee6971a91880862` | 布局通过 |
| open-ci.apk | `fb9f1f78054238f1f8bd6a6908897f6e5481f5734c61fa981043a1a1a1354dbd` | 布局通过 |
| open-real.apk | `972bb28a758393c3442aa2579a5f80231cfe92005afe2dc6b6eb8af72ce2962b` | 布局失败 |

**Open 非桩布局检查退出 1**。arm64-v8a 缺 libautovoice_frontend_jni.so、libonnxruntime.so、libsherpa-onnx-jni.so，与 turnpost-full 一致。native-lock.json 含 candidate-unverified 来源，未补入诊断库。Iflytek 布局通过只证明包结构。

本卡覆盖本地 FULL、SC、OPS、NAV 和 REL-01。兼容与负载另卡。未验真实 LAB、REL-02 设备四格、真实引擎与上游、可信 Open 生产依赖、远端 CI、灰度和回退。未执行 T23、合并、推送或部署。

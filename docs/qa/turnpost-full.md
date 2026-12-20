# turnpost full · T18–T21 本地集成复验

2026-12-20 UTC+8 · codex/turnpost-full · [T22](turn-lifecycle-t22.md) · [命令组 §5](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)

**本卡本地主门禁复验通过。Open 非桩包布局失败，生产依赖未验证，禁止据此放量。** 重构建于 18:13:44 前结束。

唯一实现为 `2f98cac439b31d989a596db212d79da18c681daf`。报告在测试结束后单独提交。以下路径相对本机 `%TEMP%/tp-full`，留存 SHA、各步同名 .cmd（含 SHA、目录与参数）、.log、.exit、各轮 JUnit 和 JaCoCo XML。使用 Windows、JDK 21.0.2、Node 22.24.0、指定 Android SDK 34 和 NDK 26.1.10909125。Gradle Wrapper 均加 `--offline --max-workers=2 --no-watch-fs --no-build-cache`，全量与 lint 加 `--rerun-tasks --continue`。未改实现、阈值或测试时限。

## 服务端 FULL 和 SC

在 AutoVoiceServer 按行设置 AUTOVOICE_SPEECH_BACKEND，分别执行下列任务。每轮随即运行 `node ../shared/verify-jacoco-coverage.mjs 75 .`，归档 XML 后再进入下一轮。统计顺序为通过、失败、跳过。

| 证据 | 任务 | JUnit | 行覆盖率 |
|---|---|---|---|
| classic | `:speech-classic:test :gateway:test :app:test` | 641 / 0 / 0 | 4510/4929，91.50% |
| omni 首轮 FAIL | `verifyServerModuleBoundaries test :app:bootJar` | 1615 / 2 / 3 | 18959/22061，85.94%，仅当轮 21 份报告 |
| omni2 | 同上 | 1617 / 0 / 3 | 19188/22336，85.91%，22 份报告 |

首轮与 Android lint 并行。AgentLoopTest:49 在 1000 ms 预算内未等到结果，FutureTask.get 超时，JUnit 用时 1.024 s。ExecutionBudgetTest:78 在 300 ms 工具预算后等待 2 秒未观察到中断，未执行后续零写断言。与 T22 的 47d58f9 相比 agent-loop 无差异。lint 与 SC 结束后独立重跑整组 Omni，原参数和断言不变，输出另存 nav2。AgentLoopTest 用时 0.355 s。结果与并发时序敏感相符，无法仅凭复跑证明唯一原因。保留 omni.log 与 omni/agent-loop 下原始失败。

SC 单独运行 `:gateway:test --tests com.autovoice.server.gateway.GatewayProtocolConformanceTest --rerun`，JUnit 1/1。根目录 `node shared/validate-protocol-conformance.mjs AutoVoiceServer/gateway/build/protocol-recordings` 比对新录制与提交版本，13/13 场景通过，9/9 篡改被拒。见 sc、protocol 及 protocol/。

## 共享契约与 CI

- shared 下 `npm ci --offline` 和 `npm test` 通过。根目录 node 执行 shared 下 validate-fixtures、verify-operations-consistency（13 个操作）、`--test shared/generate-operations.test.mjs`（15/15）、`shared/generate-operations.mjs --check`（0 变动）。见 npmci、shared、fixtures、consistency、ops、generate。
- 导航校验器自测 1/1，QA 和 scenarios.test.mjs 合计 29/29。catalog 的 268 项仅定义有效。遥测 schema 检查及 4/4 通过。见 node.ps1 和各步日志。
- WSL 运行同一提交的 LF 归档，原生工具 `python3 -B -m unittest discover -s tools/native/tests` 33/33。ci.sh 中脚本语法、verify-deploy-workflows、SKILL_MANAGER_URL、模拟分片上传与续传通过。见 native、deploy。未连接部署目标。
- AutoVoice 下 `androidDebugLint :app:processIflytekReleaseMainManifest :app:processOpenReleaseMainManifest -PuseIflytekStub=true` 688 个任务执行通过，Iflytek.xml、Open.xml 均有 `usesCleartextTraffic="false"`。见 lint。

## NAV 与 Android FULL

- `NAV_REPLAY_COMMIT` 为完整冻结 SHA，`NAV_REPLAY_DIR` 初始为空。服务端 NavigationWireReplayTest 在 classic 为 81 项（78 navigation_proposal_v1、3 legacy），omni 为 1 项（A07/voice legacy）。check.py 按 82 个索引键校验 manifest 提交号、规范化索引摘要、frames.jsonl 和 expected.json 原始摘要。Omni 复跑使用另一目录，仅预置 Classic 输入，match.py 复核全部 246 文件逐字节一致。inputs.json 记录逐文件摘要。
- 分别复制到 iflytek、open、focused，启动前各只有 246 个输入。open.gradle 仅为 `:app:testOpenDebugUnitTest` 切换 NAV_REPLAY_DIR。首次临时 launch.ps1 沿用服务端工作目录，短选项 -I 又被 PowerShell 绑定到 id，Android 全量未启动。留存该次错目录的 android/（服务端 XML）、cov1–8、两渠道 -ci 与 -verify、focused 与 focused-verify 失败日志，均不作验收。核对三份输入未写入输出，回到仓库根并改用 --init-script 后执行 full.ps1。
- 在 AutoVoice 下运行 `jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary -PuseIflytekStub=true`。503 个任务全部执行，224 份 JUnit XML 合计 1672/1672，零跳过。四边界及 NavigationLaunchBoundary 均通过。见 android-ok、count.txt。
- 两渠道 NavigationWireReplayTest 各 83 项，其中回放各 82 项。第三份输入执行 `:app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun -PuseIflytekStub=true`。分别运行 `node ../shared/verify-navigation-replay.mjs <目录>`，三次均 82/82 且返回完整冻结 SHA。每份新增 82 个输出，输入摘要不变。见 ok-{iflytek,open,focused}-verify、final-match.txt。
- 按 ci.yml 第 279–302 行原命令运行 verify-jacoco-coverage.mjs，见 ok-cov1 至 ok-cov8。JVM 82.42%、业务 76.25%、引擎 92.44%（各 ≥70%），app Iflytek 82.11%、Open 82.13%（各 ≥75%），前端 81.83%、旧前端 77.49%（各 ≥70%），适配器 41.01%（≥20%）。

## 构建物与来源

Omni 两轮 bootJar 均查得 speech-classic、speech-qwen-omni、llm、asr-gateway 四个内嵌 JAR（libs.txt、libs2.txt）。非桩使用 prep.ps1 以 git archive 提取同版 AutoVoice 与 shared 到 r/，仅添加主仓本机忽略的 engine/adapter-iflytek/libs 下两份厂商文件。vendor.txt 记录来源与复制后相同的 SHA-256。AIKit.aar 为 `48b87c9952246abcc46b43781fcb2fbe36cf7bae964c2c5bc1a602868d4e43a2`，AIKit-wake.aar 为 `5f089666bb7bb9683832452113766ed9f36ff35776591e8c54a3a2dc1038cd9f`。执行 `:app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=false`。四包分别用 `python -B tools/native/verify_apk.py <渠道>-<ci或real> <APK>` 检查。

| 文件 | SHA-256 | 结果 |
|---|---|---|
| app.jar | `cc0280448796d8b5baf0d06e8acaa8b0ad8d3c2773597f1eac84f0f3e145eb58` | 首轮装配通过，全量测试失败 |
| app2.jar | `594ead95e3cde4bcbc8f02b6ca581825344a029724339d487e21522d84856c9d` | 复跑通过 |
| iflytek-ci.apk | `cdfb6acfeb9e59292ac70b0c06d2bc0a781d98997ac7e1e4b4f1f165b5007c57` | 构建及布局通过 |
| open-ci.apk | `17e5ba6f0c3c11d2a76410ce43e0b1762c79f7543bc3fa3141352faa55a475db` | 构建及布局通过 |
| iflytek-real.apk | `985f20752841c00bdcf3f0428dd0724b192bdbf368c09c32682b0f6a2d45f9fb` | 构建及布局通过 |
| open-real.apk | `96cd0b80de0b9e0c70e1ef9cdf58073f8bf7fe964ec61439846ca99997863fa1` | 构建通过，布局 FAIL |

## 失败、阻断和未执行

- 非桩双渠道均执行 VendorAar 校验，构建通过。open-real.log 退出 1，arm64-v8a 缺 libautovoice_frontend_jni.so、libonnxruntime.so、libsherpa-onnx-jni.so，与 T22 仅补 AAR 的结果相同。native-lock.json 源状态为 candidate-unverified。可信生产库验证阻断，未注入诊断库。Iflytek 布局通过仅证明包结构。桩包检查见 ok-iflytek-ci、ok-open-ci。
- Omni 两轮各跳过 CorpusGateTest 外部语料（未提供 SAFETY_CORPUS）、QualityLoadTest 与 TelemetryV2LoadTest（未开启 VOICE_QUALITY_LOAD）。附加 NLU 6/7，test_real_cpu_model 缺离线模型。dev 维护 3/4，test_python36_online_backup 要求 Linux SQLite。跳过均未计通过。
- 本卡只覆盖本地 FULL、SC、NAV、REL-01。未跑远端 CI、生产上游、安装、部署或回退。兼容与负载另卡，REL-02 设备四格由总控单列。无实车或真实引擎运行结论。

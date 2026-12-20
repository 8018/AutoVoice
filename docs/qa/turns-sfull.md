# turns · S06 本机全量验收

2026-12-20（UTC+8） · codex/turns-sfull · [冻结条件](../superpowers/plans/2026-12-20-turn-lifecycle/final-gates.md) · [参照流程](turnrc-full.md)

**端云全量、预算组、协议、回放和桩包通过。Open 非桩布局失败，仍阻断发布。** 47 项命令中 46 项退出 0，open-real 退出 1。

唯一受测 SHA 为 `b471289e58109e0d82f250493d15854edaa01849`。报告另提。原始证据在本机 `%TEMP%/turns-sfull`，各步骤同名 .cmd 记录 SHA、目录和参数，.exit 和 .log 记录退出码和输出。JUnit、JaCoCo XML 按轮次归档。Windows、JDK 21.0.2、Node 24.19.0、npm 11.17.0、Android SDK 位于 AutoVoice-handoff-20261114/toolchain/android-sdk，NDK 26.1.10909125。Gradle Wrapper 统一用 `--offline --max-workers=2 --no-watch-fs --no-build-cache`，全量测试和 lint 追加 `--rerun-tasks --continue`。未更改代码、开关默认值或阈值。

## 共享契约与本机 CI

- aux.ps1、node.ps1 在 shared 执行 `npm ci --offline` 和 `npm test`，根目录运行 fixtures、consistency、ops、generate。13 项操作一致，生成器测试 15/15，生成物 --check 无差异。navtest 1/1，qa 含 scenarios 29/29。catalog 268 项仅验证定义。schema 通过，tel 4/4。
- ci.sh 从冻结 SHA 的 LF 归档执行 shell 语法、工作流、SKILL_MANAGER_URL 和模拟分片上传续传，deploy 通过，未连接部署主机。WSL 执行 `python3 -B -m unittest discover -s tools/native/tests`，native 33/33。
- nlu 通过 6/7，离线模型未构建跳过 test_real_cpu_model。dev 通过 3/4，test_python36_online_backup 依赖 Linux SQLite。跳过均单列。

## 双后端与协议

server.ps1、extra.ps1 在 AutoVoiceServer 设置 AUTOVOICE_SPEECH_BACKEND。Classic 验收组执行 `:speech-classic:test :gateway:test :app:test`，两后端全模块分别执行 `verifyServerModuleBoundaries test :app:bootJar`。逐轮运行 `node ../shared/verify-jacoco-coverage.mjs 75 .`。见各轮 -cov.log 和 count.log。

| 轮次 | 通过 | 失败或错误 | 跳过 | 行覆盖率 |
|---|---:|---:|---:|---:|
| classic 验收组 | 747 | 0 | 0 | 4526/4945 (91.53%) |
| omni 全模块 | 1765 | 0 | 3 | 19429/22521 (86.27%) |
| classicAll 全模块 | 1845 | 0 | 3 | 19429/22521 (86.27%) |

全模块各 22 份覆盖率报告，均通过模块边界。两轮均未提供 SAFETY_CORPUS，跳过 CorpusGateTest.externalAcceptance，未设 VOICE_QUALITY_LOAD，跳过 QualityLoadTest 和 TelemetryV2LoadTest。负载另卡。

sc 运行 `:gateway:test --tests com.autovoice.server.gateway.GatewayProtocolConformanceTest --rerun`，通过 1/1。根目录 `node shared/validate-protocol-conformance.mjs AutoVoiceServer/gateway/build/protocol-recordings` 对比新录制和仓内基准，13/13 匹配，9/9 篡改拒绝。见 protocol.log、protocol/、根目录 TEST-*ConformanceTest.xml。

### 预算组

两轮全模块均保留 JaCoCo、300 ms 工具预算和 1000 ms 主流程预算。复核各轮 agent-loop/build/test-results/test 下 AgentLoopTest 和 ExecutionBudgetTest XML。下表为 JUnit 方法耗时，含夹具及收尾。

| 轮次 | 通过 | 主流程 | 进入前超时 | 进入后超时 |
|---|---:|---:|---:|---:|
| omni | 7/7 | 289 ms | 309 ms | 316 ms |
| classicAll | 7/7 | 387 ms | 309 ms | 325 ms |

两轮 system-out 均记录 before-entry 的 entered=false、interrupted=false，after-entry 的 entered=true、interrupted=true。四条记录均 terminated=true、secondEntries=0、writes=0。独立冷启动和并发由 s06 复核。

## 录制与 Android

设置 NAV_REPLAY_COMMIT 为受测 SHA，NAV_REPLAY_DIR 指向空 nav，NavigationReplayCapture 经真实 VoiceGatewayHandler、两后端配置和受控 ASR、模型及动作依赖，采集 Classic 的 78 项 navigation_proposal_v1 和 3 项 legacy、Omni 的 1 项 legacy。check.py 核对 82 个索引键、manifest 提交、规范化索引及 frames.jsonl、expected.json 摘要。inputs.json 留存文件哈希。iflytek、open、focused 各复制 246 份同源文件。追加全量录制另存 navClassic，按字节比较有 67 份 frames 及对应 manifest 不同（rawdiff.txt），compare.py 校验各自摘要及 expected 一致，按首次出现顺序映射 UUID 和 64 位十六进制标识，保留重复引用和帧序、忽略对象键序，81/81 一致。

mobile.ps1、full.ps1 在 AutoVoice 执行 `jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary -PuseIflytekStub=true`。open.gradle 只将 Open 单测指向独立录制目录。android-ok 503 个任务执行成功，含 verifyNavigationLaunchBoundary，225 份 XML 共 1689/1689，无跳过。

两渠道 NavigationWireReplayTest 各 83/83，另跑 `:app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun -PuseIflytekStub=true`，focusedXML 83/83。三轮分别执行 `node ../shared/verify-navigation-replay.mjs <目录>`，均 82/82 且 SHA 匹配。每轮新增 82 个输出，输入摘要不变，见 ok-*-verify 和 final-match。

按 ci.yml 第 279–302 行运行 ok-cov1 至 ok-cov8。JVM 82.46%、业务 76.25%、引擎 92.44%（各 ≥70%），Iflytek 82.27%、Open 82.29%（各 ≥75%），前端 81.83%、旧前端 77.49%（各 ≥70%），适配器 41.01%（≥20%）。

lint.ps1 执行 `androidDebugLint :app:processIflytekReleaseMainManifest :app:processOpenReleaseMainManifest -PuseIflytekStub=true`，688 个任务通过。lint/ 保留各模块 XML，仍有 Warning 和 Information。Iflytek.xml、Open.xml 第 69 行均为 `android:usesCleartextTraffic="false"`。

## 包布局与发布限制

prep.ps1 从冻结提交归档 AutoVoice 和 shared 到 r/，只读复制主仓忽略的 AIKit.aar 和 AIKit-wake.aar，源与副本 SHA-256 分别一致（vendor.txt）。real.ps1 在归档内执行 `:app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=false`。桩和非桩四包均运行 `python -B tools/native/verify_apk.py <渠道>-<ci或real> <APK>`。详见 ok-*-ci、*-real 及 packages.log。

非桩构建 362 个任务通过。两份 bootJar 都含 speech-classic、speech-qwen-omni、llm、asr-gateway。

| 文件 | SHA-256 | 结果 |
|---|---|---|
| app.jar | `2b03400114425e049d8c9c1ed8921442eeb27604c1fc8adbcc7652388c61d6fd` | Omni 全量通过 |
| classic.jar | `95a87338d9fc8586e3201b73c1145bc68cd3319c1312debda71b1accf3445238` | Classic 全量通过 |
| iflytek-ci.apk | `9adf9cf9a9a75f857b100aa9e6e025debab6bbc0cb73d197f321caa0681c6003` | 桩布局通过 |
| iflytek-real.apk | `091a7624240a3ba23906f66e8d794854b9014f5325239b8031abf2cbcbc0e41f` | 非桩布局通过 |
| open-ci.apk | `7ad5472034d487e876db027a6871464b3b0e1be33505c94370f199ae20a8b9ef` | 桩布局通过 |
| open-real.apk | `5c81a7c9a980e65fa05d5b76dd551d05503570de258ce24b7a15941b3e4ec8c7` | 非桩布局失败 |

**Open 非桩布局退出 1**。open-real.log 显示 arm64-v8a 缺 libautovoice_frontend_jni.so、libonnxruntime.so 和 libsherpa-onnx-jni.so，与 turnrc-full 一致。未补入诊断库。Iflytek 布局通过只证明包结构。

本卡仅覆盖本机隔离测试。独立预算并发、逐卡复验、兼容、负载、历史数据由其他卡汇报。未验可信 Open 生产依赖、外部语料、真实 LAB、REL-02 设备四格、真实引擎及上游、远端 CI、自动部署、灰度与回退。未执行 T23、合并、推送或部署。

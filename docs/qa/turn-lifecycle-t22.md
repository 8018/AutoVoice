# turn1220 · T22 本机集成验收

2026-12-20（UTC+8） · 主责 T22 · [验收册](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md) · [T01 口径](turn-lifecycle-acceptance.md)

**禁止放量。** 本机必测代码门禁通过，Open 非桩 Debug 补入诊断库后通过布局验证。生产库未验证，REL-02 四格均未验。远端 CI、生产上游、实际升级占比、部署及回退演练均未执行。

| 对象 | 固定版本 |
|---|---|
| 新端和新云 | `47d58f9f2b3201d34f070dad4f130be5728a4fa3`（下称 N，报告提交不参与构建） |
| 旧端和旧云 | `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`（O，兼容对照和回退评估基线，未确认线上版本） |
| T14 长压测与首次失败 | `c6b9f134871fb84ed33031fa48a1ed67aa791175`（P） |
| 网关契约 | JSON Schema 2020-12，`shared/contracts/gateway-messages.schema.json` 的 Git blob 内容 SHA-256 为 `8da4c9677b891ceb053aa0de4fdb9aaaa74c523a0caf4c31a3ad97154390c04b`。端云默认关闭 `turn_terminal_v1`，仅首个 hello 申请且 ready 回显后使用 |
| 环境 | Windows、JDK 21.0.2、Node 22.24.0、Android 34、NDK 26.1.10909125、CMake 3.22.1。仅合成回环与 JVM，无设备 |

## 失败与重测

P 的 Classic / Omni 各两次出现同样 5 项失败。握手将 ready 交给连接写入器后即可返回。BusinessDialogueAssemblyTest:57 同步遍历跨线程 ArrayList，能力判断为假。NavigationTurnAssemblyTest:118 四组参数立即 remove 空队列，抛 NoSuchElementException。N 仅改这两个测试，限时 7 秒取首帧，要求非空且类型为 ready，遇 error 即失败。保留能力、业务、导航断言，并校验途经点回复类型。两个后端分别执行 `:app:test --tests '*BusinessDialogueAssemblyTest' --tests '*NavigationTurnAssemblyTest' --rerun`，各 36/36，零跳过。证据为 P 的 `{classic,omni}{,-2}.log` 与 N 的 `target-{classic,omni}/`。

## REL-01 · 本地门禁

以下证据名相对本机 N 归档，P 另存。按验收册 §5 运行 FULL、SC、NAV，Gradle 使用 `--offline --max-workers=2 --no-watch-fs --no-build-cache`，全量加 `--rerun-tasks --continue` 收齐失败。两次服务端运行按后端分别归档 JUnit，设置 AUTOVOICE_SPEECH_BACKEND。Android 仅用临时 Gradle 初始化脚本为 Open 指向独立录制副本。

| 用例 | 实测与证据 | 结果 |
|---|---|---|
| FULL Classic | `:speech-classic:test :gateway:test :app:test`，507/507，零跳过，JaCoCo 4132/4567 行（90.48%）。`classic-*/`、`classic.cov` | PASS |
| FULL Omni | `verifyServerModuleBoundaries test :app:bootJar`，1477 项中通过 1474、失败 0、跳过 3，JaCoCo 18785/21937 行（85.63%）。`omni-*/`、`omni.cov`。两后端线阈值均为 75% | 命令 PASS，跳过见下 |
| SC | `:gateway:test --tests '*GatewayProtocolConformanceTest' --rerun` 及 validate-protocol-conformance.mjs 对新录制校验，11/11，篡改拒绝 7/7。`sc.log`、`protocol.log` | PASS |
| 契约与 QA | shared 离线 npm ci、npm test、validate-fixtures、verify-operations-consistency、导航校验器自测 1/1、QA 与 BASE-01 合计 26/26。导航目录 268 项只校验定义。`shared.log`、`node.log` | PASS |
| NAV | 82 个 manifest 均为 N，核验规范化索引、frames 和 expected 摘要。Classic 81（78 个 navigation_proposal_v1，3 个 legacy），Omni 1（legacy）。每份输入仅含三种文件共 246 个。Iflytek 和 Open 分别跑 NavigationWireReplayTest，再运行 verify-navigation-replay.mjs，各 82/82。`nav/`、`iflytek/`、`open/` | PASS |
| Android FULL | jvmUnitTest、androidUnitTestCoverage、两渠道 assembleDebug、Engine / Business / Communication / Tts 四边界。503 个任务均执行，219 份 XML 共 1630/1630，零跳过。两份 NavigationWireReplayTest 各 83 项含 82 例回放。第三份干净输入单独重跑 Iflytek 82/82。`android.log`、`*_TEST-*.xml`、`focused-check.log` | PASS |
| Android 覆盖率 | 按 ci.yml 的 8 组原阈值校验，依次为 JVM 80.66%、业务 74.60%、引擎 92.57%、两渠道 app 各 82.17%、两前端 81.83% / 77.49%、适配器 41.01%。`ci.log` | PASS |
| 原生工具 | Windows 首跑 21 失败、1 错误，Bash 无法识别 Windows 路径且缺符号链接权限。以 N 的 LF 归档在本机 WSL 运行同一 `python3 -B -m unittest discover -s tools/native/tests`，33/33。`apk.log`、`native.log` | Linux PASS |
| Lint 与发布清单 | androidDebugLint、两渠道 processReleaseMainManifest 共 688 个任务执行，两份合并清单均禁止明文流量。`lint.log`、`ci.log` | PASS |
| 附加 CI 检查 | 遥测 schema 无漂移，Python 4/4；NLU 6/7，dev 维护 3/4。五个脚本语法和 verify-deploy-workflows.sh 通过。`tel.log`、`nlu.log`、`dev.log` | 跳过见下 |

**NOT_RUN** 项中，Omni 全模块的 CorpusGateTest 外部语料未提供，QualityLoadTest 与 TelemetryV2LoadTest 未开启可选 VOICE_QUALITY_LOAD。Python 的 test_real_cpu_model 未构建离线模型，test_python36_online_backup 依赖 Linux SQLite。上述不计通过。Omni 日志有 MCP 异步关闭告警，未导致断言失败。仅按本卡执行本地相关 CI 检查，无远端流水线结果。

## 构建物

SHA-256 均为此次本地构建的文件摘要。统一 app.jar 已查验 speech-classic、speech-qwen-omni、llm、asr-gateway 四个内嵌 JAR。

| N 产物 | SHA-256 | 判定 |
|---|---|---|
| app.jar | `7866f6ae693c213cdc8c5f4575fc9f45a03e5437cb36c80682d3e672d167fddb` | bootJar 与装配依赖 PASS |
| Iflytek CI Debug | `669aafc3de0e69112c04de41bae5e341a6ff7829322a55f08ce4fe3dccb16b3c` | 构建及 iflytek-ci 布局 PASS |
| Open CI Debug | `420f86ea0ff75c9279b1e009be2239ff3f95f4dcdc06ee61a930b8336b6967b7` | 构建及 open-ci 布局 PASS |
| Iflytek 非桩 Debug | `33aa424c433a6d0266dbad4520d3a28133bb33ac11a840090639c6bc2c2714ab` | 构建及 iflytek-real 布局 PASS |
| Open 非桩 Debug 首轮 | `31463bf951bafc5c23cf8781e24f0564da31c9253eff9f5fd27f0c96ea8d811f` | 构建 PASS，open-real 布局 FAIL |
| Open 非桩 Debug 诊断复测 | `98ae923838bc512d1fb16a7e3d8667cef1ce6c62814781afe18aad4c77bfc141` | 构建及 open-real 布局 PASS |

CI 使用 `-PuseIflytekStub=true`。另以 N 的 Git 快照，仅补入被忽略的 AIKit.aar 与 AIKit-wake.aar，执行 `:app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=false`。按渠道运行 `python tools/native/verify_apk.py <渠道>-real <APK>`，Open 缺 arm64-v8a 的 `libautovoice_frontend_jni.so`、`libonnxruntime.so`、`libsherpa-onnx-jni.so`。见 `real.log`、`real-{iflytek,open}.log`。
按 [FireRed 说明](../../AutoVoice/engine/adapter-firered/README.md) 仅追加 `-PnativeDevRoot=<隔离诊断目录>` 复测两个非桩 Debug。Open 重新合并原生库并打包，Iflytek 为 UP-TO-DATE、摘要不变。两包均通过原布局校验。见 `diagnostic.log`、`diagnostic-{iflytek,open}.log`。诊断回执 `productionVerified=false`，不能证明生产依赖或引擎运行通过。未安装任何包。

## WIRE-05 · LAB

运行 `tools/qa/turn-lifecycle/run.ps1 -Backend <classic|omni> -Suite <smoke|compat> -ServerRef <云> -ClientRef <端> -Out <独立目录>`。按 `lab-<后端>-<端云或smoke>/` 中 run.json、exit.txt、junit.xml 对照双方 SHA 及真实装配类 ClassicOnlineSpeechProvider / HybridBusinessChatSpeechProvider。N 双端 smoke 24/24。兼容按 [§3](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md) 判定，包含旧版预期故障。

| 端 / 云 | Classic + Omni | 判定及观测 |
|---|---|---|
| N / N | 14 项 | PASS。协商直驱回收 88 / 75 ms，DM 3、9 / 2、2 ms。两代连接启用协商控制帧 1，关闭任一方为 0，D 各交付一次。重放 A 不撤 B，A、B 各一次 |
| N / O | 14 项，含 2 KNOWN | 无协商。DM 3、7 / 2、6 ms，无本地取代证据直驱 60012 / 60015 ms，槽归零，D 可准入。旧云仍能反撤 B |
| O / N | 12 项，含 8 KNOWN | 新云重放保护生效，不发新帧。旧端保留双槽或断连后首次 D 为 BUSY |
| O / O | 12 项，含 10 KNOWN | 旧端残留、旧云反撤均可复现。仅作对照 |

共 52 项符合预期，其中 20 条 KNOWN 保留原故障。按物理连接隔离本地 epoch，语音匹配 utteranceId 与 segmentId，文本另验 requestId。端侧硬截止 60 s，流头移交后无进展上限 20 s，尾帧欠结果时仍受原硬截止约束。正式取代与远端静默分列。未据此推断旧端能自动回收。

### T14 历史证据

`git diff --name-only P N` 只有前述两份装配测试，生产代码、协议、LAB 及负载工具差异为空。复核 T14.md、results.txt 及 17 份 c6 目录的实际版本和退出状态。长压测仅在 P 执行，N 未重跑。双后端各万次断连、文本语音各千次，T14 记录 125 秒后物理连接归零，未跑 24 小时逻辑缓存。按两后端三对 A/B 的 12 份 IO-07 CSV 独立复算 120240 条健康请求，各组按最近秩取百分位后作 B−A，最大调度延迟增量 p95 / p99 为 1.7005 / 0.2847 ms，端到端为 0.4993 / 4.1393 ms。

## REL-02 · BLOCKED

Classic × Iflytek、Classic × Open、Omni × Iflytek、Omni × Open 各格文本 0/20、语音 0/20。设备、上游、弱网、抢话、重连、导航、车控、TTS、回前台及隔离动作接收器实测均 NOT_RUN，动作计数未知。不得从合成轨迹推断无误动作或无残留。保留默认关闭，补齐可信生产依赖、渠道验包与四格设备证据、确认旧端占比及升级计划、复核 CI 后再评估发布。回退关闭协商仍有旧端残留风险。未执行 T23。

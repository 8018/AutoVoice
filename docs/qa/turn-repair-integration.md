# turnfix K · T22 冻结候选本机复验

2026-12-20，Windows，JDK 21.0.2。按[验收册](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)、[T22](turn-lifecycle-t22.md)及[工具说明](../../tools/qa/turn-lifecycle/README.md)复验。**不放量**。仅本机 JVM、回环、构建和离线检查。未安装、部署、推送或操作实车。

| 对象 | 版本与证据 |
|---|---|
| N 新端、云、工具 | `7bf6d4e17f734e00fe63d209b4230eadcdc9063d`，含 M 修复。分派 `e60553bc4abfce9e4431bdb19792d395a64922c1` 相对 N 只新增 turn-repair-load-d6b16aa5.md、turn-repair-load.md。K 交付为该分派的报告子提交，完整 SHA 登记在 turnfix k |
| O 旧端、云 | `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`，仅兼容及反例基线，未确认线上版本 |
| K 原始证据 | 下文相对 `%TEMP%/av-k7/`，含运行脚本、日志、JUnit XML、录制、APK、报告和散列。LAB 以目录内 run.json、exit.txt、junit.xml、snapshots.json 与帧为准 |
| 其他窗口的本轮证据 | 总控 `%TEMP%/turnfix-control-final/{classic,omni}`，N 卡 `%TEMP%/av-n-7bf6d4e/{classic,omni,classic-perf,omni-perf}`。K 用 N 的 gate.mjs 实读复核 ledger 16/16、load 8/8，见 ledger.gate、load.gate。压测细项见[N 卡](turn-repair-load.md)，K 未另跑长压 |

## REL-01 本地结果

Gradle 统一 `--offline --max-workers=2 --no-watch-fs --no-build-cache --continue`，FULL 加 `--rerun-tasks`。服务端分别设置 AUTOVOICE_SPEECH_BACKEND，端侧两渠道使用独立录制副本，routes.gradle 仅改 Open 回放目录。详见 classic2.ps1、omni2.ps1、android.ps1、checks.ps1、real.ps1、diag2.ps1。

| 项目 | 结果及证据 |
|---|---|
| Classic | speech-classic、gateway、app 共 64 XML，551/551，JaCoCo 4411/4822 行 91.48%。classic2.log、classic2-*/、classic2.cov、cov-classic2-*/ |
| Omni | verifyServerModuleBoundaries、test、app:bootJar。205 XML，1524 项中 1521 通过、3 跳过，19086/22216 行 85.91%。omni2.log、omni2-*/、omni2.cov。两后端线阈值 75% |
| 装配与 03 | target-{classic,omni}/ 各 36/36。reconnect-{classic,omni}/ 各 1/1。VoiceGatewayHandlerTest.reconnectRejectsCompletedTurnWithoutReplayingOrRunningPipelineTwice 首连接仍等 5 帧，重连 DUPLICATE_TURN，ASR 一次。未复现 4 帧，未改断言 |
| SC、契约 | sc2.log、sc2-TEST-*.xml、protocol2.log、final/AutoVoiceServer/gateway/build/protocol-recordings/。新录制与黄金帧 13/13，9/9 篡改均拒绝，含重复拒绝误投、先拒后回、错关联、双终态、无协商。shared.log 离线 npm ci、npm test。node.log 覆盖 fixtures、operations、导航校验器及 QA 共 30/30 测试。导航目录 268 项仅定义校验 |
| NAV | nav/ 共 246 文件，check.py 逐份核 N、规范化索引、frames 与 expected 摘要。Classic 78 个 navigation_proposal_v1、3 个 legacy，Omni 仅 A07/voice 一个 legacy。iflytek/、open/ 各 NavigationWireReplayTest 83 项，含 82 回放。focused/ 独立 Iflytek 重跑。iflytek.log、open.log、focused-check.log 各 82/82 |
| Android | android.log 503 任务全执行，根目录 *_TEST-*.xml 共 222 份、1654/1654。jvmUnitTest、androidUnitTestCoverage、两渠道 assembleDebug、Engine、Business、Communication、Tts 边界通过。ci-initial.log 按 ci.yml 依次为 JVM 82.28%、业务 76.25%、引擎 92.44%、两渠道 app 均 82.17%、两前端 81.83% / 77.49%、适配器 41.01%，均过原阈值 |
| Lint 和清单 | lint.log 中 androidDebugLint 和两渠道 processReleaseMainManifest 共 688 任务执行成功。ci.log 复查两个 Release 合并清单 cleartext=false |
| 附加检查 | native2.log 用 N 的 LF 归档在 WSL 跑原生工具 33/33、5 个 Bash 语法及 verify-deploy-workflows.sh。tel.log 遥测无漂移、4/4。nlu.log 6/7，dev.log 3/4 |

首轮 Windows tar 对历史中文文档路径解码异常，临时目录从 N 恢复两份文档，额外乱码文件仅在历史目录。初次 server 纯归档没有 Git HEAD，NavigationWireReplayTest:64 直接调用 git 返回 128，两后端各失败一项，见 classic.log、omni.log 及 classic-*/、omni-*/。在 final/ 独立检出 N 后重跑两套 FULL，未复用失败轮录制。MCP 异步关闭有连接告警，未触发断言。WSL 首次传参丢失临时目录变量，native.log 未执行测试，改用 native.sh 重跑。

### 构建物与限制

| 产物 | SHA-256 | 判定 |
|---|---|---|
| app.jar 第二轮 | `19a0292a1406a84435a5ce4e4ee08a6e4c3eb940bfc1547ef5b34db94c7e684c` | 含 speech-classic、speech-qwen-omni、llm、asr-gateway，后续重建覆盖 |
| app.jar 留档 | `bd2b73e0abefb195d2b891036cfef38320e8746649bc562b9fd9a97c1d277b9c` | 第三轮复查同四个依赖，未验证字节可复现 |
| Iflytek CI | `7d32af8b3a087e223439a67e33ccd2f8c88664016fe4e9b32d88ca93af98c746` | iflytek-ci 通过 |
| Open CI | `ae677b7fb36d3d8232d4a33bdc0c29967c349e8d59a7d6ec7cd2c9b5a113fb47` | open-ci 通过 |
| Iflytek 非桩 | `0d662dc7f7980dd8c3338aeedd8327c7e2cd7cc93a2c2d667d9dc7d7a1a94bf1` | 两次 iflytek-real 通过 |
| Open 非桩 | `4aaf80534b0eda2af959ce36215ebaa434fa6003180311c52ae76d8bdd801954` | 构建成功，open-real 失败 |
| Open 诊断 | `b40d1204a923f78f8dd2ac61c3905d3780d36c42f7bc068534d110e38f351db0` | open-real 布局通过，生产未验 |

CI 使用 useIflytekStub=true。非桩以 N 归档补入 T22 本机留存的 AIKit.aar、AIKit-wake.aar 作为依赖重新构建。real-open.log 缺 arm64-v8a 下 libautovoice_frontend_jni.so、libonnxruntime.so、libsherpa-onnx-jni.so。第一次诊断脚本拆错 Gradle 参数，diagnostic.log 报 task '-'，其后验的是原包，排除。diag2.log 直接传 nativeDevRoot 指向隔离 echo-native，diag2-{iflytek,open}.log 均通过。diagnostic-build-receipt.json 的 productionVerified=false。

SC 和定向测试会刷新模块 JaCoCo XML。第二轮保留 JUnit 副本及覆盖率汇总，另从同一 N 全量重跑 Omni 留存整套 XML。omni3.log、omni3-*/、omni3.cov、final/AutoVoiceServer/ 下 1521 通过、3 跳过，19087/22216 行 85.92%。nav3/ 另存本次 Omni 单例，双渠道回放使用原 nav/。

## 基线与候选反例

base-pool/ 仅 O Classic。ML-01 四个 nlu_won，HTTP 未放行时 busy=4、queued=1、第五个未完成，放行后完成 5。base-{classic,omni}/ 各 12 项，5 个对照通过、7 个断言失败，退出 1。BASE-02 登记的是暴露缺陷的证据，未把旧 smoke 作为成功目录。候选 lab-{classic,omni}-smoke/ 两份均退出 0。audit.py 核对双端版本、后端、逐项名称、失败集合及跳过，详见 audit.log。

| 组 | O/O 失败 | N/N 观察，数字按 Classic、Omni |
|---|---|---|
| WAIT-01 repair | 双槽残留，D BUSY | 无本地准入证据时 60005、60003 ms 到期，两槽归零，D ACCEPTED |
| TURN-02 repair | A 重放反撤 B，cancelB=1，B=0 | A、B 各一，cancelB=0 |
| WAIT-07 repair | sinks、uploads、slots 各 3，挂住 96000 B PCM | 三表及持有字节均 0。扩展负载另见 N，服务端 06 另计 |
| IO-01 repair | 两仲裁线程卡写，706、705 ms，放行前未完成 | sendMessage 阻塞数 0，放行前完成，6、4 ms |
| IO-06 success、failure、stream | 三条路径注册数均 1→0→1 | 三条均 1→0→0 |

## 端云四格

目录 lab-{classic,omni}-{nn,no,on,oo}/，字母按端、云排列。两个批处理并行时重复尝试打开相同 Omni 目录，run.ps1 在启动前按非空保护拒绝，lab.status 与 omni-lab.status 保留这些退出 1。Omni 的 smoke、nn、no 取 *-run.log，on、oo 取无 -run 后缀日志。每格仅计目录内唯一一次真实执行，未覆盖失败结果。

| 端 / 云 | 两后端合计 | 观察 |
|---|---|---|
| N / N | 14，KNOWN 0 | WAIT-01 直驱 167、160 ms；DM 两段 4/6、4/2 ms，准入 4、播报 2、动作与错误各 0。双开控制帧 1，单关均 0，D 各一次。重放不撤 B |
| N / O | 14，KNOWN 2 | 无协商。直驱 60011、60015 ms 后归零，D 可准入。DM 2/7、4/8 ms。旧云仍反撤 B |
| O / N | 12，KNOWN 8 | 旧端无 DM 用例。直驱双槽残留，三种开关下断连后首次 D 均 BUSY。新云防重放，不发控制帧 |
| O / O | 12，KNOWN 10 | 上述旧端和旧云缺陷并存。仅作对照 |

## 门禁与证据范围

gates.ps1 在证据根运行。compat.gate 的 52 项符合预期，含 20 个 KNOWN，不能算作已修复。移除 Omni O/O 后 negative.gate 精确缺六项，退出 1。gate.mjs 无 smoke 总 profile，两个 subset 各 12，再由 review.mjs 调用原 verifyRun 和 compare 对照两端 SHA、后端及完整用例集合。首次调用漏传 SHA，见 review-missing-arg.log。传入 N 后 review.log 为 smoke 24/24，另核 ledger、load、compat 合计 76/76。smoke 不重复加进 LAB。

**LAB 复验通过 133/133，full 仍未通过。** 初验 lab.json 只有 51 个外部键，lab.gate、full.gate 均退出 1，缺项见 missing.log。补测后用 probes/gate.ps1 运行冻结工具 `node gate.mjs lab`，输入 N、总控两份 ledger、N 卡四份 load、K 八份 compat 和 lab-final.json。lab-final.gate 返回 PASS 133，退出 0。76 个工具键和 57 个外部键齐全，已核对 reports/ 全部 57 份证据包的 SHA-256。相同的端侧 JVM 测试供两个后端引用，不计两次执行。REL-01 四键均引用同一套 82 例混合录制，表示本地 CI 范围。full-final.gate 退出 1，按 full-plan.json 比对仅缺 160 个 REL-02 键。

| 外部键 | 复核内容及主要测试 |
|---|---|
| ML-01、BASE-02 | 固定 O 的池排队和双后端反例，见上表 |
| TURN-01、03、04、05、09 | TurnAdmissionTest 的正式确认、三个阶段各 100 次旧提交、候选中止、满队列与重试、5 个种子各 20000 步独立模型。AdmissionIsolationTest 补错会话和坏输入 |
| TURN-06、10 | RetransmissionTest、CaptureLifecycleTest、PendingRetentionTest 和 VoiceGatewayHandlerTest 的同轮分段、重复拒绝、录音释放、迟到登记与取消 |
| WAIT-02、03、05、06 | CandidateCoordinatorTest、TurnWaitRegistryTest、GatewayBusinessSpeechChannelTest。文本预留、59999/60000/60001 ms、出口两两竞争、stopAll 后原上传仍可完成及正式取代 |
| WAIT-04、08、09 | GatewaySocketTransportTest、EpochLoopbackTest、ChatEpochTest、ContentEpochTest、TurnWaitRegistryTest、VoiceBusinessServiceTest、ConversationControllerTest。跨代迟到帧与满缓冲、流头尾与独立消费者、处理和播放超时，分路测试 |
| WAIT-07 | 原端侧三段 PCM 反例及候选、CandidateCoordinatorTest 千对交错与 N 卡 load。未将 provider 取消当作端侧回收证据 |
| WIRE-01 至 04 | GatewayCodecTest、VoiceGatewayHandlerTest、GatewayWriteOrderTest、GatewayProtocolConformanceTest 及端侧关联校验。协商按物理连接冻结，原请求唯一终态与重复尝试的拒绝分别核对 |
| IO-02、03、05 | ConnectionWriterTest 覆盖字节上下界、含在途 255/256/257 帧与单物理写。GatewayWriteOrderTest、TerminalReplacementTest 和 GatewaySpeechCommunicationTest 覆盖流、回执与撤权顺序。GatewayDownlinkLifecycleTest、GatewayDrainTest 和 handler 覆盖失败及配额清理 |
| REL-01 | 双后端 FULL、SC、两渠道回放和打包、lint 与清单，见上文 |

### 六个外部键补测

仓库外 `%TEMP%/av-k7/probes/` 从 N 单独归档端、云、共享契约及工具，JDK 21 离线 Gradle 两个 worker。make.py 在夹具副本追加观测点与屏障，未修改产品代码、原门禁或生产配置。复用真实 Spring/Tomcat 回环及 ClassicOnlineSpeechProvider、HybridBusinessChatSpeechProvider，ASR、模型、TTS 为本机替身。每个用例独立 JVM。最终 r4/ 含双后端各 7 份 XML、原始日志、frames.json、trace.json、探针源码和线程栈。run.py 将退出码、后端类和断言输出封装为 JUnit，collect.py 复核 XML、逐帧关联、动作计数和栈后追加六键。见 verified.log、gates.status、sha256.txt。

| 键 | Classic 与 Omni 实测 | r4/ 文件后缀 |
|---|---|---|
| TURN-07 | 两个认证设备并发复用 T、sameText。取消 A，A 仅收到 CANCELLED，B 正常回复一次。A 持令牌重连，确认逻辑 session 未变，同主体重发 T 被 DUPLICATE_REQUEST 拒绝。新旧物理连接复用 V、shared，在新语音等待时取消旧请求、关旧连接再放行旧 ASR。新连接只收到本轮最终识别和回复各一次，无跨代撤权 | isolate |
| TURN-08 | 用合成 climate.power_on 和隔离 BusinessHandler 记录每个 recordId 的执行次数，另核播报。确认前扣住语音 ASR，无干扰时原输入能产生动作回复。排队时以独立 TTS 卡住写线程并检查队列中对应 REPLY。已写时扣住端侧仲裁结果，待新轮准入再交给真实 DM。已执行时等接收器和播报后才插入新轮 | control、before、queued、written、applied |
| IO-01 | 两个 pending 均已进入 sendMessage 时以及健康回复后放行前各取一次线程栈。四份快照各见两个受阻虚拟写线程、两个 gateway-arbiter 均在执行器 getTask，无发送、关闭、阻塞业务锁或等待 writer。健康请求 Classic 3 ms、Omni 4 ms，均在放行前完成，恢复各 3 ms。旧版 700 ms 屏障对照见 BASE-02 | repair、repair.before.txt、repair.healthy-before-release.txt |

按确认前、入队未写、已写未执行、已执行的顺序，两后端各自实测旧动作回复数为 0/0/1/1，旧动作调用及播报数均为 0/0/0/1，活跃动作调用及播报均为 1/1/1/1。前两组旧轮仅以 SUPERSEDED 收尾。确认前的旧输入经端侧协议发送器直驱，检查云端不下发旧动作；其余三组从 DM 提交文本。这里计数的是隔离接收器调用，未触达车辆。

保留探针调试失败。r1 的 audio_end 漏 durationMs 导致 INTERNAL，Classic 确认前等待新模型启动与旧 ASR 屏障互锁，常规线程枚举也漏掉虚拟写线程。r2 补合法时长、按 SUPERSEDED 释放 ASR、直接采集被阻塞线程的栈，六个重测进程通过。r3 追加对照时源文件编码处理失败，两个 control 落入 bad phase。显式用 UTF-8 重新生成并编译后，r4 同版 14/14 通过。初轮和调试结果未用于补键。

### 未运行项

- Omni CorpusGateTest 缺外部语料，QualityLoadTest 和 TelemetryV2LoadTest 未开 VOICE_QUALITY_LOAD。Python test_real_cpu_model 缺离线模型，test_python36_online_backup 依赖 Linux SQLite。五项跳过不计通过。
- REL-02 四格 Classic × Iflytek、Classic × Open、Omni × Iflytek、Omni × Open 均文本 0/20、语音 0/20，共 0/160，动作数未知。无设备、生产上游、弱网、抢话、重连、导航、车控、TTS 或回前台实测。无可信生产依赖与生产渠道验包、远端 CI、线上版本占比、部署或回退演练。T15–T21、T23 仍延期。

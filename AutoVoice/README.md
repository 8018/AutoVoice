# AutoVoice（Android 端）

> 先按构建变体确认通道与资源，再查客户端职责及助手交互。 参见 [当前架构入口](../docs/current-architecture.md)、[小麦后台助手与对话弹窗](../docs/background-assistant-design.md)。

周末 Demo 里程碑 ① 的端侧语音车控客户端：本地链路（VAD → RNNoise 降噪 → 离线/命令词
ASR → 规则 NLU）与云端链路（WS 网关 → 云端传统 NLU/LLM）**并发竞速**，由端侧仲裁
（`cloudWaitMs=2000ms` 兜底本地）收敛，再经 mock 车控执行 + TTS 播报。

- 设计：`docs/99-archive/specs/2026-08-08-autovoice-demo-design.md`
- **验收手册（真机四剧本 + 前置条件 + 常见问题）：`docs/runbook.md`**
- Android 配置字段与实际能力：[配置能力清单](../docs/android-config-capabilities.md)
- Headless 自动化验收记录：[历史验收记录](../docs/99-archive/ACCEPTANCE.md)

## 项目结构

```
AutoVoice/                      Android 端（Kotlin）
├── voice-core/                 公共消息模型与语音处理契约
├── common/                     WebSocket 客户端、消息分发、请求关联与遥测 HTTP 传输
│   └── api/                    云端 ASR/NLU 共用的 SpeechCommunication 契约
├── engine/                     本地与云端候选、识别仲裁与语义仲裁
│   ├── api/                    VoiceEngine 门面、音区控制与三类监听接口
│   ├── android/                VoiceEngineFactory、引擎生命周期、物理采集与识别链路装配
│   ├── channels/               iflytek 与 open 渠道装配
│   ├── adapter-iflytek/        讯飞唤醒与离线命令识别
│   ├── adapter-webrtc/         WebRTC 音频前端
│   ├── adapter-firered/        FireRed 本地 ASR
│   └── audio-frontend*/        音频前端契约与渠道实现
├── business/                   空调、车窗、导航等业务执行
│   └── api/                    BusinessHandler、BusinessCommand 与稳定操作 ID
├── tts/                        云端合成、缓存和播放协调
│   ├── api/                    DM 使用的 TtsOutput 接口
│   └── android/                Android 播放器、流式 PCM 播放与回声参考
├── dm/                         对话状态与上下文
└── app/                        Compose UI、权限和模式切换，连接 Engine 门面与 DM、业务及 TTS

AutoVoiceServer/                云端（Java 21 / Spring Boot）——见 ../docs/runbook.md 约定
├── contracts/                  端云共享契约（Intent / Reply / Asr|Nlu|Llm|Tts Provider SPI）
├── arbitration/                RaceArbiter（1500ms NLU 宽限 + LLM 兜底 + safety 期限）
├── session/                    SessionRegistry（会话管理）
├── nlu-traditional/            讯飞语义 API + Canonical Intent 归一化
├── llm/                        DeepSeek LLM
├── asr-gateway/ tts-gateway/   阿里云 ASR / TTS（NLS）
├── gateway/                    GatewayCodec / SegmentPipeline / VoiceGatewayHandler（WS /ws）
└── app/                        Spring Boot 装配（demo-full profile，端口 8080）

shared/                         端云共享契约（双项目校验）
├── protocol.md                 消息协议（hello/ready/audio_start/decision/reply…）
└── contracts/ + fixtures/      JSON Schema + 各 provider 应答 fixture

docs/                           spec 设计与验收手册（runbook.md）
```

## 运行方式

真机验收（前置条件、服务端/端侧启动、四剧本操作与期望、常见问题）**全部见
[`docs/runbook.md`](../docs/runbook.md)**。摘要：

```bash
# 1. 开发机：导出密钥后启动云端服务端
cd AutoVoiceServer
export XFYUN_APPID=... XFYUN_API_KEY=... DEEPSEEK_API_KEY=... \
       ALIYUN_AK=... ALIYUN_SK=... ALIYUN_NLS_APPKEY=... DASHSCOPE_API_KEY=...
./gradlew :app:bootRun --args='--spring.profiles.active=demo-full'

# 2. 手机：装 App（同一局域网），并先把 demo-full.json 的 gatewayUrl 改成开发机 LAN IP
cd AutoVoice
./gradlew :app:installIflytekDebug
```

### 渠道与环境

`speechChannel` 有 `iflytek` / `open` 两个 flavor，均以 arm64-v8a 为目标；
默认人工构建与既有安装入口选 `iflytek`，applicationId 为 `com.autovoice.app`，最低 API 26。
Open 单独选择，applicationId 为 `com.autovoice.app.open`，最低 API 27。
`debug` 仍默认读取 `demo-dev.json`（`AUTOVOICE_APP_ENV=prod` 可选 `demo-full.json`），
`release` 固定读取 `demo-full.json`，离线模式读取 `demo-offline.json`。
各渠道的同名资产分别位于 `app/src/iflytek/assets` 与 `app/src/open/assets`。

```sh
./gradlew :app:assembleIflytekDebug # app/build/outputs/apk/iflytek/debug/app-iflytek-debug.apk
./gradlew :app:assembleOpenDebug   # app/build/outputs/apk/open/debug/app-open-debug.apk
./gradlew :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest
./gradlew :app:jacocoDebugUnitTestReport -PuseIflytekStub=true
./gradlew :app:lintIflytekDebug :app:lintOpenDebug
```

`app/src/test` 的 JUnit 5 单测和 `app/src/testDebug` 的 Robolectric、Compose UI 测试共用 Debug 单测任务，
无需连接手机。首次运行需要联网下载 Robolectric 的 Android 运行时。可用
`./gradlew :app:testOpenDebugUnitTest --tests '*VoiceScreenTest' -PuseIflytekStub=true` 单跑首页交互。
运行完整的 `:app:jacocoDebugUnitTestReport` 后，在
`app/build/reports/jacoco/jacoco{Iflytek,Open}DebugUnitTestReport/html/index.html` 查看报告。
CI 分别检查两个渠道的行覆盖率，每个渠道至少 75%。真实麦克风、厂商 SDK 和模型仍需设备测试。

旧配置缺省 `frontend=legacy`、`vad.provider=silero`、`ecnr=rnnoise`，使用
`local.asr=iflytek.offline`（或显式 Demo `iflytek.fake-cmd`）和 `local.nlu=rule.nlu`。
Open 必须声明 `frontend=webrtc.apm`、`vad.provider=webrtc.vad`、
`local.asr=firered.ctc.int8`、`local.nlu=rule.text` 与 `ecnr=none`。
`ecnr` 是 legacy 字段；Open 的 NS 属于 WebRTC 前端策略，不串联 RNNoise 或系统效果。
Open 资产不声明 Silero 概率 `vad.threshold`，schema 也禁止该字段；内部默认值仅为兼容旧数据结构保留。
解析器只检查通用格式/数值，所选渠道在装配前拒绝未知或串渠道 provider。
两渠道复用公共 `WakeWordFactory` 和原进程级 AIKit runtime；Open 不构造讯飞命令识别器。

Open 已接通 WebRTC APM/VAD、FireRed final、可替换规则 NLU 和 PCM 播放参考。离线规则支持车窗开关、退出对话和结束导航。
CI 的 Open 包仅用于构建检查。实用 Debug 包需要已暂存的 native 库、真实 AIKit AAR 与单独安装的模型。API33 arm64 的 App 探针使用合成录音识别「打开车窗」并打开模拟车窗，API30/API33 验证了 PCM 播放参考和 100 ms 短流。
物理 8295、真实麦克风与双讲、唤醒授权、全车混音参考和发行信任仍待验证。
构建、校验和 App UID 安装步骤见 [Open Android 构建与安装](../docs/webrtc-firered-android-build.md)。

仅讯飞资产文件缺失时保留历史内置 Demo fallback 并记录日志；Open 缺资产明确失败。
非法 JSON、未知 provider、SDK/授权/模型失败均不会触发 fake fallback。

### 离线唤醒

前台运行且取得录音权限后，App 默认监听“小麦小麦”或“你好麦麦”。唤醒与语音链共享唯一
`AudioRecord`：待机 IVW 直接消费原始 PCM。讯飞渠道唤醒后才启用 Silero VAD/RNNoise 分支，Open 待机也持续运行 APM，
VAD `SpeechEnd` 自动提交本轮。退到后台会停止麦克风，若要
后台常驻唤醒需另行改成 Android 前台服务。

真机构建按渠道安装厂商 AAR。Open 使用原厂 IVW 单能力包（落盘为 `engine/adapter-iflytek/libs/AIKit-wake.aar`），本地识别由 FireRed 提供。讯飞渠道使用同一核心支持 IVW 和 ESR 的原厂双能力包（落盘为 `engine/adapter-iflytek/libs/AIKit.aar`）。脚本按当前交付版本检查 arm64 核心和能力插件，并原样复制 AAR。可仅准备要构建的渠道。

```bash
cd AutoVoice
adb shell mkdir -p /sdcard/iflytek

# Open
tools/prepare-iflytek-aikit.sh open "$IVW_SDK/SDK/AIKit.aar"
adb push "$IVW_SDK/resource/ivw" /sdcard/iflytek/

# 讯飞
tools/prepare-iflytek-aikit.sh iflytek "$DUAL_SDK/SDK/AIKit.aar"
adb push "$DUAL_SDK/resource/ivw" /sdcard/iflytek/
adb push "$DUAL_SDK/resource/CNENESR" /sdcard/iflytek/
```

仅持有两个单能力交付包时，可在本地忽略目录中暂存一个核心和两个插件的实验 AAR。插件文件检查只验证包结构。需在设备上先唤醒，再实际识别命令词，才能确认该核心支持两项能力。

讯飞 Release 打包会按 SHA-256 拒绝两种已在真机失败的组合：2.2.17_rc6 的 IVW 或 ESR 独立核心，配上原始两款插件、Java 包和供应商配置。Debug 仍可用这些组合复现问题。原厂组合包（AIKit 2.2.17_rc6、IVW 1.0.44、ESR 1.0.36）已在 PHB110 上验证唤醒和离线命令词。该包附带的两款合成插件在讯飞渠道打包时排除。连续两轮的声学验收结果见 [真机验收记录](../docs/99-archive/qa/engine-facade-device-20261207.md)。

凭据由根目录 `local.properties` 的 `xfyun.appid`、`xfyun.apiKey`、`xfyun.apiSecret` 注入。

### 离线语义真机测试

构建目标 Debug APK 和 AndroidTest APK 时加入 `-PengineDeviceTestFixtures=true`，分别安装同一渠道的两个 APK。此开关仅将“打开车窗”的合成 PCM 样本打入 Debug 目标应用，供生产 `testAudio` 采集入口读取。Open 需预装固定版本 FireRed 模型，讯飞需真实 SDK、资源及有效授权。

运行 `com.autovoice.app.OfflineSemanticDeviceTest` 时传入 `-e requireOfflineSemanticFixture true`，可让缺少样本的安装明确失败。普通构建省略此开关，未安装样本的日常设备测试会跳过该用例。Open 的测试包为 `com.autovoice.app.open.test`，讯飞为 `com.autovoice.app.test`，两者均使用 `androidx.test.runner.AndroidJUnitRunner`。

## 验收结果表

| 剧本 | 状态 | 备注（headless 覆盖证据） |
|---|---|---|
| 1 断网本地兜底 | **待真机验收**（headless 已覆盖） | 本地链路 + `cloud_unreachable` 由 `VoiceEngineTest` 和 `CandidateCoordinatorTest` 覆盖。 |
| 2 云端传统优先 | **待真机验收**（headless 已覆盖） | 云端链路（mock providers）由服务端 `EndToEndGatewayTest` 端到端覆盖：hello→audio→ASR→NLU→decision `nlu_first`→reply（audio + speakText + intent climate/set_temperature + segmentId 回显）；端侧 `cloud_won` 由 `VoiceEngineTest`「cloud wins fast → player got AudioReply, vehicle applied」覆盖 |
| 3 云端 LLM 兜底 | **待真机验收**（headless 部分覆盖） | 云端链路（mock providers）由 `EndToEndGatewayTest` 覆盖；拒识→LLM 分支由 `RaceArbiterTest`（`nlu_rejected_use_llm` / `llm_first_wait_timeout`）+ `DeepSeekLlmProviderTest` 单测钉住；**拒识→LLM 的端到端路径未覆盖**，需真机 |
| 4 云端超时用本地 | **待真机验收**（headless 已覆盖） | `cloud_timeout_use_local` 由 `VoiceEngineTest` 和 `CandidateCoordinatorTest` 覆盖。 |

> **诚实标注**：四个剧本的 headless 覆盖以 JVM 单测 + mock/fake provider 为限——
> 真实麦克风收音 → RNNoise 降噪 → 真实讯飞/阿里云 API → 真实授权流程 → 真实 TTS
> 播报均**未验证**，故四剧本状态全部为**待真机验收**，headless 全绿不构成真机通过证明。
> 完整 headless 运行记录（命令、退出码、测试总数）见[历史验收记录](../docs/99-archive/ACCEPTANCE.md)。

## 本地快速自检（headless）

```bash
cd AutoVoiceServer && ./gradlew test                       # 云端 64 项测试（含 EndToEndGatewayTest）
cd AutoVoice && ./gradlew test :app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=true
```


### 高德内嵌导航

构建时在本地 local.properties 配置与包名、签名匹配的 amap.androidKey，或设置 AUTOVOICE_AMAP_ANDROID_KEY。未配置时仍使用外部高德地图。

在助手首页授权精确定位，选择「启用高德内嵌导航」并阅读授权说明。启用后新发起的单目的地行程使用推荐路线，多目的地行程需选择路线。进程重启后需重新启用。外部高德地图行程可以使用下述独立退出服务。

「退出导航」「停止导航」「关闭导航」「结束导航」均请求停止应用内引导，保留语音会话。行程未开始时可取消规划。单说「退出」仍退出对话。「关闭导航播报」「不要停止导航」不属于停止口令。高德 stopNavi 没有完成回执，客户端只报告请求状态。

### 外部高德地图退出

在小麦首页点「开启外部高德导航退出」，由用户在系统无障碍服务中开启「小麦 · 高德导航退出」。打开高德驾车导航并保持屏幕解锁，说“退出导航”。无障碍服务只在停止请求后的短时间内查找高德退出控件，不截图、不保存界面、不强停进程。无法识别退出按钮或确认框时需在高德中手动操作。关闭该服务不影响应用内导航。

# Engine 统一门面实施计划

**目标**　让 Android App 通过 VoiceEngine 使用语音能力。Engine 模块负责选择渠道、装配引擎和释放资源，DM 消费识别与语义事件。

**基线**　从 dev 提交 `7c908213` 建立独立工作区。当前工作区有讯飞双能力改动，后续集成时单独验证。技术栈沿用 Kotlin、协程、Gradle、Android Library，以及 open 和 iflytek 两个渠道。契约以[设计文档](../specs/2026-12-07-engine-facade-design.md)为准。

**实施假设**　`stopRecording()` 停止物理采集，按住说话后的抬手只结束当前输入轮。这个区别影响任务 4 和 6 的接线及设备验收。

**执行顺序**　先固定接口，再迁移生产者和消费者，最后切换 App。以下文件路径相对仓库内的 `AutoVoice/` Android 工程。Gradle 命令在该目录用 PowerShell 执行。每项完成后独立提交，便于定位回归。执行时可用 executing-plans 技能逐项核对。

| 重点检查 | 可观察的结果 | 任务 |
| --- | --- | --- |
| 初始化中途释放，旧 SDK 回调迟到 | 新实例收不到旧实例事件，旧资源只释放一次 | 3 |
| TTS 正在使用网关时释放 Engine | TTS 仍可使用原连接 | 2 |
| DM 收到唤醒才开放识别 | 首轮音频使用新许可 | 4、5 |
| 关闭音区后重新开放 | 旧音频不复活，已定稿语义仍可交付 | 4 |
| 抬手和切后台 | 抬手后恢复唤醒，切后台后麦克风停止 | 6、7 |

### 1. 定义唯一公共契约，迁移 DM 的窄接口

- [x] 在 `engine/api/src/main/kotlin/com/autovoice/voiceengine/api/` 将现有 Engine 接口改名为 EngineSessionControl。同步更新 CandidateCoordinator、DM 及其测试替身。保留显式文本提交、定稿、轮次确认及字幕放行协议。
- [x] 在同目录新增 VoiceEngine.kt。按设计第 3 节定义 initialize、release、isReady、startRecording、stopRecording、startRecognition(doa)、stopRecognition(doa)、registerInitializationListener、registerRecognitionListener 和 registerSemanticListener。VoiceEngine 继承 EngineSessionControl，两处识别启停统一返回 EngineCommandResult，迁移已有 Unit 返回实现和默认音区调用。
- [x] 定义 EngineConfig、EngineInitSnapshot、Registration 和三类监听。复用 AsrEvent、EngineResult 和现有请求 ID。给事件附加实例 generation 与顺序号，区分 ASR 最终文本、仲裁胜者和实时回复。显式文本事件允许 doa 为空。
- [x] 执行 `.\gradlew.bat :engine:test :dm:test`。已有准入、仲裁和对话测试应通过，此时 App 仍可使用原组合根。

### 2. 拆开共享网关和渠道播放装配

- [x] 从 `app/.../GatewayAdapter.kt` 抽出共享连接所有权，在 common 现有 GatewaySession 附近实现连接租约。用假连接验证获取两份租约只创建一个会话，释放识别租约后播放租约仍可收发，应用关闭 owner 时底层只断开一次。
- [x] 将云 ASR/NLU 的注册、流式输入和取消逻辑接到 Engine 侧。导航上下文、旅行讲解和播放分别由原有 DM/business/TTS 接口订阅同一连接。应用组合根负责注入连接提供者。旧入口先委托新实现，支持按任务验证。
- [x] 将 `engine/channels/.../SpeechChannel.kt` 及两个渠道实现里的播放驱动创建迁入 `tts/android`。把 speaking 与 render PCM 经音频端口交给采集端。检查 channels 的 Gradle 依赖，移除迁移后多余的 TTS 依赖。
- [x] 执行 `.\gradlew.bat :common:test :tts:test :app:testOpenDebugUnitTest :app:testIflytekDebugUnitTest`。重点检查断线恢复、云端字幕、播放打断、旅行讲解和导航上下文。

### 3. 在 Engine 中创建 Android 门面并接管生命周期

- [x] 在 settings.gradle.kts 注册 `:engine:android`，沿用 channels 的 speechChannel 维度。在新模块实现 VoiceEngineFactory.create(applicationContext, platformPorts) 和 DefaultVoiceEngine。Factory 只创建实例，initialize 才创建渠道、前端、SDK、云识别订阅和仲裁器。
- [x] 用可计数的假资源覆盖并发 initialize、部分装配失败和 initialize 中 release。断言同配置并发初始化只装配一次，失败后已创建的资源全部释放，release 可重复等待，旧 generation 的回调无效。
- [x] 在 `engine/.../health/EngineCapabilityEvaluator.kt` 附近实现门面 ready 判定。输入为生命周期、权限、采集前置条件和启用的识别路径。覆盖本地单路、云端单路、双路故障、可选唤醒失败和授权恢复。文本可用性单独验证。
- [x] 实现三类订阅的有序分发及注销。测试初始化订阅先收到快照，迟注册的语义监听不会重复收到旧结果。再验证监听异常隔离、回调期间注销、队列拥塞时最终事件明确交付或报错，以及 release 返回时回调已结束。
- [x] 执行 `.\gradlew.bat :engine:test :engine:android:testOpenDebugUnitTest :engine:android:testIflytekDebugUnitTest`。两个渠道共用同一套生命周期契约测试。

### 4. 接入物理采集、音区准入和语义输出

- [x] 在 `engine/channels/.../MicrophoneRouter.kt` 拆出物理采集启停和单轮开始、结束、取消。将 AudioRecorder、WakeWordFactory、MicrophoneRouter 的生产装配从 MainViewModel 迁至 Engine Factory。物理停止需要排空有效尾帧、停止监听并禁止自动重新打开麦克风。
- [x] DefaultVoiceEngine 通过 RecognitionGate、RecognitionInput 和 CandidateCoordinator 实施识别。单声道接受音区 1，stopRecognition(0) 关闭所有音区。用假采集器统计启停，证明打开识别不启动采集，关闭识别不停止采集。
- [x] 扩展 RecognitionGateTest 与 CandidateCoordinatorTest，覆盖关闭后重开、迟到 partial、定稿与关闭竞争。按处理顺序断言只有已定稿输入能在关闭后继续仲裁，同一胜者只交付一次。
- [x] 在 Wake 分发与首轮创建许可之间设置顺序约束。用会在 Wake 回调内开启识别的假 DM 验证第一段音频进入正确的 recordId 和 doa。重跑任务 3 的三个测试目标。

### 5. 在 DM 消费事件并保留对话策略

- [x] 修改 `dm/.../VoiceBusinessService.kt` 和 `dm/.../dialog/RecordingSession.kt`。通过识别监听接收 Wake、Capture、ASR 和话语成立，通过语义监听接收胜者、pending、字幕及实时回复。DM 通过 EngineSessionControl 发出输入路由、确认和字幕放行命令。
- [x] 将旧 VoiceEngine 中的业务执行、播放和对话生命周期绑定迁至应用组合根。DM 持有交互身份和当前轮次，Engine 持有采集身份及输入许可。模式切换时分别解绑订阅和释放资源。
- [x] 在 VoiceBusinessServiceTest 验证旧轮结果不执行、ASR 文本先于语义可见、云端胜者才放行回复字幕、显式文本仍经过请求定稿。检查同一语义只有一个业务执行入口。执行 `.\gradlew.bat :dm:test :engine:test`。

### 6. 切换 App 并移除旧入口

- [x] 在 MainViewModel.initializeAssembly、模式切换和 onCleared 接入同一个实例生命周期。先注册 DM/UI 监听，再初始化。将释放任务放在能覆盖 ViewModel 销毁的作用域中。模式切换等待旧实例释放，按新 generation 接收状态。
- [x] 按钮按下和抬手绑定单轮操作，前后台与授权变化绑定物理采集操作。保留续听、实时聊天、诊断面板、弱网调试和播放状态展示。App 仅映射状态和转发用户操作。
- [x] 删除 `app/.../VoiceEngine.kt` 和 `app/.../VoiceEngineFactory.kt`。把原 VoiceEngineTest、VoiceEngineAdmissionBindingTest 的断言分别迁到实际负责的模块。删除 App 到渠道和核心实现的直接生产依赖。
- [x] 运行 `rg -n 'CandidateCoordinator|RecognitionInput|SelectedSpeechChannel|MicrophoneRouter|AudioRecorder' app/src/main`，逐项确认旧装配引用已清除。执行两个渠道的 App 单元测试，检查模式切换、文本输入和旧实例事件隔离。

### 7. 双渠道构建与设备验收

- [x] 在 dev 独立工作区用本机 Android SDK、讯飞 AAR 运行 `.\gradlew.bat :app:assembleOpenDebug :app:assembleIflytekDebug :app:assembleOpenDebugAndroidTest :app:assembleIflytekDebugAndroidTest :app:lintOpenDebug :app:lintIflytekDebug`，保存失败任务或成功报告。
- [ ] 在真实设备按顺序执行授权、唤醒、按住说话、抬手、收到语义、续听、退后台。记录麦克风状态、轮次 ID 和业务执行次数。验证抬手后可唤醒，后台物理采集已停，同轮只执行一次。
- [ ] 分渠道复核离线识别、在线故障降级、AEC 打断、实时播放和模式切换。注明设备、渠道、真实 SDK 授权及模型版本。区分已完成的 JVM、构建与真机验证。

两个渠道的 Engine 和 App 单元测试、Debug APK、AndroidTest APK、模块依赖检查和 Lint 已通过。每个渠道 Lint 报告 0 个错误、15 个警告。已在 Android 16 实机执行上述两组验收，逐项结果及讯飞命令词 SDK 的阻塞记录见[真机验收报告](../../99-archive/qa/engine-facade-device-20261207.md)。

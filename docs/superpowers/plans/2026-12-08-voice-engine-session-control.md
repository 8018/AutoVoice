# VoiceEngine 门面与 EngineSessionControl 拆分实施计划

**目标**　在一个 Engine 实例上提供十项公共操作，让 App、DM 和识别管线各自只依赖其实际使用的能力。

**基线**　`dev@e7f684dd`。本计划落实本次讨论的详细设计。此前的 [Engine 门面设计](../specs/2026-12-07-engine-facade-design.md) 和 [PHB110 验收记录](../../99-archive/qa/engine-facade-device-20261207.md) 是行为基线。

**执行方式**　建议用 `superpowers:executing-plans` 在同一功能分支按任务顺序执行。技术栈沿用 Kotlin、协程、Gradle Android product flavors、JUnit 和 AndroidJUnitRunner。下列 Gradle 命令在 `AutoVoice/` 下执行。

## 交付契约

```kotlin
interface VoiceEngine {
    suspend fun initialize(config: EngineConfig): EngineInitSnapshot
    suspend fun release()
    fun isReady(): Boolean
    fun startRecording(): EngineCommandResult
    fun stopRecording(): EngineCommandResult
    fun startRecognition(doa: Int): EngineCommandResult
    fun stopRecognition(doa: Int): EngineCommandResult
    fun registerInitializationListener(listener: InitializationListener): Registration
    fun registerRecognitionListener(listener: RecognitionListener): Registration
    fun registerSemanticListener(listener: SemanticListener): Registration
}
```

Open 和讯飞整链继续在编译时二选一。Android 当前支持 `MONO_INPUT_ZONE = 1`；新增 `ALL_INPUT_ZONES = 0`，仅用于停止。录音、识别许可和当前对话轮次独立。就绪条件沿用“已初始化、采集可用、本地或云端至少一路可用”。对外签名和生产消费者在同一任务内切换；每个任务结束时两渠道均可编译。

## 迁移顺序

### 1. 固化生命周期、音区和事件基线

- [ ] 从最新远程 `dev` 创建 `codex/voice-engine-session-control`；若基线已更新，先核对下述消费者和签名。记录两渠道当前测试结果。
- [ ] 在 `RecognitionGateTest.kt` 验证相同 DOA 重复开启返回幂等结果，原许可继续有效；关闭再开后，旧许可失效。对公共门面验证开启 DOA 0、开启不支持音区均被拒绝。
- [ ] 在 `VoiceEngineLifecycleTest.kt` 和 `VoiceEngineAdmissionBindingTest.kt` 覆盖初始化前注册、初始化监听立即回放快照、识别与语义监听只接收新事件、重复注销、唤醒回调内开启识别、释放等待在途命令，以及旧 generation 的迟到事件隔离。复用已有断言，只补空缺。
- [ ] 运行 `./gradlew :engine:test :engine:android:testIflytekDebugUnitTest :engine:android:testOpenDebugUnitTest`。先提交可在基线上通过的行为测试；新增功能的失败用例随相应实现提交。

### 2. 为新唤醒替换许可，保留普通启停的幂等语义

**改动位置**　`:engine` 的 `RecognitionGate.kt`、`request/RecognitionInput.kt`、`request/CandidateCoordinator.kt`，以及 Android 门面的命令准入逻辑。

- [ ] 先写两类对照测试。普通 `startRecognition(1)` 两次，第二次返回 `AlreadyInState`；`restartRecognitionForWake(1)` 后，同音区旧帧不再被接收，新帧可以进入新轮。
- [ ] 实现原子许可替换：在 gate 的同一临界区撤销旧许可并安装新许可，返回被撤销的许可身份。按身份清理仍在采集的旧输入；在锁外做回调和外部清理。门面先校验生命周期、DOA 和可用性，非法命令不动原许可。
- [ ] 用可控的协程屏障覆盖竞态：A 已定稿并等待云端结果，B 尚未定稿，此时关闭全部并重开。断言 A 仍按原 ID 仲裁、B 无法继续提交、迟到清理不会取消新轮。补播报中唤醒同步重入测试。
- [ ] 通过第 1 项命令，提交许可和清理改动。这一步保留旧 DM 入口，供第 4 项统一切换。

### 3. 补齐文本请求的预留、提交和取消

**改动位置**　`CandidateCoordinator.kt`、`CandidateCoordinatorTest.kt`，以及 `SpeechPipeline.kt` 的显式文本接纳回调。

- [ ] 为 DM 定义 `reserveText(requestId, text): TextSubmission`、`commitText(requestId): Boolean`、`cancelText(requestId): Boolean`。预留保留现有去重、容量及云端可用性检查；只有提交方可以放行云端理解。
- [ ] 把请求的等待对象、容量名额、字幕与仲裁轮次的清理绑定到同一请求。提交与取消竞争时只有一个生效；重复操作返回无状态变化。取消未提交请求后，名额归还一次，云端调用次数为零；保留既有请求 ID 去重窗口。
- [ ] 增加“预留后 DM 拒绝建轮”“提交与取消并发”“模式切换或释放先于提交”“正常提交只产生一次语义”用例。运行 `./gradlew :engine:test --tests '*CandidateCoordinatorTest'`；通过后提交本任务。

### 4. 同时切换门面、DM 和 App 调用点

**改动位置**　`:engine:api` 的 `VoiceEngine.kt`、`Engine.kt`、`CaptureControl.kt`；`:engine:android` 的 `DefaultVoiceEngine.kt`、`VoiceEngineFactory.kt`；`:dm` 的 `VoiceBusinessService.kt`、`VoiceEngineBinding.kt`；App 的 `AppVoiceAssembly.kt`、`AppVoiceSession.kt`、`MainViewModel.kt` 及按钮绑定。

- [ ] 由工厂创建一次实现。普通 `create` 返回十项门面；给 App 装配提供一个返回同实例各能力视图的入口。采集控制复用 `CaptureControl`，前台预热、弱网设置、实时输出 generation 查询分配给其实际调用方。视图的命令统一经过 `DefaultVoiceEngine` 生命周期检查。
- [ ] DM 改用所需操作：新唤醒执行第 2 项的替换，休眠执行 `stopRecognition(ALL_INPUT_ZONES)`；文本走第 3 项协议，建轮或提交前回调失败时取消预留。业务接纳轮次时显式按原顺序通知 Engine、旅行导览；只有采纳当前轮云端结果才放行字幕。保留播报打断时序。
- [ ] 在 App 将按钮处理函数改为 `startManualInput` 和 `finishManualInput`；前后台继续控制物理录音。迁移三类监听和 `captureState` 消费者、AndroidTest、测试替身及无参识别调用。移除 App 的 `EngineSessionControl by engine` 包装和旧七成员契约，保留同文件内仍在使用的事件及值类型。
- [ ] 扩展 `VoiceBusinessServiceTest.kt` 和 `MainViewModelSessionTest.kt`，验证每次接纳只通知一次、迟到云端结果不能释放新轮字幕、模式切换后旧视图拒绝命令。运行 `./gradlew :dm:test :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest :app:assembleIflytekDebugAndroidTest :app:assembleOpenDebugAndroidTest -PuseIflytekStub=true`。通过后提交调用方迁移。

### 5. 收回 SpeechPipeline 内部组件，简化 EngineRuntime

- [ ] 在 `:engine:android` 的 `SpeechPipeline.kt` 将 `candidates` 和 `input` 设为私有。为工厂实际使用的本地请求准入、字幕输入与重置、云端断开提供有具体含义的入口。删掉无独立行为的识别状态转发。
- [ ] 将 `EngineRuntime` 收敛为本代已装配资源的持有者，由门面在命令准入后调用采集或管线。将第 4 项暂留在运行时的委托合并到对应所有者，保留关闭顺序、在途命令计数和事件分发屏障。
- [ ] 搜索生产代码，验收 `EngineSessionControl`、`pipeline.candidates` 均无引用；确认 App 未依赖渠道实现，也未通过类型转换访问内部管线。检查 `voice-core/SpeechPipeline.kt` 中的 ASR 契约未被同名文件迁移误伤。
- [ ] 跑第 1、4 项测试及 `./gradlew verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary`；确认释放、弱网和本地/云端仲裁行为后提交。

### 6. 双渠道真机验收，通过 PR 合入

- [ ] 使用各自真实渠道的 SDK 和已有模型，以 `-PengineDeviceTestFixtures=true` 构建目标 APK 与 AndroidTest APK。按 [设备验收记录](../../99-archive/qa/engine-facade-device-20261207.md) 准备 PHB110 回放样本，运行 AndroidJUnitRunner 时传 `-e requireOfflineSemanticFixture true`。记录目标提交、设备、用例数、失败或跳过项。
- [ ] Open 既有 13 项、讯飞既有 12 项须全部通过；新增测试另计。逐项确认首轮唤醒、手动录音、自动续听的独立录音 ID、播报打断、前后台、同进程释放重建。讯飞再覆盖重新安装后冷启动。用真实渠道打包检查确认每个 APK 仅带所选链路。
- [ ] 更新 QA 记录，在功能分支提交并推送，向远程 `dev` 发 PR。执行现有 CI、双渠道 lint、覆盖率及包内容检查。GitHub 合并成功后，本地 `dev` 执行 `git pull --ff-only origin dev`，核对本地与远程哈希。

## 审查时优先核对

1. **重复启用与新唤醒**：前者保持许可身份，后者使旧身份失效（任务 2）。
2. **跨轮迟到数据**：旧帧、旧清理、旧字幕均不能影响新轮，已定稿结果仍可仲裁（任务 2、4）。
3. **两阶段文本中断**：取消与释放均能回收请求名额及等待任务（任务 3）。
4. **回调重入与释放**：监听器中可以开启识别，释放期间所有能力视图受同一保护（任务 1、4、5）。
5. **编译期选择与真实采集**：每个渠道只有一条运行链；stub 测试与真实 SDK 真机验收分别记录（任务 6）。

# Engine 统一门面设计（dev 基线）

状态：已按本设计实施。验证范围见对应实施计划。

基线：本地 `dev`、`origin/dev` 与当前 HEAD 均为 `7c908213b28f8750b5d4ed929909f5a06129f212`。这里的 origin/dev 是本地远端跟踪引用，本次未 fetch。工作区未提交的讯飞双能力改动不作为本设计基线。

## 1. 目标与已有问题

Engine 自己完成引擎装配、初始化、资源释放、录音、音区识别准入和结果输出。App 只消费门面，不了解录音器、渠道适配器、候选协调器及其回调接线。

用户要求的核心接口共十项：初始化、释放、是否 ready、开启录音、停止录音、开启识别（doa）、停止识别（doa）、注册初始化监听、注册识别监听、注册语义监听。

dev 中的具体问题：

- `app/VoiceEngine.kt` 同时装配 `RecognitionInput`、`CandidateCoordinator` 和 `VoiceBusinessService`，并公开 `candidates`、`conversation`。调用方可以绕过门面。
- `app/VoiceEngineFactory.kt` 同时组装本地引擎、云端识别、仲裁、DM、业务执行和 TTS，职责横跨多个模块。
- `MainViewModel.initializeAssembly/buildEngine/buildMicrophoneRouter` 仍然创建渠道、录音器、唤醒器，并逐条转接 PCM、VAD、ASR 和 DM 回调。
- `app/GatewayAdapter.kt` 中的 `GatewayCloudRunner` 混有云 ASR/NLU、导航上下文、旅行讲解和 TTS 创建，不能整类平移进 Engine。
- `engine:api/Engine` 实际是 DM 使用的请求控制接口；`CandidateCoordinator` 实现它，但它不具备初始化、录音和释放能力，不能当作完整 SDK 门面。
- `assemblyReady` 表示对象装配完成；现有 `canTriggerManual` 也不要求所有必要组件达到 READY，二者都不能直接实现新的 `isReady()`。

## 2. 方案与模块结构

建议方案：保留 JVM 核心 `:engine`，在 Engine 目录内增加 Android 运行时 `:engine:android`。统一门面的协议在 `:engine:api`，实现和 Factory 在 `:engine:android`。

其他方案：把整个 `:engine` 改成 Android 库可以少一个子模块，但会影响核心算法的构建和 JVM 测试；只把两个类移到 `:engine:channels` 会继续混合渠道、生命周期和跨模块装配。两种方案都不能单靠移动文件解决现有依赖问题。

实现采用 JVM 核心与 Android 运行时分离的方案。

```text
app                         UI、权限、生命周期、应用级模块接线
 ├─ engine:android          VoiceEngineFactory、DefaultVoiceEngine、资源装配
 │   ├─ engine:api          VoiceEngine、配置、事件、监听、DM 协议
 │   ├─ engine             RecognitionInput / CandidateCoordinator / 仲裁
 │   ├─ engine:channels    所选渠道、本地 SDK、MicrophoneRouter、WakeWord
 │   ├─ engine:audio-frontend
 │   └─ common             通信、会话、遥测
 ├─ dm                     对话状态、准入策略、结果采用、输出调度
 ├─ business               导航、车控、旅行讲解
 └─ tts                    合成、缓存、播放、播放身份校验
```

依赖规则：

- `:engine`、`:engine:api` 保持纯 Kotlin/JVM；Android Context 只出现在 `:engine:android` 的创建入口。
- Engine 实现不依赖 `:app`、`:dm`、`:business` 或 TTS 实现。音频回声参考使用通用音频端口，不把播放策略放进 Engine。
- `:engine:android` 依赖 `:engine:channels`，后者维持对 `:engine` 的依赖；不增加反向依赖，避免环。
- App 通过 `:engine:android` 引入实现，业务调用只 import `:engine:api`。禁止直接使用 `CandidateCoordinator`、`RecognitionInput`、`SpeechChannel`、`AudioRecorder`、`MicrophoneRouter`。
- `:dm` 继续只依赖 Engine API，不依赖 Android 运行时。
- 当前 `SpeechChannel.createPlaybackDriver` 及其 `:tts`、`:tts:android` 依赖迁入 TTS 的渠道装配；采集与播放之间只交换 render PCM 和 speaking 等音频事实。

## 3. 门面接口

以下为协议草图，辅助类型在实施时补齐；不是已经实现的代码。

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

fun interface Registration { fun unregister() }
```

`VoiceEngineFactory.create(applicationContext, platformPorts)` 位于 `:engine:android`，返回 `VoiceEngine`。创建时不打开麦克风、不启动识别、不连接网络；`initialize` 才进行装配和资源初始化。Factory 不接收 `BusinessHandler`、`AppDialogueManager`、`TtsPlayer` 或 UI 回调。

`EngineConfig` 只包含音频、渠道、ASR/NLU、云识别及诊断配置。App 选择产品模式并映射配置，SDK 凭据和渠道校验在 Engine 内处理。产品导航配置和 TTS 缓存配置不进入该类型。

`EngineCommandResult` 区分 `Accepted`、`AlreadyInState` 和 `Rejected(reason)`，拒绝原因至少包括未初始化、已释放、无录音权限、采集不可用、识别路径不可用、不支持的音区。对于异步设备启动，Accepted 仅表示已受理，实际成功或失败由带操作标识的状态事件报告。

十项接口是核心集合，不意味着删除 dev 已有的文本输入、唤醒、续听或实时对话能力。完整兼容接口见第 7 节；这些能力也通过公开协议调用，不开放内部实现对象。

## 4. 初始化、ready 与释放

生命周期：`NEW → INITIALIZING → INITIALIZED → RELEASING → RELEASED`；初始化无法完成时进入 `FAILED`。READY 是 INITIALIZED 状态下的动态能力，不等于构造完成或 WebSocket 已连接。

- `initialize` 在后台完成渠道检查、模型/SDK 初始化、音频前端准备、云识别注册和有界连接尝试，不启动持续录音。
- 同一实例、同一配置的并发初始化共享一个结果；INITIALIZED 后同配置重复调用返回当前快照。配置变化或 FAILED 后重试创建新实例，避免半初始化资源复用。
- FAILED 专指配置无效或运行时装配无法成立；缺少权限、可恢复的网络/设备问题记录为 INITIALIZED 下的不可用能力，允许条件恢复后重新探测，不要求为每次授权重建实例。
- `release` 可以与初始化并发：关闭新调用入口，作废 generation，取消初始化与识别任务，解除监听桥，停止采集及唤醒，释放 SDK、前端、通信订阅，最后结束 Engine 自有作用域。重复调用等待同一次释放完成。
- 释放失败不能中断其余资源回收；记录诊断，释放后的实例不允许重新初始化。
- `isReady = initialized && capturePrerequisitesReady && anyEnabledRecognitionRouteReady`。
- `capturePrerequisitesReady` 包括权限、配置、前端准备和采集设备前置检查；它不保证稍后申请麦克风一定成功。启动时仍检查设备占用和权限撤销。
- 本地可用、云端失败时可降级 ready；云端可用、本地不可用时同理；离线模式不把禁用的云端计为失败。两条路径都不可用则 false。
- 唤醒、AEC、辅助 VAD 不作为所有模式的共同门槛，按所需能力单独报告。TTS 或导航故障不改变 Engine ready。
- 停止录音或关闭所有音区不会让 ready 变 false。权限撤销、必要前端故障、最后一条可用识别路径故障会更新 ready；恢复后也更新。
- 麦克风不具备条件时文本链仍可单独可用，用能力快照表达，不用一个 ready 布尔值代表所有功能。

初始化监听收到的 `EngineInitSnapshot` 含 generation、lifecycle、ready、各能力状态、组件错误及降级原因。注册后先收到当前快照；初始化结束、运行期故障与恢复都发布变化。App 负责把错误码映射为提示文案。

## 5. 录音与识别分离

本提案将“录音”解释为物理采集生命周期，将“识别”解释为按 doa 开关的新输入准入。两者分别控制，初始化后两者均关闭。

| 操作 | 采集 | 识别准入 | 已定稿请求 |
| --- | --- | --- | --- |
| startRecording | 启动共享麦克风和音频处理 | 不自动开放音区 | 不变 |
| stopRecording | 结束有效输入、排空尾帧并停止共享采集及监听 | 保留音区开关 | 继续产生结果 |
| startRecognition(doa) | 不自动启动麦克风 | 开放该音区的新输入 | 不变 |
| stopRecognition(doa) | 保持采集，唤醒等能力可继续消费 | 关闭指定音区，作废未定稿输入许可 | 继续仲裁并输出 |
| release | 停止并释放全部采集资源 | 关闭全部音区 | 取消，不再对外输出 |

约束与兼容：

- 延续 dev 的 doa 约定：正整数是音区标识，`MONO_INPUT_ZONE = 1`；`stopRecognition(0)` 关闭全部音区。这里不是物理角度值。
- 当前单声道设备只支持音区 1；不支持的音区返回错误，不偷偷映射为 1。保留核心多音区准入模型，不声称现有硬件支持多音区并发。
- 重新开放音区生成新许可，旧音频、旧 partial 和旧未定稿请求不能借此复活；开放发生在采集途中时，以新的输入边界开始，不补送此前关闭期间的音频。
- `stopRecording` 在所属串行控制上下文中完成尾帧定稿；若与 stopRecognition 竞争，以控制操作和定稿的先后顺序为准。已经定稿可完成，尚未定稿且许可失效的输入丢弃。
- 禁止把当前 `MicrophoneRouter.startManualTurn()` 直接当作 startRecording：它会合成 wake 并触发 DM。拆出物理采集和手动交互两个入口。
- 禁止把现有 `stopTurn()` 直接当作 stopRecording：结束一轮后它可能恢复唤醒监听。新增门面的 stopRecording 必须确实停止物理采集，直到下一次显式启动。
- 产品的“按住说话/抬手”、常驻唤醒和续听保留：手动交互及一轮结束使用第 7 节的输入会话协议；抬手可以结束这一轮而保持麦克风监听。退后台通过 stopRecording 停止采集；回前台按产品策略重新启动。

## 6. 三类监听

### 初始化监听

输出生命周期和组件能力快照，不掺杂识别文本。包含初始化失败、降级成功、权限/设备故障和恢复。注册后的当前快照与后续变化保持顺序，不允许先收到新状态再收到旧快照。

### 识别监听

以 typed event 输出采集状态/失败、Wake、Capture Started/Opened/Finalized/Cancelled、ASR 文本、ASR 话语成立、无匹配和识别失败。保留 dev 对“文本显示”和“话语成立”的区分。

文本事件复用 `AsrEvent` 的 recordId、doa、source、text、isFinal、realtime，并增加 Engine generation。ASR 文本沿用 `TranscriptArbiter` 的既有准入/去重规则，不等待语义仲裁；raw SDK 输出不直接发给 UI。

### 语义监听

普通语音和文本请求只输出端云仲裁后的结果，保持 `EngineResult.Local/Cloud` 载荷；事件包含 generation、requestId/recordId、输入来源、音区（文本输入为空）和选中的语义来源。内部候选及仲裁日志属于诊断，不冒充最终语义。

同一结果键在一次 Engine generation 中只交付一次。DM 是否仍采用这个结果由 DM 判断，Engine 不用当前对话状态吞掉合法已定稿结果。

为兼容 dev，语义监听是事件接口，除最终结果外还区分 Pending、已放行 ReplyCaption、TextFailure、RealtimeSpeechStarted、RealtimeReply。实时流保留 generation/responseId，明确标记为实时输出，不冒充普通双路仲裁结果，也不在 Engine 内触发播放。

监听规则：

- 支持多个订阅，每次注册返回独立 Registration；unregister 幂等。UI 订阅不能替换 DM 订阅。
- 事件在 Engine 的串行事件上下文交付，携带单调序号；不在 SDK 回调线程、音频实时线程或资源锁内执行外部监听。UI 自行切换到主线程。
- 对同一请求，DM 所需的输入事实、话语成立、最终语义和放行字幕必须按因果顺序交付。不能将三类监听分别放到无序线程池。
- Wake/手动输入触发与输入准入之间设置明确屏障：先交付 Wake，由 DM 在同一控制上下文完成音区开启，再创建输入许可并开始该轮。来自当前事件回调的准入命令在该上下文内生效，不能排到输入启动之后；来自外部线程的命令排队处理。监听代码不在资源锁内执行。否则 dev 的同步 onWake 接线改为事件后会丢失首轮音频。
- 外部监听异常隔离并记录；耗时监听需要调用方转移工作。队列对 partial/状态可合并，对 final、错误和状态边界采用有界背压或明确失败收口，禁止静默丢失和无界堆积。
- 仅初始化监听回放当前快照；识别/语义不回放历史结果，避免重新订阅导致重复执行业务。
- unregister 阻止新的回调开始；已经执行的回调允许返回。release 返回后没有回调在途，也不会再开始回调；不能在监听回调内阻塞等待 release，应从外部作用域发起。
- RELEASED 作为最后生命周期事件发布后清空订阅；释放后的新注册返回明确错误，不保留订阅引用。

## 7. DM、TTS 与 common 的接线

App 中保留一个很薄的应用组合根，负责创建 Engine、DM、business、TTS 并连接公开端口；Engine 内部对象的创建和回调绑定全部移走。

DM 适配逻辑放在 `:dm`，不能把 `VoiceBusinessService` 换个名字移入 Engine：

1. 通过识别监听消费 Wake、Capture、ASR 和话语成立，更新对话状态。
2. 通过语义监听消费最终结果、pending、字幕和实时输出，决定业务执行、播放或丢弃旧轮。
3. 通过 Engine 的公开会话控制协议提交文本、确认输入和放行字幕；不能访问 `candidates` 或 `conversation`。
4. DM 决定 Idle/Turn/FollowUp、实时模式及播放打断策略；把带交互身份和 generation 的输入模式发送给 Engine。Engine 只实施采集路由，不读取 `DialogueSnapshot`。

兼容协议的具体边界：

- 将现有窄接口 `Engine` 更名为 `EngineSessionControl`，保留 `submitText(requestId, text)`、`finalizeTextInput(requestId)`、`confirmTurn(recordId)`、`releaseReplyText(recordId)` 等 DM 协议。
- 在 API 中增加会话输入控制：开始手动输入、结束/取消当前输入、设置 Idle/Turn/FollowUp 路由、启停实时输入及其身份。它们委托门面内部的同一控制队列与同一生命周期检查，不另造 Engine 实例。
- 完整的公开 `VoiceEngine` 继承该会话控制协议；第 3 节展示的是十项核心 API。App 普通 UI 只使用核心接口，应用组合根可把同一个对象以窄接口交给 DM。
- `MicrophoneEvents` 的 PCM/VAD/append/finish 等低层回调成为 Engine 内部接线。现有 `RecordingSession` 拆为 DM 的模式决策与 Engine 的输入实施，删除 App 中逐条转发的匿名子类。
- 原 `EngineEvents.onTurnUnrecognized/onTextFailure` 的 Boolean 返回仅用于调用端判断处理效果时，改为事件通知；DM 自己记录是否消费，Engine 不依赖业务处理返回值。保留必要的输入确认协议，避免改变准入顺序。

共享通信与播放：

- common 提供 `GatewayConnectionOwner`（提案名称），持有唯一连接和 GatewaySession，并提供独立订阅/租约。Engine、business、TTS 使用各自协议端口；应用组合根持有 owner。
- Engine Factory 从 common 的连接提供端口取得自己的租约并内部创建云 ASR/NLU。释放 Engine 仅释放其请求、订阅及租约；不误关业务/TTS 仍在使用的连接。整个应用退出由组合根释放 owner。
- 原 GatewayCloudRunner 拆为 Engine 云识别运行时、business/DM 导航及旅行讲解绑定、TTS 合成绑定。Engine 只读取 common 中立的请求上下文，不 import 导航领域类型。
- 导航上下文序列化及恢复由 business/DM 适配器完成，再通过 common 端口提供给请求；旅行讲解流归 business；TTS synthesizer、缓存、播放驱动归 TTS。
- 播放 speaking 状态和带身份/时序的 render PCM 经通用音频接口输入 Engine，用于 AEC/检测。该接口声明位于中立 API，不能让 App 取出 AudioRecorder 来绑定。
- 将 `SpeechChannel.createPlaybackDriver` 拆到 TTS Android 装配，同时保持 iflytek/open 渠道的播放器选择和 render reference 功能。
- App 的 `BuildConfig.DEBUG` 等作为配置值传入，Engine 不读取 App BuildConfig。Engine 相关 telemetry stage 定义迁入 Engine/common，业务和播放遥测由对应模块上报。

## 8. 迁移顺序与范围

本轮设计覆盖以下迁移，实施时以 dev 独立工作区为基线，保留当前工作区的讯飞改动：

1. 固定 API 契约与测试：VoiceEngine、监听事件、初始化快照、命令结果、会话控制协议及中立音频/通信端口。
2. 拆分 GatewayAdapter 和渠道播放装配，消除 Engine 运行时对 DM/business/TTS 实现的潜在依赖。
3. 新建 `:engine:android`，将 VoiceEngine 中的输入/识别职责迁入 DefaultVoiceEngine，并将 Factory 的 Engine 部分、AudioRecorder、WakeWordFactory、MicrophoneRouter 装配及 health 汇总收进去。
4. 将 VoiceBusinessService、TTS 和业务装配移到应用组合根；在 DM 内完成事件适配与输入模式策略。
5. 替换 MainViewModel：仅调用门面、观察状态、转发应用生命周期；删除 buildEngine/buildMicrophoneRouter 中的底层接线。模式切换先等待旧 Engine release，再创建新实例。
6. 删除 `com.autovoice.app.VoiceEngine/VoiceEngineFactory` 和旧 GatewayCloudRunner 混合装配，不以 App typealias 或包装器留下同名旧入口。
7. 更新两个渠道的测试、模块边界约束和开发说明。

本轮不改变端云仲裁策略、导航业务规则、SDK 选型、服务端协议，不把未提交的讯飞双能力实现混入基线，也不承诺新增真实多麦阵列支持。

## 9. 验收

- 结构：App 无 Engine 内部类直接引用；Engine 无 App/DM/business/TTS 实现依赖；两个渠道可构建；依赖图无环。
- 生命周期：并发 initialize、重复 release、初始化中 release、部分创建失败、模式切换、旧 generation 回调均有验证。
- ready：本地/云端单路可用、双路不可用、权限缺失/恢复、采集失败、可选唤醒失败、文本独立可用均有验证。
- 录音：初始化不打开麦克风；单独 startRecognition 不录音；stopRecording 后不自动恢复唤醒采集；保留抬手结束输入后常驻唤醒的产品流程。
- 准入：停止识别不停止录音；关闭音区后新音频拒绝；重新开启不复活旧许可；已定稿 NLU 可完成；release 后结果不再送出。
- 监听：晚注册拿到初始化快照，ASR partial/final 和语义互不混淆，多订阅/注销/监听异常/事件顺序/结果去重正确。
- 兼容：显式文本、Wake、手动输入、续听、打断、实时聊天、仲裁后字幕、导航上下文恢复、旅行讲解和 TTS 身份校验保留。
- 验证层级：核心与 DM JVM 测试、两个 Android 渠道单元测试与 Debug 构建、设备测试编译；实体录音、离线 SDK 授权、AEC 和唤醒另做设备验证，不能以 stub 测试代替。

## 10. 实施采用的设计选择

本提案建议统一采用：JVM 核心 + Engine Android 门面、物理录音与 doa 识别独立、ready 表示采集前置条件满足且至少一条识别路径可用、DM/business/TTS 留在各自模块。

其中“停止录音会停止物理采集，抬手仅结束一轮使用独立会话接口”是对用户术语的具体解释，已用于本次实现。实施细节如文件拆分、内部调度实现和辅助类型命名可由实现者决定，但不得改变上述生命周期、事件顺序与依赖约束。

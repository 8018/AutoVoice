# 小麦后台助手与对话弹窗

设计提案 · 2026-12-12 · [打开可交互原型](assistant-preview.html)

## 解锁自动恢复与排查

后台唤醒只在用户主动开启的前台服务中恢复。显示屏状态变化、供电变化、助手重新就绪和系统广播都会触发检查。亮屏后短暂加密检查，仍需确认设备可交互且锁屏已消失。每秒一次的工作线程采样可在广播被跳过时触发检查。录音操作在主线程串行执行。整个进程被系统冻结时，应用只能在重新获得调度后响应。

在 USB 供电、充电器供电和电池供电下分别测试。充电器测试可用已配对的无线调试，或复现后再连电脑读取历史。先确认锁屏时录音已停止，再解锁到桌面，期间不打开小麦或点击通知。记录从锁屏消失到录音恢复的时间，目标不超过 2 秒，并试说「小麦小麦」或「你好麦麦」确认弹窗。最后主动停止监听，再锁屏解锁，确认不会自行启动。

讯飞调试版可用以下命令交叉核对。私有记录循环保留 96 条，按第一列时间戳排序，第二列为开机后的毫秒数。仅记录状态与时间，不采集对话内容。

```sh
adb shell run-as com.autovoice.app cat shared_prefs/wake_events.xml
adb shell cmd appops get com.autovoice.app RECORD_AUDIO
adb logcat -d -v time -s AutoVoiceWake
```

关注 `probe gapMs`（包含深度睡眠时间）、`main delayMs`、`waiting reason`、`wake resume requested` 和 `keyword ready`。调度间隔长本身不足以证明系统冻结。对照系统解锁时间、录音记录和实际唤醒结果再判断。

## 首版实现与验证范围

发布标签 `v2026.12.12` 在 main 的 `0f50dd53`，仅包含本次开发前的基线。助手开发分支 `codex/background-assistant` 从 dev 的 `86da96b4` 起步。下文“一手依据”记录的是改造前状态。

- 打开应用，按需授权麦克风，点击「设为默认语音助手」。授权完成后点「试说一句」，再从其他应用用系统助手入口唤起。首次安装若讯飞资源访问受限，可展开「导航定位与离线资源权限」单独处理。未设为默认时，保留原有应用内前台唤醒，离开页面即停录。
- 设为默认后，后台唤醒默认关闭。开启时需允许通知，在应用内或通知中可停止。息屏时保留前台服务并释放麦克风，解锁后自动恢复本次开启的监听。服务被强制停止或设备重启后需手动开启。系统静音检查使用 API 29 及以上的当前录音配置。
- 实现采用同进程的系统入口和独立运行服务。运行服务通过 ViewModelStore 复用原有 MainViewModel 和 AppVoiceSession，系统入口不创建引擎。系统会话和主页面按需绑定服务，软件唤醒额外使用 microphone 前台服务。助手按键走独立的 VAD 自动收尾路径，热词命中只请求窗口。系统听写适配器与车辆指令处理隔离。
- 桌面验证覆盖双渠道构建、单元测试、设备测试代码编译、Lint 和打包后 XML 检查。仍需按文末表格实测设备角色选择、手势分发、唤醒授权、音频、功耗与隐私。原型展示的是交互意图，不能当作真机证据。

## 使用体验

打开 AutoVoice 进入设置和试用页，首屏只显示「默认助手」「后台唤醒」「试说一句」。引擎、端云仲裁、模拟声区移到调试页。默认关闭后台唤醒。引导用户先设为默认助手、授权麦克风，按语音键试说一句，最后自行决定是否开启「小麦小麦」或「你好麦麦」。说明开启后会持续使用麦克风、耗电和如何暂停。定位仅在需要时申请，媒体与存储按实际渠道需求单独处理。

| 状态 | 用户体验 | 待机时的麦克风 |
|---|---|---|
| 未设为默认或设备不支持 | 应用内试用，显示可用的设置入口 | 关闭 |
| 已设为默认，唤醒关闭 | 其他应用上使用系统助手手势或已适配的按键 | 关闭 |
| 已设为默认，唤醒开启且引擎就绪 | 增加本地唤醒词，持续通知提供「暂停」「退出监听」 | 仅本地检测 |
| 唤醒引擎授权失败 | 保留可用的按键输入，显示具体原因 | 关闭 |
| 录音被禁止 | 不显示“正在听”，提示恢复权限，可用时提供文字输入 | 关闭 |

仅在解锁后使用。锁屏即取消当前轮、隐藏内容、停止采集，同时取消启动和弹窗超时计时器。亮屏仍有锁屏界面时继续等待。收到解锁事件或检测到已解锁时，核对默认助手、录音权限、通知和音频可用性后再恢复。切换助手、撤权、用户停止服务或重启后，不静默恢复采集。

复验时先回到桌面，锁屏超过 30 秒，确认前台服务仍在且录音停止。仅点亮屏幕时录音应保持停止。解锁后无需打开主页面即可说「小麦小麦」或「你好麦麦」。重复两次，再从通知停止监听，确认下一次锁屏和解锁不会重新打开麦克风。

PHB110 长时间后台测试需查看厂商冻结日志。2026-12-13 的一次复现中，系统已解锁而通知仍为暂停，OplusHansManager 在 02:40:24.281 执行 forceUnfreezeApp，02:40:24.369 引擎才重新启用唤醒。验收时先被动采集 logcat 和系统录音事件，避免直接调用应用服务改变冻结状态。若解锁后仍暂停，可点击通知中的「恢复监听」触发状态复查，或在应用内打开耗电管理检查后台限制。恢复操作不会在锁屏或用户已停止服务时重新启动录音。

### 弹窗规则

待命时地图上没有浮球或卡片。原型启动页是演示入口。真正唤起后直接听指令，不要求再说唤醒词。竖屏底部留 16 dp 边距，横屏放在避开路线和转向提示的一侧，宽度上限 440 dp，触控目标至少 48 dp。优先展示状态、当前转写、回答和关闭按钮。候选项直接放在同一个窗口，不叠加第二个对话框。大字号或空间不足时滚动候选区，保留关闭按钮。

| 阶段 | 用户看到或听到的内容 | 退出条件 |
|---|---|---|
| 准备 → 聆听 | 采集就绪后才显示「我在听」和波形 | 8 秒无语音收起 |
| 理解 → 执行 | 「找附近的充电站」和进度，保留取消 | 超时显示重试，忽略迟到回调 |
| 追问 | 「去哪个？」可说序号或点选，最多同时展示 3 条 | 15 秒无响应清理候选 |
| 播报 | 保留回复并显示「可以继续说」 | 播报结束后延时聆听 10 秒，未接话则收起，开始接话后取消原倒计时。启动导航成功后优先让出地图 |

明确说「退下」「退出对话」等退出指令时，指令执行成功后停止播报并立即关闭当前助手窗口，跳过延时聆听。后台唤醒开关保持原状。退出事件不传给下次打开的窗口。

返回、关闭和外部取消统一结束本轮、停止播报、撤销未提交的选择。已提交的导航不会被关闭弹窗撤销。播报中再按键可打断，语音打断按引擎实际能力显示。首版不读取前台应用的截图或内容。示例时间均为待实测的产品参数。

## 一手依据与实现边界

1. [MainActivity](../AutoVoice/app/src/main/kotlin/com/autovoice/app/MainActivity.kt) 的 onStop 经 [MainViewModel](../AutoVoice/app/src/main/kotlin/com/autovoice/app/MainViewModel.kt) 进入 [AppVoiceSession](../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceSession.kt)，会取消输入、重置对话并停录。AppDialogueManager.onBackground 还会终止导航选项。页面退后台与整个语音会话结束必须拆开。
2. [Android 清单](../AutoVoice/app/src/main/AndroidManifest.xml) 当前只有主 Activity。[构建配置](../AutoVoice/app/build.gradle.kts) 为 target 34，最低 API 26，open 最低 27。[RoleManager](https://developer.android.com/reference/android/app/role/RoleManager#ROLE_ASSISTANT) 从 API 29 提供角色请求。先检查角色可用性和持有状态，经用户授权后再验证实际激活的服务。低版本或厂商不提供角色请求时打开可解析的默认助手设置，无法激活就回退应用内。
3. [VoiceInteractionService](https://developer.android.com/reference/android/service/voice/VoiceInteractionService) 由系统管理，保持轻量。注册 VoiceInteractionService、VoiceInteractionSessionService、voice-interaction-service XML 和系统绑定权限 BIND_VOICE_INTERACTION，声明 supportsAssist，按目标系统验证识别服务配置及候选资格。使用 [VoiceInteractionSession](https://developer.android.com/reference/android/service/voice/VoiceInteractionSession) 的 onCreateContentView 承载弹窗，避免申请悬浮窗权限。若复用 Compose，显式提供生命周期与保存状态的 owner，并在销毁时释放组合。
4. [麦克风前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone) 和 [后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) 分别约束采集和启动。默认助手身份不保证厂商支持低功耗热词。软件监听由可见设置页经用户操作启动 microphone 类型前台服务，声明 FOREGROUND_SERVICE、FOREGROUND_SERVICE_MICROPHONE，检查 RECORD_AUDIO，创建通知渠道并及时进入前台。通知不可见时首版不启用持续监听。按键对话单独验证助手服务豁免及实际录音能力，失败时明确引导回应用。禁止依赖开机广播强拉麦克风。
5. [原项目渠道说明](superpowers/specs/2026-11-08-open-speech-channel-design.md) 记录了 8295 目标及两渠道的讯飞唤醒依赖。[AAOS 按键分发](https://source.android.com/docs/automotive/voice/voice_interaction_guide/integration_flows) 区分长短按和投屏优先级。先确认车机 ROM 是否为 AAOS，再测方向盘短按、长按、蓝牙、投屏和休眠恢复，厂商固定路由需车厂配合。

## 开发顺序

1. 先做设备验证。用最小服务和静态 Session 窗口验证默认助手可选、按键可达、地图上可展示及采集可用。手机与车机分别记录结果。失败时先定位系统路由，避免提前搬迁整个引擎。
2. 主进程的 VoiceRuntimeService 统一持有 AppVoiceSession、引擎、对话管理、网关和播放。设置页与 Session 绑定同一服务，通过 StateFlow 订阅，只发送意图。轻量 VoiceInteractionService 可放独立进程，通过 Binder 与主进程通信，禁止多进程重复初始化 SDK。会话按需绑定，持续监听期间同一运行服务升为前台。页面退出只解绑该页面、停止页面专属刷新。导航需要位置时检查当下可用性与授权，无法获取则提示，不默认申请后台定位。
3. 复用 [MicrophoneRouter](../AutoVoice/engine/channels/src/main/kotlin/com/autovoice/engine/channels/MicrophoneRouter.kt) 单路采集。按键先确认 startRecording 成功再 startManualInput，补齐 VAD 结束和无声超时。热词已开启输入轮时只请求 showSession，不能再开一轮。用同一串行事件队列处理按键、唤醒、触摸、超时与销毁，用 sessionId、turnId、引擎代次丢弃过期结果。关闭时清理候选、云端请求、闲聊和播报，仅在持续监听仍有效时回到本地待命。
4. 最后接常驻通知、停用和异常恢复。待命时在发送入口阻断语音帧外发，检查第三方 SDK 音频与调试落盘路径。生产日志只记时间、状态、匿名轮次、错误码和计数。两种 APK 分开验证，切换默认包时旧包释放麦克风。

## 验收证据

### 改造前基线（2026-12-12，PHB110，Android 16 / API 36）

用户提供的 17:22 左右的快照显示，用户 0 的语音交互管理器已启用，当前用户受支持，状态为 No active implementation。Open 包当时没有运行中的服务。录音历史中 Open 包使用 MIC，标准包使用 VOICE_COMMUNICATION。标准包 00:39:34 曾短暂被标记为 silenced，原因未知。两包的记录需分开统计，不能从录音时长推断页面当时是否可见。

补充只读查询显示，用户 0 的语音交互服务只有 Google，ASSIST Activity 查询命中 HeyTap 和 Google，两种 AutoVoice 包均未出现。VOICE_INPUT_SETTINGS 可解析到系统 ManageAssistActivity。角色转储未显示助手持有包。上述信息只证明存在系统入口，第三方助手能否被选中、手势能否送达仍待验证。

首轮验收应在同一用户下复跑以下命令。先确认目标包的服务可解析，再经系统界面选择，核对角色持有包、活动服务组件和真实手势触发的窗口。两种入口独立检查，使用服务方案无需同时声明 ASSIST Activity。

~~~powershell
adb shell dumpsys role | Select-String 'android.app.role.ASSISTANT' -Context 0,5
adb shell cmd package query-services --brief --user 0 -a android.service.voice.VoiceInteractionService
adb shell cmd package query-activities --brief --user 0 -a android.intent.action.ASSIST
adb shell cmd package resolve-activity --brief --user 0 -a android.settings.VOICE_INPUT_SETTINGS
~~~

### 实施后验收目标（尚未实测）

| 测试 | 通过条件 | 可复核材料 |
|---|---|---|
| 角色与跨应用 | 每包各 20 次真实系统入口调用，均只出现一个窗口，关闭后仍在原应用 | 系统默认应用截图、dumpsys voiceinteraction、连续录屏与窗口记录 |
| 按键和热词 | 分开各测 50 次，报告命中率、冷暖启动及 P50/P95，建议热启动触发到窗口首帧 P95 ≤ 500 ms | Perfetto、单调时钟事件、外部同步录像。热词从检测命中计时，另报漏唤醒与每小时误唤醒 |
| 多轮与并发 | 地图切换、按键与热词同时触发、选择和关闭竞态各 20 次，重复执行和取消后新增提交均为 0 | Kotlin 协程虚拟时间测试、UI Automator、业务提交计数与轮次日志 |
| 停止与隐私 | 按键待机无活动采集，持续待机 30 分钟无音频上传，暂停后 1 秒内释放。撤权、切换角色、来电、锁屏逐项复测 | AudioRecord 状态、系统音频记录、客户端发送计数、网关收帧计数和 SDK 出站审计。仅看加密流量大小无法证明内容 |
| 功耗与稳定性 | 同机同音量同网络，关闭和打开唤醒各跑 3 轮 8 小时，报告耗电增量、温升、内存、崩溃与 ANR，依据车机预算决定是否开放 | Batterystats、Perfetto、电源仪或车机电流日志、版本号与工况 |

每次保存 APK 哈希、系统版本、渠道、操作脚本和原始记录。可先用以下只读命令采集环境，系统裁剪导致某项缺失时用系统界面和实际触发结果交叉验证。

~~~powershell
adb shell getprop ro.build.fingerprint
adb shell settings get secure assistant
adb shell settings get secure voice_interaction_service
adb shell dumpsys voiceinteraction
adb shell dumpsys activity services com.autovoice.app.open
adb shell cmd appops get com.autovoice.app.open RECORD_AUDIO
adb shell dumpsys audio
adb shell dumpsys batterystats com.autovoice.app.open
~~~

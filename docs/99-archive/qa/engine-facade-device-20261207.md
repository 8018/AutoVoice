# Engine 门面真机验收

## 2026-12-08 会话控制重构验收

基于 `dev@e7f684dd`，验收代码为 `38e6b30a`。[PR #178](https://github.com/8018/AutoVoice/pull/178)

| PHB110（Android 16） | 条件 | 结果 |
| --- | --- | --- |
| Open | 同机外放，媒体音量 100/160 | 13/13 |
| 讯飞 | 同机外放，媒体音量 100/160，要求离线语义样本 | 12/12 |
| 讯飞重新安装后冷启动 | 覆盖安装目标和测试 APK，保留模型与回放文件 | 12/12 |

Open 首次在 70/160 时通过 11/13。唤醒后续听和手动输入后续听均在等待第二轮开窗语义时超时。最终一次使用相同样本、断言和测试超时，在 100/160 通过全套。测试结束后已核对扬声器媒体音量恢复到 0/160。

两渠道均通过真实 SDK 普通 Debug APK 的包内容检查（`verify_apk.py open-real`、`iflytek-real`）。真机套件覆盖显式唤醒、手动输入、续听、播报打断与释放重建；手动输入沿用现有 ViewModel 入口，前后台切换使用实际 Activity。跨轮云端回复使用本地 WebSocket 测试服务验证。

2026-12-07 使用 PHB110（Android 16，arm64）验证基于 dev `7c908213` 的两个 Debug 渠道。目标 APK 使用真实 AIKit AAR 和设备上的模型。设备已授予录音与模型目录访问权限。Open 的 FireRed 模型修订为 `423be1acfdc5d8aaa5a485fb6263fe4ea8570b06`。

## PHB110 同机扬声器回放复验

在相同的手机媒体音量（100/160）、同一份“打开车窗”PCM、相同的首尾静音下，改变 WAV 的扬声器声道布局。双声道同时播放（单声道源）、仅左声道、左右反相的对照均未通过手动首轮加续听；仅右声道通过。把现场识别成功的人声改由原单声道回放，以及单独关闭显式 Android AEC 的诊断试验，也未恢复两项测试。差异定位在这台手机的外放到麦克风路径，现有测量不能将其进一步归因于某一种系统音效。

最终回放的唤醒词和命令词都使用右声道，左声道静音，首尾各加 500 ms 静音。已逐样本核对右声道的原始语音。正式回归使用原版 Engine、活动的系统 AEC 和原版 AndroidTest。最终两份样本连续三次运行讯飞全套均为 **12/12**（32.0 秒、31.9 秒、31.5 秒）；第三次在重新安装应用及测试 APK 后冷启动。在一次运行中，唤醒首轮返回 `window/power_on`（`254434c1-5b04-43f7-95ec-56e0d2115b9f`），自动续听再次开窗（`e86d53e6-cad6-4060-9f9f-fa78a5731260`）。手动首轮与自动续听也通过原有的双轮语义和独立轮次 ID 断言。

## 现场人声复测

PHB110 上的讯飞应用在同一进程中于 23:00:53.620 命中一次“你好飞飞”。随后出现四次完整的 VAD 起止事件，各产生一条本地语义。后三轮均有“延时聆听检测到人声，建立临时 capture”日志，期间未再次唤醒。

| 设备时间 | 输入来源 | 本地语义 |
| --- | --- | --- |
| 23:00:56.618 | 唤醒首轮 | `window/power_on` |
| 23:00:59.799 | 自动续听 | `rule.nlu/unknown` |
| 23:01:06.956 | 自动续听 | `window/power_on` |
| 23:01:10.462 | 自动续听 | `window/power_on` |

现场验证了唤醒首轮开窗，以及连续两次自动续听开窗。第一轮续听未匹配已知意图；日志未记录该轮原话。下节 10/12 为修正回放样本前的扬声器自动化成绩。

## 原厂组合包复验

讯飞使用 AIKit 2.2.17_rc6 原厂组合 AAR，包含 IVW 1.0.44 和 ESR 1.0.36。AAR 的 SHA-256 为 `48b87c9952246abcc46b43781fcb2fbe36cf7bae964c2c5bc1a602868d4e43a2`。构建时排除 AiSound 和 XTTS 的插件。对生成的未签名 Release APK 和 AAB 分别运行 `tools/native/verify_apk.py iflytek-real`，两者均通过 arm64 原生库、DEX 及资产检查。

PHB110 上两个能力均就绪，复验未再出现 `18601`。修复播报中 VAD 先建立候选录音导致 IVW 错过显式唤醒的问题后，播放中唤醒打断通过。讯飞正式样本的全套真机结果为 **10/12**。固定 PCM 离线语义通过；用手机扬声器发声时，手动结束首轮也曾得到“打开车窗”的本地语义。

两个未通过的用例均要求两个不同轮次各返回一次 `window/power_on`。在原始样本复验中，唤醒后首轮等待语义超时；手动首轮成功后的自动续听也超时。另一份语速较慢的中文合成样本未解决问题。在另一轮声学测试中，手动首轮还曾返回 `conversation`。这些数据不足以把原因确定为 AEC、VAD 或 ESR 中的某一个环节。

独立声源对照中，电脑默认音频输出已按手机日志提示播放唤醒样本，但手机在测试窗口内未报告唤醒，故该轮未进入命令阶段。下一次现场验收应使用人声或确认手机能清晰拾取的外部扬声器。

同一版代码的 Open 真机全套复跑 **13/13**。前一次运行有一个续听轮次已返回开窗语义，但断言当时未观察到对应的最终转写；未改代码和断言，复跑全部通过。

## 使用独立核心的早期基线

| 场景 | Open | 讯飞 |
| --- | --- | --- |
| 初始化、物理录音启停、识别开关独立、释放 | 通过 | 通过 |
| 前后台麦克风状态、离线→完整→离线模式切换 | 通过 | 通过 |
| 冷启动后扬声器播放“你好飞飞”，麦克风拾音 | 命中唤醒词，打开首轮 | 命中唤醒词，打开首轮 |
| 手动首轮与续听 | 实录两次“打开车窗”，各返回一个独立轮次的开窗语义 | 命令词引擎初始化失败，未产生语义 |
| 唤醒后的首轮与续听 | 同一会话连续产生两个 `window/power_on`，轮次 ID 分别为 `be83ef1e-5087-439c-8a3a-5b7cf771f8f9` 和 `66c5a1d8-f109-4e21-9a5c-09880073fdb9` | 受同一命令词故障阻塞 |
| 关闭云端，注入固定 PCM | 一次 final、一条本地语义，generation、音区和轮次一致 | 本地 ASR 失败，门面报告未就绪 |
| 网关主动拒连 | 云组件失败，本地就绪，可打开识别 | 两条路径均不可用，释放正常 |
| AEC | 物理采集期间，真实 AudioTrack 的参考帧进入 WebRTC AEC | 系统 AEC 已附着到活动录音会话 |
| 同进程释放并重建 | 先运行 AEC，再重建 Engine，成功唤醒 | 相同顺序通过 |
| 播放中显式唤醒打断 | 播放中的真实驱动收到对应 playbackId 的中断，新轮麦克风保持活动 | 手机扬声器和独立电脑扬声器均未触发显式唤醒；独立声源实测由 VAD 先开启待确认轮 |

Open 的播放用例还覆盖了真实写入、排空、流式完成与停止。声学测试使用机身扬声器，测试后恢复原媒体音量。这里统计的是 Engine 语义回调次数；车身执行器动作、回声衰减分贝及远端实时对话未作测量。

讯飞共享运行时报告 READY，离线命令能力 `e75f07b62` 的 `engineInit` 实际返回 `18601`。本次记录对应使用 IVW 核心与两种插件的构建。项目方已确认讯飞授权有效。交付约束为构建时选择 Open 或讯飞整链；讯飞包需要同一 AIKit 核心支持 IVW 与 ESR。

Open 最终全套 13/13 通过。讯飞全套 6/12 通过，其中 5 个失败用例依赖离线命令词，另 1 个是播放中显式唤醒打断。独立声源复测中，VAD 在播放唤醒词后先建立候选输入；按 dev 的策略，这时暂停 IVW，等待 ASR/NLU 确认打断。本次保留该策略。

真机复现的两处生命周期问题已修复。Open 在 FireRed 模型加载中释放时可正常等待原生所有者完成清理。两渠道的讯飞唤醒会话在尚未收到首帧时也会按 BEGIN、END、end 顺序关闭；此前在同一进程中重新启动 IVW 会返回 `10005`。

## 编译期拆分后的对照验证

在同一台 PHB110 上，使用与两份 Android SDK 配置匹配的同一组凭据。Open 包使用原厂 IVW AAR，实际通过全部 13 项真机测试。检查两个 Debug APK 的 DEX，只有 Open 包含 FireRed 与 Open PCM 播放器，只有讯飞包包含命令词适配器与 TtsPlayer。两个包都包含 IVW。

为区分能力插件和核心的影响，在讯飞 Debug 包固定 IVW 与 ESR 两个插件，每次仅打入一个 arm64 `libAIKIT.so`。

| 实验输入 | 麦克风实测“你好飞飞” | 离线识别“打开车窗” |
| --- | --- | --- |
| 现有 IVW 核心 | 通过 | ESR 初始化返回 `18601` |
| 现有 ESR 核心 | IVW 返回 `18601` | 通过，唯一语义为 `window/power_on` |

两个单项能力均已在有效授权下运行成功。供应方交付的双能力单核心 AAR 仍是讯飞整链验收所需的输入。取得后应使用同一个讯飞 APK 运行 `AcousticCaptureDeviceTest#acousticWakeAndFollowUp`，在一次引擎生命周期内验证唤醒、首轮命令和续听。

## 复测

使用 `-PengineDeviceTestFixtures=true` 构建目标 Debug APK 与 AndroidTest APK，安装同一渠道的两个包。运行 `OfflineSemanticDeviceTest` 时传入 `-e requireOfflineSemanticFixture true`。普通 Debug 构建不打入验收样本。

物理录音与模式切换使用 `VoiceEngineDeviceTest`。声学验收使用 `AcousticCaptureDeviceTest`，在目标应用的私有 `files/acoustic` 目录准备含“你好飞飞”的 `wake.wav` 和含“打开车窗”的 `command.wav`，并将媒体音量设为可听。通过 AndroidJUnitRunner 的 `-e class` 参数可分别复测各方法。

### 重现讯飞 PHB110 同机回放

在 `AutoVoice/` 下准备两个 16 kHz、16 位、单声道 PCM WAV。唤醒样本说“你好飞飞”，下例中的命令样本为仓库内的“打开车窗”。第一个参数替换为实际唤醒文件路径。将生成的两个文件放到讯飞目标应用的私有目录，再将手机媒体音量调至本次实测值（100/160）。该声道布局仅用于 PHB110 的同机外放验收。

```sh
python tools/prepare-phb110-replay.py /path/to/wake.wav engine/adapter-firered/src/androidTest/assets/open-window.wav app/build/phb110-replay
adb push app/build/phb110-replay/wake.wav /data/local/tmp/av-wake.wav
adb push app/build/phb110-replay/command.wav /data/local/tmp/av-command.wav
adb shell run-as com.autovoice.app mkdir -p files/acoustic
adb shell "cat /data/local/tmp/av-wake.wav | run-as com.autovoice.app tee files/acoustic/wake.wav > /dev/null"
adb shell "cat /data/local/tmp/av-command.wav | run-as com.autovoice.app tee files/acoustic/command.wav > /dev/null"
adb shell am instrument -w -e requireOfflineSemanticFixture true com.autovoice.app.test/androidx.test.runner.AndroidJUnitRunner
```

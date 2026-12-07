# Engine 门面真机验收

2026-12-07 使用 PHB110（Android 16，arm64）验证基于 dev `7c908213` 的两个 Debug 渠道。目标 APK 使用真实 AIKit AAR 和设备上的模型。设备已授予录音与模型目录访问权限。Open 的 FireRed 模型修订为 `423be1acfdc5d8aaa5a485fb6263fe4ea8570b06`。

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

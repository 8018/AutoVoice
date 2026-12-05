# Windows SenseVoice 真机验收（2026-11-14）

当前结论：采集/播放时序、参考失效边界、纯标点误建轮次的开发修复已实现，真实 SDK 同签名开发包已覆盖安装并完成自动回归。应用工厂和 SenseVoice 固定文件均为 29/29。**真人正确打断尚未通过；用户已要求暂停真人测试、先完成开发工作。不得标记回声/双讲问题全部修复。**

## 最新开发包与修复范围

- AudioRecord 硬件单调时钟传入前端，512→160 样本网格保留首样本时间；APM delay 按播放呈现/反向处理与采集/处理的时间差计算。缺失、过期、跳变时间戳不能作为打断资格。
- 实际播放开始/结束与参考信号撤销分开：音量、路由或参考失效不会被当成实际播报结束；预录音严格裁到具备参考和时序保护的边界。
- SenseVoice 纯标点结果不发布识别文字、不建立新轮；保留正常中日韩文字、数字和句内标点。探针区分成功解码为空与超时/撤销，后者不再算安静通过。
- Open 优先使用系统明确支持的 UNPROCESSED，否则 VOICE_RECOGNITION，避免系统 AGC/NS 与软件前端叠加。PHB110 实际选择 source=9。原 MIC 与原始音源测得约 24 dB 电平差，内部回声延迟约 160→84 ms；这是本机观测，不是所有设备承诺。
- 原始采集后使用 AEC/NS，再启用 WebRTC AGC2 自适应数字增益。该增益在一次整段探针中恢复了“第二个”的精确识别，但后续实际切段试验仍失败，**属于待声学验收的开发配置**。没有改 VAD 阈值、静音播放或硬编码拒绝播报文字来制造通过。
- 新增 `OpenAcousticInterruptionTest`：实际 AudioRecorder + RecordingCoordinator + 本地 SenseVoice + 播放驱动，统计候选、完成解码、建立轮次及真实停播；它不覆盖云端识别、业务仲裁或候选地点执行。后续无播报对照已增加手机短提示音，用户暂停后没有运行。

最终主包 SHA-256：`54aacdcaa235cfd5cc0c0a10761e8b0937f2b1bdec6e7c6668a2ca6ebdbe634e`；测试包：`c7c6c1814ef0bcf96cf0921eea20fed1039022c131d739c96e429e8d9ab1da98`。原签名覆盖安装，未卸载、清数据或改服务器。APK 中 native 哈希与当前源码构建收据一致；native 使用固定版本的增量开发构建，未宣称生产发布验证。[构建身份](qa/navigation-asr-runs/20261114-windows-device/development-final-build-identity.json)、[native 收据](qa/navigation-asr-runs/20261114-windows-device/development-final-native-receipt.json)。

## 最新自动回归

| 检查 | 结果与限制 |
| --- | --- |
| 所有模块/变体 `test`、Open lint | Windows 1505 项中 1503 通过；仅模型符号链接创建因 Windows 缺少权限在 Debug/Release 各失败一次。Open/Iflytek 应用各变体 266/266、258/258，lint 通过。不能称 Windows 全套通过 |
| 同一模型测试在 WSL | 24/24，无跳过，包含真实符号链接安全测试 |
| native 工具 | Linux 临时源码快照 29/29，仅 shell 文件换行转 LF；保留此前 Windows/CRLF 失败记录 |
| Node 评分契约 | 38/38 |
| 真实 SDK 主包、测试包与 APK 布局 | 构建、同签名覆盖安装、open-real 布局检查通过 |
| 最终应用工厂 + 所有权撤销断言 | 29/29 exact、29/29 callbacks；过期及撤销所有者拒绝通过 |
| 最终完整双模型 v1 比较 | SenseVoice 29/29；Zipformer 25/29，原四项失败保留，总门禁仍失败 |
| dev 完整文本 | 首轮 31/33（含 4 边界），换批两步失败；完整复测 33/33（29 正常 + 4 边界），P95 2560 ms，套件预算通过。保留首轮失败，不宣称无波动 |
| dev 路线/语音/统计 | 3/3、3/3、3/3；统计只读共 7 个 HTTP 请求 |

本轮云端实际版本仍为 `b8a9f275b7792a4e0ff68b20741ea313654e7c47`，JAR SHA-256 `a7a8b39b32bb448800ace094fc9bc7c84ba6a890ffa05d1fb8ebaa0c79e5eeda`，未部署。最新证据：[应用工厂](qa/navigation-asr-runs/20261114-windows-device/development-final-app-results.json)、[模型评分](qa/navigation-asr-runs/2026-11-14T10-30-04.481Z-score.json)、[Windows 单测汇总](qa/navigation-asr-runs/20261114-windows-device/development-final-unit-summary.json)、[WSL 模型测试](qa/navigation-asr-runs/20261114-windows-device/development-final-wsl-model-tests.txt)、[native 测试](qa/navigation-asr-runs/20261114-windows-device/development-final-native-tool-tests.txt)、[文本首轮](qa/navigation-benchmark-runs/2026-11-14T10-28-20.308Z-339a159.json)、[文本复测](qa/navigation-benchmark-runs/2026-11-14T10-30-36.702Z-339a159.json)、[路线](qa/navigation-route-runs/2026-11-14T10-29-03.391Z-339a159.json)、[语音](qa/navigation-voice-runs/2026-11-14T10-29-03.997Z-339a159.json)、[统计](qa/navigation-asr-runs/20261114-windows-device/development-final-cloud-statistics.json)。

## 真人暂停前的声学证据

| 测试 | 实际结果 |
| --- | --- |
| AGC2 整段真人探针 | 整段和前 4 秒均精确匹配“第二个”；不等于应用打断通过 |
| 实际协调链路，纯播报 | 4 个候选、4 次完成解码、0 识别字符、0 建轮、正常播完；此单轮局部链路断言通过 |
| 实际协调链路，真人插话 | 两轮各 1 次建轮且实际停播，但都未精确匹配“第二个”；失败，约 3.2–3.3 秒从播报开始到建轮，并非端点延迟 |
| 同一次真人采集连续/切段对照 | 两条都未匹配，不能据此认定仅为切段丢首字 |
| 无播报人声对照 | 未识别人声；用户确认可能开口早/晚，时间对齐不可信，不能判定麦克风基础能力失败 |
| 严格纯播报零 VAD 候选探针 | AGC2 版仍出现 4 个候选；原断言及失败记录保留，没有改成通过 |

证据：[整段匹配](qa/navigation-asr-runs/20261114-windows-device/post-aec-gain-double-talk.txt)、[纯播报协调链路](qa/navigation-asr-runs/20261114-windows-device/coordinator-speaker-only.txt)、[真人停播失败](qa/navigation-asr-runs/20261114-windows-device/coordinator-double-talk.txt)、[同次采集对照](qa/navigation-asr-runs/20261114-windows-device/coordinator-window-double-talk.txt)、[未对齐基线](qa/navigation-asr-runs/20261114-windows-device/coordinator-standalone-human.txt)。文件 `echo-metrics-double-talk.txt` 名称有误：用户明确说第二轮没有说话，应按纯播报复测处理。

后续恢复真人测试时，先运行带手机短提示音的无播报对照，确认原始/处理后人声基线，再核验正常音量下实际协调链路精确识别与停播，以及在线业务中“第二个”选择正确地点。验证启动、收尾回声和参考中断恢复。当前保持 `openMicDeviceValidated=false`，不得跳过失败或用固定文件/云端语音成绩代替。

## 初始阶段历史记录（以下保留原始失败，不代表最新状态）

初始结论：已安装迁移版 SenseVoice Open，固定文件对比中 SenseVoice 29/29；真实播报打断失败，应用入口集成测试当时失败。其后修复与复测结果以上文为准。

## 分支、迁移包和设备

- 已 fetch origin，新建并切换跟踪分支 `codex/navigation-product`，HEAD 为 `339a1599b250ac73728891c73ea31a1de9e6b4d2`。
- 原本地未跟踪交接文档与远端 Git 内容相同，原始字节备份在 `C:\Users\Neo\code\AutoVoice-handoff-20261114\original-windows-sensevoice.md` 和 `local-windows-sensevoice.md`；交接 ZIP 保留在原处。未 reset、clean、卸载或清数据。
- 迁移包解压至 `C:\Users\Neo\code\AutoVoice-handoff-20261114\bundle`，manifest 的 59 个文件全部通过大小/SHA-256 核验。
- 使用 `D:\platform-tools\adb.exe`，USB 设备 `28b0ca85`，PHB110。
- 主包与测试包均 `adb install -r` 成功。主包 SHA-256：`e73f8bae4d1d4813d209237c221e1fdd3a1612006cfa9767fb8631d9cdae8ae9`；测试包：`0a0d8baaf821491fbfc97925eb889ba75f59783cb7b471a5f205f883fcc1a02b`。运行时报告也匹配这两个摘要。

## 本轮执行结果

| 检查 | 结果 |
| --- | --- |
| 离线评分契约 `node --test tools/qa/tests/*.test.mjs` | 38/38 |
| 应用工厂集成测试，首次及复测 | 两次均 `ASR initialization timeout`，0/29 条执行，断言失败；ADB 退出码 0 不代表测试通过 |
| 完整 v1 Silero 对比，Zipformer 500 ms 收尾 | SenseVoice 29/29，Zipformer 25/29，总分 `passed=false`、脚本退出 1 |
| SenseVoice 文件解码 P50 / P95 | 54.62 / 73.11 ms，不含麦克风、模型加载、网络或动作 |
| 应用实际启动 | `local.asr=sensevoice.int8 READY HEALTHY`；讯飞唤醒、云端、录音、前端和播放就绪 |
| 用户真实试用 | 用户反馈播报仍被自己识别，真实打断验收失败 |
| 用户保持安静时的纯播报探针 | 见下表；执行完成，但声学验收失败 |

完整对比：[原始结果](qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-raw.json)、[严格评分](qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-score.json)、[instrumentation 输出](qa/navigation-asr-runs/2026-11-14T08-54-55.612Z-instrumentation.txt)。

其余本轮证据位于 [20261114-windows-device](qa/navigation-asr-runs/20261114-windows-device/)。没有保存用户原始麦克风音频或识别文字到本轮证据；纯播报探针只输出统计和本地识别字符数。

## 纯播报回声测量

用户确认手机放稳、保持当前音量、保持安静后，执行现有 `OpenAcousticEchoProbeTest#speakerOnlyCaptureReportsWebRtcEchoAndVadStatistics`，`recognizeEcho=true`，`referenceGain=production`。公开固定播报重复 13 次，约 13.884 秒；房间/音量未做实验室标定。

| 指标 | 全程 | 预热 2 秒后 |
| --- | ---: | ---: |
| 原始/处理后能量差 | 26.25 dB | 35.44 dB |
| segmentationStarts | 3 | 2 |
| bargeInStarts | 3 | 2 |
| VAD 语音帧 / 总帧 | 173 / 1372 | 102 / 1174 |
| AEC 参考有效块 | 429 | 367 |

本地 SenseVoice 输出字符数为 **1**（不保存文字）。这证明本轮纯播报条件下仍有 VAD 触发和非空识别；不等于应用已经实际停播 3 次，也不能仅凭这个字符推定完整用户试用转写内容。能量差包含回声消除和降噪，不是独立 ERLE 指标。JUnit `OK (1 test)` 只证明探针执行和参考链断言成立，探针没有断言残留字符/误触发必须为零。

探针结束后已重新打开 AutoVoice Open。`openMicDeviceValidated` 保持 `false`。

## 代码定位与限制

1. 当前前端是 WebRTC APM：启用回声消除、高通、中等降噪，关闭两种自动增益；处理后的 PCM 再进入 WebRTC VAD。SenseVoice + Silero 属于后续识别，不替代 AEC。
2. `WebRtcAudioFrontend.echoCancellationActive` / HEALTHY 检查播放参考新鲜度和处理状态，没有测量实际回声抑制质量。参考有效仍可能有可识别残留，本次探针已出现这种情况。
3. `consumeRender()` 传给 APM 的 delay 是最后参考的年龄。代码明确没有 AudioRecord 采集时间戳，未标定真实采集缓冲延迟。这是需要测量验证的时序缺口，尚不能认定为本次故障的唯一原因。
4. `RecordingCoordinator.onOpenMicBargeInDetected()` 在 VAD 命中后建立候选 capture，再等待 ASR/NLU 确认；它没有凭 VAD 单独停播。残留播报仍是语音，非空识别不能单独证明近端用户开口。后续修复需要区分残留回声、近端人声和双讲，不能只放宽/收紧阈值后宣称修复。
5. 应用工厂测试直接调用 `channel.validateConfig()`，随后才建立并注册 `ChannelComponentReporting`，未调用 `reporting.readConfig`。`local.asr` 依赖 `config`，所以即便模型自身 READY，测试所读有效状态也会被 config 的 NOT_STARTED 阻塞。应把配置读取/校验移到已注册 reporting 的 `readConfig` 路径，并断言 config READY，再原样跑 29 条和回调失效断言。此为明确的测试设置缺陷；未修改已安装 APK，未将独立模型结果替代应用集成结果。

## 尚未完成的门槛

- 应用入口测试修正、原签名重建及真机重跑。交接 APK 证书 SHA-256 为 `c0f417a4265333594f8cf1a2c14d524ce7b4f091007461025376ff818d6dc2b1`，Windows 调试证书为 `7e72681cc2c06eaaf026060d239a08c7292d39b30ffed461a3e4f26310f4c39e`，两者不同。没有尝试用不同签名覆盖、卸载或绕过签名检查。
- 本机 JBR 为 25，SDK 未安装 android-34；交接要求 JDK 21 / SDK 34。此次安装使用迁移包原 APK，没有重建。
- 本轮未重跑云端文本/路线/语音/统计：Windows 缺少 `AutoVoice/local.properties`、benchmark token/token-file 和统计 token 配置。迁移包之前的云端通过结果仅属历史证据。本轮未部署或修改服务器。
- 完整硬件延迟测量、纯播报无误触发、真正双讲下“第二个”立即打断且不混入播报、无提前超时，仍未通过。

## Windows 清单换行注意

`core.autocrlf=true` 使三份固定 JSON 清单检出成 CRLF，导致脚本按字节验证时与已批准的 LF 素材不符。本轮先确认差异仅为 CRLF，再临时写回对应 HEAD blob 的原始字节运行完整比较，结束后恢复 Windows 原检出字节；没有改用例、素材、阈值或评分标准。
# 后续安装版本

2026-11-20 已按用户要求改用系统 AEC/NS + RNNoise，并保留 WebRTC 前端 VAD。当前安装身份和验证结果见 [11 月 20 日记录](navigation-open-system-aec-2026-11-20.md)。以下保留为原软件 APM 包的历史证据；真人测试仍暂停。


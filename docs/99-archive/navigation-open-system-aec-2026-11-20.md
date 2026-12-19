# Open 系统 AEC／RNNoise／WebRTC VAD 开发验证（2026-11-20）

**2026-11-21 后续：** 用户更新完整讯飞授权后，真实授权与唤醒引擎初始化已通过；同时接入高德 Android Key 并通过公开路线规划。当前安装身份见 [11 月 21 日记录](navigation-wake-amap-2026-11-21.md)。以下保留为 11 月 20 日历史证据。

**同日用户启动应用后的补充：唤醒目前不可用。** 实际 `iflytek.runtime` 在授权阶段返回 `SDK_AUTH_FAILED / 18005`，使 wake BLOCKED。官方定义为能力授权过期；麦克风权限、共享目录访问和四个唤醒模型存在，手机自动时间正常，APK 的三项讯飞凭据与用户提供的唤醒 SDK 配置一致。未清数据或修改授权。此前文件型 ASR/前端回归没有验证唤醒启动，不能据其通过声称完整语音可用。当前阻塞需要有效唤醒授权，或另行替换唤醒实现。详见 [诊断证据](qa/navigation-asr-runs/20261120-system-aec/wake-auth-diagnosis.json)及[官方错误码](https://www.xfyun.cn/doc/asr/AIkit_awaken/Android-SDK.html)。

已按用户要求将 Open 的采集与降噪改为旧讯飞渠道同一实现，前端 VAD 保留 WebRTC，识别保留 SenseVoice。原签名修复包已在 PHB110 上覆盖安装，未卸载、清数据或部署服务器。用户暂停的真人测试没有恢复；**不能据此宣称扬声器回声、真人插话或驾驶验收通过**。`openMicDeviceValidated` 仍为 `false`。

本记录接续 11 月 14 日记录，旧记录对应的软件 APM 包不再是当前安装版本。

## 实际链路与修复

`VOICE_COMMUNICATION → Android 系统 AEC/NS → RNNoise → WebRTC VAD → SenseVoice`

- `AndroidCaptureEffects` 原实现移到公共模块，两渠道共用。RNNoise Kotlin 和 C/C++ 算法保持原样，独立为 `audio-denoise`，避免把旧 Silero 模块的 ONNX Runtime 带入 Open。
- WebRTC 增加独立的 VAD-only native 创建入口。选中此链路时不创建 APM，不再叠加软件 AEC、NS 或 AGC。保留原软件 APM 实现与回归供其他用途。
- 512-sample 采集、480-sample RNNoise、160-sample WebRTC VAD 之间保留连续位置、时间戳与真实样本数，末尾补齐不计作真实采集。
- 插话使用实际系统 AEC 可用状态及播放生命周期；应用渲染引用撤销不再错误地禁用系统 AEC。录音效果 attach/release 主动刷新健康状态，不依赖下一帧。
- 播放开始与终止串行化，避免停止后迟到的开始事件让前端永久认为仍在播放。业务回调放在物理播放锁外，避免与协调器停止锁互相等待。新增重入停止、跨线程停止回归，均先观察到旧行为失败，再修复通过。
- 前端分段、跟进和插话检测器均为 WebRTC VAD。SenseVoice 内部既有的整段无语音拒识仍使用 Silero；固定模型比较的 `silero` 标识描述这个文件识别准入，不能解释成前端切回 Silero。

## 安装身份

包名 `com.autovoice.app.open`；目标和测试 APK 均使用原调试签名：

| 项目 | SHA-256 |
|---|---|
| 目标 APK | `1ec6a6e9e4a9d636e89dc172014403b7e7e0381e1850f9902f72d045a445ef19` |
| 测试 APK | `4d1e1a2bae1a5ce63eed41f222eb67ea8afbec9a0ec0af946d12c89c00b6c8d4` |
| 签名证书 | `c0f417a4265333594f8cf1a2c14d524ce7b4f091007461025376ff818d6dc2b1` |
| WebRTC frontend native | `d4c632fb6c30a046ee929fbee0780db664a4444d2ed20e40749471191f3b9a26` |

真实 AIKit SDK 构建，未使用 stub。严格 `open-real` APK 布局通过，包含 RNNoise、没有 `libonnxruntime4j.so`；native receipt 与源码及 APK 内二进制匹配。此 native 是有凭据的增量开发构建，**不是生产供应链发布验收**。源码 HEAD 为 `339a1599b250ac73728891c73ea31a1de9e6b4d2`，含未提交修改；文件摘要见 [build-identity.json](qa/navigation-asr-runs/20261120-system-aec/build-identity.json)。

## 自动验证

| 检查 | 结果与范围 |
|---|---|
| Android 全量单测 | 1515 项，1513 通过；失败仅为模型符号链接安全测试在 Debug/Release 缺少 Windows 创建链接权限。整个 Windows Gradle 命令仍为失败，未改写成通过 |
| 模型同组 WSL 回归 | 24/24，无跳过，包含真实符号链接测试 |
| Open 应用测试 | Debug、Release 各 268/268 |
| Iflytek 应用测试 | Debug、Release 各 258/258 |
| Open lint | 通过 |
| native 构建／打包工具 | 29/29；严格真实 APK 布局另行通过 |
| 云端判分契约 | 38/38 |
| 配置 schema 正反例 | 通过；新增系统链路合法例与禁用错误 VAD／ECNR／ASR 组合例，旧例保留 |
| 真机前端文件回归 | 通过；实际 RNNoise 和 WebRTC VAD 加载，公开语音触发分段，样本守恒；identity denoiser 对照逐字节确认 VAD-only 不做 APM DSP |
| 真机实际应用 ASR 入口 | 固定 29/29 精确匹配、29/29 回调有效；过期与撤销请求检查通过，执行 APK 摘要匹配 |

全量单测的最终日志为 [final-full-regression.txt](qa/navigation-asr-runs/20261120-system-aec/final-full-regression.txt)；聚合为 [unit-summary.json](qa/navigation-asr-runs/20261120-system-aec/unit-summary.json)。中间红灯、增量编译旧接口导致的失败和完整重编译后的结果均保留，没有删除失败证据。独立只读复核确认两项生命周期问题和后续锁序问题已解决；最终相关回归通过。

## 固定双模型比较

保持 v1 的 29 条案例、音频哈希、模型、评分规则和 500 ms Zipformer 收尾不变。两个模型完整执行，原始结果和严格评分都保存，执行包摘要与上表一致。

| 模型 | 精确通过 | 文件处理 P50 / P95 |
|---|---:|---:|
| SenseVoice + 既有文件准入 | 29/29 | 57.54 / 81.74 ms |
| Zipformer + 既有文件准入 | 25/29 | 67.85 / 112.97 ms |

Zipformer 仍在 next-page、previous-page、none、stop-nav 失败，和前次同类失败一致。**完整双模型门禁仍为失败**，不是全模型通过；未把未选用模型的旧失败隐藏到总分中。分组质量及延迟详见 [严格评分](qa/navigation-asr-runs/2026-11-20T14-31-23.553Z-score.json) 和 [原始输出](qa/navigation-asr-runs/2026-11-20T14-31-23.553Z-raw.json)。这些耗时不含实际采集、播放、端点等待或云端。

## 云端门禁与未完成验收

只读核对 dev 当前 JAR 与发布目录 JAR 的 SHA-256 一致，实际部署 revision 为 `b8a9f275b7792a4e0ff68b20741ea313654e7c47`；没有部署修改，也没有访问生产。文本、路线、公开合成语音、只读统计均执行完整门禁；结果索引为 [dev-identity.json](qa/navigation-asr-runs/20261120-system-aec/dev-identity.json)。

首次完整云端文本 33/33（含 4 个边界案例），均值 1200 ms、P95 2408 ms；路线 3/3、语音 3/3、统计 3/3。最终复核过程中出现 SSH 转发失效／重连未就绪，失败文件按时间戳保留。连接恢复后完整重跑：文本 33/33、均值 1232 ms、P95 2391 ms；路线 3/3、语音 3/3、统计 3/3，均通过。语音两条分别 2907/693 ms，TTS 1607 ms，独立于文本统计。完整重跑结果另列于索引，不覆盖初始不可变基线。

真人安静播报、真实插话、无播报人声基线继续暂停。此轮没有打开 AudioRecord 或播放探针，也没有存储用户语音。开发实现和上述自动验证不替代声学验收；待用户恢复真人测试后才可判断当前硬件、音量和位置下是否解决自识别与误打断。

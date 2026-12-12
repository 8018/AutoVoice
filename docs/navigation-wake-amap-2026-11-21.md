# 讯飞授权与高德 Android Key 验证（2026-11-21）

已同步用户更新的讯飞 APPID/APIKey/APISecret，以及 `SDK/高德/license.md` 中“离线”标记的 Android Key。原调试签名覆盖安装 `com.autovoice.app.open`，未卸载或清除数据。密钥和配置备份只保存在忽略的本地文件中，未写入报告。

当前结果：**讯飞授权和唤醒引擎初始化通过；高德 Android Key 通过真实 SDK 路线规划验证。** 真人唤醒、扬声器回声和插话测试仍按用户要求暂停，不以初始化成功替代声学验收。

## 变更范围与安装身份

- 更新本地 `xfyun.appid`、`xfyun.apiKey`、`xfyun.apiSecret`、`amap.androidKey`。保留网关、SDK 路径、签名等其他配置；没有更新服务端 Web Key或部署 dev/生产。
- 使用已有高德四合一 SDK 接入，版本 `11.3.100_3dmap11.3.100_loc11.3.101_sea9.8.1`。Key 绑定当前 Open 包及原签名；不代表其他包名的渠道也已授权。
- 新增 `WakeAuthorizationTest` 和 `AmapAuthorizationTest`，分别验证实际应用唤醒工厂和高德导航适配器。高德测试仅在传入明确隐私同意参数时初始化，用户已在本次会话同意。
- 音频链路继续为系统 AEC/NS + RNNoise + WebRTC 前端 VAD + SenseVoice，没有改变检测、解码、打断或导航业务逻辑。

| 身份 | SHA-256 |
|---|---|
| 目标 APK | `3ff685ba5923b62e321e3440844eb1f7ea0e30e8d030378408f0eb85322cef24` |
| 测试 APK | `87e97e498ac700d2ca3eb3218ba987b1ce053a6cddf76671f931a993b36e18c7` |
| 高德 SDK JAR | `0217bd91d5c7b077e56b647ab1f8e4407bb4af7c9e7db35ed618f19543b2b071` |

证书 SHA-1：`59:84:66:89:02:FD:F4:D9:40:BA:1D:FE:47:60:67:94:35:9F:6B:3C`。目标与测试的执行摘要与构建产物匹配。验证严格检查原 Open 库集合加固定高德 SDK 的完整 arm64 库／资源集合，无重复或额外项；高德资源逐字节匹配 JAR，native 分别校验提取及 Gradle 剥离后的实际产物，原 WebRTC native receipt 仍匹配。[打包身份](qa/navigation-asr-runs/20261121-wake-amap/apk-identity.json)

## 设备结果

| 验证 | 结果 |
|---|---|
| 讯飞授权 | `iflytek.runtime = READY / HEALTHY`，无错误码 |
| 唤醒引擎 | `wake = READY / HEALTHY`；初始化、arm、pause 后重新 arm 均成功 |
| 高德 Android Key | 实际适配器查询公开“天安门→北京南站”路线，556 ms 返回 3 条有距离和时间的路线 |
| 前端文件回归 | RNNoise/WebRTC VAD 实际加载和分段通过，样本守恒，VAD-only 不叠加 APM |
| 应用 ASR 入口 | 29/29 精确匹配，回调有效，过期／撤销检查通过 |
| 固定双模型 v1 | SenseVoice 29/29，Zipformer 25/29；完整比较仍为失败，保留原 4 项不匹配 |

这轮不打开麦克风、不播放用户语音、不请求当前位置、不启动实时导航。高德只做固定公开坐标的路线规划；地图显示、真实定位、实时引导及驾驶接受度不在此次验证范围内。应用内导航的 UI 仍保留“同意并启用”入口，没有绕过用户界面流程。

证据：[唤醒](qa/navigation-asr-runs/20261121-wake-amap/device-wake.json)、[高德](qa/navigation-asr-runs/20261121-wake-amap/device-amap.json)、[应用入口](qa/navigation-asr-runs/20261121-wake-amap/device-app-stable.json)、[双模型原始输出](qa/navigation-asr-runs/2026-11-21T04-08-09.325Z-raw.json)、[严格评分](qa/navigation-asr-runs/2026-11-21T04-08-09.325Z-score.json)。SenseVoice 文件处理 P50/P95 为 53.46/73.75 ms，Zipformer 为 66.52/107.09 ms；不含实际采集、端点等待或网络。

## 离线和完整 dev 门禁

- Open 应用测试 268/268、讯飞适配器 29/29、业务模块 94/94，Open lint 通过。[聚合](qa/navigation-asr-runs/20261121-wake-amap/offline-summary.json)
- 导航判分契约 38/38。
- 只读核对 dev 活跃 JAR 和发布 JAR 同为 `a7a8b39b32bb448800ace094fc9bc7c84ba6a890ffa05d1fb8ebaa0c79e5eeda`，实际部署版本仍是 `b8a9f275b7792a4e0ff68b20741ea313654e7c47`。
- 完整文本 33/33（含 4 个边界项），均值 1248 ms、P95 2544 ms；[结果](qa/navigation-benchmark-runs/2026-11-21T03-20-54.533Z-339a159.json)。
- 路线 3/3；[结果](qa/navigation-route-runs/2026-11-21T03-21-41.783Z-339a159.json)。
- 公开合成语音 3/3；两条语音 3227/833 ms，TTS 1039 ms，与文本延迟分开；[结果](qa/navigation-voice-runs/2026-11-21T03-21-42.465Z-339a159.json)。
- 只读统计 3/3；[结果](qa/navigation-asr-runs/20261121-wake-amap/cloud-statistics.json)。

## 保留的失败与边界

第一版授权更新只变更了 APPID，设备返回 `18705`（APIKey/APISecret 校验失败）；用户更新同一应用下完整三项后，重新构建验证通过。此前 11 月 20 日的 `18005` 过期证据仍保留。

第一轮补充应用识别回归未结束时启动了后续比较，比较脚本的 force-stop 中断了原进程，这是执行顺序错误。之后 USB 调试连接中断，比较结果最初未能拉回；恢复取回的结果中 Zipformer 首条耗时约 485 秒，严格评分仍判超预算，未删除或当作通过。证据保存在 `20261121-wake-amap/recovered-comparison-*` 及 `2026-11-21T03-41-48.742Z-*`。用户恢复连接并保持解锁后，按顺序重跑应用入口、前端和完整双模型比较，最终结果见上。

Zipformer 固有失败仍为 next-page、previous-page、none、stop-nav，未放宽匹配规则。真人测试暂停、完整双模型比较失败和驾驶验收未执行等边界保持不变。

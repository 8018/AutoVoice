# 2026-11-21 打断时序与导航启动修复

用户反馈：播报不支持打断；已有候选或路线但未进入导航。保留现有本地改动和手机数据，没有提交、推送或部署生产。真人说话/双讲验收仍暂停。

## 已确认的原因和修复

1. 实际高德适配器把零起始列表下标传给 `selectRouteWithIndex`。该方法要求路线 ID 12、13、14，而 `getPath(index)` 使用列表下标；它们又不同于用于身份核验的 `pathid`。真实第二路线启动测试先失败，修正编号映射后推荐和第二路线均收到准确的 `Started` 回调并立即停止。保留选前、选后 `pathid` 核验。接口依据：[高德独立路径规划官方说明](https://lbs.amap.com/api/android-navi-sdk/guide/route-plan/independentcalculateroute)。
2. 缺少合格起点时，目的地选择已被消费，定位刷新成功却没有恢复规划。现在保留有身份和时限的等待请求；合格定位返回后只恢复一次，失败给出提示。缓存实际回调的 native/WGS84 fix，保留 30 秒、50 米质量限制；系统定位关闭或 provider 停用时不使用缓存。替换、取消、后台、关闭和过期拒绝晚回调。
3. 计划列表明确显示开始导航入口。“开始导航”选推荐路线，“走第二条路线”选第二条。裸“第二个”仍属于地点候选上下文；预览仅重新规划，不自动启动。
4. 原采集时钟把每个硬件锚点重新映射，真机相邻映射最大变化 4.767ms，触发前端 2ms 连续性检查；前 1281 块内发生 88 次连续性拒绝。改为按采样计数连续推进、硬件锚点验证的会话时钟。最终锚点偏差限制 8ms，返回减去 8ms 的保守采集时间，避免把播放边界前样本算作边界后人声。更大跳变、时钟回退、过期和未来时间仍拒绝；API 临时缺失仅在已验证锚点 100ms 内复用。前端原 2ms 检查未放宽。最初 5ms 版本在 4481 块中仍有 3 次超界，已单独保留其证据；最终边界包含原 2.4ms、增补 6.4ms 和精确 8ms 抖动测试。
5. 运行时打断状态随采集恢复/失败更新，采集读取失败会撤销保护并通知协调器；后台与播放并发不会恢复旧状态，也不引入播放锁与采集锁反向等待。`openMicDeviceValidated` 仍为 false，界面区分运行就绪与真人效果尚未验收。

## 最终安装身份

源 HEAD `339a1599b250ac73728891c73ea31a1de9e6b4d2`，工作区有改动。Open 包 `com.autovoice.app.open`，保留原签名覆盖安装。

- 目标 APK SHA-256：`d47997e6b8de395ebd0736a719f8000fd2fdffe764fdc1f881420fa336863b11`
- 测试 APK SHA-256：`d53e1191a8790b12a30e7e3a90bcfe5ac85cfecea4107ff7a23d8b8413c8d1fb`
- 真实设备结果和固定 ASR 比较均记录以上身份。原 WebRTC native receipt、严格 arm64/资源布局及高德 SDK 固定 JAR 校验通过。

证据目录：[20261121-navigation-interruption](qa/navigation-asr-runs/20261121-navigation-interruption)。失败启动、诊断包和修复前测试身份单独保留，没有覆盖旧基线。

## 验证

| 范围 | 结果 |
|---|---|
| 本地 app / audio-frontend / adapter-webrtc / voice-business | 276 / 15 / 38 / 94 全通过；另有对应前端 release 变体回归 |
| Android Lint、Node 判分契约 | 通过；Node 38/38 |
| 实际 Android Runtime、假 SDK/公开位置 | 新增 v1 套件 12/12，覆盖恢复、取消、替换、迟到回调、预览与准确选路 |
| 真实高德 SDK 推荐路线 | 开始确认 13ms；停止被接受，SDK 关闭 |
| 真实高德 SDK 第二路线 | 开始确认 14ms；准确 pathid，停止被接受，SDK 关闭 |
| 最终测试 APK 综合设备回归 | 6/6：两条真实路线、runtime、唤醒授权、前端文件、应用 ASR |
| 应用 SenseVoice 入口 | 29/29 公共文件，生命周期与过期/撤销回调通过 |
| 固定 v1 双模型比较 | SenseVoice 29/29；Zipformer 25/29，完整比较仍失败 |

新运行时用例和产品 ID 映射：[navigation-runtime-cases-v1.json](qa/navigation-runtime-cases-v1.json)。实际 SDK 延迟只计选路启动到确认，不含规划、定位或驾驶；假 SDK 场景不用于性能结论。

固定 ASR [最终评分结果](qa/navigation-asr-runs/2026-11-21T05-56-24.482Z-score.json)：SenseVoice P50/P95 71.05/97.12ms，Zipformer 83.92/134.06ms。Zipformer 保留 next-page、previous-page、none、stop-nav 四项严格不匹配；没有降低预期。固定文件套件仍使用规范指定的 Silero 文件准入，不能与应用 WebRTC 前端 VAD 混为一谈。

此前最终包比较在 `zipformer/west-lake` 阶段 600 秒超时，仅完成 17 项，未算通过。驱动已停止该测试进程并取回检查点，保留 [失败记录](qa/navigation-asr-runs/2026-11-21T05-29-57.382Z-failure.json) 及同时间戳 raw/instrumentation 文件。设备当时亮屏、USB 可用，未证明超时根因；独立完整重跑得到上述最终结果，不能抹去该次不稳定性。

完整 dev 最终门禁，实际部署版本 `b8a9f275b7792a4e0ff68b20741ea313654e7c47`，活跃及发布 JAR 身份只读核验一致：

- [文本](qa/navigation-benchmark-runs/2026-11-21T05-28-18.238Z-339a159.json)：33/33，均值 1091ms、P95 2177ms；报告保留引入版本及产品分组。
- [路线](qa/navigation-route-runs/2026-11-21T05-29-00.220Z-339a159.json)：3/3。
- [合成语音](qa/navigation-voice-runs/2026-11-21T05-29-00.810Z-339a159.json)：3/3；语音 2883/707ms，TTS 1083ms，与文本延迟分开。
- [只读统计](qa/navigation-asr-runs/20261121-navigation-interruption/timing-final-gate/cloud-statistics.json)：3/3，7 次只读 HTTP。

## 设备时钟观察与剩余验收

锁屏阶段仅产生首块采集，未算连续观察。用户解锁后，最终包采集时间线累计观察约 169 秒；早期出现一次 9.212ms 超界锚点，按设计拒绝并重新同步。从第 801 块到第 5281 块，连续 143.36 秒没有新增时序拒绝，前端仅保留该次对应的缺失时间戳记录。相邻硬件映射最大变化 5.813ms，前端连续性没有因这些抖动反复失效。[统计摘要](qa/navigation-asr-runs/20261121-navigation-interruption/capture-clock-summary.json) 明确区分累计拒绝和稳定窗口；Android 日志环形缓冲仅保留末段，早期数值来自当时白名单读取。未保存麦克风音频或识别内容。临时亮屏设置已恢复原值 0。

真人插话、扬声器纯回声/双讲以及驾驶验收尚未执行。静音公开路线启动验证不证明真实当前位置质量、导航播报或驾驶效果；文件识别、时钟连续性也不替代真实插话效果。本批没有把“尚未验收”改成已通过。

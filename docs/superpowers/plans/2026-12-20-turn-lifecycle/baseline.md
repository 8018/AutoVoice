# 轮次生命周期复核证据摘要

[实施计划](README.md) · [测试与验收册](acceptance.md) · [开发提示词](prompt.md)

复核日为 2026-12-20。代码基线为 [dev 的固定提交](https://github.com/8018/AutoVoice/tree/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd)。下列数字反映该提交在合成输入下的观测结果，不能外推为生产故障率或新版本验收结果。

<a id="wait"></a>

## 等待、准入与 PCM

- **WAIT-01**　同一已握手连接内，文本 A、B 先后 pending，语音 C 完成正式提交并得到回复。Classic 和 Hybrid 的旧模型 future 都已结束，取消状态分别为 false 和 true。53 秒后两组连接仍 READY，文本预留和等待槽各有 2 个，下一条文本 BUSY。对照组应保留有效并发占满时的 BUSY。
- **TURN-02**　语音 A 已回复，文本 B 已 pending。在两次 TTS 应答作为顺序屏障的条件下，实验组只多发一次 A 原始 turn_commit。对照组 A、B 各有一条回复，实验组只有 A。B 的输出许可被标为 SUPERSEDED。
- **WAIT-07**　v0 与 v4 正常结束。其间 v1 至 v3 各留下 32,000 字节 PCM。引用从 LiveUpload 的 reply 经等待协程到 cloudAudio。以堆支配关系和各资源余额共同验证修复。

<a id="io"></a>

## 下行与连接

- **IO-01**　扣住两个 pending 发送约 700ms，健康连接从约 2–3ms 增至约 705ms，第二次为 702ms。线程栈指向仲裁调度线程内的下行写入。新实验保留受控屏障并增加真实慢读组。
- **IO-06**　断开后等待下行登记从 1 变为 0，再放行迟到 TTS 回调，登记数回到 1。不能从登记数推算每条连接实际保留了整个 4 MiB 上限。

<a id="pool"></a>

## 落败后的计算

- **ML-01**　四个 Classic 管线的 NLU 均先胜出，MockWebServer 仍扣住上游 HTTP。工作池 4 忙、队列 1，放行后第 5 个请求完成，两次排队观测为 721ms 和 720ms。本项仅作策略评估依据。
- 既有保护测试仍生效。是否改变落败计算策略由 T16 的逐事件决策决定。

## 证据边界与获取方式

历史环境包括 Java 21、生产 Kotlin 通道、OkHttp、回环 Tomcat WebSocket 与真实 handler，ASR、LLM 和 TTS 的返回受控。原有 559 项选定测试通过，另有 8 组协议录制对照及 4 组篡改自测。历史实验未验证完整 DM、渠道包、真机或外部云厂商。端侧 JVM 运行曾受本机 SDK 和 NDK 配置限制，详见验收册的分层要求。

最初的开发交接包为 `AutoVoice-dev-plan.zip`。经授权的开发者可从总控对话的原交接包读取 `baseline/README.md`、`Audit.kt`、`Pool.java`、`reproduce.ps1` 与相应复核记录。它们只用于定位和对照，按原交接包的本地保留期管理。仓库不存放原始日志、转储、个人路径或临时看板。即使没有历史实验包，也可按上述动作和验收册重建回归测试。T02 须从指定候选 SHA 构建并断言，不能直接把固定历史提交的脚本作为修复门禁。

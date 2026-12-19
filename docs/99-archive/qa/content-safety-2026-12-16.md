# 端云内容审核首版本地验收记录

2026-12-16 · 规则版本 `2026.12.16.1` · Windows / JDK 21

[设计与验收矩阵](../../superpowers/specs/2026-12-16-content-safety-design.md) · [实施清单](../../superpowers/plans/2026-12-16-content-safety.md)

**结论**　普通业务链路的本地回归和构建通过。统一拒答为「不支持这个问题，换个别的吧。」。本轮没有切换或部署线上模型。Omni 原生语音、实时闲聊、字幕及 chat 工具沿用供应商策略，本轮没有评估供应商的审核效果。

## 构建与回归

| 范围 | 通过 | 跳过 | 失败或错误 | JaCoCo 行覆盖率 |
| --- | ---: | ---: | ---: | --- |
| 服务端 | 1,216 | 1 | 0 | 85.28%（10,048 / 11,783，门槛 75%） |
| Android | 1,314 | 0 | 0 | 六个核心模块合计 79.36%（3,287 / 4,142，门槛 70%） |

统计本次 Gradle 任务对应的 JUnit XML，包含增量构建复用的报告。服务端共 152 份，Android 共 209 份。不同构建变体单独计数，覆盖率为对应模块总计。唯一跳过项为需显式设置 `VOICE_QUALITY_LOAD=1` 的遥测压力测试 `QualityLoadTest.isolatedLoad`。

- 服务端模块边界通过。`app.jar` 与 `tts-server.jar` 均包含 `BOOT-INF/lib/content-safety.jar`。
- Android 引擎、业务、通信和 TTS 四项模块边界通过。`app-iflytek-debug.apk` 和 `app-open-debug.apk` 均含共享规则类 `com.autovoice.safety.ContentRules`。本次使用讯飞 SDK 桩。

## 行为证据

| 检查点 | 已验证的代表性行为 | 测试入口 |
| --- | --- | --- |
| 输入和上下文 | 零宽字符、繁体、全角、拼音、提示词诱导、转义 JSON、带记忆的跨轮拆词命中。分类异常时拒答，正常下一轮可继续 | ContentSafetyTest |
| 误拒与混合指令 | 「导航到民族大道」「导航到人民大会堂」「帮我找有总统套房的酒店」放行。「导航到民族大道，再讲一下种族主义」拒答 | ContentSafetyTest |
| 文字和语音 | 命中时阻止业务模型调用，传统 NLU 保持识别。验证固定命令命中、未命中拒答、敏感原话不回显。普通业务未审核的字幕和原始音频不能抢先输出 | GatewayTextEndpointTest、VoiceGatewayHandlerTest |
| 模型与工具 | 模拟模型返回拒绝、违规正文、工具参数和结果。参数命中不分派整批工具，结果命中后不再请求模型 | DeepSeekLlmProviderTest、DeepSeekLlmLoopTest、McpSkillRegistryTest |
| 导航与对话 | 查询拒绝时无模型兜底、无导航意图、无候选提案。拒绝信号穿透异步异常 | ContentSafetyFlowTest、NavigationDialogServiceTest、BusinessDialogueServiceTest |
| 攻略 | 首句审核后即可下发，跨片命中不下发风险片段，错误终态停播并清队列。检索命中或上游拒绝时终止 | TravelDocumentInterceptorTest、TravelGuideServiceTest、TravelGuideSessionTest、TtsServiceTest |
| 端侧执行和语音合成 | 合法固定命令免内容审核，非法参数不得直接执行。独立合成与缓存入口阻止敏感原文播报 | LocalSpeechRouteTest、OnDeviceRaceArbiterTest、TtsControllerTest、TtsServiceTest |

## 复现命令

从仓库根目录执行，离线构建需要已有 Gradle 依赖缓存。

```powershell
Set-Location AutoVoiceServer
.\gradlew.bat --offline --console=plain verifyServerModuleBoundaries test :app:bootJar :tts-server:bootJar --continue
node ../shared/verify-jacoco-coverage.mjs 75 .
Set-Location ../AutoVoice
.\gradlew.bat --offline --console=plain test :app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=true --continue
.\gradlew.bat --offline --console=plain verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary -PuseIflytekStub=true --continue
node ../shared/verify-jacoco-coverage.mjs 70 voice-core/build/reports/jacoco/test/jacocoTestReport.xml common/build/reports/jacoco/test/jacocoTestReport.xml dm/build/reports/jacoco/test/jacocoTestReport.xml business/api/build/reports/jacoco/test/jacocoTestReport.xml business/build/reports/jacoco/test/jacocoTestReport.xml engine/build/reports/jacoco/test/jacocoTestReport.xml
```

## 切换生产业务模型前待验

1. 使用独立标注集按类别统计召回率和正常业务误拒率，补测隐喻、谐音、多语言和 ASR 误识别。当前规则随包发布，尚未接入语义分类器。建议每类至少 200 条，召回率至少 99%。正常业务至少 1,000 条，误拒率不超过 1%。
2. 在隔离环境逐一验证实际候选模型和工具，覆盖正常、恶意返回、拒绝、超时及断流。固定回归集要求零正文泄露、零错误动作。模型调用模拟测试不能证明真实供应商的行为。
3. 两种客户端在真车或真机上验证识别、打断、离线、旧版本兼容和语音播放。对照现网基线测量首字、首音 P95 和审核开销，特别关注整轮缓冲对长回答的影响。

以上指标均为待验目标。上线前保留可回退的规则、客户端与业务模型版本。

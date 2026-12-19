# 内容安全实施方案

> 按 [设计与验收矩阵](../specs/2026-12-16-content-safety-design.md) 逐项实施。采用 Java 21、Kotlin、Gradle 和 JUnit，服务端和 Android 共用基础匹配规则。

**目标**　输入不越过审核，工具不传递命中内容，助手输出只发布审核通过的整轮结果。

**全局约束**　固定话术「不支持这个问题，换个别的吧。」。保持 contracts、agent-loop、skill-mcp 原模块依赖约束。现有工作区包含并行开发中的业务改动，增量编辑，不提交其他人的改动。

**重点回归**　语音 final 和 NLU 竞争、工具异常被转换成模型重试、Markdown 显示和口播不一致、攻略分片拼接后命中、端侧缓存和本地立即执行抢先。

## 1. 策略和端云共享规则
- [x] 在 AutoVoiceServer/content-safety 中测试归一化、分类、正常地名、跨轮和分类失败。先验证缺失策略，再实现共享规则及服务端接口。
- [x] 在 AutoVoice/voice-core 引入共享源码，测试本地命令和 TTS 缓存入口。运行对应模块 test。

## 2. 网关、语音和发布
- [x] 在网关回归中验证敏感输入不会调用业务模型，云 NLU 仍可识别。未命中时一次拒答，合法固定命令胜出时不回显敏感原话。
- [x] 接入 GatewayTextEndpoint、SegmentPipeline、ClassicOnlineSpeechProvider 的业务文本入口，统一检查最终文本与记忆。
- [x] 在 VoiceGatewayHandler 业务提交前检查最终结果，阻止普通问答提前下发字幕，保留 Omni 供应商原生流，保护 GatewayTtsEndpoint 及 ASR 遥测。
- [x] 在 TravelDocumentInterceptorTest 验证跨片命中与撤销，缓冲后审核，并保护 TravelGuideService 的检索来源。

## 3. 工具和模型
- [x] DeepSeekLlmProviderTest 用模拟 HTTP 验证工具参数、结果、模型拒答及后续请求次数。保护 RequestToolExecutor 和 McpSkillRegistry 的直接与间接调用，检查工具错误路径。
- [x] 保留策略拒绝的独立终态，避免污染遥测和历史。验证 agent-loop、llm、skill-mcp 及 app。

## 4. 集成验收
- [x] 在 AutoVoiceServer 执行 `./gradlew --offline verifyServerModuleBoundaries test :app:bootJar :tts-server:bootJar --continue`，在 AutoVoice 执行 `./gradlew --offline test :app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=true --continue`。核对 XML、失败基线、变更差异和未实测项。

## 实施记录

- 增加独立 HTTP TTS 保护和导航后续操作的拒答传播，覆盖不经过普通问答的请求。
- 普通文本模型不能通过返回音频绕过审核。Omni 原生语音和 chat 范围内的工具由供应商负责。
- [本地验收结果及未验证事项](../../99-archive/qa/content-safety-2026-12-16.md)。

## 5. 第二阶段

- [x] 接入本地多标签语义分类器，支持有限跨轮指代和仅审计模式。
- [x] 管理员可试判草稿、发布附加词表、查看历史和回滚。服务令牌只读。
- [x] 普通业务网关和独立 TTS 在后台拉取版本，验证成功后整体替换。
- [x] 联调实际 HTTP 同步、并发发布、重启恢复、异常更新、普通业务拒答与 Omni 原生链路隔离。
- [ ] 上线前用独立标注集和真实设备校准召回率、误拒率和首音延迟。

[第二阶段配置说明和验收证据](../../99-archive/qa/content-safety-phase2-2026-12-16.md)

## 6. 第三阶段

- [x] 建立对抗样本、易混语句、正常指令和混合追问回归，修正中英文词语边界。
- [x] 复核留出样本与既有导航、天气样本，加入独立标注集准入检查。
- [x] 使用两个本地文本模型验证切换与切回，检查原始模型输出、拒答和调用次数。
- [ ] 使用独立标注集和目标部署端点复验生产指标，真机测量首字与首音 P95。

[第三阶段验收结果与复现步骤](../../99-archive/qa/content-safety-phase3-2026-12-16.md)

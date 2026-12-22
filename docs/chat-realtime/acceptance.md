# 实时闲聊本地验收与发布清单

对应 [实施计划](plan.md) 和 [接口约定](contract.md)。本分支保留 Classic 默认业务装配，独立实时闲聊默认关闭。以下记录用于本地交接；部署、真实模型调用和手机试验仍须单独安排。

## 本地验收

| 阶段 | 核对内容 | 可复查证据 |
| --- | --- | --- |
| A | 基线 5fab1596，原分支 03322857 未合并，启动、上游和闲置超时分开 | contract.md、shared/protocol.md §3.7 |
| B | 默认关闭，Classic 开启，缺密钥与配置冲突，文字不启动麦克风，导航待办保护 | SpeechBackendSelectionTest、ClassicOnlineSpeechProviderTest、NavigationTurnAssemblyTest |
| C | 最终写出后一次性进入，抢占、取消、提前结束、迟到回包、普通输入互斥、100 次进退 | VoiceGatewayHandlerTest。循环只覆盖网关，不等同手机持续采集压测 |
| D | 采集和就绪双条件、启动时快照、关闭交错、语音活动与播报状态、两种界面和旧代拒收 | VoiceEngineLifecycleTest、GatewayRealtimeChatChannelTest、ChatEpochTest、AssistantScreenTest、VoiceScreenTest、RecordingCoordinatorTest |
| E | 配置确认、拒绝、无确认超时、中断、转写与退出工具隔离 | QwenOmniRealtimeChatProviderTest。按[上游事件说明](https://help.aliyun.com/zh/model-studio/client-events)模拟配置确认 |
| F | 同连接语音入口、实时转写和音频、退出、恢复 Classic。冻结 82 条导航样本，额外 81 条 Classic 开启闲聊的服务端回放 | ClassicChatWireTest 使用本机 WebSocket 对端，模型返回预设字幕和音频字节。NavigationWireReplayTest 校验网关输出与 Android 消费，新增 81 条不改变原 82 条设备索引 |
| H | 普通 16 kHz 单声道 PCM16 整轮至少 10 ms，支持首包短于门槛，规避旧坏缓存，普通音频失败不阻断后续请求 | AliyunTtsProviderTest、RemoteTtsProviderTest、PcmReceptionTest、TtsServiceTest、ContentEpochTest、SpeechIntegrationTest。长度仅是下限，不能确认语言或音质 |

### 复跑

1. 使用 JDK 21，在 AutoVoiceServer 运行 `./gradlew.bat test :app:bootJar :tts-server:bootJar verifyServerModuleBoundaries`。真实供应商凭据不用于本地模拟。默认跳过项见 CorpusGateTest、QualityLoadTest、TelemetryV2LoadTest。
2. Android 配置 SDK 和 NDK 后，在 AutoVoice 运行 `./gradlew.bat -PuseIflytekStub=true :common:test :business:test :dm:test :engine:test :engine:channels:test :tts:test :engine:android:testIflytekDebugUnitTest :engine:android:testOpenDebugUnitTest :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest :app:assembleIflytekDebug :app:assembleOpenDebug`。此处构建使用测试替身，不用于现场演示。
3. 单独重放时，清除仅选某后端的环境过滤，设置 NAV_REPLAY_DIR 为全新临时路径、NAV_REPLAY_COMMIT 为当前 HEAD。服务端运行 `./gradlew.bat :app:test --tests '*NavigationWireReplayTest' --rerun`。客户端运行 `./gradlew.bat -PuseIflytekStub=true :app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun`。仓库根目录运行 `node shared/verify-navigation-replay.mjs "$env:NAV_REPLAY_DIR"`。Open 渠道换用 testOpenDebugUnitTest 和另一份干净的网关输出。缺输入时 Android 跳过该项，不能计为端云回放通过。

## G　待授权试验与回滚

1. 记录手机型号、默认助手、旧 APK 摘要、网关 JAR 摘要与运行参数。保留原二进制备份。Git 标签 demo-dev-20261222-pre-chat 固定的是开发前远端 dev 源码 5fab1596；此前 dev 网关备份来源是 004e744b。标签不包含运行配置、密钥、厂商包或数据库。
2. 在隔离实例先部署兼容网关并验证默认 Classic，使用真实厂商包构建同提交的 dev APK。启动时保持 AUTOVOICE_SPEECH_BACKEND=classic，仅对试验实例设置 AUTOVOICE_CHAT_REALTIME_ENABLED=true，凭据由现有安全配置注入。检查运行时装配、ready 和 realtime_chat_v1。不要把构建时 VOICE_BACKEND 当作运行时开关。
3. 按计划 F5/F6 记录同一代的入口、配置确认、首个上行、转写、首个下行、扬声器实播、终止原因和下一条普通业务结果。真实日泰韩每种三次独立会话，加跨语言连续切换与退出重入。普通泰语 TTS 单独记录供应商返回及听感。
4. 任一错路由、串话、退出后采集、不可恢复断线或功能回退均停止试验。关闭 AUTOVOICE_CHAT_REALTIME_ENABLED，保持 Classic，重启并核实普通语音、导航和入口不可用提示。必要时恢复试验前网关和手机备份，逐个复核摘要。仅在需要重建开发前 dev 源码时使用演示标签。
5. 外部语料、隔离压测、实际供应商、真机听辨及回滚演练分别列证。未取得证据前不作生产或演示放行结论。

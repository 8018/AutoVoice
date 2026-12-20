# TURN-08 双 JVM 动作取证

在 Windows 仓库根目录运行 `python tools/qa/turn-lifecycle/turn08/run.py`。
使用 Python 3.12+、JDK 21、本地 Android SDK 和已缓存的 Gradle 依赖。
每次从 `git archive 7bf6d4e17f734e00fe63d209b4230eadcdc9063d` 解到新的临时目录，
先跑 gateway、common、engine、dm 原测试，再向副本的两个 test 源集各添加一个独立测试。
overlay.gradle 仅供 dm 测试引用 common 解码器和 Gson。每条 Gradle 命令使用两个 worker 上限。
失败时查控制台首行目录中的日志及 src 下 test-results，旧 ZIP 不能视为本次结果。

## 如何核查

成功后查看 `%TEMP%/av-supplement-p/{classic,omni}.zip`，各有 commands.txt、日志、JUnit XML、脚本和 SHA-256 清单。
按 XML 中 POINT、COMMIT 和 UUID 关联 INPUT、WRITE、DELIVER、REJECT、RECEIVER。
server 的 oldOutputBefore/After 包含 pending、decision、reply，撤权控制帧 turn_terminal 单独断言。
client 的 old/active 取自 BusinessHandler 收到的 BusinessCommand，另断言字幕和 TTS 调用序列。
测试以端侧 submitText 生成的 UUID 为请求和话轮标识。引擎端口通过本机回环将 ID 交给云侧测试装配，
组装固定文本“退出对话”，经 GatewayCodec、VoiceGatewayHandler、真实 Classic 或 HybridBusinessChatSpeechProvider、
仲裁和 ConnectionWriter 写入隔离传输。返回该传输收到的原始 reply JSON，
由 GatewayPayloadParser 解码，向 VoiceBusinessService.onTurnResult 提交，经过生产 DM 和 ResponseDispatcher。
BusinessHandler 记录调用并返回已受理，未连接真实设备。不会上传录音、请求外部模型或执行真实退出。

| 时点 | 插入下一次 submitText 之前的证据 | 旧动作预期 |
|---|---|---|
| BEFORE | 显式文本已准入，真实 provider 已给出 action，代理暂缓完成 future，pending 已写，尚未确认最终语义。新请求进入 handler 后释放 | 0 |
| QUEUED | ready 已交给传输，阻塞其返回。在 writer 锁内只读 FIFO 取出旧 REPLY 副本，记录正文和快照。新请求进入后释放 | 0 |
| WRITTEN | 等待写回执完成，把原帧交到端侧缓冲区。新轮准入后再交给 DM | 0 |
| EXECUTED | 同一写毕屏障后立即交付，接收器、字幕、播报均已发生。新轮后重投原帧 | 1 |

CONTROL 为无打断对照。EXECUTED 也用作 WRITTEN 的反例，提前交付后要求零执行的断言必须失败，见 NEGATIVE。
LEGACY 在未协商 turn_terminal_v1 的连接复跑已写未执行。所有取代组重复交付新回复，验证仅执行一次。
本实验隔离了引擎端口、WebSocket 传输和实体执行器，未覆盖 Android 界面、真实网络、上游语音或历史版本二进制。
整体验收、兼容矩阵和 lab.json 由总控独立核验。

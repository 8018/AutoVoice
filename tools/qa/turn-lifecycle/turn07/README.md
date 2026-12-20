# TURN-07 同标识隔离补测

在本仓库使用 Windows、Python 3.12+、Git、JDK 21 和已缓存的 Gradle 依赖。仓库根目录执行

```powershell
$env:JAVA_HOME="$HOME/.jdks/openjdk-21.0.2"
python tools/qa/turn-lifecycle/turn07/run.py
python tools/qa/turn-lifecycle/turn07/run.py --negative
```

每个后端单独用 git archive 解出 7bf6d4e17f734e00fe63d209b4230eadcdc9063d 的 AutoVoiceServer 和 shared，仅追加 Turn07Test.java。禁用 Gradle 构建缓存并限制为两个 worker。脚本写入 %TEMP%/av-supplement-o 下的 classic.zip、omni.zip，反例另存为 classic-negative.zip、omni-negative.zip。每份包含执行命令与日志、测试和脚本源码、JUnit XML。检查 XML 的 testsuite 属性及 system-out 中的 provider、会话恢复状态、连接代次、下行帧和调用记录。仅将正常组交付签收，反例供核查断言使用。

使用生产 VoiceGatewayHandler、SessionRegistry、ClassicOnlineSpeechProvider 或 HybridBusinessChatSpeechProvider 的业务语音和文本路径。复用冻结测试的内存 WebSocket、合成输入及写回执屏障。ASR、模型、工具和 TTS 受控，不连接外网、实车或实时聊天服务。仅使用测试身份，不记录握手令牌。

- independentDevices 与 recoveredSession 分别让 A/B、A/恢复后的 A 同时采集 shared 和 seg-shared。旧连接收到 cancel_turn，核对 CANCELLED，注入迟到 partial、旧 close 和迟到 final。
- independentCloseOnly 与 recoveredSessionLegacy 不协商终态，保留旧采集直到 close，随后注入旧 ASR。noInterferenceLegacy 作为无干扰对照。
- 检查旧流取消一次且不 finish，活跃采集归属不变，活跃流取消和工具取消均为零，最终识别、模型处理、正常回复各一次。A 先提交 same-request，B 同 ID 仍成功，恢复后的 A 同 ID 收到 DUPLICATE_REQUEST 且无二次模型调用。
- --negative 将 independentDevices 的取消故意投给活跃连接。只有 Gradle 失败且对应 XML 出现 live stream cancelled 才符合反例预期。

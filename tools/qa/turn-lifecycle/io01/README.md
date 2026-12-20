# IO-01 慢写隔离取证

在本仓库用 Python 3.12+、PowerShell 7.4+、Node 22 和已填充的离线 Gradle 缓存运行。运行前设置 JAVA_HOME 指向 JDK 21，并通过 ANDROID_HOME 或 ANDROID_SDK_ROOT 指定 Android SDK。输出目录下的后端目录须不存在。

```powershell
python tools/qa/turn-lifecycle/io01/run.py "$env:TEMP/av-supplement-q" classic
python tools/qa/turn-lifecycle/io01/run.py "$env:TEMP/av-supplement-q" omni
```

run.py 从 7bf6d4e17f734e00fe63d209b4230eadcdc9063d 归档原实验工具。临时副本只定位原仓库、复制标准流和插入观察点。原 run.ps1 分别从 ea83ea0cfebedd1e3af518d1e9904a66980bd1cd 和冻结提交归档端云与 shared，Gradle --max-workers=2。保留原 smoke 模式、700ms 超时、原断言和控制组。Tomcat 与真实客户端通过本机 WebSocket 通信，使用合成文本和受控上游。慢写屏障位于两个 /slow 会话的 pending sendMessage 入口，未模拟内核缓冲耗尽。

每个 ZIP 解压后在根目录运行 `python verify.py .` 重算 summary.json。commands.log 记录实际命令和构建输出。old 与 target 各含 run.json、JUnit、日志、帧、事件及以下原件。

- IO-01-repair.log 中 before、after 分别在健康请求发起前和结果判定后，均早于 release。held 对应会话、线程 ID、isVirtual。预热加五次对照后第七个请求是 underload，原客户端检查 TextReply 内容为 done，trace 复核同请求 REPLY。
- IO-01-repair.{before,after}.json 是 HotSpotDiagnosticMXBean 全线程原始转储，按 tid 匹配两次均在 CountDownLatch.await 的同一对发送者。旧版要求两个仲裁线程阻塞、700ms 未返回、原实验断言失败。冻结版要求两个虚拟 gateway-writer 位于 ConnectionWriter.write，健康回复先于放行。
- 同名 .platform.txt 是相邻 ThreadMXBean 仲裁线程快照，补充线程状态和锁拥有者。冻结版两份栈均只接受 JDK 调度队列取任务的空闲等待，要求无锁拥有者，拒绝业务锁、发送、关闭和等待 writer。转储是离散采样，不能排除采样间极短暂的状态变化。

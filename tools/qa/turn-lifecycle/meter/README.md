# T15 计算退出对照

在干净的仓库根使用 PowerShell 7.4、JDK 21、离线缓存和新证据目录。生产代码保持原样。ML-01 仍用上级 run.ps1 的 classic pool，在旧基线和当前 HEAD 各跑一次。

```powershell
$meter = 'tools/qa/turn-lifecycle/meter'
$out = Join-Path $env:TEMP ("avx15-" + [guid]::NewGuid())
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
node --test "$meter/audit.test.mjs"
foreach ($mode in 'events','classic','hybrid') {
    & "$meter/run.ps1" -Mode $mode -Out "$out/$mode"
}
node "$meter/audit.mjs" "$out/events" "$out/classic" "$out/hybrid" > "$out/report.json"
```

## ML-02、ML-03

使用真实 SegmentPipeline、RaceArbiter、Classic 和 Hybrid 业务路由，合成 PCM、固定 ASR 和 NLU、本机 MockWebServer。DEVICE 通过端侧 OnDeviceRaceArbiter 验证迟到云结果被拒。CANCELLED、SUPERSEDED、CONNECTION_CLOSED 分别触发真实 TurnAdmission 的结束、新文本确认和关闭，按连接逻辑唤醒许可并取消精确 Operations。这里测调用边界，未启动 WebSocket、聊天域、外部工具或车辆。TIMEOUT 用 1 秒仲裁测试定时器，模型预算保持默认。

- events.json 每个后端各十项。registered 读取 Hybrid TurnIndex，Classic 无此索引。outputAllowed 表示连接许可，output 表示本次等待者可见结果。STOP 只停止等待，PROVIDER 直接调用带会话的 cancel，RESULT 取消语音结果 future。CONSUMER 在 NLU 胜出后实际读取模型文本。
- queue.json 以第 5 项被移出真实队列为证。saturation.json 扣住 4 个 HTTP、填满 32 个队列位置，验证第 37 项确实因执行器拒绝而失败。tool.json 中隔离读工具被屏障扣住，记录取消后独立退出。工具的 HTTP 已在读工具前完成。
- 所有时间为同一 JVM 的相对纳秒，0 表示没发生或不适用。提交取模型调用前，开始取 queue 遥测。run.ps1 在证据目录编译 DeepSeek 的临时副本，只加入执行器 afterExecute 及预算线程 HTTP 关联标识。upstreamStopped 取 OkHttp callEnd 或 callFailed，表示客户端调用结束，不能证明远端停止计费。workerReleased 表示模型任务已返回，二者先后均可能。诊断保留仲裁事件和原因，无输入正文。

## PERF 与 T16 口径

每后端 27 个独立实例并发，各自使用默认 4 工作线程和 32 队列。每秒 1、3、5 次，命中率 0%、50%、90%，每格重复 3 次。固定种子 122015，每十次打乱 6/3/1 个 200/1000/4000 ms 响应头延迟。按单调时钟固定到达，预热 60 秒，采样 300 秒，保留原始时序和 JFR。并发实例共享主机，三次为同负载重复，不能推断独立生产样本。

对账要求到达等于拒绝、排队移除、HTTP 自然完成和工作中止之和。仅真实 RejectedExecutionException 且无开始、HTTP 和释放记录的项计作拒绝。其他缺失记录直接失败。有效模型需求为 NLU 未命中组，分母含拒绝，分子要求 15 秒内返回夹具结果。排队 p95 只取已开始的有效需求。另列到达偏差。无后续用途的线程纳秒按 max(0, workerReleased − max(started, lost)) 计算，每千次以总到达归一。STOP、无明确失用时点和已消费项不算浪费。固定场景无替代，替代单列在事件对照中。无策略 A/B，本报告无法证明可节省比例或批准 T17。回退只需撤销本目录的测试提交。

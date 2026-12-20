# S06 本机兼容复验 · turns/scompat

2026-12-20，分支 `codex/turns-scompat`。新端、新云及测试工具 N 均为 `b471289e58109e0d82f250493d15854edaa01849`，旧端、旧云 O 为 `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`。仅提交本报告，沿用冻结阈值。

## 双后端账本与故障注入

工具夹具 38/38，无跳过。Classic、Omni 各 8 项，ledger 16/16。双开、云关、端关共六份 BASE-01 的 s1=1、s2=2，文本与语音各结算一次，每份 writer 24 条，actions、slots 均为 0。IO-08 在 terminal、tts、navigation、ack、tail 上分别观察到正常 null、队满 FULL、发送失败 FAILURE。

inject 先验证原账本，再单独破坏副本。请求哈希错误、缺 final、重复终态、跨代 PCM、未释放、乱序、缺项、重复项、错 SHA、跳过均退出 1 且诊断匹配，合计拒绝 10/10。

## 端云协议

compat.log、recheck.log 均通过 52/52。count.log 中 32 项普通通过，另有 20 项复现预期旧行为。下表按云、端排序，格内为执行数 / 其中 KNOWN 数。

| 云 | 端 | 后缀 | Classic | Omni |
|---|---|---|---:|---:|
| N | N | nn | 7 / 0 | 7 / 0 |
| N | O | no | 6 / 4 | 6 / 4 |
| O | N | on | 7 / 1 | 7 / 1 |
| O | O | oo | 6 / 5 | 6 / 5 |

- 旧端 WAIT-01-direct 和 WIRE-05 的三种开关组合共 16 项保留两槽，首次 D 为 BUSY。旧云 TURN-02-repair 共 4 项反向取消 B，cancelB=1、B=0，新云为 0、1。
- 新端 WAIT-01-direct 对新云 Classic / Omni 用时 59 / 58 ms，均小于 1 秒。旧云未协商，failures=[a,b]，耗时 60005 / 60010 ms，均在 61000 ms 内。四组均清槽，D 获准，旧回复为 0。新端 DM 各接纳 4 次、播报 2 次，错误、动作、预约和剩余槽均为 0。矩阵不含旧端 DM。
- 将首格 classic-nn 分别换为 omni-nn、classic-on、classic-no。错后端、错云、错端分别对应 reject-4、2、1，均触发 matrix 断言并退出 1。恢复原目录列表后复核通过。

## Smoke 与 Classic pool

audit.log 通过 verifyRun 和 compare 校验 SHA、后端、JUnit、帧和用例名，Classic / Omni 各 12 项，共 24/24。smoke 使用 Legacy 适配器。WAIT-01-repair 分别用时 60005 / 60002 ms，清槽后 D 获准且无旧回复。WAIT-07-repair 的 sinks、uploads、slots、retainedBytes 均为 0。IO-01-repair 均在放行前完成，affectedMs 为 3 / 2。

ML-01-observe 在 N、O 都退出 0。四次 nlu_won 后，HTTP 屏障前 busy=4、queued=1、sent=4、fifthDone=false，放行后 completed=5。日志含 u1 至 u5 的提交、启动和释放上界。候选仍有第五个请求排队的已知行为。最后一轮旧版 pool 于 22:05:29–22:05:41（UTC+8）完成。

## 范围与复核

本卡未发现新增回归。仅本机隔离业务回环，ASR、LLM、TTS 使用替身，IO-08 使用受控 WebSocketSession。本卡未验全量、负载、Open 非桩原生库、外部语料、历史数据、真实 LAB、REL-02、真实上游、远端 CI、自动部署、灰度回退或 T23 发布授权。

原始目录 `%TEMP%/turns-scompat`。test.ps1 在指定工作树检查 HEAD 后从 git archive 取快照，Gradle 使用 `--offline --max-workers=2`。JDK 21.0.2、NDK 26.1.10909125、Python 3.13.15、Node 24.19.0、PowerShell 7.7.0。run.log 记录命令、时间和退出码，各组保留 run.json、snapshots.json、junit.xml、exit.txt 与用例材料。重采需换空输出目录，在 N 上运行脚本。

在本分支仓库根用 PowerShell 7 复核现有证据。

```powershell
$d = "$env:TEMP/turns-scompat"
$n = (Get-Content "$d/tool.sha").Trim()
$t = 'tools/qa/turn-lifecycle'
$dirs = @(foreach ($backend in 'classic','omni') {
  foreach ($k in 'nn','no','on','oo') { "$d/$backend-$k" }
})
node "$t/gate.mjs" ledger $n "$d/classic" "$d/omni"
node "$t/inject.mjs" $n "$d/classic" "$d/omni"
node "$t/gate.mjs" compat $n @dirs
python "$d/count.py" $d
node "$d/smoke.mjs" $d
Get-Content "$d/classic-pool.log","$d/old-pool.log" -Tail 2
```

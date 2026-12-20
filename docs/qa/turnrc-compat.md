# turnrc compat · R07 本机复验

2026-12-20，分支 `codex/turnrc-compat`。工具和新端云 N 固定为 `7f40dbb1b8b74a89a227af385ee6c110be03aa05`，旧端云 O 固定为 `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`。交付提交仅含本文。

## 账本与注入

Classic 和 Omni 各 8 项，ledger 16/16。双开、云关、端关的六份 BASE-01 observed 都记录了 s1=1、s2=2，文本与语音各结算一次，writer 各 24 条，actions 和 slots 均为 0。IO-08 的 terminal、tts、navigation、ack、tail 均按正常、队满、发送失败分别得到 null、FULL、FAILURE。

inject 先复核原账本，再对副本注入请求哈希错误、缺 final、重复终态、跨代 PCM、未释放、乱序、缺项、重复项、错 SHA、跳过。十项均以 1 退出且诊断匹配，注入脚本退出 0。工具夹具另计 38/38。

## 新旧协议矩阵

compat.log 与 recheck.log 均通过 52/52。按 count.log 分开统计，普通通过 32 项，另有 20 项复现预期旧行为，不计为修复。后缀先云后端，表格为执行数 / 其中 KNOWN 数。

| 云 / 端 | 后缀 | Classic | Omni |
|---|---|---:|---:|
| 新 / 新 | nn | 7 / 0 | 7 / 0 |
| 新 / 旧 | no | 6 / 4 | 6 / 4 |
| 旧 / 新 | on | 7 / 1 | 7 / 1 |
| 旧 / 旧 | oo | 6 / 5 | 6 / 5 |

- 旧端 WAIT-01-direct 和 WIRE-05 三种开关组合均保留两个槽，首次 D 为 BUSY，共 16 项。旧云 TURN-02-repair 反向取消 B，cancelB=1、B=0，共 4 项。新云对应值为 0、1。
- 新端 WAIT-01-direct 在新云下 Classic / Omni 用时 127 / 135 ms，均小于 1 秒。旧云未协商，failures=[a,b]，分别耗时 60006 / 60014 ms，均在原 61000 ms 上限内。四组均清槽，D 获准，旧回复为 0。新端 DM 均接纳 4 次、播报 2 次，错误、动作、预约、剩余槽均为 0。旧端按矩阵不跑 DM。
- 将 classic-nn 依次替换为 omni-nn、classic-on、classic-no，错后端、错云、错端对应 reject-4、2、1，均报 matrix 断言且退出 1。恢复目录列表后复核通过。

## 候选 smoke 和 Classic pool

audit.log 通过 verifyRun 和 compare 核对 SHA、后端、JUnit、帧和用例名，Classic / Omni 各 12 项，合计 24/24。run.ps1 在 smoke 使用 Legacy 适配器。WAIT-01-repair 分别于 60002 / 60003 ms 后清槽，D 获准且旧回复为 0。IO-01-repair 均在放行前完成，affectedMs 分别为 4 / 3。

ML-01-observe 在 N 和 O 均退出 0。四次 nlu_won 后，HTTP 屏障前均为 busy=4、queued=1、sent=4、fifthDone=false，放行后 completed=5。两份日志均含 u1 至 u5 的提交、启动和释放上界。候选仍有这一已知排队行为。old-pool 是旧版对照，classic-pool 仅作候选观察。

本卡未发现新增回归。最后一次旧版 pool 构建及执行在本机 19:42:32–19:42:45 完成。本机 Classic 与 Hybrid 业务回环使用 ASR、LLM、TTS 替身，IO-08 使用受控 WebSocketSession。本卡未验真实 LAB、REL-02 设备矩阵、Open 非桩依赖、真实上游、远端 CI、灰度回退或 T23 发布授权，未执行负载与全量汇总。

## 复核入口

原始输出根目录为 `%TEMP%/turnrc-compat`。test.ps1 固定候选并串行调用 run.ps1，从 git archive 提取端云快照，Gradle 离线且每次最多两个 worker。JDK 21.0.2，NDK 26.1.10909125，Python 3.13.15，Node 24.19.0。run.log 记录命令、时间及退出码。分组目录保留 run.json、snapshots.json、junit.xml、exit.txt 和用例材料，根目录同名日志记录构建与观察值。重采时复制 test.ps1 与 smoke.mjs 到新空目录并改脚本中的输出根，保留原证据。

在 N 的仓库根用 PowerShell 7 复核已有输出。

```powershell
$d = "$env:TEMP/turnrc-compat"
$n = (Get-Content "$d/tool.sha").Trim()
$t = 'tools/qa/turn-lifecycle'
$dirs = @(foreach ($b in 'classic','omni') {
  foreach ($k in 'nn','no','on','oo') { "$d/$b-$k" }
})
node "$t/gate.mjs" ledger $n "$d/classic" "$d/omni"
node "$t/inject.mjs" $n "$d/classic" "$d/omni"
node "$t/gate.mjs" compat $n @dirs
python "$d/count.py" $d
node "$d/smoke.mjs" $d
Get-Content "$d/classic-pool.log","$d/old-pool.log" -Tail 2
```

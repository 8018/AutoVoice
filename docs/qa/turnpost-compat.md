# turnpost compat · T18–T21 集成复验

2026-12-20，分支 `codex/turnpost-compat`。候选端云与 T22 工具均取干净提交 N `2f98cac439b31d989a596db212d79da18c681daf`，旧版 O `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`。交付提交只新增本文。

## 双后端账本与预期拒绝

- ledger 16/16，Classic、Omni 各 8，整体退出 0。双开、云关、端关共六份 BASE-01 observed 均为 s1/s2 顺序 1/2，文本、语音各结算一次，writer 各 24 条记录，动作帧与剩余槽均为 0。IO-08 的 terminal、tts、navigation、ack、tail 各验正常、满队列、发送失败，原因依次为 null、FULL、FAILURE。
- inject 先重验 ledger，再修改临时副本。请求 ID、缺 final、重复终态、跨代 PCM、缺释放、顺序错、缺项、重复项、错 SHA、跳过共 10 次均退出 1 且诊断匹配。inject 本身退出 0。
- 分别用 omni-nn、classic-on、classic-no 替代 classic-nn，模拟错后端、错云、错端。reject-4、2、1 均退出 1 并报告 matrix。恢复列表后 recheck 仍通过 52 项。

## 兼容矩阵

目录后缀按云、端排列。每格为执行数 / 其中 KNOWN 数。完整门禁退出 0，52 项中普通通过 32 项，20 项命中已知故障，修复数不含 KNOWN。

| 云 / 端 | 后缀 | Classic | Omni |
|---|---|---:|---:|
| 新 / 新 | nn | 7 / 0 | 7 / 0 |
| 新 / 旧 | no | 6 / 4 | 6 / 4 |
| 旧 / 新 | on | 7 / 1 | 7 / 1 |
| 旧 / 旧 | oo | 6 / 5 | 6 / 5 |

- 旧端 WAIT-01-direct 与 WIRE-05 三种组合保留两个槽，首次 D 为 BUSY。旧云 TURN-02-repair 反向取消 B，cancelB=1、B=0。新云 cancelB=0、B=1。
- 新端 WAIT-01-direct 在新云下 Classic / Omni 分别耗时 68 / 56 ms，均小于 1 秒。旧云未协商，分别为 60014 / 60007 ms，failures=[a,b]，在原 61000 ms 上限内清槽，D 获准，旧回复为 0。新端四组 DM 均 admissions=4、spoken=2，错误、动作、预约、槽位均为 0。旧端按矩阵不运行 DM。

## 新版 smoke 和 Classic pool

- smoke 24/24，两个后端各 12。使用 gate.mjs 的 verifyRun 和 compare 复核两端 SHA、后端、JUnit、帧和完整用例名。WAIT-01-repair 按工具原设定用 Legacy 适配器，均为 60005 ms 后清槽，D 获准，无旧回复。IO-01-repair 均在放行前完成，影响时长分别为 2 / 1 ms。
- Classic 的 ML-01-observe 在 N 和 O 各退出 0。两次均为四个 nlu_won 后 HTTP 屏障前 busy=4、queued=1、sent=4、fifthDone=false，放行后 completed=5。u1 至 u5 均有提交、启动、释放上界记录。候选仍有这一已知排队行为。按 README 仅 old-pool 可作为 ML-01 旧版对照，classic-pool 仅作候选观察。

## 证据和边界

本卡未发现新增回归，无阻断，无主验收漏项或产品失败重跑。工具夹具 38/38 单列。未执行实车、REL-02、真实外部聊天、渠道 APK 验收、压力及 LAB/FULL 汇总。双后端指本机 Classic 和 Hybrid 业务回环，ASR、LLM、TTS 用替身，IO-08 使用受控 WebSocketSession。REL-02 由总控另列。

证据根为 `%TEMP%/tp-compat`。tool.sha 固定工具，test.ps1、base.ps1 和 run.log 记录命令及退出码。各目录保留 run.json、snapshots.json、junit.xml、exit.txt 及相应用例材料。根目录同名日志保留构建和观察值，inject.log、reject-*.log 保留预期拒绝，audit.log 为 smoke 核对结果。使用 JDK 21.0.2、NDK 26.1.10909125、Node 24.19.0、Python 3.13.15，Gradle 离线、最多两个 worker。最后一次旧版 pool 构建及执行时间为本机 18:17:30–18:17:37。

在 N 的仓库根用 PowerShell 7 复核已有证据。重新采集须另用空目录，按 run.log 的参数在 tools/qa/turn-lifecycle 执行 run.ps1。

```powershell
$d = "$env:TEMP/tp-compat"
$n = Get-Content "$d/tool.sha"
$t = 'tools/qa/turn-lifecycle'
$dirs = @(foreach ($b in 'classic','omni') {
  foreach ($k in 'nn','no','on','oo') { "$d/$b-$k" }
})
node "$t/gate.mjs" ledger $n "$d/classic" "$d/omni"
node "$t/inject.mjs" $n "$d/classic" "$d/omni"
node "$t/gate.mjs" compat $n @dirs
node "$d/smoke.mjs" $d
Get-Content "$d/classic-pool.log","$d/old-pool.log" -Tail 2
```

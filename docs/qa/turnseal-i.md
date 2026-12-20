# turnseal I 双后端验收 · 2026-12-20

被测端云与工具固定为 `b84afb974287423abcdda9712f237c01fbaee1cc`（n），兼容对照为 `ea83ea0cfebedd1e3af518d1e9904a66980bd1cd`（o）。从干净的 codex/turnseal-i 运行。每组分别归档云、端源码，使用本机 OpenJDK 21.0.2、离线 Gradle 缓存和 `--max-workers=2`，各组串行。仅新增本文。

## 账本及故障注入

两后端各 8 项，合计 **16/16**，完整 ledger 门禁退出 0。

- BASE-01 双开、云关、端关共 6 份 observed.json。每份 s1/s2 顺序为 1/2，text、voice 各结算一次，writer 共 24 条取得、提交、释放记录，动作帧和剩余槽均为 0。门禁同时核对实际 frames.json。
- IO-08 逐后端覆盖 terminal、tts、navigation、ack、tail。每类依次观察到正常写毕、队列满、发送异常，对应原因 null、FULL、FAILURE。
- inject.mjs 先复验双后端正例，再逐项修改 Classic 临时副本。请求标识错配、缺 final、重复终态、PCM 跨代、缺释放、错误 order、缺项、重复项、错 SHA、跳过共 10 项均退出 1 且诊断匹配。见 inject.log。

## 兼容矩阵

目录后缀第一位表示云端，第二位表示客户端，每个单元格为执行项数 / 其中 KNOWN 数。

| 云 / 客户端 | 后缀 | Classic | Omni |
|---|---|---:|---:|
| 新 / 新 | nn | 7 / 0 | 7 / 0 |
| 新 / 旧 | no | 6 / 4 | 6 / 4 |
| 旧 / 新 | on | 7 / 1 | 7 / 1 |
| 旧 / 旧 | oo | 6 / 5 | 6 / 5 |

完整 compat 门禁退出 0，52 项符合预期。32 项为普通通过，20 项复现旧故障，不计入修复数。旧端不执行 WAIT-01-dm。

- 旧端 WAIT-01-direct 和 WIRE-05 三种开关组合均保留两个槽，D 首次 BUSY。旧云 TURN-02-repair 反向取消 B，cancelB=1、B=0。新云该用例 cancelB=0、B=1。
- WAIT-01-direct 新云新端清理耗时 Classic 114 ms、Omni 124 ms，均在 1 秒内。旧云新端未协商，分别耗时 60013、60002 ms，记录 failures=[a,b]，在原 61000 ms 上限内释放槽位，D 获准，无旧回复。新端四组 DM 均为 admissions=4、spoken=2，错误、动作、预约及槽位均为 0。
- 分别用 classic-nn 替换 omni-nn、用 classic-on 或 classic-no 替换 classic-nn 作为门禁输入，三次均退出 1 并报告 matrix。恢复原目录列表后 compat 52、ledger 16 再次通过。详见 reject-*.log 和 check.log。

## 复核方法和边界

证据根目录为 `%TEMP%/ts-i-b84afb97`。根下 test.ps1、run.log、tool.sha、java.txt 保存串行命令、退出码和版本。每个运行目录含 run.json、snapshots.json、junit.xml、exit.txt 及对应帧材料。根下同名 .log 保留构建和观察值。check.ps1 和 check.log 记录额外负对照与正例复验。

在被测提交的仓库根目录用 PowerShell 7 复核。重新采集时另选空目录，并使用 test.ps1 中的原始 run.ps1 参数。下列命令仅 inject 在临时副本上改写样本。

```powershell
$t = 'tools/qa/turn-lifecycle'
$out = "$env:TEMP/ts-i-b84afb97"
$sha = 'b84afb974287423abcdda9712f237c01fbaee1cc'
$compat = @(foreach ($b in 'classic','omni') {
  foreach ($k in 'nn','no','on','oo') { "$out/$b-$k" }
})
node "$t/gate.mjs" ledger $sha "$out/classic" "$out/omni"
node "$t/inject.mjs" $sha "$out/classic" "$out/omni"
node "$t/gate.mjs" compat $sha @compat
```

两后端使用真实 ClassicOnlineSpeechProvider 和 HybridBusinessChatSpeechProvider 的本地业务回环。ASR、LLM、TTS 使用替身，IO-08 使用受控 WebSocketSession。未验证外部聊天服务、真实设备或车辆执行。此处仅签收 I 卡，未覆盖压力、其他回归、完整 LAB、FULL 或发布。

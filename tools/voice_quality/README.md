# 语音质量对账与压测

需要 JDK 21 和 Python 3，使用标准库。以下命令从仓库根目录在 PowerShell 执行。

```powershell
python -B -m unittest discover -s tools/voice_quality -p "test_*.py"
Push-Location AutoVoiceServer
try {
    $env:VOICE_QUALITY_LOAD = '1'
    .\gradlew.bat :telemetry:test --tests "*QualityLoadTest" --rerun-tasks
} finally {
    Remove-Item Env:VOICE_QUALITY_LOAD -ErrorAction SilentlyContinue
    Pop-Location
}
$g1 = 'AutoVoiceServer/telemetry/build/quality/g1'
python -B tools/voice_quality/audit.py --db "$g1/backup.db" --export "$g1"
```

QualityLoadTest 在 127.0.0.1 随机端口创建临时 Spring 服务、独立令牌和空 SQLite 库。仅用这条命令运行写入脚本。全程使用合成 ID。脚本先通过 /round 和 /events 回放 g1.json，再按 7 天窗口预置 1 万轮。两个读者并发查询，另一个线程以每秒 5 包写入。退出码非零时先查 build/quality/run.log，检查读写预算和对账差异。常规测试跳过此项，避免 CI 的共享资源影响耗时。

audit.py 以只读模式打开一致性备份。输入目录包含 summary.json（原始接口响应）和 ids.json（筛选键到所有页轮次 ID 数组的映射）。至少提供 all、abnormal=true。还支持 primary、arbiter、execution、playback、spanState 的单条件集合。采集期间冻结写入，使用同一 snapshot，发生 409 就重新导出。比对重复 ID、遗漏、分位数和状态计数，均值允许误差 0.01 毫秒。退出码 0 表示一致，1 表示存在差异，2 表示输入不完整或不可读。不要提交真实数据、令牌、录音或数据库。

压测库只对账汇总和写入 ID 清单。G1 另对账 26 个列表集合。详见[验收记录](../../docs/99-archive/qa/voice-quality-acceptance.md)。

## Telemetry 2.0（独立审计 / G2 黄金样本 / 并发压测）

以下工具同样只用 Python 3 标准库，不需要安装 `requests`、`PyYAML` 等依赖；需要 Python 3.9+。G2 与压测只使用合成 ID、设备、时间戳与文本，不提交真实数据、令牌、录音或数据库。

### G2 黄金样本：`g2.json`

`g2.json` 包含 10 个合成轮次 `G2-01`..`G2-10`、13 个可回放的 v2 ingest 信封，以及每个轮次的期望事实。机器可读结构：

- `turns[].expected`：最终事实期望，覆盖 `primaryFailure`、`finalRoute`、`ttfrMs`、`ttfaMs`、`latencyState`、`hasLateEvent`、`hasBadPayload`、`hasConflict`、`eventCount`、派生延迟与时间桶等。
- `batches[]`：`role` 为 `initial` / `late` / `duplicate` / `bad_payload`；`envelope` 是可直接 POST 的 `TelemetryEnvelopeV2`；`deliveryAtMs` 是回放/落库测试时模拟 `received_ms` 的确定性时刻。
- `delivery[]`：按阶段给出批次顺序：`baseline`（10 个初始批次）→ `late`（G2-03 的迟到 `tts_play_end(failed)`，晚 1200ms）→ `duplicate`（G2-04 原样重放 15 个 eventUid）→ `bad_payload`（G2-10 的 `-50ms` 时钟倒退事件与坏载荷标记）。`expected.phaseOverrides` 记录每个阶段后相对最终期望的覆盖字段（未覆盖即等于最终期望）。
- `replay.late` / `replay.duplicate` / `replay.badPayload`：引用对应批次、事件 UID 与预期变化。
- `expected.aggregate`：最终轮次事实的概览指标参考；`expected.snapshot`：最终行数（152 条 raw 行、10 条事实、10 条 rollup 总轮次）、按轮次事件数和重放不变式。

关键边界：G2-03 初始 `playbackState=pending`，迟到事件后变为 `failed`，`primaryFailure=playback`、`hasLateEvent=true`，异常轮次数 2→3；G2-04 重复批次不新增 raw 行、事实或 rollup 计数；G2-10 初始 `ttfrMs=610/valid`，注入 `-50ms` 事件后 `ttfrMs=null/ttfaMs=null/latencyState=invalid/hasBadPayload=true`，但 `primaryFailure` 仍为 `none`（不计异常）。G2-07 的 `user_barge_in` 也不是异常。

G2-10 的坏载荷事件在信封里是合法的 JSON 对象（`payload.bad_payload=true`，HTTP 边界只能发送 JSON）；同时带 fixture-only 的 `payloadJson: "{not-json"` 覆盖，落 SQLite 回放测试应把该值写入 `v2_raw_events.payload_json` 来验证非法 JSON 检测。重放批次的 `clientHealth` 为 `null`，避免补传/重放重复累计心跳；初始批次每人一条 `seqStart=seqEnd`。

### 独立审计：`audit_v2.py`

`audit_v2.py` 不导入服务端代码，以 `file:...?...mode=ro` 的只读 URI 打开一致性 SQLite 备份，独立执行契约 §8 的 reducer，再对账导出目录。**默认要求** `overview.json`、`trends.json`、轮次分页、`navigation.json`、`compare.json` 全部存在；缺文件属于输入错误（退出码 2）。导出目录约定：

```text
export/
  manifest.json         可选：{"from":INT,"to":INT,"filters":{"flavor":"open",...},"asOfMs":INT,
                         "snapshot": {...} 或 "snapshot.json"}
  overview.json         必需：GET /api/v2/telemetry/overview 的原始响应（契约 §2）
  trends.json           必需：GET /api/v2/telemetry/trends 的原始响应（§3）
  turns-page-01.json    必需其一：每页 GET /api/v2/telemetry/turns 的原始响应
  turns-page-02.json       {items,total,nextCursor}；按文件名的自然数字顺序拼接；
  ...                     或用一个 turns.json 数组按同样顺序列出各页响应
  turns.json            可选替代：页响应数组（也接受 {"pages":[...]} 或单页 {items,...}）
  turns/<turnId>.json   可选：单轮详情 {fact,events,domainOperations}（§4）
  navigation.json       必需：导航专项响应（§5）
  compare.json          必需：版本/渠道对比响应（§6）
  snapshot.json         可选：期望快照/重放不变式；优先级 --snapshot > snapshot.json >
                         manifest.snapshot > --expected 文件里的 expected.snapshot
```

`manifest.json` 可省略；省略时窗口取自 `overview.json.from/to`，默认无公共筛选。若导出带 `filters`，overview/trends/turns/navigation 都应在该公共筛选下导出；`compare.json` 本身由 `left.spec`/`right.spec` 决定切片。`turns.json` 若只是一个 turn item 数组则按单页处理。

```powershell
# 全量 G2：DB 需处于最终状态（152 raw 行 / 10 事实）；expected 同时校验逐轮事实、aggregate 和 snapshot
python -B tools/voice_quality/audit_v2.py --db build/g2/backup.db --export build/g2/export --expected tools/voice_quality/g2.json --pretty

# 只对账 API 导出（不带黄金期望）
python -B tools/voice_quality/audit_v2.py --db build/g2/backup.db --export build/g2/export
```

退出码：`0` 全部一致；`1` 有差异（stdout 为 JSON 摘要，`differences` 给出 where/expected/actual，最多列 250 条，`differenceCount` 是总数）；`2` 输入/读取错误（`inputErrors`）。`--pretty` 仅改变 JSON 缩进，`--snapshot PATH` 可显式给快照。

独立校验内容：
- 从 `v2_raw_events` 去重（`event_uid`）并按契约 §8 归并每个 `turn_id`；核对 `v2_turn_facts` 的物化结果（不含无法独立推导的 revision/创建更新时间和转写/音频字段）。`navigation_operation` / `navigation_handshake` 单独分组不产生轮次事实。
- overview 的计数、分位（nearest-rank `ceil(p*n)-1`）、路由/缓存/入口/渠道/域分布、dataQuality、可选 `comparison`（`comparePrev` 上一周期）与可选 completeness；trends 的分桶计数与分位；turns 分页的总数、排序（`startEpochMs DESC, turnId DESC`）、nextCursor 链、重复/遗漏/顺序；可选详情的 fact 与原始事件；navigation 从 raw `navigation_operation` 与 `navigation_handshake` 重算 13 操作 × 11 结果；compare 从原始事实重算两侧、7 行和可比性分布。浮点比率容差 `1e-4`（API 4 位小数舍入），计数和分位须严格相等。
- `v2_metric_rollups_5m`：每个六字段桶的全部计数器/和/有效数由已重算事实独立重算；且 `SUM(total_turns) == COUNT(v2_turn_facts)` 并检查与 raw 重算轮次数一致。
- 可选快照：`rawEventRows`、`distinctEventUids`、`turnFactRows`、`rollupTotalTurns`、`turnIds`、`turnEventCounts`、`eventUidCounts`、`facts`、`replayedEventUids` 等；`replay` 数组检查每个重放 eventUid 恰好一行、`before/after/deltas` 算术（迟到 +1 raw 行、重复重放全零、事实/rollup 总行数不变）。

契约未完全写死、审计与后端已对齐的口径（若后续改契约需同步此处）：`missing_end` = 没有 `turn_finished`（`endEpochMs is null`）；`abnormal = primaryFailure != "none"`；`fail_timeout` 仅 `primaryFailure=="timeout"`；`route_fallback` 含超时与离线两种兜底；非法延迟（`<0` 或 `>120000ms`）只把该指标置 null 并令 `latencyState="invalid"`（不抹掉其它仍有效的指标）；`ttfr.invalidCount/ttfa.invalidCount` 均统计 `latencyState=="invalid"` 的事实数；域 `successRate=(total-abnormal)/total`；`compare` 的 `leftN/rightN` 对异常率/直出率用总轮次、对 TTFR/TTFA 用有效样本数、对缓存命中率用 hit+miss；`comparability` 分布是两侧原始计数；导航 `failureCount=outcome=="failed"`，成功口径 `succeeded|accepted|handed_off`，`samples` 含所有非成功结果；completeness 的 health 行按与窗口有交叠的 5 分钟桶聚合，只应用 device/app_flavor 筛选（health 表没有 version/entry/domain）。

### 并发压测：`load_v2.py`

只对隔离的测试服务运行；脚本使用真实 HTTP（gzip ingest + 4 个并发读者）并产生合成数据，不连接生产。默认压测 180 秒、每秒 10 轮、4 个读者循环 overview/trends/turns（`flavor=open&entry=wake` 复合过滤）/详情，5% 轮次的主批次省略 `tts_play_end` 并在约 1.2 秒后单独发送失败终态批次。`--seed-bulk` 先以每 POST 最多 500 事件（33 轮）预置 10 万轮 × 15 事件 = 150 万事件；默认把合成轮次分布在 7 天窗口内的 6 天中（`--bulk-span-hours 144`），给真实压测时长留出窗口余量，并按 7 天 overview 的 `totalTurns` 核对 bulk 轮次数。

```powershell
$env:VOICE_QUALITY_ACCESS_TOKEN = '<test ingest token>'
$env:VOICE_QUALITY_ADMIN_TOKEN  = '<test admin/viewer token>'
python -B tools/voice_quality/load_v2.py --url http://127.0.0.1:18090 --seed-bulk --duration 180 --rate 10 --seed 42 --readers 4 --output build/voice-quality-v2
```

常用参数：`--seed-bulk`、`--bulk-turns 100000`、`--bulk-span-hours 144`、`--bulk-batch-events 500`、`--seed-workers 2`、`--late-rate 0.05`、`--late-delay-ms 1200`、`--visibility-timeout 30`、`--output DIR`。令牌也可用 `--access-token` / `--admin-token` 传入，但推荐环境变量。`--output DIR` 写 `manifest.json`（参数、窗口、SLO 限额，不含令牌）与 `summary.json`（各接口 P50/P95/P99、错误、可见延迟、bulk/写入/迟到计数、每条 SLO 的 pass 与失败原因）。

写可见延迟：写入线程 POST 返回后立即把 `(turnId, sentPerf)` 入队，独立的轮询线程反复 `GET /api/v2/telemetry/turns/{id}?includeRaw=false`；基线以事实可查为满足，迟到批次以 `playbackState=="failed"` 为满足。读者线程只用 admin token（符合契约的 viewer/admin 读取规则）。SLO 按文档 §3.5：ingest P95≤20ms、可见延迟 P95≤1000ms、overview≤150ms、trends≤80ms、turns≤120ms、detail≤40ms；另要求 0 个 SQLITE_BUSY/503、0 个请求错误、0 个未解释丢失轮次、bulk 全部被 overview 计数。任何一项失败时退出码 1，参数/运行错误退出码 2，全部通过退出码 0。

```powershell
# 新增的 G2 / 审计 / 压测工具单测（连同原有 G1 测试全部运行）
python -B -m unittest discover -s tools/voice_quality -p "test_*.py"
```

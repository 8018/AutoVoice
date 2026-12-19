# G2 黄金样本与导出对账格式（工具实现备忘）

> 对应工具：`tools/voice_quality/g2.json`、`audit_v2.py`、`load_v2.py`。
>
> 契约依据：[04-implementation-contract.md](./04-implementation-contract.md) §2–§8；验收依据：[02-architecture-implementation-acceptance.md](./02-architecture-implementation-acceptance.md) §3.2、§3.5。
> 本文只记录合成测试夹具与独立审计/压测工具的落地约定；不修改接口契约。

## 1. `g2.json` 结构与时间

- `schemaVersion: 2`，`fixtureVersion: 1`，10 轮 `G2-01`..`G2-10`，13 个批次（10 initial + 1 late + 1 duplicate + 1 bad_payload）。
- 合成窗口为 UTC `2026-12-14T00:00:00Z` 至 `2026-12-21T00:00:00Z`，即 `from=1797206400000`、`to=1797811200000`（严格 7 天）。
- 轮次起点（UTC）：G2-01 周一 01:00、G2-02 01:02（与 G2-01 落在同一个 5 分钟桶）、G2-03 02:00、G2-04 03:00、G2-05 04:00、G2-06 05:00、G2-07 06:00、G2-08 07:00、G2-09 08:00、G2-10 09:00，全部在 `2026-12-14`。
- 设备/渠道：`g2-open-01`（Xiaomi 14，`open`）用于 G2-01/03/04/06/07/09；`g2-iflytek-01`（vivo X100，`iflytek`）用于 G2-02/05/08/10。`appVersion=1.5.0-g2`，`configVersion=cfg-g2-20261214`，会话为 `sess-G2-xx`。
- 事件使用完整 `TelemetryEnvelopeV2` / `TelemetryEventV2` 字段：`eventUid/turnId/sessionId/spanId/parentSpanId/emitter/stage/phase/eventEpochMs/deviceMonoMs/durationMs/level/result/reason/domain/operationId/payload`。`spanId` 关联成对起止事件（VAD、TTS 播放等），服务端事件 `deviceMonoMs=null`，客户端事件都带单调时钟（G2-08 的 `device_arbiter` 除外，见下）。
- 单调时钟以每轮 `vad_end` 为 0ms（text 轮 G2-09 以 `utterance_start` 为 0ms），锚点前事件用负相对偏移；轮次 `startEpochMs` 是 `utterance_start` 的 `eventEpochMs`。G2-01 为 `eventEpochMs=1797210000000`。

### 1.1 逐轮期望事实（最终状态）

| 样本 | 渠道/入口/域 | 场景 | `primaryFailure` | `finalRoute` | `ttfrMs` / `ttfaMs` | `latencyState` | 其它关键期望 |
|---|---|---|---|---|---|---|---|
| G2-01 | open / wake / vehicle | 云端超时，本地兜底成功，TTS 缓存命中 | `none` | `local_fallback_timeout` | `420 / 590` | valid | `arbiterState=fallback`, `executionState=applied`, `playbackState=completed`, `ttsCacheState=hit`, `cloudRoute=absent` |
| G2-02 | iflytek / wake / navigation | 多途径点导航；`search` 被 QPS 限流、`trip_request=handed_off`、`plan=succeeded` | `none` | `cloud_won` | `1290 / 1620` | valid | `operationId=plan`, `cloudRoute=llm`, `ttsCacheState=miss`, `hasConflict=false`；三个导航操作均带 `G2-02` 的 `turn_id` |
| G2-03 | open / button / navigation | 周边搜索成功；初始 pending，封包后 1.2s 到达 `tts_play_end(failed)` | `playback`（最终） | `cloud_won` | `1180 / null` | valid | `playbackState=failed`, `executionState=applied`, `hasLateEvent=true`, `ttsCacheState=miss` |
| G2-04 | open / wake / vehicle | 车控本地优先直出；同一批 15 个事件重复 POST；初始与最终相同 | `none` | `local_priority` | `185 / 310` | valid | `arbiterState=routed`, `executionState=applied`, `playbackState=completed`, `ttsCacheState=hit`, `cloudRoute=llm` |
| G2-05 | iflytek / button / vehicle | 仲裁通过、`execute(failed)`，但兜底错误播报 `completed` | `execution` | `cloud_won` | `520 / 690` | valid | `executionState=failed`, `playbackState=completed`, `ttsCacheState=miss`；`turn_finished.result=failed` |
| G2-06 | open / wake / travel_guide | 攻略流式生成：首块 `first_feedback=890`，`tts_play_start=1180` | `none` | `cloud_won` | `890 / 1180` | valid | `executionState=applied`, `playbackState=completed`, `ttsCacheState=miss`, `cloudRoute=llm` |
| G2-07 | open / wake / news | 新闻流式播报被用户主动打断 `tts_play_interrupted(user_barge_in)` | `none` | `cloud_won` | `740 / 1050` | valid | `playbackState=interrupted`, `bargeInType=user_barge_in`, `ttsCacheState=hit`；不计异常 |
| G2-08 | iflytek / wake / unknown | 弱网断连，`device_arbiter`: `both_failed`；该事件 `deviceMonoMs=null` | `arbiter` | `both_failed` | `null / null` | missing | `arbiterState=failed`, `executionState=absent`, `playbackState=absent`, `cloudRoute=absent`, `ttsCacheState=absent`，全部延迟指标为 null |
| G2-09 | open / text / skill | 显式文本 + Skill/MCP 天气工具；无 VAD，`utterance_start` 为时钟锚点 | `none` | `cloud_won` | `610 / 840` | valid | `operationId=weather.get`, `cloudRoute=skill`, `executionState=applied`, `playbackState=completed`, `ttsCacheState=miss`；`localNluMs/cloudAsrMs=null` |
| G2-10 | iflytek / followup / navigation | 追问窗口选择候选导航；注入 `first_feedback` 时钟倒退 `-50ms` 与坏载荷 | `none` | `cloud_won` | `null / null`（`invalid`） | invalid | `hasBadPayload=true`, `executionState=applied`, `playbackState=absent`, `cloudRoute=llm`；`localNluMs=100` 等其它有效延迟保留，异常仍不计数 |

补充：`ttfr.invalidCount = ttfa.invalidCount = 1`（G2-10）；最终 ttfr 有效 n=8、ttfa 有效 n=7。原始文档 `G2-10` 的“预期 TTFR / TTFA: invalid”在夹具中落实为二者 `null` 且 `latencyState=invalid`。

`expected.aggregate` 记录最终概览参考：`totalTurns=10`、`abnormalTurns=3`（G2-03/05/08）、`abnormalRate=0.3`、`failureBreakdown={arbiter:1,execution:1,playback:1,timeout:0}`、`routes={cloud_won:7,local_priority:1,local_fallback_timeout:1,local_fallback_offline:0,both_failed:1,absent:0}`、`cloudRoutes={llm:7,skill:1,absent:2,其余0}`、`cache={hit:3,miss:5,mixed:0,absent:2,hitRate:0.375}`、`entryTypes={wake:6,button:2,text:1,followup:1,realtime:0,unknown:0}`、`flavors={open:6,iflytek:4,unknown:0}`、`bargeIn={none:9,user_barge_in:1,system_preempted:0}`、`dataQuality={missingEndTurns:0,badPayloadTurns:1,lateEventTurns:1,clockSkewP50Ms:4950,clockSkewP95Ms:6200}`。`domains` 为 vehicle 3（abnormal 0）、navigation 3（abnormal 1，successRate 0.6667）、travel_guide/news/skill 各 1、unknown 1（abnormal 1，successRate 0）。

### 1.2 回放批次与阶段不变式

| 阶段 | 批次 | 关键内容 | 阶段后的状态 |
|---|---|---|---|
| `baseline` | `g2-01`..`g2-10`（顺序交付） | 10 个 `initial` 批次；G2-03 初始 16 条事件（有 `tts_play_request`/`tts_cache_miss`/`tts_synth_ok`，但无 `tts_play_start`，故 `ttfaMs=null`、`playbackState=pending`）；G2-10 初始 12 条事件、无坏载荷与 `first_feedback` | raw 150 行 / 10 轮；G2-03 仍为 `none/pending/hasLateEvent=false`；G2-10 为 `ttfrMs=610/valid/hasBadPayload=false`；异常轮次 2（G2-05/08） |
| `late` | `g2-03-late`（delivery +1200ms） | 1 条 `tts_play_end(failed)`，`eventUid="G2-03:client:0016"`；事件发生在封包前后、但到达晚 1200ms | raw 151 行；G2-03 → `playbackState=failed`、`primaryFailure=playback`、`hasLateEvent=true`、`eventCount=17`；异常 3；rollup 仅该轮相关计数变化，不新增事实行 |
| `duplicate` | `g2-04-replay`（`replayOf="g2-04"`） | 与 `g2-04` 完全相同的 15 个 eventUid（`clientHealth=null` 仅用于避免心跳重复）。`INSERT OR IGNORE`/UNIQUE(event_uid) 必须忽略整批 | raw 仍 151 行；所有 10 条事实逐字段不变、G2-04 的 eventCount 仍 15、rollup/revision 零差量 |
| `bad_payload` | `g2-10-bad`（delivery +100ms） | 1 条 `first_feedback`：`eventUid="G2-10:client:0004"`，`deviceMonoMs` 比锚点小 50，`eventEpochMs` 为锚点前 50ms；`payload.bad_payload=true`；fixture-only `payloadJson="{not-json"` | raw 152 行；G2-10 `ttfrMs=null`、`ttfaMs=null`、`latencyState=invalid`、`hasBadPayload=true`、`eventCount=13`；`primaryFailure=none`；异常仍 3 |

`expected.phaseOverrides` 给出每个阶段后相对最终期望的完整覆盖：`baseline` 含 G2-03 与 G2-10 的初始覆盖；`late` 与 `duplicate` 只保留 G2-10；`bad_payload` 为空（全部回到最终期望）。`delivery[]` 的 `batchIds` 顺序即为阶段内交付顺序。

最终 `expected.snapshot`：`rawEventRows=152`、`distinctEventUids=152`、`turnFactRows=10`、`rollupTotalTurns=10`；`turnEventCounts={G2-01:15,G2-02:19,G2-03:17,G2-04:15,G2-05:17,G2-06:19,G2-07:18,G2-08:6,G2-09:13,G2-10:13}`；`replayedEventUids` 是 G2-04 的 15 个 uid；`replay[]` 三条 `before/after/deltas` 分别验证 late +1 raw 行、duplicate 全零、bad_payload +1 raw 行，而 turn/rollup 总行数恒为 10。

### 1.3 导航与坏载荷约定

- G2-02 含 3 个 raw `navigation_operation`：`search`（`outcome=failed`、`rateLimited=true`、reason `qps_rate_limit`、durationMs 95）、`trip_request`（`handed_off`、40ms）、`plan`（`succeeded`、210ms）。G2-03 另有 `search`（`succeeded`、160ms），G2-10 另有 `plan`（`succeeded`、180ms）。因此导航汇总为 `plan total 2 / succeeded 2`、`search total 2 / succeeded 1 failed 1 / rateLimitedCount 1 / failureCount 1`、`trip_request total 1 / handed_off 1`；每个操作全部列出 13×11 的零值矩阵。导航操作事件 `payload.operationUid` 确定性为 `nav-g2-02-search-01`、`nav-g2-02-trip-01`、`nav-g2-02-plan-01`、`nav-g2-03-search-01`、`nav-g2-10-plan-01`。
- `search` 操作的 `outcome` 由 `payload.outcome` 提供（`failed`），`result` 列/原因是限流标记（`rate_limited` / `qps_rate_limit`），不是导航 11 种 outcome 之外的 `rate_limited`。
- G2-10 的“坏 JSON 载荷”在 HTTP 边界用合法 JSON 里的 `payload.bad_payload=true` 表达；`payloadJson` 是只给 SQLite 回放测试读取的夹具字段，不发送给 ingest 接口。`audit_v2.py` 与 `g2.json` 没有硬编码 G2 事实；只有显式 `--expected tools/voice_quality/g2.json` 才读入这些期望。
- 本夹具没有 `navigation_handshake` 事件，导航握手的三个计数均为 0。

## 2. `audit_v2.py` 的输入与输出

完整导出目录说明见 `tools/voice_quality/README.md` 的 Telemetry 2.0 章节。摘要：

```text
export/
  manifest.json       可选 {from,to,filters,asOfMs,snapshot}
  overview.json       必需 §2 原始响应
  trends.json         必需 §3 原始响应
  turns-page-*.json   必需其一；或 turns.json 为页响应列表
  turns/<id>.json     可选详情 {fact,events,domainOperations}
  navigation.json     必需 §5 原始响应
  compare.json        必需 §6 原始响应
  snapshot.json       可选（或 --snapshot / manifest.snapshot / expected.snapshot）
```

命令：

```powershell
python -B tools/voice_quality/audit_v2.py --db backup.db --export export --expected tools/voice_quality/g2.json --pretty
```

退出码 0（全部一致）、1（有差异，打印 JSON 摘要）、2（输入/读取错误，打印 `inputErrors`）。SQLite 只以 `mode=ro` URI 打开并 `PRAGMA query_only=ON`，不会修改备份。核心逻辑是纯函数 `reduce_turn(rows)` / `reduce_all_facts(rows)` / `compute_rollups(facts)` 与 `audit(db, export, expected, snapshot)`，单元测试直接调用。

与契约/后端实现对齐后固定下来的口径：

- 规范事件顺序 `(eventEpochMs, id, eventUid)`；元数据/L1 字段取非空值的最新事件，`appFlavor` 归一化为 `open|iflytek|unknown`。`entryType` 取最新 `utterance_start`/`turn_finished` 的 `entryType|entry_type|source`；最新值不合法则 `unknown`，不回退到更旧事件。显式 `event.domain` 缺失时，`execute.payload.intent` 的域前缀接受可选前导 `/`（`vehicle/x` 与 `/vehicle/x` 都归 `vehicle`），否则回退 `payload.domain`/`unknown`。
- 文本锚点 = 最早带非空 `deviceMonoMs` 的 `utterance_start`；其它入口 = 最晚带非空单调时钟的 `vad(phase=end)`/`vad_end`。`ttfr` 候选 = `execute` 且有效结果 `applied`、`first_feedback`、`tts_play_start` 的最早单调时刻；`ttfa` 同理仅 `tts_play_start`；`local_nlu_ms`/`arbiter_wait_ms` 取对应事件最早单调时刻；`tts_startup_ms` 取最早 `tts_play_start` 减不晚于它的最近 `tts_play_request`（不依赖锚点）。
- 服务端时长优先取 `durationMs`：`cloud_asr` 无 duration 时用相邻 start/end 的 `eventEpochMs`（同 span 优先，退化用单调时钟）；`llm_total_ms` 取首个有 duration 的 `llm`；`llm_ttft_ms` 取该事件 `payload.ttftMs` / `ttft_ms`，否则 duration；`tts_synth_ms` 取 `tts_synth_ok|tts_synth_failed` 的首个 duration。
- 负值或 >120000ms 只清空该指标并置 `latency_state=invalid`；`missing` 仅在无非法值且 TTFR、TTFA 都缺失时；其它仍有效指标保留并仍计入各自 count/分位。
- 主因优先级 `arbiter failed → execution failed → playback failed → timeout（终态事件 reason/result/event 含 timeout/timed_out/disconnected）→ none`；`primaryFailure` 是唯一异常口径。`arbiterState` 按 reason/route 分类，`finalRoute` 单独按 both_failed > local_fallback_timeout > local_fallback_offline > local_priority > cloud_won 合并；离线本地兜底不当作 arbiter 失败。
- `has_late_event = max(received_ms)-min(received_ms) > 500`（严格大于）；`has_bad_payload` = payload_json 不是合法 JSON 对象或 `bad_payload`/`badPayload` truthy；`has_conflict` = `tts_play_end.result` 与 `payload.event` 冲突或同阶段终态结果/路由互相矛盾；`clock_skew_ms = min(received_ms-event_epoch_ms)`（可为负）。
- rollup：六字段键 `(bucket_5m,device_id,app_flavor,app_version,entry_type,domain)`；`fail_*` 分别按阶段 `failed` 计数（`fail_timeout` 例外，只按 `primaryFailure=timeout`）；`abnormal_turns` 按主因；`route_fallback` 计两种兜底；缓存 `hit`/`miss` 分别计数、`mixed` 不计；`ttfr/ttfa` 只累加有效非空值。审计同时比对 raw 重算事实与 `v2_turn_facts`，再对 `v2_metric_rollups_5m` 的每个桶逐列重算。
- overview 的 `abnormalRate=abnormalTurns/totalTurns`，`cache.hitRate=hit/(hit+miss)`，分位 nearest-rank `ceil(p*n)-1`，`ttfr/ttfa.invalidCount` 均等于 `latencyState=="invalid"` 的轮次数；domain `successRate=(total-abnormal)/total`，仅含出现的域。completeness 的 `receivedTurns=窗口内筛选后轮次数`，health 汇总覆盖与 `[from,to)` 相交的 5 分钟桶（`floor(from/5m)*5m .. ceil(to/5m)*5m`），仅按 device/app_flavor 过滤（health 表没有 version/entry/domain）。
- trends 的分位/计数由审计直接从事实按 `bucket=(startEpochMs//granularity)*granularity`（UTC epoch 对齐）聚合；窗口最好按粒度对齐。
- turns 排序 `startEpochMs DESC, turnId DESC`；页 `total` 是忽略 cursor 的匹配总数；分页必须连续，`nextCursor` 在末页为 null；详情 `events` 可选核对，按 `device_mono_ms IS NULL, device_mono_ms, event_epoch_ms, id`。
- compare：`left.spec/right.spec` 语法 `flavor:open` 或 `flavor=open`；`localDirectRate=count(local_priority)/total`；7 行固定 key 顺序；`leftN/rightN` 的指标分母：异常率/直出率=总轮次，TTFR/TTFA=有效样本数，缓存命中率=hit+miss；两侧 n<20 或 entry/device 任一类占比差 >0.20 时 `comparable=false` 并应出现对应 warning；分布是原始计数。审计只校验 warning 语义与 `comparable`，不要求服务器 warning 文案逐字一致。
- 浮点比率/差值比较容差 `1e-4`，计数、整数分位、集合、顺序严格相等；expected 只比较其列出的字段，API 额外字段允许。expected.aggregate 与 snapshot 亦作子集校验。

## 3. 已知契约留白 / 后续同步点

1. 导出目录不是服务端现有接口的一部分，由验收脚本/集成测试生成；`audit_v2.py` 不负责抓 HTTP，只读取导出的原始响应 JSON。若 API 后续改名或新增字段，需要同步本工具的比较字段。
2. 契约未规定 `availableFilters` 的取数范围，审计不比较该字段（只比较可独立推导的 KPI/延迟/分布/数据质量/完整性）。
3. 契约未规定 health 对 version/entry/domain 筛选如何处理；按 server-query 决定只保留 device/app_flavor，审计已对齐。
4. `summary` 中“事件行数”与 HTTP 回放：通过 `g2.json` 直接 POST 时，服务端 `received_ms` 由真实到达时间决定；1200ms 的迟到批次需要回放脚本真实等待（或直接用 `deliveryAtMs` 作为 `received_ms` 灌 SQLite），否则 `hasLateEvent` 可能为 false。`payloadJson` 只用于 SQLite 回放，不放进 POST 的 event 对象。
5. 压测 `load_v2.py` 的 `--seed-bulk` 默认 100000 轮、每轮 15 事件、占 6 天（为 180s 压测留 1 天窗口余量）；若把 `--bulk-span-hours` 调到接近 168，预置+压测耗时可能把最早合成轮次挤出 7 天窗口，脚本会打印 warning，overview bulk 校验则会把这种偏移直接判失败。

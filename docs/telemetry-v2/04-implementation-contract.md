# Telemetry 2.0 实施契约（内部开发约定）

本文把设计文档中的接口落成可并行开发的精确 JSON 形状，供服务端查询、前端与独立审计共同使用。

## 通用约定

- 时间参数为 Unix 毫秒，窗口统一半开 `[from, to)`；`from >= 0`、`to > from`，跨度最多 7 天，否则 HTTP 400。
- JSON 字段使用 camelCase。缺失的数字指标为 `null`，计数缺失按 `0` 处理。
- 所有 `/api/v2/telemetry/**` 的 `GET` 都要求 viewer 或 admin 角色（见 `TelemetryAuthInterceptor`）；`POST /api/v2/telemetry/ingest` 仅允许 ingest 角色。`POST/DELETE /api/telemetry/audio/diagnostic` 和 `GET /api/telemetry/audio/**` 仅允许 admin。
- viewer 读取时，非空 `asrCloud/asrLocal` 统一返回 `"[redacted]"`；admin 且开启转写采集时返回原文。payload 中 `text` 等 L2 字段对 viewer 也返回 `"[redacted]"`。
- 公共筛选参数：`flavor`（open/iflytek）、`version`（appVersion）、`entry`（entryType）、`device`（deviceId）、`domain`。可选值来自 SQL 当前数据，不硬编码版本列表。

## 1. 上报

`POST /api/v2/telemetry/ingest`

- 支持普通 JSON 与 `Content-Encoding: gzip`，请求体是 `TelemetryEnvelopeV2`；最多 512 条事件。
- 同步校验并递归清洗敏感键，然后仅入有界内存队列；成功返回 HTTP 202：
  `{ "accepted": true, "count": 12 }`。
- 队列满返回 503；校验错误返回 400。`schemaVersion` 必须为 2，事件须有 `eventUid` 和 `stage`。

## 2. 总览 `GET /api/v2/telemetry/overview`

参数：公共筛选 + `comparePrev=true|false`。

```json
{
  "from": 0, "to": 0, "asOfMs": 0, "metricVersion": "v2",
  "totalTurns": 0, "abnormalTurns": 0, "abnormalRate": 0.0,
  "missingTerminalTurns": 0,
  "failureBreakdown": {"arbiter": 0, "execution": 0, "playback": 0, "timeout": 0},
  "latency": {
    "ttfr": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null, "invalidCount": 0},
    "ttfa": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null, "invalidCount": 0},
    "localNluMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "cloudAsrMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "llmTotalMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "llmTtftMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "arbiterWaitMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "ttsSynthMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null},
    "ttsStartupMs": {"count": 0, "p50Ms": null, "p95Ms": null, "p99Ms": null}
  },
  "routes": {"cloud_won": 0, "local_priority": 0, "local_fallback_timeout": 0, "local_fallback_offline": 0, "both_failed": 0, "absent": 0},
  "cloudRoutes": {"llm": 0, "nlu-traditional": 0, "skill": 0, "safety": 0, "multiple": 0, "other": 0, "absent": 0},
  "cache": {"hit": 0, "miss": 0, "mixed": 0, "absent": 0, "hitRate": null},
  "bargeIn": {"none": 0, "user_barge_in": 0, "system_preempted": 0},
  "entryTypes": {"wake": 0, "button": 0, "followup": 0, "text": 0, "realtime": 0, "unknown": 0},
  "flavors": {"open": 0, "iflytek": 0, "unknown": 0},
  "domains": {
    "vehicle": {"total": 0, "abnormal": 0, "successRate": null, "ttfrP95Ms": null, "ttfaP95Ms": null}
  },
  "dataQuality": {"missingEndTurns": 0, "badPayloadTurns": 0, "lateEventTurns": 0, "clockSkewP50Ms": null, "clockSkewP95Ms": null},
  "completeness": {"receivedTurns": 0, "seqDelta": 0, "droppedJson": 0, "droppedAudio": 0, "rate": null},
  "availableFilters": {"devices": [], "versions": [], "flavors": []},
  "comparison": null
}
```

- `abnormalRate = abnormalTurns / totalTurns`（total=0 为 null）；`cache.hitRate = hit / (hit + miss)`。
- `completeness.rate = totalTurns / (seqDelta + droppedJson)`，分母为 0 为 null，封顶 1。`seqDelta` 取同窗口筛选条件下的 `v2_device_ingest_health` 汇总。
- `domains` 只包含窗口内出现的 domain（固定 schema 顺序）。
- `comparePrev=true` 时 `comparison` 为：
  `{ "previousTotalTurns": 0, "previousAbnormalTurns": 0, "previousAbnormalRate": null, "abnormalRateDelta": null, "currentTtfrP95Ms": null, "previousTtfrP95Ms": null, "currentTtfaP95Ms": null, "previousTtfaP95Ms": null }`。
  上一周期为紧邻的等长窗口 `[from-(to-from), from)`，无数据时率为 null。
- 所有分位数只使用 `latency_state != "invalid"` 且该列非 NULL 的事实；排序后取 `ceil(p*n)-1` 位置。`invalidCount` 为该列相关延迟非法（或事实 latency_state=invalid）的数量。

## 3. 趋势 `GET /api/v2/telemetry/trends`

参数：公共筛选 + `granularity=5m|1h|1d`（默认 5m）。

```json
{
  "from": 0, "to": 0, "granularity": "5m", "asOfMs": 0,
  "buckets": [
    {
      "bucketStartMs": 0, "totalTurns": 0, "abnormalTurns": 0, "abnormalRate": null,
      "ttfrCount": 0, "ttfrP50Ms": null, "ttfrP95Ms": null,
      "ttfaCount": 0, "ttfaP50Ms": null, "ttfaP95Ms": null,
      "failArbiter": 0, "failExecution": 0, "failPlayback": 0, "failTimeout": 0,
      "routeCloudWon": 0, "routeLocalPriority": 0, "routeFallback": 0,
      "missingEnd": 0, "lateEventTurns": 0, "badPayloadTurns": 0
    }
  ]
}
```

- 计数来自 `v2_metric_rollups_5m`，按粒度合并；分位数来自 `v2_turn_facts`（只读，精确）。
- 只返回有数据的桶，按 bucketStartMs 升序；时间桶按 UTC epoch 对齐（5m=300000ms）。
- 所有桶的 `totalTurns` 之和必须等于同筛选总览的 `totalTurns`。
- 性能实现补充（G4 压测后）：overview/trends 结果按窗口与筛选做进程内缓存，用
  `v2_store_meta(key='facts_version')` 的单调版本令牌校验；写入引擎在同一事务内更新该令牌。
  仅当窗口事实数 ≥ 5000 且持续写入（2 秒内至少 5 次事实变更、最近一次 < 450ms）时采用
  stale-while-revalidate（后台单飞刷新、陈旧上限 60 秒）；写入静默超过 450ms 或小窗口时
  必须同步精确重算，保证测试/对账读到的不是陈旧快照。没有 meta 行的直接 SQL 夹具会回退到
  `count(*) / max(updated_ms) / sum(revision)` 令牌。

## 4. 轮次 `GET /api/v2/telemetry/turns`

参数：公共筛选 + `q`、`failure`、`abnormal=true`、`route`、`minTtfr`、`maxTtfr`、`minTtfa`、`maxTtfa`、`operation`、`cursor`、`limit`（默认 50，最大 200）。

```json
{
  "items": [{
    "turnId": "t1", "sessionId": "s1", "deviceId": "d1", "deviceModel": "Xiaomi 14",
    "appFlavor": "open", "appVersion": "1.5.0", "configVersion": "cfg",
    "entryType": "wake", "domain": "vehicle", "operationId": "climate.set",
    "startEpochMs": 0, "endEpochMs": null, "bucket5m": 0,
    "arbiterState": "routed", "executionState": "applied", "playbackState": "completed",
    "primaryFailure": "none", "finalRoute": "cloud_won", "cloudRoute": "llm",
    "ttsCacheState": "hit", "bargeInType": "none",
    "ttfrMs": 420, "ttfaMs": 590, "localNluMs": 110, "cloudAsrMs": 340,
    "llmTotalMs": 780, "llmTtftMs": 180, "arbiterWaitMs": 410,
    "ttsSynthMs": null, "ttsStartupMs": 170, "latencyState": "valid",
    "hasLateEvent": false, "hasBadPayload": false, "hasConflict": false,
    "clockSkewMs": 12, "asrCloud": null, "asrLocal": null, "audioPath": null,
    "revision": 2, "createdMs": 0, "updatedMs": 0
  }],
  "total": 1, "nextCursor": null
}
```

- 排序 `start_epoch_ms DESC, turn_id DESC`；游标为不透明 URL-safe base64，内容是上一页最后一项的 `startEpochMs|turnId`。`nextCursor` 无更多数据时为 null。
- `total` 是忽略 cursor、应用全部其它筛选后的匹配总数。
- `q` 匹配 turnId / deviceId / operationId；仅 admin 且采集开启时额外匹配转写文本。viewer 的非空转写返回 `"[redacted]"`。
- `failure` 精确匹配 primaryFailure；`abnormal=true` 匹配 `primary_failure != 'none'`；`route` 精确匹配 finalRoute；TTFR/TTFA 区间筛选要求该列非 NULL 且满足上下界。

`GET /api/v2/telemetry/turns/{turnId}?includeRaw=true`

```json
{
  "fact": { "...": "同上 TurnSummary" },
  "events": [{
    "id": 1, "eventUid": "e1", "turnId": "t1", "sessionId": "s1", "deviceId": "d1",
    "spanId": null, "parentSpanId": null, "emitter": "client", "stage": "vad", "phase": "end",
    "eventEpochMs": 0, "deviceMonoMs": 0, "durationMs": null, "level": "info",
    "result": null, "reason": null, "domain": "vehicle", "operationId": null,
    "payload": {}, "receivedMs": 0
  }],
  "domainOperations": [{
    "operationUid": "op1", "turnId": "t1", "deviceId": "d1", "appFlavor": "open",
    "appVersion": "1.5.0", "domain": "navigation", "operationName": "plan",
    "outcome": "succeeded", "durationMs": 210, "finishedEpochMs": 0, "createdMs": 0
  }]
}
```

- `includeRaw=false` 仅返回 `fact` 与空 events/domainOperations（字段仍存在）；默认 true。
- 单轮 O(1) 点查，不再全窗哈希；不存在返回 404。
- 事件排序按 `device_mono_ms IS NULL, device_mono_ms, event_epoch_ms, id`；原始事件表默认按接收序保留。

## 5. 导航专项 `GET /api/v2/telemetry/domains/navigation`

参数：`from,to,device,flavor,version`。

```json
{
  "from": 0, "to": 0,
  "operations": [{
    "operation": "plan", "total": 3, "successRate": 0.6667,
    "outcomes": {"succeeded": 2, "failed": 1, "...": 0},
    "failureCount": 1, "timeoutCount": 0, "rateLimitedCount": 0,
    "p50Ms": 210, "p95Ms": 400,
    "sampleTurnIds": ["turn-1"], "sampleOperationUids": ["op-1"],
    "samples": [{"operationUid": "op-1", "turnId": "turn-1", "outcome": "failed",
                 "durationMs": 300, "finishedEpochMs": 0}]
  }],
  "handshakes": {"navigation_proposal_v1": 2, "legacy": 1, "declined": 0}
}
```

- `operations` 必须始终按 schema 顺序列出全部 13 项（零值也在）。`outcomes` 包含全部 11 项零值。
- `samples` 返回非 `succeeded/accepted/handed_off` 的最近最多 20 条；成功项 `samples=[]`。`sampleTurnIds` 为对应去重非空 turnId。
- 限流计数：操作 payload 含 `rateLimited=true` 或 `result=rate_limited` / `reason` 含 `qps`/`rate_limit`。
- `handshakes` 来自 `v2_raw_events.stage='navigation_handshake'`：payload.protocol=`navigation_proposal_v1` 归第一项，protocol=`legacy` 归 legacy，result/decision 为 `declined/rejected` 归 declined；其它非 protocol 的旧事件按 payload.result 归类，默认 legacy。

## 6. 对比 `GET /api/v2/telemetry/compare`

参数：`from,to,leftSpec,rightSpec`；切片语法 `flavor:open` / `version:1.4.1` / `entry:wake` / `device:phone` / `domain:navigation`（也接受 `=` 分隔）。无效切片 HTTP 400。

```json
{
  "from": 0, "to": 0,
  "left": {"spec": "flavor:open", "n": 100, "metrics": {
    "totalTurns": 100, "abnormalTurns": 2, "abnormalRate": 0.02,
    "ttfrN": 90, "ttfrP50Ms": 300, "ttfrP95Ms": 600,
    "ttfaN": 80, "ttfaP50Ms": 500, "ttfaP95Ms": 900,
    "localDirectRate": 0.31, "cacheHitRate": 0.62
  }},
  "right": {"spec": "flavor:iflytek", "n": 80, "metrics": {"...": 0}},
  "rows": [
    {"key": "abnormalRate", "label": "明确异常率", "left": 0.02, "right": 0.03,
     "delta": 0.01, "leftN": 100, "rightN": 80},
    {"key": "ttfrP50Ms", "label": "首反馈 P50", "left": 300, "right": 320,
     "delta": 20, "leftN": 90, "rightN": 70}
  ],
  "comparability": {
    "comparable": true, "warnings": [],
    "leftDistribution": {"entry": {"wake": 100}, "device": {"phone": 100}},
    "rightDistribution": {"entry": {"wake": 80}, "device": {"phone": 80}}
  }
}
```

- `rows` 固定包含：明确异常率、TTFR P50、TTFR P95、TTFA P50、TTFA P95、本地直出率、缓存命中率。`delta = left - right`。
- `localDirectRate = count(finalRoute local_priority) / totalTurns`。
- `comparability.warnings`：任一边 `n < 20` 时提示小样本；entry 或 device 任一类别的占比差超过 20 个百分点时提示“样本分层不可比，仅供描述性参考”；此时 comparable=false。占比分布按各自 n 归一化。

## 7. 实时 `GET /api/v2/telemetry/live`

- 参数：`device,flavor`（都可选）。`Accept: text/event-stream`。
- 每个更新后的轮次推 `event: turn`，`data: TurnSummary JSON`（与 /turns items 同形）；每 15 秒发送 `event: heartbeat` `data: {"asOfMs":...}`。
- 连接建立后先发送最近最多 20 条符合条件的快照，事件名同为 `turn`。鉴权走 `X-Telemetry-Token` 请求头。

## 8. 内部数据模型补充（必须与对账脚本统一）

`v2_raw_events` 在文档 DDL 基础上增加以下元数据列（否则只从 raw 表无法独立重算切片事实）：
`device_model TEXT NOT NULL DEFAULT ''`、`app_flavor TEXT NOT NULL DEFAULT 'unknown'`、
`app_version TEXT NOT NULL DEFAULT ''`、`config_version TEXT NOT NULL DEFAULT ''`。

`TurnFactReducer` 的确定性规则：

- 输入是同一 turn 的全部 raw 事件（去重后），结果与到达顺序无关。
- 元数据取非空值；若不同事件元数据冲突，优先最新 `event_epoch_ms`，再按 `id` 大者。
- 入口取 `utterance_start` / `turn_finished` 的 payload `entryType`/`entry_type`/`source`（合法值归一化）；
  文本轮次为 `text`，旧端 `source=button/wake/followup/realtime` 直接映射，未知为 `unknown`。
- 领域：显式事件 `domain` 优先，其次 `execute.payload.intent` 的 `/` 前缀或 payload.domain，默认 unknown。
- `entryType=text` 的时钟锚点为最早 `utterance_start` 的 `device_mono_ms`；其它入口取最后一个有效
  `vad` end 事件（`stage=vad && phase=end`，或 stage=`vad_end`）的 `device_mono_ms`。
- `ttfr_ms` 取以下事件最早的有效单调时刻减锚点：`execute` 且 result=applied；`first_feedback`；
  `tts_play_start`。`ttfa_ms` 取最早 `tts_play_start` 减锚点。`local_nlu_ms` 取 `local_nlu` 减锚点；
  `arbiter_wait_ms` 取 `device_arbiter` 减锚点；`tts_startup_ms` 取最早 `tts_play_start` 减它之前最近的
  `tts_play_request`。服务端 duration 列：`cloud_asr_ms`=cloud_asr.durationMs（否则相邻 start/end），
  `llm_total_ms`=llm.durationMs，`llm_ttft_ms`=payload.ttftMs/ttft_ms 或 durationMs（存在时），
  `tts_synth_ms`=tts_synth_ok/failed.durationMs，缺失为 null。
- 任一时间差 `< 0` 或 `> 120000` 视为非法：该指标置 null，`latency_state="invalid"`（优先级高于 valid/missing）；
  无非法值且 TTFR 与 TTFA 均缺失 → missing；有任一有效 → valid。
- `arbiter_state`: device_arbiter reason 含 `both_failed`→failed，`cloud_timeout`→fallback，
  route=local/cloud 或 reason=cloud_won/local_priority→routed，否则 unknown；无事件 absent。
- `final_route`: both_failed→both_failed；cloud_timeout_use_local→local_fallback_timeout；
  含 offline 的本地兜底→local_fallback_offline；route=local 且 reason 含 priority→local_priority；
  route=cloud 或 reason=cloud_won→cloud_won；单一 local→local_priority；缺失 absent。
- `execution_state`: result/event ∈ failed/rejected/applied/duplicate 取优先序 failed > rejected > applied > duplicate；否则 unknown/absent。
- `playback_state`: 优先序 failed > interrupted > completed > unknown > pending > absent；
  `tts_play_end` 的 result 与 payload.event 任一 failed 则 failed、任一 completed 则 completed；
  `tts_play_interrupted` 为 interrupted（若已有 failed 仍 failed），`tts_play_request/start` 为 pending。
- `tts_cache_state`: hit/miss 事件同时存在 → mixed；否则命中→hit，未命中→miss，缺失 absent。
- `barge_in_type`: tts_play_interrupted 的 payload.bargeInType 或 reason/reason 包含 user_barge_in→user_barge_in；
  其它 interrupted→system_preempted；无中断 none。
- `cloud_route`: cloud_arbiter 的 payload.route 合法值，多值 multiple，未知 other，缺失 absent。
- `primary_failure`: arbiter_state=failed→arbiter；execution_state=failed→execution；playback_state=failed→playback；
  否则若存在 timeout/timed_out/disconnected 终态原因→timeout；否则 none。主动打断不算异常。
- `has_late_event`: 同一 turn 的 `max(received_ms)-min(received_ms) > 500`。
- `has_bad_payload`: 任一行 payload_json 不是合法 JSON 对象，或显式 bad_payload 标记。
- `has_conflict`: tts_play_end 的 result 与 payload.event 均非空且不同，或同一 stage 终态冲突。
- `clock_skew_ms`: `min(received_ms - event_epoch_ms)`（同轮全部事件），无有效值 null。
- `tts_cache_state`, `has_late_event` 等字段更新也计入 rollup 差量；revision 每次事实更新 +1。
- v1 适配：`navigation_operation` 不得作为普通轮次；其 turn_id 仅当 v2 显式提供时保留，旧 v1 路径写 NULL。

# AUTOVOICE / 遥测 2.0：架构设计、实施方案与验收方案

> **配套文档**：[产品与数据重设计方案](./01-product-and-data-redesign.md) · [交互原型](./03-interactive-prototype.html)  
> **状态**：工程评审稿（**仅设计，未实施**）  
> **适用仓库**：`AutoVoice`（Android / Kotlin）、`AutoVoiceServer`（Java 21 / Spring Boot / SQLite）、`telemetry-web`（React 18 / TS / Vite）、`shared/`、`tools/voice_quality/`

---

# 第一部分：系统与数据架构设计

## 1.1 总体架构与核心原则

### 设计原则
1. **业务零阻塞、协议零耦合**：遥测继续走独立 HTTP 通道，绝不阻塞网关 WebSocket（`/ws`）语音流、车控执行或 TTS 播报；端侧队列满或网络不可达仅降级计数，不抛业务异常。
2. **单一真相源（SSOT）**：所有阶段枚举、业务域、导航操作与结果、隐私等级统一定义在 `shared/telemetry/telemetry-schema.yaml`，三端代码由构建/校验脚本同步，杜绝漂移。
3. **写时增量物化 + 读时无全表扫描**：用 **Bronze（原始事件）→ Silver（轮次与操作事实）→ Gold（5 分钟聚合桶）** 替代“每次查询扫 7 天明细 + 现场 `json_extract` + 全窗 SHA-256”。
4. **同进程轻部署起步、存储接口可演进**：继续与 `AutoVoiceServer` 同进程部署在本地 SQLite WAL 上；通过 `TelemetryRepository` 抽象接口隔离 SQL 方言，未来规模扩大时可平滑切换至 PostgreSQL / ClickHouse。
5. **向后兼容与可回退**：保留 v1 上报端点 `/api/telemetry/round` 与 `/api/telemetry/events` 兼容旧版 APK（通过适配层自动归一化写入 v2 存储），新面板与 v2 API 由开关 `autovoice.telemetry.v2-enabled` 独立控制。

### 端到端拓扑

```mermaid
flowchart TB
    subgraph Android["Android 客户端 (AutoVoice: Open / 讯飞)"]
        A1["各业务埋点\n(audio-frontend / engine / dm / business / tts)"]
        A2["TelemetryClient v2\n(双时钟: monotonic_ms + synced_epoch_ms\n唯一 event_uid + 真实 entry_type)"]
        A3["RingDiskBuffer\n(NDJSON 环形磁盘缓冲: 200轮/5MB/24h\n维护 device_seq + dropped_count)"]
        A4["TelemetryTransport\n(Retrofit + OkHttp + gzip + wss->https\nX-Telemetry-Token 拦截器)"]
        A1 --> A2 --> A3 --> A4
    end

    subgraph Gateway["AutoVoiceServer (同进程 / Spring Boot)"]
        G1["服务端埋点\n(gateway / llm / arbitration / skill-mcp /\ncapability-navigation / content-safety / tts-gateway)"]
        G2["TelemetryAuthInterceptor v2\n(路径 + 角色白名单: ingest / viewer / admin)"]
        G3["IngestController v2 + v1 兼容适配器\n(敏感键拦截 / 隐私分级脱敏 / 幂等校验)"]
        G4["BatchIngestPipeline\n(单常驻写连接, 200ms 或 100条微批事务)"]
        G5["TurnFactReducer + RollupUpdater\n(确定性局部重算 turn_facts + 增量更新 5m 桶)"]
        G1 --> G4
        A4 -->|"POST /api/v2/telemetry/ingest (gzip)"| G2
        G2 --> G3 --> G4 --> G5
    end

    subgraph TTS["tts-server (独立进程)"]
        T1["TtsTelemetryForwarder"] -->|"POST /api/v2/telemetry/ingest"| G2
    end

    subgraph DB["SQLite WAL 分层存储 (TelemetryRepository 接口)"]
        D1[("Bronze\nraw_events\naudio_audit_log")]
        D2[("Silver\nsessions / turn_facts\ndomain_operations / device_ingest_health")]
        D3[("Gold\nmetric_rollups_5m")]
        G4 --> D1
        G5 --> D2
        G5 --> D3
    end

    subgraph Query["只读查询与实时层 (独立只读连接池, query_only=ON)"]
        Q1["Overview & Trend Service\n(Gold 趋势 + Silver 精确分位)"]
        Q2["Turns & Waterfall Service\n(Silver 游标分页 + Bronze 单轮点查)"]
        Q3["LiveTailBroker\n(按 device/flavor 过滤推送 SSE)"]
        Q4["Domains & Compare Service\n(导航外键回源 + 版本/渠道对比)"]
        D3 --> Q1
        D2 --> Q1
        D2 --> Q2
        D1 --> Q2
        G5 --> Q3
        D2 --> Q4
    end

    subgraph Web["telemetry-web v2 (React 18 + TS + Vite)"]
        W1["总览驾驶舱"]
        W2["轮次检索 & 6泳道瀑布流"]
        W3["Live Tail (fetch SSE) + 诊断录音开关"]
        W4["业务域 & 版本对比"]
        Q1 --> W1
        Q2 --> W2
        Q3 --> W3
        Q4 --> W4
    end
```

---

## 1.2 统一契约模型（Single Source of Truth）

在仓库新建 `shared/telemetry/telemetry-schema.yaml`，定义全链路唯一契约，内容包含：
- `schemaVersion: 2`
- `entryTypes`: `wake | button | followup | text | realtime | unknown`
- `appFlavors`: `open | iflytek | unknown`
- `domains`: `vehicle | navigation | travel_guide | news | skill | realtime | safety | unknown`
- `stages`: 每项定义 `{ id, labelZh, lane(0..5), kind(span_start|span_end|point), emitter(client|server|both), privacyLevel(L0|L1|L2) }`
- `navigationOperations`（完整 13 项）与 `navigationOutcomes`（完整 11 项，含 `handed_off`）
- `sensitiveKeyFragments`：与现有 [TelemetryFields.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/telemetry/TelemetryFields.java) 对齐并在网关入库层**强制递归清洗**（移除或替换为 `"[blocked]"`）。

通过仓库脚本 `tools/telemetry_schema/check_or_gen.py`（仅用 Python 标准库，无额外依赖）：
- 生成/校验 Kotlin 常量 `AutoVoice/common/.../TelemetrySchemaV2.kt`
- 生成/校验 Java 常量 `AutoVoiceServer/contracts/.../TelemetrySchemaV2.java`
- 生成/校验 TypeScript 常量 `AutoVoiceServer/telemetry-web/src/generated/schemaV2.ts`
- 在 CI 中运行 `--check`，任何手工修改单端枚举都会立即阻断合并。

---

## 1.3 双时钟模型与 Span 结构

### 统一事件信封（Ingest Wire Format）

```json
{
  "schemaVersion": 2,
  "deviceId": "car-mi14-01",
  "deviceModel": "Xiaomi 14",
  "appFlavor": "open",
  "appVersion": "1.5.0-dev",
  "configVersion": "cfg-20261218",
  "clientHealth": {
    "seqStart": 1042,
    "seqEnd": 1043,
    "droppedJson": 0,
    "droppedAudio": 0,
    "bufferedRounds": 0
  },
  "events": [
    {
      "eventUid": "utt-9f4a-21c8:client:0004",
      "turnId": "utt-9f4a-21c8",
      "sessionId": "sess-8821",
      "spanId": "sp-vad-1",
      "parentSpanId": null,
      "emitter": "client",
      "stage": "vad",
      "phase": "end",
      "eventEpochMs": 1797609735420,
      "deviceMonoMs": 8842100,
      "durationMs": 1440,
      "level": "info",
      "result": "ok",
      "reason": null,
      "domain": "vehicle",
      "operationId": null,
      "payload": { "segmentCount": 1, "bytes": 46080, "maxProb": 0.96 }
    }
  ]
}
```

### 精确耗时计算规则（彻底取代旧 `spanMs`）
- **锚点定义（`eou_mono_ms`）**：
  - 语音类轮次（`wake / button / followup`）：取该轮最后一个有效 `vad(phase=end)` 的 `device_mono_ms`。
  - 显式文本轮次（`text`）：取 `utterance_start` 的 `device_mono_ms`。
- **端侧单调时钟直接差值（零端云时钟漂移）**：
  - `ttfr_ms` = `min(first_execute_applied_mono, first_stream_chunk_visible_mono, tts_play_start_mono) - eou_mono_ms`
  - `ttfa_ms` = `first_tts_play_start_mono - eou_mono_ms`（仅存在播放开始事件的轮次有值）
  - `local_asr_nlu_ms` = `local_nlu_mono - eou_mono_ms`
  - `arbiter_wait_ms` = `device_arbiter_decided_mono - eou_mono_ms`
  - `tts_startup_ms` = `tts_play_start_mono - tts_play_request_mono`
- **服务端单调时钟直报（`System.nanoTime()`）**：
  - `cloud_asr_ms`、`llm_ttft_ms`、`llm_total_ms`、`tool_call_ms`、`tts_synth_ms` 均由服务端直接记录在 `duration_ms` 列。
- **合理性护栏**：任意计算得到的延迟若 `< 0` 或 `> 120_000 ms`（2 分钟），标记为 `latency_state = 'invalid'`，单列统计，绝不污染 P50/P95/P99。

---

## 1.4 分层存储 Schema（SQLite WAL DDL）

所有 v2 表使用前缀清晰命名，与现有 `rounds` / `events` 表共存于同一数据库（或独立 v2 库文件），避免原地破坏历史表结构。

```sql
-- 1. 会话维度表 (Silver)
CREATE TABLE IF NOT EXISTS v2_sessions (
    session_id         TEXT PRIMARY KEY,
    device_id          TEXT NOT NULL DEFAULT '',
    device_model       TEXT NOT NULL DEFAULT '',
    app_flavor         TEXT NOT NULL DEFAULT 'unknown',
    app_version        TEXT NOT NULL DEFAULT '',
    config_version     TEXT NOT NULL DEFAULT '',
    network_type       TEXT NOT NULL DEFAULT 'unknown',
    connected_ms       INTEGER,
    last_active_ms     INTEGER NOT NULL,
    reconnect_count    INTEGER NOT NULL DEFAULT 0,
    clock_offset_ms    INTEGER,
    rtt_ms             INTEGER
);

-- 2. 原始事件表 (Bronze: 追加写, 幂等去重, 核心列标量化免 json_extract)
CREATE TABLE IF NOT EXISTS v2_raw_events (
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    event_uid          TEXT NOT NULL UNIQUE,
    turn_id            TEXT,                 -- 系统级事件(握手/重连)允许 NULL
    session_id         TEXT NOT NULL DEFAULT '',
    device_id          TEXT NOT NULL DEFAULT '',
    span_id            TEXT,
    parent_span_id     TEXT,
    emitter            TEXT NOT NULL,        -- client | server | tts_server
    stage              TEXT NOT NULL,
    phase              TEXT NOT NULL DEFAULT 'point', -- start | end | point
    event_epoch_ms     INTEGER NOT NULL,
    device_mono_ms     INTEGER,
    duration_ms        INTEGER,
    level              TEXT NOT NULL DEFAULT 'info',
    result             TEXT,
    reason             TEXT,
    domain             TEXT,
    operation_id       TEXT,
    payload_json       TEXT,
    received_ms        INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_v2_events_turn ON v2_raw_events(turn_id, id);
CREATE INDEX IF NOT EXISTS idx_v2_events_received ON v2_raw_events(received_ms);
CREATE INDEX IF NOT EXISTS idx_v2_events_stage_ts ON v2_raw_events(stage, event_epoch_ms);

-- 3. 轮次事实表 (Silver: 每轮一行, 写时/迟到时确定性局部重算)
CREATE TABLE IF NOT EXISTS v2_turn_facts (
    turn_id            TEXT PRIMARY KEY,
    session_id         TEXT NOT NULL DEFAULT '',
    device_id          TEXT NOT NULL DEFAULT '',
    device_model       TEXT NOT NULL DEFAULT '',
    app_flavor         TEXT NOT NULL DEFAULT 'unknown',
    app_version        TEXT NOT NULL DEFAULT '',
    config_version     TEXT NOT NULL DEFAULT '',
    entry_type         TEXT NOT NULL DEFAULT 'unknown', -- wake|button|followup|text|realtime
    domain             TEXT NOT NULL DEFAULT 'unknown',
    operation_id       TEXT NOT NULL DEFAULT '',
    start_epoch_ms     INTEGER NOT NULL,
    end_epoch_ms       INTEGER,
    bucket_5m          INTEGER NOT NULL,     -- (start_epoch_ms / 300000) * 300000
    -- 确定性阶段状态 (继承并扩展 QualityReducer 优先级)
    arbiter_state      TEXT NOT NULL DEFAULT 'absent',
    execution_state    TEXT NOT NULL DEFAULT 'absent',
    playback_state     TEXT NOT NULL DEFAULT 'absent',
    primary_failure    TEXT NOT NULL DEFAULT 'none',    -- arbiter|execution|playback|timeout|none
    final_route        TEXT NOT NULL DEFAULT 'absent',  -- cloud_won|local_priority|local_fallback_timeout|local_fallback_offline|both_failed|absent
    cloud_route        TEXT NOT NULL DEFAULT 'absent',  -- llm|nlu-traditional|skill|safety|multiple|other|absent
    tts_cache_state    TEXT NOT NULL DEFAULT 'absent',  -- hit|miss|mixed|absent
    barge_in_type      TEXT NOT NULL DEFAULT 'none',    -- none|user_barge_in|system_preempted
    -- 单调时钟真实延迟 (ms, NULL 表示无有效样本)
    ttfr_ms            INTEGER,
    ttfa_ms            INTEGER,
    local_nlu_ms       INTEGER,
    cloud_asr_ms       INTEGER,
    llm_total_ms       INTEGER,
    llm_ttft_ms        INTEGER,
    arbiter_wait_ms    INTEGER,
    tts_synth_ms       INTEGER,
    tts_startup_ms     INTEGER,
    latency_state      TEXT NOT NULL DEFAULT 'missing', -- valid|missing|invalid
    -- 数据质量与治理字段
    has_late_event     INTEGER NOT NULL DEFAULT 0,
    has_bad_payload    INTEGER NOT NULL DEFAULT 0,
    has_conflict       INTEGER NOT NULL DEFAULT 0,
    clock_skew_ms      INTEGER,
    asr_cloud          TEXT,                 -- 仅授权采集开关开启时写入，API 默认脱敏
    asr_local          TEXT,
    audio_path         TEXT,
    revision           INTEGER NOT NULL DEFAULT 1,
    created_ms         INTEGER NOT NULL,
    updated_ms         INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_v2_turns_window ON v2_turn_facts(start_epoch_ms DESC, turn_id DESC);
CREATE INDEX IF NOT EXISTS idx_v2_turns_dim ON v2_turn_facts(start_epoch_ms, app_flavor, app_version, entry_type, device_id);
CREATE INDEX IF NOT EXISTS idx_v2_turns_fail ON v2_turn_facts(primary_failure, start_epoch_ms DESC);
CREATE INDEX IF NOT EXISTS idx_v2_turns_domain ON v2_turn_facts(domain, start_epoch_ms DESC);
CREATE INDEX IF NOT EXISTS idx_v2_turns_created ON v2_turn_facts(created_ms);

-- 4. 业务域操作事实表 (Silver: 导航/车控/Skill 细粒度操作, 外键关联 turn_id)
CREATE TABLE IF NOT EXISTS v2_domain_operations (
    operation_uid      TEXT PRIMARY KEY,
    turn_id            TEXT,                 -- 允许 NULL (如纯手动地图点击)，语音触发时必有值
    device_id          TEXT NOT NULL DEFAULT '',
    app_flavor         TEXT NOT NULL DEFAULT 'unknown',
    app_version        TEXT NOT NULL DEFAULT '',
    domain             TEXT NOT NULL,        -- navigation | vehicle | skill | travel_guide | news
    operation_name     TEXT NOT NULL,        -- plan | start | trip_request | sdk_submit | ...
    outcome            TEXT NOT NULL,        -- succeeded | handed_off | failed | timeout | ...
    duration_ms        INTEGER,
    finished_epoch_ms  INTEGER NOT NULL,
    created_ms         INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_v2_ops_query ON v2_domain_operations(domain, finished_epoch_ms, device_id);
CREATE INDEX IF NOT EXISTS idx_v2_ops_turn ON v2_domain_operations(turn_id);

-- 5. 5 分钟预聚合表 (Gold: 驱动秒级趋势图与总览计数)
CREATE TABLE IF NOT EXISTS v2_metric_rollups_5m (
    bucket_5m          INTEGER NOT NULL,
    device_id          TEXT NOT NULL,
    app_flavor         TEXT NOT NULL,
    app_version        TEXT NOT NULL,
    entry_type         TEXT NOT NULL,
    domain             TEXT NOT NULL,
    total_turns        INTEGER NOT NULL DEFAULT 0,
    abnormal_turns     INTEGER NOT NULL DEFAULT 0,
    fail_arbiter       INTEGER NOT NULL DEFAULT 0,
    fail_execution     INTEGER NOT NULL DEFAULT 0,
    fail_playback      INTEGER NOT NULL DEFAULT 0,
    fail_timeout       INTEGER NOT NULL DEFAULT 0,
    route_cloud_won    INTEGER NOT NULL DEFAULT 0,
    route_local_prio   INTEGER NOT NULL DEFAULT 0,
    route_fallback     INTEGER NOT NULL DEFAULT 0,
    tts_cache_hit      INTEGER NOT NULL DEFAULT 0,
    tts_cache_miss     INTEGER NOT NULL DEFAULT 0,
    missing_end        INTEGER NOT NULL DEFAULT 0,
    late_event_turns   INTEGER NOT NULL DEFAULT 0,
    bad_payload_turns  INTEGER NOT NULL DEFAULT 0,
    ttfr_sum_ms        INTEGER NOT NULL DEFAULT 0,
    ttfr_valid_count   INTEGER NOT NULL DEFAULT 0,
    ttfa_sum_ms        INTEGER NOT NULL DEFAULT 0,
    ttfa_valid_count   INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (bucket_5m, device_id, app_flavor, app_version, entry_type, domain)
);

-- 6. 端侧采集完整率心跳表 (Silver)
CREATE TABLE IF NOT EXISTS v2_device_ingest_health (
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id          TEXT NOT NULL,
    app_flavor         TEXT NOT NULL,
    bucket_5m          INTEGER NOT NULL,
    seq_delta          INTEGER NOT NULL DEFAULT 0, -- 端侧发出的轮次增量
    dropped_json       INTEGER NOT NULL DEFAULT 0,
    dropped_audio      INTEGER NOT NULL DEFAULT 0,
    received_ms        INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_v2_health_win ON v2_device_ingest_health(bucket_5m, device_id);

-- 7. 敏感资源访问审计日志 (Governance)
CREATE TABLE IF NOT EXISTS v2_audio_audit_log (
    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
    action             TEXT NOT NULL,        -- OPEN_WINDOW | CLOSE_WINDOW | READ_AUDIO | READ_TRANSCRIPT
    target_device_id   TEXT,
    target_turn_id     TEXT,
    actor_role         TEXT NOT NULL,
    remote_addr        TEXT,
    ts_ms              INTEGER NOT NULL
);
```

### 微批写入与局部重算机制（Core Data Engine）
1. **单常驻写连接 + 微批事务**：
   - `BatchIngestPipeline` 持有**单一常驻 JDBC 连接**（配置 `PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA busy_timeout=5000; PRAGMA temp_store=MEMORY;`），不再每次写入 `DriverManager.getConnection()`。
   - 有界队列 `ArrayBlockingQueue(8192)` 收集来自 HTTP 与服务端内部插桩的事件；写线程以 **“凑满 100 条或等待满 200ms”** 唤醒一次，开启单次 SQLite 事务：
     1. 批量 `INSERT OR IGNORE INTO v2_raw_events`（通过 `event_uid` 天然幂等）；
     2. 收集本批实际新增行的唯一 `turn_id` 集合（通常 1~15 个）；
     3. 对每个受影响 `turn_id`：
        - 查出旧的 `v2_turn_facts` 快照（若存在）；
        - 查出该 `turn_id` 全部 `v2_raw_events`（单索引点查通常 8~25 行，耗时 `<0.3ms`），运行纯函数 `TurnFactReducer.reduce(events)` 得到新事实；
        - `UPSERT v2_turn_facts`（`revision = revision + 1`）；
        - 对 `v2_metric_rollups_5m` 执行 **旧维度桶 `-1`、新维度桶 `+1`** 的原子差量更新（完美处理迟到事件导致的维度/状态变化！）；
     4. 若包含 `navigation_operation` 等业务操作事件，同步 `INSERT OR IGNORE INTO v2_domain_operations`；
     5. `COMMIT` 后，向 `LiveTailBroker` 异步推送本批更新的 `TurnFactSummary`。
2. **数据保留与清理**：每日定时清理 `created_ms < cutoff` 的 `v2_raw_events`、`v2_turn_facts`、`v2_domain_operations`、`v2_metric_rollups_5m`、`v2_device_ingest_health` 及对应 `.wav` 音频文件，清理后执行 `PRAGMA wal_checkpoint(PASSIVE)` 控制 WAL 文件膨胀。

---

## 1.5 API v2 合约与 RBAC 鉴权设计

### 路径级 RBAC 鉴权矩阵（彻底修复现有越权漏洞）

取消 [TelemetryAuthInterceptor.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryAuthInterceptor.java#L55-L60) 中“仅凭 `POST` 走 `accessToken`”的粗糙判断，改为**显式路由表 + 三级角色**：

| 角色 | 令牌来源 | 允许访问的端点 |
|---|---|---|
| `INGEST` | `autovoice.telemetry.access-token` | `POST /api/v2/telemetry/ingest`、`POST /api/telemetry/round`、`POST /api/telemetry/events`、`POST /api/telemetry/audio` |
| `VIEWER` | `autovoice.telemetry.viewer-token`（未配时回落 `admin-token`） | `GET /api/v2/telemetry/overview`、`GET /api/v2/telemetry/trends`、`GET /api/v2/telemetry/turns`（原文默认脱敏）、`GET /api/v2/telemetry/domains/*`、`GET /api/v2/telemetry/compare`、`GET /api/v2/telemetry/live` |
| `ADMIN` | `autovoice.telemetry.admin-token` | 包含 `VIEWER` 全部权限 + `GET /api/v2/telemetry/turns/{id}`（授权读取原文，若开关开启）+ `POST/DELETE /api/telemetry/audio/diagnostic` + `GET /api/telemetry/audio/{file}`（写审计日志） |

> [!CAUTION]
> **解除端口硬编码耦合**：移除 [TelemetryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryService.java#L69-L73) 中 `"8090".equals(env.getProperty("server.port"))` 判定；改为显式配置 `autovoice.telemetry.transcript-capture-enabled`（生产 Profile 启动校验 `ProductionConfigGuard` 强制检查：若在 `prod/production` 开启则要求非空 `admin-token` 与明确确认开关）。

### API v2 端点一览

| 端点 | 参数 | 数据源 | 目标耗时 |
|---|---|---|---|
| `POST /api/v2/telemetry/ingest` | gzip/JSON 批量信封 | 写入队列 | P95 ≤ 20ms |
| `GET /api/v2/telemetry/overview` | `from, to, flavor?, version?, entry?, device?, domain?, comparePrev?` | Gold 计数 + `v2_turn_facts` 精确分位 + `v2_device_ingest_health` | P95 ≤ 150ms |
| `GET /api/v2/telemetry/trends` | 同上 + `granularity(5m\|1h\|1d)` | `v2_metric_rollups_5m` | P95 ≤ 80ms |
| `GET /api/v2/telemetry/turns` | 公共筛选 + `q?, failure?, route?, minTtfr?, cursor?, limit=50` | `v2_turn_facts` 游标分页 | P95 ≤ 120ms |
| `GET /api/v2/telemetry/turns/{turnId}` | `includeRaw=true` | `v2_turn_facts` + `v2_raw_events` 单轮点查 | P95 ≤ 30ms |
| `GET /api/v2/telemetry/live` | `device?, flavor?` | `LiveTailBroker` SSE（支持 `fetch` 流式读 Header 鉴权） | 实时推 ≤ 1s |
| `GET /api/v2/telemetry/domains/navigation` | `from, to, device?, flavor?, version?` | `v2_domain_operations` + 握手事件（每项附带代表 `turn_id` 下钻列表） | P95 ≤ 100ms |
| `GET /api/v2/telemetry/compare` | `from, to, leftSpec, rightSpec` | `v2_turn_facts` 双切片聚合 + 分层均衡校验 | P95 ≤ 200ms |

---

## 1.6 前端架构（`telemetry-web` v2）

继续坚持零重型 UI 库（纯 React 18 + TypeScript + 轻量 CSS + 原生 SVG 图表，构建产物 `< 120KB gzip` 嵌入 JAR）：
- **状态层**：`useUrlFilterState()` 将 `tab / from / to / flavor / version / entry / device / turn / q / quickFilter` 与 `window.location.search` 双向同步，支持直接分享排查链接；内部使用 `AbortController` + 请求序号防慢响应覆写。
- **SSE 鉴权适配**：Live Tail 使用原生 `fetch()` + `ReadableStream` 解析 `text/event-stream`，既兼容同源代理注入 Header，也支持直连携带 `X-Telemetry-Token`（避免将 token 放入 URL）。
- **核心组件模块**：
  - `OverviewDashboard`（KPI 卡 + 双 SVG 趋势图 + 6 段耗时条 + 主因/路由 + 业务域健康矩阵 + 数据可信度条）
  - `TurnsExplorer` + `ParallelWaterfall`（6 泳道以 `0ms EoU` 为纵轴、支持点击 Span 展开全量 JSON Inspector、支持原始事件表切换、按需诊断录音播放器）
  - `LiveTailConsole`（设备锁定、暂停滚动、管理员诊断录音 5 分钟倒计时控件）
  - `DomainsAndCompare`（Open vs 讯飞 / 版本对比表 + 升级版可回源导航统计表 + 多业务域卡片）

---

# 第二部分：分阶段实施方案

所有改动采用**功能开关 + 兼容双轨**推进，每个阶段（Milestone）都可独立合入 `dev` 分支、独立测试验证、随时回退。

```mermaid
flowchart LR
    M0["M0: 安全止血与统一契约\n(2~3天)"] --> M1["M1: Bronze/Silver引擎与双时钟\n(4~5天)"]
    M1 --> M2["M2: 瀑布流与轮次检索UI\n(3~4天)"]
    M2 --> M3["M3: Gold趋势/完整率/LiveTail\n(4~5天)"]
    M3 --> M4["M4: 业务域专项与版本对比\n(3~4天)"]
```

## Milestone 0：安全止血、协议修复与单一契约（前置地基）

**目标**：先堵住鉴权越权与 `wss://` 缺陷，建立三端统一 Schema，把最关键的缺失维度（真实 `entry_type`、`app_flavor`、`app_version`、导航 `turn_id`）补齐。

| 仓库模块 | 精确文件 / 新增内容 | 具体改造点 |
|---|---|---|
| `shared/` | **新增** `shared/telemetry/telemetry-schema.yaml`<br>**新增** `tools/telemetry_schema/check_or_gen.py` | 定义全量 `stage`、6 泳道映射、13 个导航操作、11 个导航结果、隐私分级、敏感键；脚本自动生成/校验 Kotlin、Java、TS 枚举。 |
| `AutoVoiceServer:telemetry` | 修改 [TelemetryAuthInterceptor.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryAuthInterceptor.java)<br>修改 [TelemetryProperties.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryProperties.java) | 重写为**路径 + 角色白名单**鉴权，强制 `POST/DELETE /api/telemetry/audio/diagnostic` 仅允许 `adminToken`；新增 `viewerToken`、`v2Enabled`、`transcriptCaptureEnabled` 配置；解除 `server.port == 8090` 硬编码。 |
| `AutoVoice:app` & `:common` | 修改 [AppVoiceAssembly.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt)<br>修改 [TelemetryClient.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryClient.kt)<br>修改 [TelemetryTransport.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryTransport.kt) | 1. 修复 `telemetryBaseUrl()` 支持 `wss://`→`https://`；<br>2. OkHttp 统一注入 `X-Telemetry-Token`（配置非空时）；<br>3. 移除硬编码 `source="button"`，由 `SpeechPipeline` / 文本入口 / 追问窗口 / 闲聊通道透传真实 `entry_type`；<br>4. 注入 `BuildConfig.FLAVOR`（`open`/`iflytek`）、`BuildConfig.VERSION_NAME`、`configVersion`；<br>5. `navigationOperationRecorder()` 接收并透传触发该操作的 `turnId`。 |
| `telemetry-web` | 更新 [NavigationStats.tsx](../../AutoVoiceServer/telemetry-web/src/components/NavigationStats.tsx) & [stages.ts](../../AutoVoiceServer/telemetry-web/src/stages.ts) | 接入自动生成的 `schemaV2.ts`，立即消除导航枚举与新增 stage 的前端空白。 |

- **阶段验证**：`check_or_gen.py --check` 通过；`TelemetryAuthInterceptorTest` 新增越权用例全绿；Android 双变体单测与服务端 `:telemetry:test` 全绿。
- **回退**：纯向后兼容修复，无需数据回退。

---

## Milestone 1：Bronze / Silver 存储引擎、微批写入与单调时钟延迟

**目标**：落地 `v2_raw_events`、`v2_turn_facts`、`v2_domain_operations`、`v2_sessions`、`v2_audio_audit_log`，上线微批写入与 `TurnFactReducer` 增量局部重算，支持新旧端上报双兼容。

| 仓库模块 | 精确文件 / 新增内容 | 具体改造点 |
|---|---|---|
| `AutoVoiceServer:contracts` | 新增 `TelemetryEnvelopeV2.java`、`TelemetryEventV2.java` | 定义 v2 批量信封与 Span 字段（`eventUid`, `spanId`, `parentSpanId`, `phase`, `deviceMonoMs`, `durationMs`, `domain`, `operationId`），补全敏感键递归脱敏工具。 |
| `AutoVoiceServer:telemetry` | 新增 `TelemetryRepository.java` 接口 + `SqliteTelemetryV2Store.java`<br>新增 `BatchIngestPipeline.java`<br>新增 `TurnFactReducer.java`<br>新增 `TelemetryV2IngestController.java`<br>修改 [TelemetryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryService.java) | 1. 启动建表（DDL 见 1.4 节）并开启 WAL；<br>2. 实现单常驻连接 200ms/100 条微批事务提交；<br>3. `TurnFactReducer` 纯函数计算：仲裁/执行/播放终态、主因、路由、barge-in、基于 `device_mono_ms` 的 `ttfr_ms` / `ttfa_ms` 及 6 段耗时；<br>4. v1 `/round`、`/events` 及服务端 `record()` 经适配器双写进 `BatchIngestPipeline`，确保旧 APK 同样出现在 v2 视图中；<br>5. 音频开启/关闭/读取强制写入 `v2_audio_audit_log`。 |
| `AutoVoice:common` & `:engine` & `:tts` | 扩展 [TelemetryClient.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryClient.kt)<br>修改 `SpeechPipeline.kt`、`TtsPlaybackOutput.kt` | 为关键事件补充 `eventUid`、`spanId`、`phase(start/end/point)`、明确标注 `barge_in_type`（`user_barge_in` vs `system_preempted`）；在流式首字可见 / 车控生效 / 导航拉起时发射 `first_feedback` 锚点事件以精确计算 `ttfr_ms`。 |
| `AutoVoiceServer` 各业务模块 | `SegmentPipeline.java`、`DeepSeekLlmProvider.java`、`NavigationTrace.java`、`AliyunTtsProvider.java`、Skill/安全/攻略/新闻模块 | 服务端各段改用 `System.nanoTime()` 填充精确 `durationMs` 与 `spanId`，补齐 `llm_ttft_ms`、Skill 工具名与安全拦截原因。 |

- **阶段验证**：新建 `TurnFactReducerTest`（覆盖乱序、重复 `eventUid`、迟到回执局部重算、非法负延迟过滤、v1 兼容适配）与 `BatchIngestPipelineTest`。
- **回退**：关闭 `autovoice.telemetry.v2-enabled=false`，系统完全回到 v1 读写路径，v2 表无副作用。

---

## Milestone 2：轮次检索 API 与「6 泳道并行瀑布流」前端

**目标**：交付研发日常排障体感跃升最大的核心工作台——游标分页轮次检索 + 6 泳道端云并行瀑布流 + URL 分享。

| 仓库模块 | 精确文件 / 新增内容 | 具体改造点 |
|---|---|---|
| `AutoVoiceServer:telemetry` | 新增 `TelemetryV2QueryService.java`、`TelemetryV2QueryController.java` | 实现独立只读连接池（`query_only=ON`, 最大 4 并发 + 5s `ProgressHandler` 超时）；实现 `GET /api/v2/telemetry/turns`（游标分页 + 多维筛选 + 文本/ID 检索）与 `GET /api/v2/telemetry/turns/{turnId}`（O(1) 单轮点查，返回 `fact` + `events` + `domainOperations`）。 |
| `AutoVoiceServer:telemetry-web` | 重构 `src/App.tsx`<br>新增 `src/hooks/useUrlFilters.ts`<br>新增 `src/components/TurnsExplorer.tsx`<br>新增 `src/components/ParallelWaterfall.tsx`<br>新增 `src/components/PayloadInspector.tsx` | 1. 全局顶栏与筛选条双向同步 URL Query；<br>2. 轮次列表展示入口徽章、渠道/版本、业务域、三段状态、`TTFR/TTFA`；<br>3. 6 泳道并行瀑布流（以 `0ms EoU` 为基准纵轴，支持点击任意 Span 展开完整 JSON Inspector、支持「泳道/原始表」切换、复用 [NavigationCall.tsx](../../AutoVoiceServer/telemetry-web/src/components/NavigationCall.tsx) 与按需诊断录音播放）。 |

- **阶段验证**：Vitest 覆盖 `useUrlFilters`、`ParallelWaterfall` 坐标与负时间轴渲染、`PayloadInspector`；`eslint --max-warnings=0` 与 `tsc && vite build` 零告警通过。

---

## Milestone 3：Gold 预聚合趋势图、端侧离线缓冲完整率与 Live Tail

**目标**：交付“总览驾驶舱”和“实时联调台”，消灭“采集完整率未知”。

| 仓库模块 | 精确文件 / 新增内容 | 具体改造点 |
|---|---|---|
| `AutoVoice:common` | 新增 `RingDiskBuffer.kt`<br>改造 [TelemetryUploadDispatcher.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryUploadDispatcher.kt) | 1. 仅 JSON 事件落本地环形 NDJSON 文件（上限 200 轮 / 5MB / 24h，绝不缓音频）；<br>2. 弱网失败按指数退避（1s→5s→30s）重试，重连后自动补传；<br>3. 维护持久化 `device_seq` 与 `dropped_json / dropped_audio` 计数器随批量信封上报。 |
| `AutoVoiceServer:telemetry` | 新增 `RollupUpdater.java`、`LiveTailBroker.java`<br>扩展 `TelemetryV2QueryService.java` | 1. 在微批事务中对 `v2_metric_rollups_5m` 执行“旧事实扣减 + 新事实累加”原子维护；<br>2. 提供 `/overview`（Gold 计数 + `v2_turn_facts` 精确分位 + 采集完整率）、`/trends`（支持 5m/1h/1d 粒度）、`/live`（SSE 按设备/渠道过滤推送）；<br>3. 清理任务联动清理 `v2_metric_rollups_5m` 与 `v2_device_ingest_health`。 |
| `AutoVoiceServer:telemetry-web` | 新增 `src/components/OverviewDashboard.tsx`<br>新增 `src/components/TrendCharts.tsx`<br>新增 `src/components/LiveTailConsole.tsx`<br>新增 `src/lib/fetchSse.ts` | 1. 总览 4 KPI 卡（含环比）+ 双 SVG 趋势图（点击异常柱下钻）+ 6 段耗时 + 主因/路由 + 业务域健康矩阵 + 数据可信度条；<br>2. Live Tail 使用 `fetch` 流式读取 SSE（支持自定义 `X-Telemetry-Token`），集成设备锁定与管理员 5 分钟诊断录音窗口倒计时开关。 |

- **阶段验证**：端侧 `RingDiskBufferTest`（验证断网暂存、超上限滚动淘汰、重启恢复补传、序号连续性）；服务端 `RollupConsistencyTest`（验证迟到事件更新 `v2_turn_facts` 后 Gold 桶计数与从 Silver 全量重算 100% 一致）。

---

## Milestone 4：业务域专项回源与版本 / 渠道对比

**目标**：打通导航操作到原语音轮次的双向跳转，交付科学严谨的 Open vs 讯飞 / 版本回归对比工作台。

| 仓库模块 | 精确文件 / 新增内容 | 具体改造点 |
|---|---|---|
| `AutoVoiceServer:telemetry` | 扩展 `TelemetryV2QueryService.java` & `TelemetryV2QueryController.java` | 1. `GET /api/v2/telemetry/domains/navigation` 基于 `v2_domain_operations` 统计全量 13 操作 × 11 结果，每个失败/超时聚合项附带关联的 `sampleTurnIds`；<br>2. `GET /api/v2/telemetry/compare` 支持任意两组切片（如 `flavor=open` vs `flavor=iflytek` 或 `version=A` vs `version=B`），输出指标、差值、样本量及分层可比性告警（检查两边设备/入口占比差异是否 > 20pp 或 `n < 20`）；<br>3. 聚合攻略/新闻/Skill/闲聊/内容安全专项卡片指标。 |
| `AutoVoiceServer:telemetry-web` | 新增 `src/components/DomainsAndCompare.tsx` | 上线并排对比表、可折叠全零列的导航质量表（点击失败数直接通过 `turnId` 跳进瀑布流）及其他业务域指标卡；最终 `npm run build` 产物打包进 `AutoVoiceServer/telemetry/src/main/resources/static/telemetry/`。 |

- **阶段验证**：前后端全量集成测试 + 进入第三部分全套验收门禁。

---

# 第三部分：验收方案（Acceptance Plan）

所有验收项均作为发布至 `dev` → `main` 的硬性准出门禁（Release Gate）。禁止用“单测绿灯”代替对账、安全、压测和真机验收。

## 3.1 验收门禁总览

| 门禁类别 | 核心目标 | 验收工具 / 方式 | 准出标准 |
|---|---|---|---|
| **G1. 契约与编译门禁** | 三端 Schema 零漂移、双 APK/服务端/Web 构建通过 | `check_or_gen.py --check` + Gradle + npm | 0 漂移、0 编译错、0 ESLint 警告 |
| **G2. 黄金样本独立对账** | 指标口径 100% 可复核、乱序/重放/迟到零误差 | 扩展 `tools/voice_quality/audit_v2.py` + `g2.json` | 退出码 `0`，所有计数/分位/集合完全一致（均值误差 ≤ 0.01ms） |
| **G3. 安全与治理红线** | 无越权、无敏感信息泄露、审计留痕 | 自动化安全用例 + 手工黑盒接口检查 | 100% 越权用例返回 401/403，敏感键 0 落库 |
| **G4. 性能与并发压测** | 7 天 10 万轮高负载下读写不阻塞、低延迟 | `TelemetryV2LoadTest` + `load_v2.py` | 满足全部 P95 SLO，0 次 `SQLITE_BUSY`、0 未解释丢数 |
| **G5. 真机 E2E 与排障实测** | Open + 讯飞双真机全链路闭环 + 研发排障效率达标 | 真机验收清单（模拟车控/高德/攻略/新闻/弱网） | 全场景通过；异常定位 ≤ 2 次点击 / ≤ 30 秒 |

---

## 3.2 黄金样本集 G2 与独立对账设计

延续现有 [tools/voice_quality/README.md](../../tools/voice_quality/README.md) 的独立 Python 审计机制，构造合成黄金数据集 **`tools/voice_quality/g2.json`**（10 个典型轮次，覆盖全部边界条件）：

| 样本 ID | 渠道 / 入口 | 场景与注入边界条件 | 预期 `primary_failure` | 预期 `final_route` | 预期 `TTFR / TTFA` | 重点核验点 |
|---|---|---|---|---|---|---|
| `G2-01` | Open / `wake` | 车控「打开车窗」：云端超时，本地兜底成功 + TTS 缓存命中 | `none` | `local_fallback_timeout` | `420 / 590 ms` | 双端竞速归因、单调时钟差值 |
| `G2-02` | 讯飞 / `wake` | 多途径点导航：高德搜索 + QPS 限流 + `navigation_operation(plan, succeeded)` 带 `turn_id` | `none` | `cloud_won` | `1290 / 1620 ms` | `v2_domain_operations` 与 `turn_id` 双向关联 |
| `G2-03` | Open / `button` | 周边搜索成功，但**封包后迟到 1.2s 到达** `tts_play_end(failed)` | `playback` | `cloud_won` | `1180 / null` | 迟到事件局部重算 `v2_turn_facts` + 同步扣减/更新 `v2_metric_rollups_5m` |
| `G2-04` | Open / `wake` | 车控本地优先直出，且**同一批事件重复 POST 2 次** | `none` | `local_priority` | `185 / 310 ms` | `event_uid` 幂等去重，事件行与汇总计数均不翻倍 |
| `G2-05` | 讯飞 / `button` | 仲裁通过，车控 `execute(failed)`，但兜底错误播报 `completed` | `execution` | `cloud_won` | `520 / 690 ms` | 执行失败不被播报成功掩盖 |
| `G2-06` | Open / `wake` | 旅行攻略流式生成：首块可见 890ms，TTS 1180ms 起播 | `none` | `cloud_won` | `890 / 1180 ms` | `TTFR` 取首块可见而非等播报完成 |
| `G2-07` | Open / `wake` | 新闻流式播报中途 `tts_play_interrupted(user_barge_in)` | `none` | `cloud_won` | `740 / 1050 ms` | 主动打断不计明确异常，单列 `barge_in_type` |
| `G2-08` | 讯飞 / `wake` | 弱网断连导致 `device_arbiter(both_failed)` | `arbiter` | `both_failed` | `null / null` | 缺执行/播报时阶段记 `absent`，不计成功 |
| `G2-09` | Open / `text` | 显式文本输入 + Skill/MCP 天气工具调用 | `none` | `cloud_won` | `610 / 840 ms` | 无 VAD 时以 `utterance_start` 单调时钟为 `0ms` 锚点 |
| `G2-10` | 讯飞 / `followup` | 追问窗口选择候选导航，且注入一条**时钟倒退非法耗时 (`-50ms`)** 和一条**坏 JSON 载荷** | `none` | `cloud_won` | `invalid` | 负延迟进 `latency_state='invalid'` 不污染分位；坏载荷计入 `bad_payload_turns` |

**独立对账校验项（`python -B tools/voice_quality/audit_v2.py`）**：
1. 仅从一致性备份 SQLite 的 `v2_raw_events` 独立重算所有 10 轮事实，与 `/api/v2/telemetry/overview`、`/trends`、`/turns`、`/domains/navigation`、`/compare` 接口返回逐字段比对；
2. 校验 `SUM(v2_metric_rollups_5m)` == `COUNT(v2_turn_facts)`（含 `G2-03` 迟到事件触发前后的增量一致性）；
3. 校验 `G2-04` 重放前后数据库行数与所有指标零漂移；
4. 校验游标分页遍历全量轮次无重复 ID、无漏 ID。

---

## 3.3 自动化测试与回归命令清单

从仓库根目录（PowerShell）全部通过且 0 跳过失败：

```powershell
# 1. Schema 一致性校验
python -B tools/telemetry_schema/check_or_gen.py --check

# 2. 服务端单测与集成测试
Push-Location AutoVoiceServer
.\gradlew.bat :contracts:test :telemetry:test :gateway:test :llm:test :app:test
Pop-Location

# 3. 客户端单测与双变体 Debug 构建验证 (CI 桩模式)
Push-Location AutoVoice
.\gradlew.bat :common:test :engine:android:test :dm:test :tts:test :app:assembleOpenDebug :app:assembleIflytekDebug -PuseIflytekStub=true
Pop-Location

# 4. 前端类型检查、零告警 Lint、单测与生产构建
Push-Location AutoVoiceServer/telemetry-web
npm run lint
npm run test
npm run build
Pop-Location

# 5. Python 独立审计工具单测
python -B -m unittest discover -s tools/voice_quality -p "test_*.py"
```

---

## 3.4 安全与数据治理红线验收

必须逐项实测并留存 HTTP 状态码与数据库查询证据：

| 编号 | 验收场景 | 预期结果 |
|---|---|---|
| `SEC-01` | 使用 `accessToken`（设备上传令牌）调用 `POST /api/telemetry/audio/diagnostic?deviceId=dev1` | 返回 **401 / 403**（修复现有越权漏洞） |
| `SEC-02` | 使用 `accessToken` 调用 `GET /api/v2/telemetry/overview` 或 `GET /api/v2/telemetry/live` | 返回 **401 / 403** |
| `SEC-03` | 使用 `viewerToken` 调用 `GET /api/v2/telemetry/turns/{id}` 与 `GET /api/telemetry/audio/{file}` | 转写返回 `"[redacted]"`；音频下载返回 **401 / 403** |
| `SEC-04` | 使用 `adminToken` 开启诊断录音、读取 WAV、关闭窗口 | 均返回 **200**，且 `v2_audio_audit_log` 完整落库 3 条审计记录 |
| `SEC-05` | 在事件 payload 嵌套层注入 `apiKey` / `authorization_token` / `password` | 落库前被强制清洗为 `"[blocked]"`，原值不进入 `v2_raw_events` |
| `SEC-06` | `GET /api/telemetry/audio/..%2Ftelemetry.db` 路径穿越探测 | 返回 **400 / 404**，不泄露任何文件 |
| `SEC-07` | 网关配置 `wss://host:8443/ws` 且未显式填 `telemetry.url` | 客户端自动推导 `https://host:8443`，并附带 `X-Telemetry-Token` |
| `SEC-08` | 生产 Profile 下未配置 `adminToken` 或 `accessToken` 启动服务 | `ProductionConfigGuard` 阻止启动（fail-closed） |

---

## 3.5 性能与并发压测验收（SLO 门禁）

扩展现有 `QualityLoadTest` 为 `TelemetryV2LoadTest`（通过 `$env:VOICE_QUALITY_LOAD = '1'` 触发），在固定开发/测试机上记录 CPU/内存/磁盘与 SQLite 版本：

- **压测模型**：预置 **7 天窗口 × 100,000 轮（约 1,500,000 条 `v2_raw_events`）**；压测期间持续开启 **10 轮/秒并发写入（含 5% 迟到事件）** + **4 个并发读者循环请求总览/趋势/分页列表/单轮瀑布流**，持续运行 3 分钟。
- **硬性达标线（SLO）**：

| 指标 | 达标阈值 | 说明 |
|---|---|---|
| `POST /api/v2/telemetry/ingest` 响应 P95 | **≤ 20 ms** | 仅入内存有界队列，不等待落盘 |
| 写入可见延迟（从 POST 返回到 `v2_turn_facts` 可查）P95 | **≤ 1,000 ms** | 200ms 微批周期下正常约 150~400ms |
| `GET /api/v2/telemetry/overview` P95 | **≤ 150 ms** | 对比 v1（1 万轮目标 1000ms）提升 6x+ 且数据规模放大 10x |
| `GET /api/v2/telemetry/trends` P95 | **≤ 80 ms** | 直查 `v2_metric_rollups_5m` |
| `GET /api/v2/telemetry/turns`（游标分页 + 复合过滤）P95 | **≤ 120 ms** | 走 Silver 索引 |
| `GET /api/v2/telemetry/turns/{turnId}`（瀑布流明细）P95 | **≤ 40 ms** | 单轮索引点查，不再扫全窗 |
| `SQLITE_BUSY` / 503 错误率 | **0%** | WAL 模式 + 单常驻微批写连接 + 只读隔离 |
| 压测结束独立对账（`audit_v2.py`） | **0 差异** | 写入清单与落库数 100% 匹配 |

---

## 3.6 真机 E2E 与产品可用性验收

在安装真实 SDK/模型的 **小麦 Open（`com.autovoice.app.open`）** 与 **小麦 讯飞（`com.autovoice.app`）** 两台真机上各走完一轮：

1. **全业务链路实测（每项在控制台检查瀑布流与指标）**：
   - 车控（“打开空调调到 22 度”）：验证 `entry_type=wake`、`flavor` 正确、`TTFR` 与真机体感一致（偏差 < 100ms）、TTS 缓存第二次命中。
   - 端云竞速兜底（人为限制云端超时或弱网）：验证瀑布流中 2/3/4 泳道清晰呈现“本地早到 → 等云端超时 → 本地兜底胜出 → 云端迟到被丢弃”。
   - 高德导航（“导航到深圳北站顺路找充电站”）：验证导航专项表计数 +1，点击该行跳转至对应 `turn_id` 瀑布流并展开高德搜索候选。
   - 旅行攻略 / 新闻流式 / 显式文本 / 追问窗口：验证各 `entry_type` 与 `domain` 分类准确、barge-in 打断准确标记 `user_barge_in`。
2. **弱网离线补传与完整率实测**：
   - 开启飞行模式执行 3 条本地离线车控指令 → 恢复网络 10 秒内检查 `v2_turn_facts` 收到全部 3 轮，且总览「采集完整率」准确反映上传与丢弃状态。
3. **Live Tail 与诊断录音闭环实测**：
   - 管理员在 Live Tail 锁定测试机 → 点击「开启 5 分钟诊断录音」→ 手机说 1 句 → 3 秒内 Live Tail 刷出卡片 → 点击打开瀑布流并成功播放 WAV → 点击「立即关闭」→ 再说 1 句确认不再留存 WAV。
4. **产品排障效率对比验收（PM 验收标准）**：
   - 预置 5 道典型线上排障题（仲裁双败、执行失败、迟到播放失败、导航限流慢查询、云端超时兜底），记录研发/QA 使用 2.0 控制台从首页定位到命中事件完整 Payload 的操作步数与用时：要求**平均 ≤ 2 次点击、单题定位用时 ≤ 30 秒**，且支持复制 URL 给另一位同学一键复现同一视图。

---

## 3.7 灰度发布与回退演练 Checklist

- [ ] **Step 1**：部署带 `v2-enabled=false` 的服务端新包，确认现有 v1 面板与端侧零回归。
- [ ] **Step 2**：在测试环境开启 `v2-enabled=true`（保持 v1 兼容双写），完成 G1~G5 全部验收并归档 `docs/qa/telemetry-v2-acceptance.md`（仅留合成 ID 与脱敏摘要）。
- [ ] **Step 3**：演练一次完整回退：关闭 `v2-enabled=false` 并回退静态面板，验证旧接口、旧数据与正在运行的语音业务零中断。
- [ ] **Step 4**：按设备/测试组灰度发布新版 APK，观察 48 小时采集完整率（≥ 99%）、WAL 体积与 P95 指标平稳后全量切流并计划下线旧 v1 `QualityQueryService`。

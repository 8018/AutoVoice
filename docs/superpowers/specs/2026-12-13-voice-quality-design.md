# 语音统计平台架构设计

2026-12-13 · 评审稿 v1.0 · 对应 [产品需求 Q1–Q6](../../specs/2026-12-13-voice-quality-prd.md) · [实施计划](../plans/2026-12-13-voice-quality.md)

## 1. 决策和边界

实施更新见[验收记录](../../99-archive/qa/voice-quality-acceptance.md)。首版增加 abnormal=true 用于明确异常并集下钻。并发压测发现长读阻塞写入，启用开关时改用持久 WAL。部署前核对本地存储和备份方案，关闭开关后 WAL 仍保留。

采用现有 Spring Telemetry 模块内的只读查询服务。SQLite 筛选窗口和提取字段，Java 按轮归并，React 只渲染统计结果。首版无 Android 协议变更，无历史回填，无新增外部服务。

| 方案 | 取舍 |
|---|---|
| 扩充 RoundSummary 后继续在浏览器统计 | 改动小，但最后一次写入会遮住多次执行，页面还要下载全量记录 |
| **窗口查询 + 确定性按轮归并** | 可从现有原始事件回算，易对账。成本随窗口内事件数增加，发布前必须测量 |
| 写时物化事实表 | 适合高频大窗口。需要处理迟到重算、历史重建和清理，压测不达标时再评估 |

核查基线 c895eec5。下列路径相对仓库根目录。

- [AppVoiceAssembly.kt](../../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt#L118) 上报 execute.result，来源固定 button。不能由来源推断输入方式。
- [TelemetryClient.kt](../../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryClient.kt#L80) 允许封包后追加事件。[TtsPlaybackOutput.kt](../../../AutoVoice/tts/src/main/kotlin/com/autovoice/tts/TtsPlaybackOutput.kt#L325) 在播放终态带 event 字段。历史数据还可能使用 result。
- [TelemetryService.java](../../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryService.java#L94) 的 record 和 recordDeviceRound 都写库，仅后者推送摘要。现有查询经过单写线程。新聚合避免排在写队列内执行。
- [SqliteTelemetryStore.java](../../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/SqliteTelemetryStore.java#L55) 的 rounds 保留轮次元数据，events 保留阶段证据。既有导航按事件闭区间查询。保留原有 API 语义。

## 2. 数据流

```mermaid
flowchart LR
  A[Android 轮次包] --> W[现有单写队列]
  B[云端及迟到事件] --> W
  W --> DB[(SQLite rounds + events)]
  DB --> R[只读事务按轮扫描]
  R --> F[QualityReducer]
  F --> S[QualityQueryService]
  S --> O[总览与设备选项]
  S --> L[过滤和分页]
  S --> D[带证据标记的详情]
  DB --> N[现有导航统计]
  O --> UI[质量总览]
  L --> UI
  D --> UI
  N --> UI
```

### Q1、Q5 · 读取边界和一致性

1. 服务端校验毫秒时间戳，0 ≤ from < to，跨度 ≤ 604800000。取 source='button' 且 start_ms ≥ from 且 start_ms < to 的轮次，精确匹配可选 device。设备选项取同时间段全部设备，排除空标识。缺开始指 NULL 或 ≤0，按 created_ms 归窗单独计数，不参与总数。已有骨架的 start_ms 可能来自事件，缺开始数量只代表库中可观察的缺失。
2. 通过独立 JDBC 连接设置 query_only，开启单次读事务。按 start_ms DESC、utterance_id DESC、events.id ASC 左连接流式读取。事件按所属轮次归窗，不能再按事件时间裁剪。仅选择阶段、事件 ID、时间和白名单标量，使用 CASE WHEN json_valid(...) 防止坏 JSON 中断查询。无事件的轮次也保留。所有筛选绑定参数。
3. 为 rounds(source,start_ms,utterance_id) 增加 IF NOT EXISTS 索引，复用 idx_events_utt。使用 EXPLAIN QUERY PLAN 检查设备过滤代价。新查询最多并发 2 个，超限返回 503 和 Retry-After。设置查询超时 5 秒，关闭结果集并释放连接。独立读事务仍可能阻塞 SQLite 写提交，压测须同时测写入。
4. 每次查询在同一事务计算 snapshot，使用 SHA-256 对口径版本、窗口、设备条件、缺开始数和有序输入行求摘要。每字段用带类型及长度的 UTF-8 编码，区分 null 与空字符串。包括主键、起止、设备及所选事件字段。快照不含查询时刻、分页和下钻筛选。详情在同一读事务中取事件。时间范围固定后若证据变化，返回 409 提醒重查。摘要仅用于检测变更，不承担授权。
5. 快照表示当次读取可见的已提交数据。当前写路径可能分多次提交，页面可短暂看到半轮。实时轮询重新计算，固定窗口允许用户手动刷新。历史明细已删除时返回 404。生产采集丢失无法从库内反推。

## 3. Q2–Q4 · 从原始事件到指标

QualityReducer 按 utteranceId 累积布尔标记、有限枚举集合和命中事件 ID。各阶段按下表从左到右选择展示状态。保留全部命中证据。相同事件重复到达只会重复原始明细，统计按集合计一次。多个真实操作合在同一轮时，任何失败都保留，不能据此计算操作级成功率。

| 事实 | 事件与优先级 |
|---|---|
| arbiter | device_arbiter.reason=both_failed → failed，cloud_timeout_use_local → fallback，route 为 local/cloud → routed，其余 unknown |
| execution | execute.result 依次为 failed、rejected、applied、duplicate，其余 unknown |
| playback | tts_play_end 的 event 或 result 命中 failed 优先，其次 tts_play_interrupted，再次 completed。无法解释的终态记 unknown，只有 tts_play_request 或 tts_play_start 记 pending |
| cache | tts_cache_hit 与 tts_cache_miss 同时出现记 mixed，仅其一记 hit 或 miss |
| route | cloud_arbiter.route 非空去重，多个记 multiple。单个只输出 llm、nlu-traditional、cloud，其他归 other |
| 缺失 | 本阶段无事件记 absent。路由无有效值记 absent。坏载荷计入诊断，禁止将其当作通过 |
| primary | 依次检查 arbiter.failed、execution.failed、playback.failed，命中第一项输出 arbiter、execution、playback，否则 none |

对于冲突的 event 与 result，任一为 failed 即保留失败并标记 conflict。阶段有记录数为总数减去 absent。一个阶段各状态含 absent 合计必须等于总数。主因并集大小等于 total 减 primary.none。路由与缓存均按 PRD 计算，分母为零返回 null。

跨度分类依次为 missing（end 为空或 ≤0）、invalid（end ≤ start 或差值超过 86400000）、valid。只收集 valid 的 long 值，升序后第 p 百分位下标为 (p×n+99)/100 向下取整再减 1。均值用浮点除法。筛选跨度用原始毫秒值，左闭右开。仅前端格式化为一位小数百分比和整数毫秒。

## 4. API 合约

下列均为拟新增 GET，前缀 /api/telemetry/quality。沿用 TelemetryAuthInterceptor 管理读权限。公共参数 from、to 必填，device 可选。返回 Cache-Control 为 no-store。

| 路径 | 附加输入 | 输出 |
|---|---|---|
| /summary | 无 | QualitySummary，包含下例字段，另有 devices、各阶段完整枚举计数、cache、route、badPayloadRounds、conflictRounds |
| /rounds | snapshot 必填，page 从 1 开始，每页 50，其他筛选见下文 | {snapshot, page, total, items}，total 为过滤后轮数，超出末页返回空数组 |
| /rounds/{id} | snapshot 必填，id 按路径段编码 | {snapshot, fact, events}，events 含 id、stage、tsMs、level、payload、matched，按 tsMs、id 排序。仅限窗口内轮次 |

列表项 fact 含 utteranceId、deviceId、startMs、endMs、spanMs、spanState、arbiter、execution、playback、primary、cache、route、conflict。筛选键 primary、arbiter、execution、playback、spanState、minMs、maxMs 可组合，彼此 AND。只允许表内枚举，跨度上下界需非负且上界大于下界。详情 matched 标记支撑阶段状态的事件。完整 payload 仅出现在管理详情，列表和汇总不含原文、音频路径及令牌。

G1 总览响应节选，示意时间与样本值，未列字段由上述合约定义。

```json
{
  "metricVersion": "v1",
  "from": 1000, "to": 10000, "device": "A",
  "asOfMs": 11000, "snapshot": "example",
  "total": 6, "abnormal": 3, "missingStart": 0,
  "primary": {"arbiter": 1, "execution": 1, "playback": 1, "none": 3},
  "span": {"valid": 5, "missing": 1, "invalid": 0, "meanMs": 300, "p50Ms": 300, "p95Ms": 500, "p99Ms": 500}
}
```

错误码 400 参数非法，401 无读权限，404 详情不存在，409 快照变化，503 繁忙或超时。错误体沿用 error 字段，不返回 SQL 和敏感载荷。线上需由获授权的同源管理代理注入 X-Telemetry-Token，核对代理的用户鉴权及路径限制。未具备该条件时仅做受控本地验收，禁止把管理令牌写入前端包、URL 或日志。

## 5. Q1、Q3、Q5 · 浏览器状态

- App 持有设备和时间选择。每次刷新只计算一次 to。质量接口用 [from,to)，导航传 from 和 to−1 毫秒适配现有 BETWEEN。两个区域分别显示加载与错误，禁止沿用另一窗口的数据。导航按操作计数，不受语音阶段筛选影响。
- 实时模式每 5 秒刷新一次总览和导航。禁止同类请求重叠，切换条件时 AbortController 取消旧请求并校验请求序号。恢复前台或网络时立即刷新。401 清空页面并停止轮询，其他错误显示上次成功时间。10 秒目标以可见页面、正常网络和查询达标为前提。
- 下钻时冻结 from、to、snapshot 并暂停轮询。返回沿用页码。409 时保留条件、清除旧页、重新取同窗口摘要，经提示后从第一页开始。原始轮次页保留 SSE 和原有回放，按需挂载；其旧失败标识改称“仲裁失败”。质量页不订阅旧摘要，不依赖原生 EventSource 传管理头。
- 新旧页面均保留既有诊断音频授权边界。新详情不自动拉音频。用户主动选择回放后通过原有轮次详情读取 audioPath，空值提示无录音，音频请求 404 提示文件不可用，401 清空受保护内容。不得延长保留期或开默认录音。

## 6. Q6 · 对账、性能和退出

独立 Python sqlite3 脚本读取一致性备份，只用 rounds 元数据和 events 原文重算。对账时暂停测试写入，导出同窗口 summary 和分页 ID 集合。比较所有计数、分位数和筛选集合，均值允许 0.01 ms 误差。区分端侧未发送、传输未达、写入未落库与统计偏差，缺少对应清单时标“未知”。报告只留合成 ID 或脱敏摘要。

建议验收负载为 7 天 1 万轮、每轮 20 事件、两个并发读者和每秒 5 个轮次包。固定机器记录硬件、SQLite 版本、查询计划、内存峰值和写入延迟。目标为预热后 100 次总览 P95 ≤ 1 秒、写入可见延迟 P95 ≤ 2 秒、无未解释丢失。均为待实测目标。超限先缩小灰度范围，评估物化方案后再放量。

通过配置开关控制新入口，先部署兼容后端再发布 Web。发生对账差异、权限异常或写入退化时关闭入口并回退静态资源及服务版本。新增索引可保留，原始事件及诊断文件不变。

# AUTOVOICE / 遥测 2.0 重设计方案

> **视角**：数据工程师（Data Engineer） × 产品经理（Product Manager）  
> **原稿状态**：设计评审稿。后续已有[本地验收记录](../qa/telemetry-v2-acceptance.md)，实际交付按模块核对。
> **基线依据**：基于当前仓库 `AutoVoice` 客户端、`AutoVoiceServer/telemetry` 服务端、`telemetry-web` 控制台及既有规格文档（[2026-08-12 平台设计](../../docs/superpowers/specs/2026-08-12-telemetry-platform-design.md)、[2026-12-13 质量 PRD](../../docs/specs/2026-12-13-voice-quality-prd.md)）实测审计。

---

## 1. 现状深度诊断：为什么需要重新设计？

当前的 `AUTOVOICE / 遥测` 已经完成了从“无结构化日志”到“可复核的轮次异常统计（v1）”的跨越，尤其是 `QualityReducer` 的确定性归并、快照防漂移和诊断录音默认关闭做得非常克制扎实。但在代码级审计中，可以看到**数据底座**与**产品决策**两层都已触及结构性天花板：

### 1.1 数据工程师视角（Data Engineering）的 6 个结构性问题

| 维度 | 现状根因（代码实证） | 实际后果 |
|---|---|---|
| **1. 实体与表语义混用** | `rounds` 表（[SqliteTelemetryStore.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/SqliteTelemetryStore.java#L54-L65)）同时装载三种异构实体：应用话语轮次（`source='button'`）、导航单次操作（[TelemetryClient.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryClient.kt#L95-L113) 用 `operationId` 冒充 `utterance_id`、`source='navigation'`）以及匿名握手事件（`navigation_handshake` 用随机 UUID 建空 round 骨架）。 | 导航操作与触发它的语音话语**彻底脱钩**，无法从“路线规划失败”下钻回原话语；聚合查询必须靠 `source='button'` 硬过滤。 |
| **2. 契约割裂与字段空转** | 服务端 [TelemetryEvent.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/telemetry/TelemetryEvent.java#L14-L25) 已定义 7 个结构化上下文字段（`subject/session/turn/request/configVersion/result/reason`），但落库时被丢弃，仅存 `payload_json`；同时端侧 [TelemetryStages.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryStages.kt)、服务端 [TelemetryStages.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/telemetry/TelemetryStages.java)、前端 [stages.ts](../../AutoVoiceServer/telemetry-web/src/stages.ts) **三处手工维护且已漂移**（`local_nlu`、`llm_phase`、`turn_finished`、`local_admission_pressure` 等在前端无定义）；`NavigationStatistics.java` 新增了 `trip_request`/`sdk_submit`/`handed_off` 等枚举，但 [NavigationStats.tsx](../../AutoVoiceServer/telemetry-web/src/components/NavigationStats.tsx#L3-L13) 未同步。 | 新增能力频繁在前端显示为原始英文串或缺失列；历史字段（如 `tts_play_end` 同时有 `event` 与 `result`）迫使查询层写大量防御性补丁。 |
| **3. 耗时与时序失真** | 当前唯一的耗时指标 `spanMs = end_ms - start_ms` 实际只是**应用封包周期**（不含封包后到达的播放回调，却混入了说话停顿）；端侧已上报 `deviceElapsedMs`（[TelemetryClient.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryClient.kt#L162)），但服务端和前端**完全未消费**；前端 [Timeline.tsx](../../AutoVoiceServer/telemetry-web/src/components/Timeline.tsx#L58-L64) 靠写死的 `stageOrder` 强排时间线。 | 算不出车载语音最核心的 **EoU→首反馈 / EoU→首音（TTFA）** 延迟；强制排序**掩盖了端云并发竞速、pending 延窗、barge-in 打断与分段播报的真实因果时序**。 |
| **4. 读时全表扫描 + 无物化层** | [QualityQueryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/QualityQueryService.java#L94-L209) 每次查 `/summary`、`/rounds`、**甚至查单条 `/rounds/{id}` 详情**，都会全扫描整个时间窗口（最长 7 天）的 `rounds LEFT JOIN events`，逐行 `json_extract` 并重算全窗 SHA-256。同时写入侧 `SqliteTelemetryStore` 每次写入都新建短连接、单条事件独立提交事务。 | 数据量增长后查询延迟线性恶化；活跃环境下任意新事件/迟到回执都会改变全窗 SHA-256，导致下钻频繁触发 409 打断排查。 |
| **5. 采集完整性无观测** | [TelemetryUploadDispatcher.kt](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/telemetry/TelemetryUploadDispatcher.kt#L28-L96) 仅内存队列、无重试、无本地缓冲、满队列静默丢弃；且没有轮次序号（`seq`）或端侧发送统计。 | 永远只能标注“采集完整率未知”，弱网、切后台或进程回收导致的静默丢数无法与真实业务下降区分。 |
| **6. 权限边界与连接隐患** | [TelemetryAuthInterceptor.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryAuthInterceptor.java#L55-L60) 仅按 HTTP Method 分权（`POST` 用 `accessToken`），导致本应限管理员的 `POST /api/telemetry/audio/diagnostic` 可被设备上传令牌调用；[AppVoiceAssembly.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt#L205-L210) 的 `telemetryBaseUrl()` 未处理 `wss://`→`https://`。 | 存在诊断音频开关越权风险；启用 TLS 网关时端侧遥测默认推导地址失效。 |

### 1.2 产品经理视角（Product Management）的 5 个决策盲区

1. **只看到“有没有报错”，看不到“用户觉得快不快、好不好用”**  
   车载语音中，**“成功但等了 4.5 秒才出声”**和**“误打断/播报截断”**比硬报错更伤体验，但现有总览完全没有分段延迟（VAD 尾点 → 本地识别 / 云端 ASR / LLM 首字 / 业务执行 / TTS 首音）和打断率视图。
2. **入口与版本维度完全黑盒**  
   [AppVoiceAssembly.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt#L188) 把所有轮次的 `source` 硬编码为 `"button"`，无法区分「语音唤醒 / 按钮 / 追问窗口 / 显式文本 / 实时闲聊」；同时缺乏 `channel`（**小麦 Open vs 小麦讯飞**）、`appVersion`、`modelVersion`、`configVersion` 切片，发版前后无法判断质量是涨是跌。
3. **产品新能力在遥测里“隐身”**  
   AutoVoice 已演进为多能力车载助手（车控、高德多途径点导航、旅行攻略流式生成、新闻流式播报、Skill/MCP 平台、内容安全、实时闲聊），但当前遥测只有“老三段（仲裁/执行/播放）”加一张孤立的导航统计表，**其余核心业务域完全无业务级观测**。
4. **缺少趋势图与异常定位上下文**  
   只有静态窗口聚合值，没有时间序列曲线，无法识别“14:20 发布后异常突刺”还是“某台车全天弱网”；且 URL 不携带筛选态，研发无法把异常视图或某轮 Trace 链接直接发给同事协作。
5. **联调实时流入口断裂**  
   旧版 SSE 实时轮次列表在当前 [App.tsx](../../AutoVoiceServer/telemetry-web/src/App.tsx) 中已失去页面入口，真机/实车联调时缺少“对着手机说一句，控制台秒出双端竞速瀑布流”的高效调试闭环。

---

## 2. 产品重定位与指标体系 v2（PM 视角）

### 2.1 产品定位升级

将 `AUTOVOICE / 遥测` 从单一的“失败轮次计数器”重新定位为：

> **面向车载语音全链路的「可观测性与语音质量决策台」**——同时服务**研发排障（分钟级定位根因）**、**QA 验收（可对账、可回放、可回归）**与**产品/算法迭代（感知延迟、端云收益、版本对比）**。

### 2.2 三类核心用户与核心作业（JTBD）

| 用户角色 | 核心问题（JTBD） | 2.0 目标完成体验 |
|---|---|---|
| **联调 / 值班研发** | 1. 刚刚真机说了一句“导航去深圳北站”，为什么慢了/没执行？<br>2. 过去 1 小时线上异常是不是某个模块或某台车炸了？ | 1. 在 **Live Tail** 锁定设备，秒看**端云并行瀑布流（Waterfall）**，一眼看清竞速谁赢、哪步卡顿、完整 Payload 与诊断录音。<br>2. 在**总览趋势图**看到突刺 → 框选时间段 → 下钻定位根因事件，支持复制 URL 共享。 |
| **测试 / QA 验收** | 1. 本次 Open 版 vs 讯飞版、或新旧分支回归，关键指标有无退化？<br>2. 数据是否完整可信，能否独立对账？ | 1. 使用**固定窗口 + 版本/渠道对比**，所有指标自带分子/分母、样本量与小样本警示。<br>2. 看到明确的**采集完整率（端侧发送 vs 服务端落库）**与独立审计校验。 |
| **产品 / 算法负责人** | 1. 端侧离线能力到底拦截了多少请求、省了多少云端耗时？<br>2. 车控、导航、攻略、新闻、Skill 各业务域谁最影响口碑？ | 1. 查看**路由效率视图**（本地直出率、云端超时兜底率、TTS 缓存命中率与节省耗时）。<br>2. 查看**业务域健康矩阵**与 **EoU→首反馈延迟分层**，直接排定下个迭代优先级。 |

### 2.3 分层指标体系 v2（Metric Dictionary v2）

> [!IMPORTANT]
> **延续 v1 的核心数据纪律**：绝不把“缺失记录”当成功；所有比率必须同时展示分子与分母；小样本（`n < 20`）强制标注；不推不透明的“综合健康分”。

#### Layer 1：北极星与语音交互体验（Interaction Experience）

| 指标 | 定义（口径 v2） | 解决什么决策 |
|---|---|---|
| **有效交互轮次（Turns）** | 按真实 `entry_type` 分层统计（`wake` / `button` / `followup` / `text` / `realtime`），与系统运维事件（握手/重连）彻底隔离 | 区分真实语音请求、追问连续对话与文本调试 |
| **端到端无异常率 & 明确异常率** | 明确异常 = 仲裁双败 ∪ 业务执行失败 ∪ 播放失败 ∪ 链路超时/断线中止；同时单列「未知/缺终态」占比 | 兼顾正向健康度与负面排查入口 |
| **首反馈延迟（TTFR，P50/P95）** | `first_visible_or_audible_mono_ms - eou_mono_ms`（端侧同一单调时钟计算：从用户说完 VAD 尾点到首个可感知反馈：车控生效 / 首字流式输出 / 导航拉起 / TTS 起播） | **车载核心体验北极星**：衡量用户说完话“等多久有反应” |
| **首音延迟（TTFA，P50/P95）** | `tts_play_start_mono_ms - eou_mono_ms`（仅统计有语音播报的轮次，端侧单调时钟） | 衡量听觉响应速度，消除端云时钟偏差与静默期干扰 |
| **非正常打断/未播完率** | `tts_play_interrupted`（区分 `user_barge_in` 主动打断 vs `system_preempted` 异常抢占）与 `pending` 无回执占比 | 识别“播报说一半吞字”或回声自打断（AEC 退化） |

#### Layer 2：链路分段耗时拆解（Latency Breakdown，端侧单调时钟 + 服务端 Span）

将用户等待拆解为可归责到具体模块的 6 个标准段（全部提供 P50 / P95 / P99）：
1. **收音与尾点判停**：`vad_end - vad_start`（仅作语音长度参考，不计入系统延迟）
2. **本地识别与规则**：`local_nlu_done - vad_end`（衡量 FireRed / 讯飞离线速度）
3. **云端上行与 ASR**：`cloud_asr_done - vad_end`（衡量网络 + 网关 ASR）
4. **LLM / Skill / 工具规划**：`llm_done - cloud_asr_done`（细分 `ttft` 首 Token 与 `tool_call_total` 工具调用耗时）
5. **仲裁收敛等待**：`device_arbiter_decided - vad_end`（揭示云端超时窗口、pending 延窗对体验的影响）
6. **TTS 合成与起播**：`tts_play_start - tts_play_request`（按缓存命中 vs 未命中拆开对比）

#### Layer 3：端云协同与成本效率（Routing & Efficiency）

- **仲裁采纳分布**：`cloud_won` / `local_won_priority` / `local_fallback_timeout` / `local_fallback_offline` / `both_failed`
- **云端语义路由分布**：`nlu-traditional`（离线命令池） vs `llm`（大模型） vs `skill/mcp` vs `safety_blocked`
- **端侧 TTS 缓存收益**：请求级缓存命中率（不再是模糊的“轮次级”）+ 缓存命中 vs 未命中的 TTFA 差值（直观看到缓存省了多少 ms）
- **LLM Token / 外部工具调用次数**（若服务端可观测）：为后续成本与限流（如高德 QPS `navigation_wait`）优化提供依据

#### Layer 4：业务域结果矩阵（Domain Outcomes）

将所有业务域纳入统一口径，按 `domain` + `operation_id` 聚合：
- **车控（`climate` / `window` / `vehicle`）**：`applied` / `rejected` / `duplicate` / `failed`
- **导航（`navigation`）**：保留高德规划/发起/搜索/途经点/控制全量操作（同步全部 13 个 `OPERATIONS` 和 11 个 `OUTCOMES`），**并外键关联 `turn_id`** 支持双向跳转；同步展示高德搜索命中率与 QPS 限流等待时长
- **长文本/流式能力（`travel_guide` / `news`）**：首块可见时间（TTFB）、完整生成率、用户中途取消率、流式播报中断率
- **Skill / MCP 与内容安全（`skill` / `safety`）**：工具调用成功率、超时率、安全拦截命中率
- **实时闲聊（`realtime_chat`）**：建连成功率、重连次数、首音延迟、代次丢弃（stale generation）率

#### Layer 5：数据可信度与采集健康（Data Quality & Completeness）

- **端侧采集完整率**：`服务端收到轮次数 / 端侧上报计数器增量（含队列丢弃与发送失败计数）`
- **时序健康度**：`clock_skew_ms`（端云时钟偏移 P95）、`late_event_rate`（封包后迟到事件占比）、`bad_payload_rate`、`missing_terminal_rate`

#### 统一切片维度（Global Dimensions）

所有指标支持按以下标准维度下钻与对比：
`device_id` · `device_model` · `app_flavor (open / iflytek)` · `app_version` · `config_version` · `entry_type (wake / button / followup / text / realtime)` · `domain` · `network_type (wifi / cellular / offline)`

---

## 3. 数据架构与数仓分层重设计（Data Engineer 视角）

### 3.1 端到端数据流架构

保持“**网关同进程轻部署（SQLite）起步，存储抽象与分层模型天然兼容演进到 PostgreSQL / ClickHouse**”的务实原则，核心变化是引入 **Schema 单一真相源 + 端侧可靠缓冲 + Bronze/Silver/Gold 三层物化**：

```mermaid
flowchart TB
    subgraph Client["Android 客户端 (Open / 讯飞)"]
        C1["统一 Telemetry SDK\n(双时钟: monotonic_ms + synced_epoch_ms)"]
        C2["本地环形磁盘队列\n(SQLite/NDJSON, 断网暂存 + 序号 seq + 丢弃计数)"]
        C3["按需诊断录音\n(仅设备诊断窗口激活时上传)"]
        C1 --> C2
    end

    subgraph Server["AutoVoiceServer / tts-server"]
        S1["服务端埋点\n(ASR / 离线池 / LLM / Skill / 导航 / TTS)"]
        S2["统一契约校验 & 脱敏网关\n(/api/v2/telemetry/ingest)"]
        S3["批量写引擎\n(单连接池 + 200ms/100条微批事务)"]
        S1 --> S2
        C2 -->|"gzip 批量上报 + 心跳完整率头"| S2
        C3 -->|"受控上传"| S2
        S2 --> S3
    end

    subgraph Storage["分层存储 (SQLite WAL -> 可无缝切 PG/ClickHouse)"]
        B[("Bronze 原始事件层\nraw_events + raw_audio_meta")]
        SV[("Silver 实体事实层\nturn_facts + domain_operations + sessions")]
        G[("Gold 预聚合指标层\nmetric_rollups_5m (维度 × 指标)")]
        S3 --> B
        S3 -->|"同步/微批增量归并\n(迟到事件仅局部重算该 turn_id)"| SV
        SV -->|"增量更新对应 5m 桶"| G
    end

    subgraph Serve["查询与实时推送服务"]
        Q1["总览与趋势 API\n(直查 Gold + 尾部热桶, <50ms)"]
        Q2["轮次检索 API\n(直查 Silver 索引, 支持分页/多维筛选)"]
        Q3["单轮瀑布流 API\n(按 turn_id 点查 Silver + Bronze, <10ms)"]
        Q4["Live Tail SSE\n(按 device/flavor 过滤推送最新 turn_fact)"]
        G --> Q1
        SV --> Q2
        SV --> Q3
        B --> Q3
        SV --> Q4
    end
```

### 3.2 统一实体层级与关联键（Entity Model）

彻底纠正把 `navigation_operation` 和 `navigation_handshake` 塞进 `rounds` 的历史包袱，建立清晰的四层实体关系：

```mermaid
erDiagram
    SESSIONS ||--o{ TURNS : contains
    TURNS ||--o{ RAW_EVENTS : records
    TURNS ||--o{ DOMAIN_OPERATIONS : triggers
    TURNS ||--o| AUDIO_ASSETS : "optional diagnostic"

    SESSIONS {
        string session_id PK
        string device_id
        string device_model
        string app_flavor
        string app_version
        string config_version
        int64 connected_ms
        int64 disconnected_ms
        int reconnect_count
    }

    TURNS {
        string turn_id PK
        string session_id FK
        string device_id
        string entry_type
        string app_flavor
        string app_version
        int64 start_epoch_ms
        int64 eou_mono_ms
        int32 ttfr_ms
        int32 ttfa_ms
        string primary_failure
        string final_route
        string domain
        string status
        int32 revision
    }

    DOMAIN_OPERATIONS {
        string operation_uid PK
        string turn_id FK
        string device_id
        string domain
        string operation_name
        string outcome
        int32 duration_ms
        int64 finished_epoch_ms
    }

    RAW_EVENTS {
        int64 id PK
        string event_uid UK
        string turn_id FK
        string session_id
        string span_id
        string parent_span_id
        string emitter
        string stage
        string phase
        int64 event_epoch_ms
        int64 device_mono_ms
        int32 duration_ms
        string level
        string result
        string reason
        string payload_json
    }
```

关键设计决策：
- **`turn_id` 唯一贯通**：每一轮用户交互（语音/追问/文本）生成唯一 UUID `turn_id`；导航操作 `DOMAIN_OPERATIONS` 携带外键 `turn_id`（用户手动点击地图触发的非语音操作允许 `turn_id = NULL`，彻底不再污染语音轮次表）。
- **`event_uid` 幂等去重**：端侧每条事件带确定性 `event_uid`（如 `{turn_id}:{emitter}:{seq}`），配合 `UNIQUE(event_uid)`，重试和重放天然幂等，彻底消除重放造成的重复时间线事件。
- **区分 Span 与 Point Event**：
  - 既有事件用 `phase` 区分：`start` / `end` / `point`，并用 `span_id` + `parent_span_id` 关联起止（例如 `vad`、`local_asr`、`cloud_asr`、`llm`、`nav_search`、`tts_synth`、`tts_play`），前端可直接绘制真实的**并行泳道甘特图（Waterfall）**，而不再依赖写死的 `stageOrder` 猜顺序。

### 3.3 统一事件契约（Single Source of Truth）

- 在仓库 `shared/telemetry/` 下建立单一契约文件 **`telemetry-schema.yaml`**（定义所有 `stage`、`phase`、`domain`、`operation`、`outcome`、中文标签、泳道归属、PII 敏感级别与必填字段）。
- 通过轻量构建脚本在编译期生成/校验三端代码：
  - Kotlin（`AutoVoice/common`）
  - Java（`AutoVoiceServer/contracts`）
  - TypeScript（`AutoVoiceServer/telemetry-web`）
- **效果**：从此杜绝“后端加了 `trip_request` 和 `llm_phase`，前端不认识”的三端漂移。

### 3.4 双时钟与真实延迟计算模型

解决跨端时钟偏差与 `spanMs` 口径失真的核心机制：

1. **端内耗时（首选，零漂移）**：客户端所有事件必须附带 `device_mono_ms`（`SystemClock.elapsedRealtime()`）。以下用户感知指标**完全由端侧单调时钟差值计算**：
   - `eou_to_local_nlu_ms = local_nlu_end_mono - vad_end_mono`
   - `eou_to_arbiter_ms = device_arbiter_decided_mono - vad_end_mono`
   - `ttfr_ms = first_feedback_mono - vad_end_mono`（显式文本输入则以 `utterance_start_mono` 为起点）
   - `ttfa_ms = tts_play_start_mono - vad_end_mono`
2. **服务端内部耗时（零漂移）**：服务端各组件（`cloud_asr`、`offline_pool`、`llm`、`navigation_tool`、`tts_synth`）使用 `System.nanoTime()` 计算精确 `duration_ms` 并直接写入事件列，不依赖端云时间相减。
3. **跨端全局瀑布流对齐**：每次 WebSocket 握手记录 `clock_offset_ms` 与 `rtt_ms`；前端瀑布流渲染时，端侧泳道按 `device_mono_ms` 精确定位，云端泳道以网关收到 `audio_end` 与端侧 `vad_end` 对齐（辅以 `clock_offset_ms` 修正），并清晰标注“端云对齐估算误差 ±RTT/2”。

### 3.5 Bronze / Silver / Gold 存储与查询引擎重设计

彻底解决当前 `QualityQueryService` 的性能与一致性瓶颈：

| 层级 | 表名 | 写入方式 | 查询用途与性能目标 |
|---|---|---|---|
| **Bronze 原始层** | `raw_events` | 微批事务追加写（复用单一常驻写入连接，每 100 条或 200ms 一次 `COMMIT`，吞吐提升 20x+），提取核心标量列（`stage, result, reason, duration_ms, device_mono_ms`），**查询不再依赖 `json_extract`**。 | 仅用于**单轮详情点查**（走 `idx_raw_events_turn(turn_id, id)` 索引，`<10ms`）与离线全量审计重算。 |
| **Silver 事实层** | `turn_facts`、`domain_operations`、`sessions` | **事件驱动增量物化**：每批次写入涉及的 `turn_id` 集合，立即在同事务内运行确定性 `TurnFactReducer`（升级自现有 `QualityReducer`），增量更新对应 `turn_facts` 行并递增 `revision`。**迟到事件到来时，只重算那 1 个 `turn_id`**！ | 支撑**轮次检索列表、分页、多维筛选、Live Tail**；彻底告别每次查询扫 7 天 `events` 表！ |
| **Gold 聚合层** | `metric_rollups_5m` | 每次 `turn_facts` 更新（或迟到变更）时，按“旧状态扣减 + 新状态累加”原子更新该轮 `start_bucket_5m` 对应的预聚合桶（按 `bucket × device × flavor × entry_type × domain` 维度存储计数与延迟直方图桶 DDSketch/HdrHistogram 或对数桶）。 | 支撑**总览 KPI、7 天时间趋势图、版本对比**；100 万轮次下总览与趋势查询稳定 `<50ms`。 |

> [!TIP]
> **关于一致性与 409 的优雅替代**：  
> 现有方案为了防止“总览数字和下钻列表对不上”，每次请求都扫全窗算 SHA-256，导致活跃环境下看详情频繁 409。  
> 2.0 改为：**列表页基于游标分页（`(start_epoch_ms, turn_id)`）+ `as_of_cutoff_ms` 窗口封顶**；单轮详情直接点查 `turn_id` 并返回该轮自身的 `revision`，页面顶部以非打断的柔和提示条显示“该窗口有 N 条新数据更新，[点击刷新]”，**不再强行把用户踢回第 1 页**。

### 3.6 采集完整率与数据治理（Completeness & Governance）

1. **采集完整率可观测**：
   - 客户端增加**轻量本地环形缓冲**（如最多保留 500 轮 / 10MB 的 NDJSON 或 SQLite 队列），断网/弱网/退后台时持久化，重连后按批 gzip 补传（带指数退避）。
   - 客户端维护单调递增的 `device_seq` 与 `client_dropped_count`，随每个批次或心跳上报 `telemetry_health`；服务端即可精确计算**端侧丢弃率、传输到达率、入库成功率**。
2. **安全与隐私治理修复**：
   - **修复鉴权越权**：`TelemetryAuthInterceptor` 改为**路径 + 角色白名单映射**，而非仅看 HTTP Method：
     - `ingest` 角色（`accessToken`）：仅允许 `POST /api/v2/telemetry/ingest`、`POST /api/v2/telemetry/audio`
     - `viewer` 角色（只读令牌）：允许总览、趋势、脱敏轮次列表
     - `admin` 角色（`adminToken`）：允许查看授权原文、开启/关闭 `POST/DELETE /api/telemetry/audio/diagnostic`、下载诊断音频
   - **协议与隐私分级**：修复 `wss://` → `https://` 推导；事件字段在 `telemetry-schema.yaml` 中标记隐私等级（`L0 指标标量` / `L1 脱敏摘要` / `L2 原始转写与音频`），落库前在网关侧统一拦截敏感键（复用并强制执行 `TelemetryFields.isSensitiveKey`），并在访问 `L2` 诊断音频时记录审计日志。

---

## 4. 产品信息架构与 UI 交互重设计（PM × UX 视角）

### 4.1 信息架构（Information Architecture）

保留简洁、高信息密度、轻量无重型 UI 框架的工程审美，将页面重组为**统一顶栏 + 4 个高内聚工作台**，**所有筛选状态双向同步至 URL Query**（可收藏、可分享、支持浏览器前进后退）：

```mermaid
flowchart LR
    Top["全局顶栏 (URL 同步)\n时间范围 | 渠道(Open/讯飞) | 版本 | 设备 | 入口 | 实时/冻结"]
    Top --> T1["1. 总览驾驶舱\nOverview"]
    Top --> T2["2. 轮次检索与瀑布流\nTurns & Waterfall"]
    Top --> T3["3. 实时联调台\nLive Tail (SSE)"]
    Top --> T4["4. 业务域与版本对比\nDomains & Releases"]

    T1 -->|"点击异常柱/KPI/趋势突刺"| T2
    T3 -->|"点击任一实时轮次"| T2
    T4 -->|"点击失败导航操作/退化版本"| T2
```

### 4.2 工作台 1：总览驾驶舱（Overview）

解决“一眼判断系统健不健康、趋势有没有恶化、瓶颈在哪一段”：

```text
+-----------------------------------------------------------------------------------+
| AUTOVOICE / 遥测    [总览]  [轮次检索]  [实时联调]  [业务域 & 版本]    状态: 自动更新 ● |
+-----------------------------------------------------------------------------------+
| 渠道: 全部▾  版本: 全部▾  入口: 全部▾  设备: 全部▾  [最近1h][24h*][7d][自定义]  [对比上周期□] |
+-----------------------------------------------------------------------------------+
| [有效轮次]          [明确异常率]          [首反馈 TTFR P95]      [首音 TTFA P95]     |
|  1,428              2.4% (34/1,428)      680 ms (n=1,390)       1,120 ms (n=980)  |
|  语音 1,290 文本 138  较上周期 -0.6%        本地 190ms / 云端 840ms  缓存命中 62%      |
+-----------------------------------------------------------------------------------+
| [吞吐与异常趋势图 (按小时/5分钟)]          | [感知延迟趋势图 (TTFR / TTFA P50 & P95)] |
|   柱状: 轮次量   折线: 明确异常率          |   虚线: P50   实线: P95   标注: 版本发布点 |
+-----------------------------------------------------------------------------------+
| [分段耗时拆解 (P50 / P95 水平条)]         | [异常归因漏斗 & 端云路由分布]              |
|  本地识别+NLU   ████ 110 / 240 ms         |  仲裁双败   12 轮 (35%)  -> [下钻]       |
|  云端 ASR      ███████ 340 / 610 ms      |  执行失败    9 轮 (26%)  -> [下钻]       |
|  LLM / 工具    ██████████ 780 / 1,620 ms |  播报失败    8 轮 (24%)  -> [下钻]       |
|  TTS 合成(未命中) █████ 290 / 540 ms      |  链路超时    5 轮 (15%)  -> [下钻]       |
|  TTS 播放启动   ██ 85 / 170 ms           |  路由: 云端 61% | 本地直出 31% | 兜底 8%  |
+-----------------------------------------------------------------------------------+
| [业务域健康矩阵] 车控 99.1% | 导航 94.2% | 攻略 96.0% | 新闻 98.5% | Skill 93.8%    |
| [数据可信度条]   采集完整率 99.4% (端侧丢弃 8) · 缺终态 11 · 时钟偏移 P95 38ms · 口径 v2 |
+-----------------------------------------------------------------------------------+
```

**交互亮点**：
- 在趋势图上**鼠标框选一段异常突刺区间**，直接联动过滤并一键跳转到「轮次检索」。
- 所有卡片与进度条保持 v1 的**可点击下钻**与**分子/分母显式标注**。

### 4.3 工作台 2：轮次检索与「端云并行瀑布流」详情（Turns Explorer & Waterfall）

解决“从列表快速过滤问题轮次，点开 5 秒看懂端云竞速与耗时根因”：

1. **高级检索栏**：支持按 `turn_id`、识别文本（受权时）、`entry_type`、`domain`、`operation_id`、阶段结果、`primary_failure`、`ttfr_ms` / `ttfa_ms` 区间、`route`（如只看 `cloud_timeout_use_local` 兜底轮）组合过滤。
2. **列表信息升级**：每行直接呈现 `时间` · `入口徽章(唤醒/按钮/追问/文本)` · `设备/渠道(Open/讯飞)` · `识别文本摘要` · `业务域/动作` · `采纳路由` · `三段状态点(仲裁/执行/播放)` · **`TTFR` / `TTFA`**（取代看不懂的封包跨度）。
3. **单轮详情页核心革新 —— 并行泳道瀑布流（Parallel Swimlane Waterfall）**：
   彻底取代一维 `Timeline.tsx` 文本行列表，以 `t = 0 ms (EoU / VAD 尾点)` 为纵轴基准线，按物理执行泳道展示真实并发关系：

```text
轮次 turn-8f2a...   [Open v1.4.2] [唤醒] [车控: window.power_on]   TTFR: 420ms  TTFA: 590ms  [复制链接] [诊断录音 ▶]
识别: 云端「打开车窗。」 | 本地「打开车窗」   命中证据: [device_arbiter: cloud_won] [execute: applied] [tts_play_end: completed]

泳道                  -1400ms        0ms (EoU)      +500ms         +1000ms        +1500ms
------------------------------------------------------------------------------------------
1. 采集与 VAD       [==== VAD 语音段 1440ms ====]|
2. 本地引擎(Open)                                |[ASR 33ms][NLU 12ms] -> 候选入队
3. 云端链路                                      |...[ASR 409ms]...[LLM 968ms]...(超时丢弃)
4. 端云仲裁                                      |..[收本地].........[等待云端]..●[本地兜底胜出 +410ms]
5. 业务执行                                      |                              ●[applied: 打开车窗 +420ms]
6. TTS 与播放                                    |                               ●[缓存命中 2ms][▶播放起播 +590ms === 1200ms]
------------------------------------------------------------------------------------------
* 点击任意色块 -> 右侧/下方展开该 Span 完整结构化 Payload（无 3-key 截断）；导航工具调用复用折叠卡片嵌入第 3/5 泳道。
* 切换按钮：[泳道瀑布流（默认）] | [原始事件表（按接收序/单调序/服务器序）]
```

**为什么这个设计对 AutoVoice 具有决定性价值？**
- 直观回答 [需求.md](../99-archive/sources/需求.md) 中反复困扰研发的“时间线混乱”问题：端云本来就是**并行竞速**的，强行压成一维列表永远会让人困惑“为什么云端仲裁和端云仲裁穿插、为什么本地早就出结果却还在等”；泳道瀑布流把并行结构还原出来，**1 秒看懂竞速逻辑**。

### 4.4 工作台 3：实时联调台（Live Tail）

把已经存在的 SSE 基础设施重新释放给真机开发与测试：
- **一键锁定当前测试设备**（如自己的手机 `deviceId`），支持暂停/恢复滚动、清空屏幕。
- 手机刚说完一句，3 秒内顶部追加一行卡片（显示识别文本、路由、TTFR/TTFA、是否异常），点击直接展开**并行瀑布流**。
- **内嵌受控诊断录音快捷开关**（仅管理员可见）：点击「为当前设备开启 5 分钟诊断录音」，直接调用修复鉴权后的 `POST /api/telemetry/audio/diagnostic`，并显示倒计时与一键关闭，告别手工 `curl`。

### 4.5 工作台 4：业务域专项与版本对比（Domains & Releases）

1. **导航专项（升级现有 `NavigationStats`）**：
   - 自动从 Schema 同步全部 13 类操作与 11 类结果，默认**折叠零值列**（不再 11 列横向撑爆屏幕），突出显示成功率、失败/超时/限流占比与 P50/P95。
   - **支持点击任一失败/超时数字下钻**到关联的 `turn_id` 与高德工具调用详情（`NavigationCall` 卡片）。
   - 同时展示协议握手分布（`navigation_proposal_v1` vs `legacy` vs `declined`）。
2. **其他业务域卡片**：车控（各操作执行分布）、旅行攻略与新闻（流式首块延迟、完成率、中途取消率）、Skill/MCP（按工具名称统计调用量、成功率与 P95）、内容安全（拦截次数与原因分布）。
3. **版本 / 渠道对比视图（Release & Flavor Compare）**：
   - 支持选择两个切片（如 `Open vs 讯飞`，或 `v1.4.1 vs v1.4.2`），并排对比核心指标（异常率、TTFR P50/P95、TTFA P50/P95、本地直出率、缓存命中率）。
   - 遵循 PRD 科学统计要求：每个对比项显式标注**两边样本量 `n1 / n2`、差值 Δ、小样本警示**；若设备或入口构成差异过大，顶部提示“样本分层不可比，仅供描述性参考”。

---

## 5. 分阶段演进路线图（不推倒重来）

建议分 4 个渐进里程碑落地，每阶段都独立可验证、可灰度回退：

| 阶段 | 核心交付 | 数据与产品收益 | 预计改动面 |
|---|---|---|---|
| **Phase 0：止血与契约对齐** | 1. 修复 `TelemetryAuthInterceptor` 路径级鉴权（堵住 `POST /audio/diagnostic` 越权）与 `wss://` 推导。<br>2. 建立 `shared/telemetry/telemetry-schema.yaml`，对齐三端 `stages` 和导航 13 操作/11 结果。<br>3. 端侧上报真实 `entry_type`、`app_flavor`、`app_version`、`config_version`，导航操作携带 `turn_id`。 | 消除安全隐患与三端枚举漂移，补齐最关键的维度切片。 | 极小，完全向后兼容 |
| **Phase 1：Silver 事实层与瀑布流** | 1. 落地 `raw_events` 微批写入 + `event_uid` 幂等去重 + `turn_facts` 增量物化（`TurnFactReducer`），消除单轮详情扫全窗与 409 打断。<br>2. 基于端侧 `device_mono_ms` 计算真实 `TTFR` / `TTFA` 及分段耗时。<br>3. 前端上线**并行泳道瀑布流（Waterfall）** + URL 状态同步。 | **最大体感跃升**：查询性能数量级提升，研发排障效率质变，延迟口径首次对齐用户感知。 | 中等（核心架构升级） |
| **Phase 2：Gold 趋势、完整率与 Live Tail** | 1. 落地 `metric_rollups_5m` 预聚合表，上线总览**趋势图**与**业务域健康矩阵**。<br>2. 端侧增加本地环形磁盘缓冲 + `device_seq` / `dropped_count`，让「采集完整率」可见。<br>3. 上线 **Live Tail 实时联调台** + 管理员诊断录音快捷开关。 | 彻底告别“盲人摸象”与“采集完整率未知”，真机联调闭环打通。 | 中等 |
| **Phase 3：版本对比与规模化演进** | 1. 上线 **Open vs 讯飞 / 版本对比视图**（带样本量与分层校验）。<br>2. 扩展旅行攻略、新闻、Skill/MCP、实时闲聊、内容安全专项埋点与面板。<br>3. 如多实例或高并发到来，将 `TelemetryStore` 接口后置实现无缝切换为 PostgreSQL / ClickHouse（Bronze/Silver/Gold 表结构保持不变）。 | 支撑算法/产品长期数据驱动迭代，并具备生产级水平扩展能力。 | 按需渐进 |

---

## 6. 关键权衡与待拍板决策（供评审确认）

在进入任何实施之前，建议先就以下 4 个产品与数据边界达成一致：

1. **端侧本地缓冲策略**：弱网/断网轮次是否需要本地持久化补传？若开启，建议上限设为「最多 200 轮或 5MB，保留 24 小时，仅 JSON 不缓音频」，以平衡数据完整率与车载/手机存储占用。
2. **Gold 层分位数算法**：在单机 SQLite 阶段，总览趋势图的时间桶 P50/P95 是采用**固定对数直方图桶（如 50ms 粒度，零依赖、误差 <5%）**，还是在 7 天窗口内直接从 `turn_facts`（每轮仅一行，10 万轮也极快）精确计算？
   - *建议*：单机 10 万轮以内时，**直接查 `turn_facts` 算精确分位**（简单可对账），仅对趋势图按桶做预聚合；待规模超过 50 万轮再引入直方图桶。
3. **原始转写与诊断录音的访问边界**：目前 `qualityTranscripts` 强绑定 `server.port == 8090`（[TelemetryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryService.java#L69-L73)）硬编码，2.0 是否改为显式的环境配置项 + `adminToken` RBAC 鉴权 + 访问审计，解除端口耦合？
4. **Live Tail 鉴权方式**：浏览器原生 `EventSource` 不支持自定义 `X-Telemetry-Token` 请求头。若线上通过同源管理代理注入 Header 则无缝支持；若需无代理直连，建议用 `fetch()` 流式读取 SSE（支持自定义 Header），避免把令牌放进 URL。

## 关联设计与适用范围

原始需求分为五组。事件名称和兼容口径以实施契约及机器定义为准，以下各项仍需核对。

| 事项 | 对账要点 |
|---|---|
| TTS | 区分播报请求、缓存检查与命中或未命中、生成结果、开始播放及中断或结束。 |
| VAD | 关联开始与结束标识，核对端云仲裁的轮次归属，区分采集标识和业务准入。 |
| 云端仲裁 | 分别记录命令词与模型候选到达、胜出或丢弃原因，包括超时及旧轮。 |
| 端云仲裁 | 保留本地与云端候选、先后顺序、最终采用结果及原因。 |
| 时间线 | 用同一轮的事件和时钟基准排查重复请求、乱序及重复执行，区分真实重试和重复上报。 |

交叉检查 [实施契约](04-implementation-contract.md)、[黄金样本](05-g2-fixtures.md) 与 [本地验收记录](../qa/telemetry-v2-acceptance.md)。

来源：[AutoVoice](../99-archive/sources/需求.md)

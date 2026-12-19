# Telemetry 2.0 本地验收记录

日期：2026-12-19（Asia/Shanghai）

分支：`codex/telemetry-v2`（基线 `9e3a38af`）

范围：`shared/telemetry`、`tools/telemetry_schema`、`AutoVoiceServer`、`telemetry-web`、`AutoVoice` Android 客户端与独立审计/压测工具。

> 本记录只包含合成 ID/合成设备/合成令牌，不含真实转写、录音、令牌或生产数据。

## 门禁结论

| 门禁 | 结论 | 证据摘要 |
| --- | --- | --- |
| G1 契约与编译 | **PASS** | Schema `--check` 通过（51 stage、13 操作、11 结果）；服务端、Web、Android 单测/构建通过 |
| G2 黄金样本独立对账 | **PASS** | 10 轮、4 个投递阶段；`audit_v2.py` 退出 0，`differenceCount=0`、`snapshotChecked=true` |
| G3 安全与治理 | **PASS（自动化）** | SEC-01..08 由 `TelemetryAuthInterceptorTest`、`TelemetryV2IntegrationTest`、Android token/baseUrl 测试及 `ProductionConfigGuardTest` 覆盖 |
| G4 性能与并发 | **PASS** | 100,000 轮 / 1,500,000 事件 / 7 天 / 180 秒；全部 SLO 达标，0 次 503，0 错误，0 丢轮 |
| G5 真机 E2E | **未执行** | 本机没有装有真实 SDK/模型与可授权麦克风的两台设备；验收清单仍以设计文档 §3.6 为准 |

## G1：契约与编译

- `python -B tools/telemetry_schema/check_or_gen.py --check`：退出 0，`changed=[]`。
- `python -B -m unittest discover -s tools/telemetry_schema -p "test_*.py"`：4 tests OK。
- 服务端验收命令（JDK 21）：
  `.\gradlew.bat :contracts:test :telemetry:test :gateway:test :llm:test :app:test --console=plain`
  → **BUILD SUCCESSFUL**。最终服务端共 714 项测试：712 passed、2 skipped、0 failed；`telemetry` 套件 96 项（94 passed + 环境开关跳过的 `QualityLoadTest`、`TelemetryV2LoadTest`），含 G2 对账、集成、安全、缓存与完整性测试。
- Web：`npm run lint`（ESLint 0 warnings / 0 errors）、`npm run test`（17 files / 74 tests）、`npm run build` 通过；构建产物总计约 92.9 kB gzip（JS 85.14 kB、CSS 7.47 kB、HTML 0.30 kB）。
- Android：`.\gradlew.bat :common:test :engine:android:test :dm:test :tts:test` 通过（74 / 202 / 78 / 22 项）；`.\gradlew.bat :app:assembleOpenDebug :app:assembleIflytekDebug -PuseIflytekStub=true` 通过，两个 Debug APK 均产出。
- Python：`python -B -m unittest discover -s tools/voice_quality -p "test_*.py"` → 36 tests OK（含 G1/G2 与压测工具测试）。

## G2：黄金样本独立对账

测试：`TelemetryV2GoldenAcceptanceTest`（真实 `BatchIngestPipeline` + `TelemetryV2QueryService`，`deliveryAtMs` 作为确定性时钟）。

- 按 `g2.json` 的 4 个 delivery phase 回放：baseline 10 个投递批次 → `g2-03-late` 迟到 1.2s → `g2-04-replay` 重复投递 → `g2-10-bad` 非法延迟/坏载荷。
- 每个阶段对 10 轮的 30 个事实字段逐一断言；原始行数 150 → 151 → 151 → 152；重复投递不改变事实、revision、事件行。
- 导出真实查询响应：`overview.json`、`trends.json`、4 页 `turns-page-*.json`（limit=3）、`navigation.json`、`compare.json` 和 `manifest.json`，并对实时 SQLite 做一致备份。
- `python -B tools/voice_quality/audit_v2.py --db <backup> --export <dir> --expected tools/voice_quality/g2.json --pretty`：

```json
{
  "ok": true,
  "rawEventRows": 152,
  "distinctEventUids": 152,
  "turnCount": 10,
  "storedTurnFactRows": 10,
  "rollupTotalTurns": 10,
  "differenceCount": 0,
  "differences": [],
  "expectedTurnsChecked": 10,
  "snapshotChecked": true
}
```

最终状态：10 轮、3 个明确异常（仲裁/执行/播放各 1）、1 个坏载荷、1 个迟到事件；`SUM(v2_metric_rollups_5m.total_turns) == COUNT(v2_turn_facts) == 10`。

## G3：安全与治理证据

| 编号 | 自动化断言 |
| --- | --- |
| SEC-01 | `TelemetryAuthInterceptorTest` 与 `TelemetryV2IntegrationTest`：access 令牌调用 `POST /api/telemetry/audio/diagnostic` 得 401 |
| SEC-02 | 同一集成测试：access 令牌调用 `GET /api/v2/telemetry/overview` 得 401；viewer 令牌调用 ingest 得 401 |
| SEC-03 | 集成测试：viewer 查询 `/turns/{id}` 得 200 且 `asrCloud="[redacted]"`、事件 text 脱敏；viewer 下载音频得 401 |
| SEC-04 | 集成测试：admin 开启诊断窗口 → 读取 WAV → 关闭窗口均 200；`v2_audio_audit_log` 按序写入 `OPEN_WINDOW:admin`、`READ_AUDIO:admin`、`CLOSE_WINDOW:admin` |
| SEC-05 | 集成测试在 `context.nested.authorization_token` / `context.apiKey` 注入敏感值：查询结果均为 `[blocked]`，`LIKE '%super-secret-value%'` 对原始表计数为 0；合同测试验证递归列表清洗 |
| SEC-06 | 集成测试以编码路径 `GET /api/telemetry/audio/..%2Ftelemetry.db` 得 4xx；`TelemetryServiceTest` 覆盖 `../`、`/` 等非法文件名 |
| SEC-07 | `TelemetryBaseUrlTest` 验证 `wss://host:8443/ws → https://host:8443`；`TelemetryTokenInterceptorTest` 验证非空令牌仅通过 `X-Telemetry-Token` 注入 |
| SEC-08 | `ProductionConfigGuardTest`：production profile 缺 `accessToken` 或 `adminToken` 时启动校验失败 |

补充：`TelemetryAuthInterceptor` 已改为路径 × 角色表（INGEST / VIEWER / ADMIN）；`viewerToken` 未配置回落到 admin；`/api/telemetry/quality/**` 仍仅 admin；无令牌的本地/demo 兼容模式保留。音频窗口在 `TelemetryService` 构造时真实接线（不再只在测试中设置）。

## G4：10 万轮 / 7 天并发压测

命令（隔离随机端口与临时 SQLite；`VOICE_QUALITY_LOAD=1` 触发，`telemetry` 测试 JVM 堆设为 2g）：

```powershell
$env:VOICE_QUALITY_LOAD = '1'
Push-Location AutoVoiceServer
.\gradlew.bat :telemetry:test --tests "*TelemetryV2LoadTest" --rerun-tasks --console=plain
Pop-Location
```

数据：预置 100,000 轮 / 1,500,000 事件（6 天跨度，位于 7 天窗口内）。压测 180 秒：10 轮/秒写入、5% 迟到事件（约 1.2s 后补发）、4 个并发读者循环、1 个可见性轮询器；共 1,876 次 ingest（1,800 轮基线 + 76 迟到包）。

| 指标 | 实测 P95 / 实测值 | SLO | 结果 |
| --- | --- | --- | --- |
| ingest 响应 P95 | **5.005 ms** | ≤20 ms | PASS |
| 写入可见延迟 P95 | **241.416 ms** | ≤1000 ms | PASS |
| overview P95 | **11.777 ms** | ≤150 ms | PASS |
| trends P95 | **19.263 ms** | ≤80 ms | PASS |
| turns（游标分页+复合筛选）P95 | **30.969 ms** | ≤120 ms | PASS |
| turns/{id} 瀑布流详情 P95 | **12.166 ms** | ≤40 ms | PASS |
| SQLITE_BUSY / 503 | **0** | 0 | PASS |
| 请求错误 | **0** | 0 | PASS |
| 未解释丢轮 | **0** | 0 | PASS |
| 批量语料接受与可见 | **100,000 / 100,000** | 100000 | PASS |

汇总：overview 33,039 次、trends 14,294 次、turns 7,731 次、detail 29,996 次、可见性轮询 9,575 次全部成功；`visibilityObservedBaseline=1800`、`visibilityObservedLate=76`、`lostTurns=0`。`load_v2.py` 输出 `RESULT: PASS`。

实现备注（压测中发现并修复）：

1. 队列同时按事件总数封顶 8192（不只是按 envelope 数封顶），超出即返回 503，避免大信封导致测试/服务进程大量堆占用；HTTP 大客户端应按 503 退避重试。
2. 客户端 `device_seq` 使用正区间 `[n,n]` 的包含式语义；心跳、迟到事件和导航级 envelope 发送 `[0,0]`，不虚增采集完整率分母。
3. overview/trends 使用带事实版本令牌的短时缓存：100,000 轮 7 天窗口下冷查询仍较慢（首次约 3.2s，趋势约 0.67s），持续写入时由后台单飞刷新并提供上一精确快照，写入静默 450ms 后下一次请求同步刷新。该缓存仅在窗口 ≥5000 个事实且持续写入时启用；小窗口、G2 对账与普通测试均同步精确计算。
4. 只读查询池仍为 4 个并发连接；当短暂超出时等待最多 2 秒而不是立即 503，因此并发轮询不会产生误报。

## G5：尚需真机执行的清单

未在本机执行的原因：真机 E2E 需要两台设备（小麦 Open 的 `com.autovoice.app.open` 与小麦讯飞的 `com.autovoice.app`）、真实 SDK/离线模型、可用地图与云端服务，以及人工授权麦克风/录音。实现已准备的 Code 侧入口包括：真实 `entryType`（wake/button/followup/text/realtime）、`appFlavor/appVersion/configVersion`、`first_feedback`、barge-in 类型、导航 turnId 关联、离线磁盘缓冲与诊断窗口控制。真机测试须按设计文档 §3.6 执行并逐项记录。

另行说明（不阻塞 G1–G4 自动化，但应作为后续增强）：

- 上游业务模块的深度专项埋点目前覆盖通用事件与既有埋点（如 ASR、LLM、导航、TTS、execute、first_feedback）；`skill_call`/`safety_block` 等常量级埋点以及攻略/新闻/实时闲聊的专用业务指标未逐一接入所有模块，当前“业务域 & 版本”页的其他业务域卡片展示 `/overview` 的通用 domain 健康聚合（总量、异常、TTFR/TTFA P95），完整的逐工具/流式专项统计留待后续埋点补齐。
- 本地压测是 Windows 单机回环结果，不等同于 Linux 生产部署容量测试；正式灰度前建议在部署环境重复 G4 并记录主机资源。

## 复现命令（仓库根目录，PowerShell）

```powershell
python -B tools/telemetry_schema/check_or_gen.py --check
python -B -m unittest discover -s tools/telemetry_schema -p "test_*.py"
python -B -m unittest discover -s tools/voice_quality -p "test_*.py"

$env:JAVA_HOME = 'C:\Users\Neo\.jdks\openjdk-21.0.2'
$env:Path = "$env:JAVA_HOME\bin;" + $env:Path
Push-Location AutoVoiceServer
.\gradlew.bat :contracts:test :telemetry:test :gateway:test :llm:test :app:test --console=plain
$env:VOICE_QUALITY_LOAD = '1'
.\gradlew.bat :telemetry:test --tests "*TelemetryV2LoadTest" --rerun-tasks --console=plain
Remove-Item Env:VOICE_QUALITY_LOAD
Pop-Location

Push-Location AutoVoiceServer/telemetry-web
npm run lint
npm run test
npm run build
Pop-Location
```

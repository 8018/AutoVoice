# S01–S06 本地封板实施计划

起点 codex/turn-lifecycle@25dd2dec，比较 dev@7e1401c2。第 4 轮复核确认原 [R 验收](../../../qa/turnrc.md) 遗漏了兼容入口、嵌套请求及版本分叉。原测试数据保留，原整体封板判断撤回，以本计划验收为准。遵循[验收册](acceptance.md)、[撤权边界](seal.md)和[取消决定](../../../decisions/turn-computation-cancellation.md)。本轮不重开 T17、R02、R04，不变更默认开关、协议、生产阈值或发布环境。不自动改写已迁移的历史生效数据。

## 批次 turns

由当前总控登记并集成，使用 codex/turns- 加看板 ID，独立工作树。架构决策极高，执行中级。每卡先核对基线、在库外保留红测和负对照，提交永久回归及最小实现。交接必须有 SHA、复跑命令、结果、失败及未验项。禁止外部调用、推送、合入 dev 或发版。

| 顺序 | 看板 | 所有权与依赖 |
|---|---|---|
| 1 并行 | s01、s02、s34、s05、s06a | 同计划提交起步。s01 独占匿名入口，s02 独占地图链和 Provider 的位置逻辑，各用独立测试类。s34 同一负责人先确定快照再绑定来源，两个验收面不可拆交。s06a 只做预算用例。 |
| 2 串行 | 总控 | 核验架构决定、改动职责、反例及正常对照。仅在 gate 通过且 ready SHA 与干净工作树一致时按项保留祖先合并。检查相互影响，再冻结实现 SHA。 |
| 3 统一验证 | s06、sfull、scompat、sload | 只从同一冻结提交启动，各自只提交 docs/qa/turns-看板ID.md。先跑 T14 定向与常规负载；端云全量、兼容、逐项复验可并行。两后端 IO-07 在其余重构建退出后串行。 |
| 4 封板 | 总控 | 从原始结果重核，登记每项 SHA。仅报告可后置，代码或测试改变则重新冻结复验。 |

## S01　P1　匿名录音被取代后禁止重获执行权限

GatewayTurnCoordinator 的 audio_end 与文本准入、GatewayConnection.AnonymousSnapshot、OnlineSpeechProvider 兼容入口。正式取代已成立后，匿名批量快照仅可用于受限的冻结上下文观察，不能通过默认开放的 process 启动业务。禁止用旧键重新寻找授权。兼容观察默认安全，不能把空 sink 当成撤权。保留有效录音正常路径。

用真实网关及 Hybrid 配受控 ASR、模型，先开始只有 segmentId 的录音，准入新文本，再迟到 audio_end，最后发送“继续”。旧内容分别为“陪我聊聊天”和“查天气”。覆盖显式 ID、带或不带结束标识、重复结束、断连、纯批量及流启动失败回退。VoiceGatewayHandlerTest 的冻结位置断言与 CaptureLifecycleTest 必须保持。取代后旧轮模型、工具、业务输出、旅行和会话写入为零，下一轮恰好走一次正确路由。验证没有重新占槽、误撤销或跨接新录音。

## S02　P1　位置与地点请求逐阶段授权

沿 Classic / Hybrid、LocationContextEnricher、BusinessBackendConfig、LocationContextService、注册表、NavigationCapability、AmapRoutePreview、PlaceSearch、DeepSeekPlaceSearch 透传原 StageGate。保证生产装配和真实适配器不丢失许可。每个出队、转换、逆编码、搜索、提取、重试和退避后发送前独立取权。不得在许可锁内做 I/O。StageGate.Revoked 穿透一般错误与降级处理。保持局部超时、无位置与普通上游异常的原处理。

双后端测试覆盖占满四线程后排队、WGS84 转换中、第二次请求前、DeepSeek 搜索返回前。用回环 HTTP 或精确计数的网络边界，先确认原操作失权再放行。显式取消、有效取代、断连、截止后新增请求、旧回问和状态写入为零，已启动请求允许收尾，截止最多一次兜底，新轮成功、队列和任务释放。覆盖无位置、非 WGS84、默认高德、DeepSeek 正常搜索和提取各一次。保留 R01 原有 ProviderAuthority、仲裁落败、并行读与非撤权超时对照。

## S03 与 S04　P1 / P2　同一负责人交付

S03 在 skill-manager 的 StudioRelease、StudioStore、SkillPlatformMigrator、SkillManifestCompiler 和 SkillPlatformService 追踪 studio_active。初始版本只能来自可验证的实际生效规则。校验与编译均指定正确的目标 revision，禁止按 latestSkill 提升新草稿。兼容多份审核历史、剥离示例、版本重排与回滚。不能唯一还原时明确阻断。保留合法草稿供后续候选使用。

- SkillPlatformV1Test 或独立 SQLite 测试分别构造日期 v1 / 天气 v3、天气 v1 / 新指令 v3、冲突 v1 / 合法 v3、合法 v1 / 歧义 v3、无新草稿。验证同 ID 的文本、绑定和实际生效版本，只有非法生效版阻断初始切换。覆盖回滚、无关草稿、示例差异和重复迁移。检查 activeManifest、runtimePlatformConfig、预览、评估、实际路由及可见工具一致，错误草稿不能发布。
- S04 先检查原 binding 的 source、sourceRevision、工具名、连接 scope 与 configured_at 对应关系，再显式映射到平台工具版本。缺失、版本失效、连接已更新目录未刷新、同名换源分别有诊断。绑定 1 / 目录 2 及 configured_at 失效不得授权，合法 1/1 和 2/2 可映射至不同编号。失效 active 阻断，孤立失效草稿仅阻断自身。重复执行不得扩权或漂移。回归 DOM-02 与模块边界。

## S05　P3　本轮必交

以 MeterIT 的同步点限定 tools/qa/turn-lifecycle/meter/audit.mjs 和测试的断言。独立破坏 Classic STOP 自然结束的 modelDone 晚于 workerReleased 五秒、queue-2 完成等于 submitted、工具控制组进入及取消前已完成，各自返回非零且定位行和字段。核对同候选重复 RECEIVED / LOST；保留原消费清零、取消却输出两项负例。不可强制主动取消后的 HTTP 和 worker 统一先后，不混淆早期 NLU 与提交、不同消费者和两个后端。原始 63 项及 54 格复算不变，统一候选新采事件通过。

## S06　预算补证与统一封板

s06a 仅改 agent-loop 测试。ExecutionBudgetTest 将 300 ms 内工具未进入与已进入后中断分开，计时外准备夹具，确定性屏障证明进入和退出；两条路径都确保工作结束后实际断言后续操作及写入为零，前一断言失败不能短路证据。保留冷启动、AgentLoopTest、JaCoCo、原预算与断言，单跑和可证明方法时间重叠的并发跑均通过。禁止用关闭插桩或拉长预算替代。

1. s06 复验 S01–S05 所有反例和正常对照、预算组与原 R01 关键路径、工具实采和历史数据。按 [逐卡模板](../../../qa/turnrc-r07.md) 保留零写、次数及授权记录。
2. sfull 参照 [全量](../../../qa/turnrc-full.md) 跑两后端全模块、覆盖率、模块边界、协议录制与篡改、共享工具、Android 双渠道单测、lint、APK 与各 82 项回放。标明桩与非桩、哈希和跳过条件。
3. scompat 参照 [兼容](../../../qa/turnrc-compat.md) 复验 ledger 16、故障注入 10 项拒绝、compat 52 项含 20 个预期旧行为、矩阵替换拒绝及 smoke/pool。旧端云固定 ea83ea0c。
4. sload 参照 [负载](../../../qa/turnrc-load.md) 复验 load 8、缺项拒绝、堆与预算 27 项、JFR、队列、连接回收与 120240 条延迟样本。按原验收册 p95/p99 增量不超过 20/50 ms。
5. 本地封板要求所有必测断言和负例通过，无未解释失败、跳过必测项或新增核心回归。看板全部 INCLUDED，工作树干净，报告与受测代码一致。Open 非桩原生库、外部语料、历史数据核查、真实 LAB、REL-02、真实上游、远端 CI、自动部署、灰度回退及 T23 授权独立列示；不将本机结果视为发布许可。

[本轮总控验收记录](../../../qa/turns.md)

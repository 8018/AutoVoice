# R01–R07 本地封板实施计划

起点 `codex/turn-lifecycle@09e07ae2`，比较基线 `dev@7e1401c2`。本轮只关闭复核 F01–F05。沿用 [核心封板](seal.md)、[验收册](acceptance.md) 和 [取消决定](../../../decisions/turn-computation-cancellation.md)。不实施 T17，不变更普通落败策略，不改协议和默认开关，不推送、不合 dev、不发布。

## 依赖与交接

总控维护 turnrc 批次。任务使用 codex/turnrc- 加小写任务号，独立工作树。中级执行，跨层授权及 R06 触发判断由极高思考独立决策。R01–R05 同基线并行，含 R05。R03 先交真实证据。若证明错误范围可生效，R06 从包含 R03 的提交出发，先红后绿。否则在 R06 登记不改生产的判据和证据。其他任务无需等待 R06。总控核对差异、负例、测试与登记 SHA 后逐一串行合并，禁止从工作目录拼装候选。

每项提交测试、实现及必要的本项说明，报告基线和结果 SHA、重现命令、原始日志路径、失败与未验项。测试使用本机受控上游、隔离数据库和动作接收器。不得修改旧证据、放宽阈值、跳过失败用例或用模拟值填真实设备结果。意外问题按是否直接违反下列断言判断，其他发现只登记。

## R01 · P1　正式撤权后禁止新阶段

- 归属 AutoVoiceServer 的 gateway、speech-classic、混合后端、模型接口、llm、agent-loop 和实际工具执行入口。沿 GatewayTurnCoordinator、OperationSink、ClassicOnlineSpeechProvider、DeepSeekLlmProvider、AgentLoop 跟踪精确操作实例。显式传递可原子取得的阶段启动权，异步出队时再取得，避免布尔检查与执行分离。锁内不做远端调用。不按会话键或线程复用授权。更新取消 ADR 说明边界。
- ProviderAuthorityTest 及模型/工具用例用屏障扣住 ASR、首个 HTTP、已排队未执行的工具、工具后下一次请求。以真实网关和回环 HTTP 对照取消、有效取代、断连、超时，区分正式撤权与单纯停止等待。首个 HTTP 返回工具指令前撤权，修前 Classic 为 1 次工具、2 次 HTTP、0 旧回复。
- 双后端撤权先赢则后续启动、旧回复及会话写入为零，新轮只完成一次，任务与票最终归零。正常对照 1/2/1。已启动写入保留收尾，共享消费者、正常落败、stopWaiting 和仲裁兜底按既有约定。回归 ProviderAuthority、SegmentPipeline、RaceArbiter、模型关闭与预算。

## R02 · P2　途中编辑恢复

- AutoVoice app 的 InTripEditing、MainViewModel.commitEdit、NavigationRuntime。将当前提交的一次性归属判定与地图提交授权分开。使用提交票、版本、行程、预览身份。只恢复仍安全的未确认修改，不复用授权。生产回调可抽出直接共测。
- Open 和 Iflytek 各跑进度新鲜/过期 × 地点核验成功/失败。28 秒确认加站，2.1 秒后返回，同一行程跨过 30 秒进度界限。过期时 SDK 零调用，有且仅有一次反馈，刷新后可重新预览和确认，最终一次提交。
- 覆盖迟到、重复回调、换行程、新草稿、相同路线驶过站点、确认失效。不得覆盖新状态或恢复旧执行权。运行编辑器、导航运行时及 TripEditPolicy 回归。

## R03 · P2　真实迁移同源验证

- 只改 skill-manager 等相关测试与本项证据。SkillPlatformV1Test 使用 SQLite 和可验证的连接、工具版本，走 SkillPlatformMigrator、SkillManifestCompiler、SkillPlatformEvaluation、运行时实际路由。禁止用另建技能替代迁移产物。
- 天气绑定 maps_weather 且含“日期”、纯日期、多工具歧义、无效绑定分别建库。记录迁移问题码、技能 ID、版本及清单摘要，比较候选、预览、评估、运行的范围、原因、顺序与追问上下文。证明幂等。若收到 409 必须查出具体原因并有合法对照，单一 409 不足以下结论。
- 若发现错误可生效，保留可运行的反例和观测结果，明确交接 R06，不将错误值固化成长期期望。证据不足继续补 R03。

## R04 · P2　优先级防漂移

- shared/generate-operations.mjs、verify-operations-consistency.mjs、Messages.kt、DeviceCandidate 及其测试。精确匹配 domain 和 intent，独立保留槽位安全校验。生成器与测试期望不能共用同一错误来源。
- 实跑 Kotlin 真值表，覆盖 13 项、跨域同名、未知组合、空和非空槽。隔离副本分别篡改导航、车窗的 && 为 || 或等效放宽，CI 对应任务必须逐一失败。空槽 navigation.navigate 不可转为即时 action。
- 连续生成两次无差异，OPS 全过，业务 11、端优先 4、云优先 6、枚举顺序、导航隔离和云端空槽规则保持。不得通过删掉辅助函数而漏验其实际行为。

## R05 · P3　本轮必交

- tools/qa/turn-lifecycle/meter/audit.mjs 及测试，依据 MeterIT 逐后端和事件校验消费、授权、future、输出、HTTP、时序。保留合法差异。禁止重写历史样本。
- 分别令 Classic CONSUMER 消费为零、Hybrid CANCELLED 保留失败 HTTP 却允许输出且成功产生命令。两次都应返回非零并定位字段和事件。回验原 63 项事件和 54 格样本，异常则重查相关结论，禁止从失用时间推算生产收益。

## R06 · 条件任务

极高思考依据 R03 的同源证据裁定。仅错误范围能静默生效时修改 SkillPlatformMigrator 范围选择或阻断不可消歧的迁移，保留可验证的既有明确范围，禁止单纯调整关键词先后。以 R03 反例先红后绿，验证合法天气及日期、冲突原因、重复迁移、清单和真实路由，重跑 DOM-02。无需修改时记录判据及覆盖，禁止顺带重构。

## R07 · 统一候选与封板

冻结 R01–R05 及 R06 结论所在 SHA 后启动。沿用 [上轮本地 T22](../../../qa/turnpost.md) 的执行入口。先验证 T14，再并行 full、compat、load 三组，负载采样避开重构建争用。各组只写 docs/qa/turnrc-对应组名.md。R07 在相同 SHA 核对每个 R 项、汇总报告和证据。报告提交不改变被测代码，若代码改变重冻结复验。

1. full 按 turnpost-full 跑 Classic、Omni 全量测试和构建、Open 与 Iflytek 单测、lint、APK、模块边界、OPS、真实 handler 与导航冻结回放。记录包哈希、开关与环境。AgentLoopTest 和 ExecutionBudgetTest 单跑与并发复跑，核实写入断言，保留首跑失败。
2. compat 按 turnpost-compat 重跑双后端账本、故障注入、老新协议矩阵，16/16、10 项注入全拒、52/52，已知旧行为单列。load 按 turnpost-load 重跑 8 项、负例、堆、线程、队列、延迟和资源回收，遵守验收册原阈值。记录证据与 SHA 对应关系。
3. 总控封板需要每项断言和负例通过、无未解释失败、无新增明确功能回归或核心约束违反、全部交接 SHA 在本地集成历史内、工作树干净。不得以历史报告替代本轮执行。
4. 单列真实 LAB、REL-02 设备矩阵、Open 非桩依赖、真实上游、远端 CI、灰度回退及 T23 授权。缺少外部条件阻断对应发布，不把本地封板称为生产签收。不修改外部环境。

[总控验收记录与最终被测版本](../../../qa/turnrc.md)

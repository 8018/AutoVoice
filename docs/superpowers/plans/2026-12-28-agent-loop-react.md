# AutoVoice AgentLoop 增强现有 ReAct 实施方案

> **执行说明**　后续进入开发阶段时，使用 `superpowers:executing-plans` 或 `superpowers:subagent-driven-development` 逐项实施。复选框供执行者记录进度。

**目标**　让助手根据工具回包补齐用户明确提出的问题，在一次发话内完成有依据的答复，保留简单指令的响应速度。

**架构**　保留同一个 AgentLoop。技能层限制工具范围，业务适配器核验事实和缺口，网关与端侧继续决定交付和采用。

**技术栈**　Java 21、Gradle、JUnit、MockWebServer、MCP、Kotlin/JVM。

**依据**　[第二版架构方案](../../03-architecture/agent-loop-orchestration-proposal.md) · [验收标准与证据表](../../qa/agent-loop-react-acceptance.md) · `dev` 基线 `6f2754c5` · 2026-12-28 · **待实施**

## 全局约束

- 仅在受管 `llm` 业务请求试点。不开独立 Planner、DAG、跨轮任务存储、新网关消息或新 DM 任务槽。
- 每个请求只有一份快照和租约，最多 2 个只读技能、每批 2 个调用、全请求 4 次实际工具尝试。按绑定后的参数去重。纠正机会 1 次，明确暂时性错误的重试机会 1 次。重试也占总次数。
- 保留 7 轮模型上限和末轮禁用工具。网关、执行及工具预算取有效最小值。默认 15 秒仲裁超时和 20 秒工具循环预算均不得重置。
- 只允许一个最终业务候选。`pending` 至多一次。不得在模型侧产生车控、导航、播放等副作用。撤销、硬超时、安全拦截不进入补查逻辑。
- 保持[仓库模块边界](../../../AGENTS.md)。仅在现有模块内扩展，`:contracts` 不放业务状态。当前文档不改变源码、运行配置或协议。
- 下文为建议的文件、方法和测试名。未勾选项均未交付。各批先完成测试再启用，禁止同时打开全部能力做第一次验证。

## 评审重点

1. 无标点语音、否定和引语不能因关键词重叠扩大工具权限，归 T06。
2. 跨午夜、缺日期或两城不同指标不能生成确定结论，归 T02。
3. 异步回包乱序、重复 ID 和未执行调用不能污染下一轮消息，归 T03。
4. 排队耗尽时间或旧轮失效时不能再开始一次付费尝试，归 T04。
5. 评测包装、旧客户端及同会话短答不能绕过授权或重复播报，归 T05、T09。

## 1. 批次与合入顺序

| 阶段 | 任务及依赖 | 可独立交付的结果 | 启用条件 |
|---|---|---|---|
| P0 | T01 | 固定输入、基线、对照和报告格式 | 可重放，既有行为有记录 |
| P1 | T02、T03、T04 依赖 T01，三者完成后接 T05 | 天气单技能能核验、补查、诚实降级 | T09 按 P1 验收，先旁路后生效 |
| P2 | T06 依赖 T05，T07 依赖 T06 | 日期与天气独立双查询 | T09 按 P2 验收，确有复问收益才放量 |
| P3 | T08 依赖 T07 | 按已验证的星期决定是否查天气 | T09 按 P3 验收，条件错误调用为零 |
| 每次放量前 | T09 随 P1、P2、P3 分别执行 | 双后端、端侧、回退和效果证据 | 任一硬性断言失败即停在上一阶段 |

建议每个 T 编号独立评审。T02 至 T04 可以在接口约定后分别开发，预留扩展默认关闭。T09 的测试应随对应阶段合入。允许只上线 P1，P2 和 P3 的开关独立控制。

建议由服务端技能维护者负责 T02、T06，模型与循环维护者负责 T03、T05、T07、T08，网关维护者负责 T04。测试人员维护 T01 的对照集并牵头 T09，端侧维护者复核 DM 采用、任务版本与播报。每个任务交付时附上对应的用例编号、测试结果和开关状态。

## 2. 文件分工与接口

服务端主源码路径为 `AutoVoiceServer/<模块>/src/main/java/com/autovoice/server/<包>/`，测试将 `main` 换成 `test`。下表和任务中的文件名均相对此路径，`+` 表示计划新增。接口只在进程内传递。

| 任务 | 模块 / 包 | 文件与职责 |
|---|---|---|
| T01 | `app / evaluation` | `+ReactBaselineTest.java`，固定模型和工具回包。复用 `EvaluationRunner.java`、`EvaluationTrace.java` 的隔离评测入口 |
| T02 | `contracts-tools / contracts/tools`、`skill-mcp / skillmcp` | `ToolExecutor.java`、`McpToolException.java`、`McpToolSession.java` 保存可判定的错误类型。`+ReadEvidence.java` 核验日期和预报 |
| T03 | `agent-loop / agentloop` | `AgentLoop.java` 提供默认兼容的检查点，复用 `RequestToolExecutor.java` 与 `ToolExecutionPolicy.java` 的执行边界 |
| T04 | `contracts / contracts`、`gateway / gateway`、`agent-loop / agentloop` | `StageGate.java`、`GatewayConnection.java` 提供可选剩余时间。`+ContinuationBudget.java` 合并时限和次数 |
| T05 | `contracts-tools / contracts/tools`、`skill-mcp / skillmcp`、`llm / llm` | `+ReadTurn.java`、`ToolExecutor.java` 携带可选请求接口。`+VerifiedReadTurn.java` 管理本次查询。`+ReadTurnAdapter.java`、`DeepSeekLlmProvider.java` 接入循环 |
| T05 | `app / app`、`app / evaluation` | `BusinessToolAssembly.java`、`BusinessBackendConfig.java`、`EvaluationRunner.java`、`EvaluationTrace.java` 统一开关、请求包装和评测时钟 |
| T06 | `skill-mcp / skillmcp` | `+ReadQuestionMatcher.java`、`SkillRequestAssembler.java`、`RequestToolProjector.java`、`McpSkillRegistry.java` 识别组合、保留归属、复查授权。T05 已用后两者传递单技能视图 |
| T07、T08 | `skill-mcp / skillmcp`、`llm / llm` | 复用 T05、T06 的类，分别增加独立查询及条件判断，无新调度器 |
| T09 | `arbitration / arbitration`、`gateway / gateway`、`app / app`、Android | 仅加回归测试。保持生产仲裁、DM、车控、导航和握手原样 |

### 请求内的接口约定

| 提供方 | 约定 | 使用方 |
|---|---|---|
| T02 | `ToolExecutor.ToolFailure.kind()` 返回 `FailureKind`，默认 `UNKNOWN`。`ReadEvidence.inspect(String tool, String boundArgs, String content, Instant anchor)` 返回 `Evidence`，包含核验状态、可用事实、目标日期与缺失原因 | T05 通过 `ErrorFormatter` 提取失败类别，在批次完成后归并成功数据。失败和成功均按调用 ID 对应 |
| T03 | `Adapter.preflight(M message, List<AgentToolCall> calls)` 与 `Adapter.reviewAnswer(M message)` 均返回 `Review<R>`。只允许 `PASS`、`CONTINUE`、`FINISH(reply)`。默认 `PASS` | T05 的 `ReadTurnAdapter` 决定是否继续，`AgentLoop` 独占轮数和退出权 |
| T04 | `StageGate.remainingNanos()` 返回 `OptionalLong`，默认空。`ContinuationBudget.canContinue(long executionLeftNs, OptionalLong gatewayLeftNs, long reserveNs)` 返回布尔值 | T05 在准备下一轮时判断，实际 I/O 仍走原始准入 |
| T05 | `ToolProvider.Request.readTurn()` 返回 `Optional<ReadTurn>`，旧构造器默认空。`ReadTurn.visibleTools()` 返回 `List<FunctionTool>`，`check(List<Call>)` 返回 `Check`，`observe(List<Outcome>)` 和 `reviewAnswer()` 返回 `Decision` | T06 至 T08 扩展同一个 `VerifiedReadTurn`，`:llm` 不导入 `:skill-mcp` |

`Call` 只携带 ID、工具名和已绑定参数。`Check` 给出是否放行及拒绝原因。`Outcome` 增加调用状态和受控结果。`Decision` 只携带下一步、可公开反馈和可选答复。以上均为 `ReadTurn` 的嵌套值类型。租约、授权映射、原始回包与业务状态不写入端云协议。

## 3. 分项实施清单

命令默认在 `AutoVoiceServer/` 执行。各项先固定失败用例，观察失败原因，再实现和复跑。新测试类名在对应模块的测试目录，现有类就地追加。提交步骤只在后续开发任务获得提交授权时执行，按编号保存独立变更，避免夹带其他工作。

### T01 · P0 固定对照组

**交付**　可重复的基线和统计口径，覆盖 B01、A01、A02、A04、A09、A15。由服务端与测试共同维护。

- [ ] 在 `ReactBaselineTest` 建立固定时钟、模拟模型、MCP 回包和调用记录。`routeWithAndWithoutPunctuation` 断言带逗号为 `CLARIFY`，无标点与问号版为 `NONE`，日期和天气的单问分别路由到相应技能。先反转一个期望，确认回放能检出差异，恢复正确期望。
- [ ] 分开保存内置规则与实际受管清单的结果。使用[现有天气夹具](../../qa/skill-platform-v2/umbrella-cases.json)构造完整和缺次日两版。冻结请求集及分层标签，记录每项调用、答复和既有故障。原有错误单独标注，不能写成新功能的正确期望。
- [ ] 执行 `./gradlew :app:test --tests '*ReactBaselineTest' --tests '*PlatformEvaluationParityTest'`。重复两次得到相同的路由、调用顺序和事实结论，耗时单独记录。按验收标准冻结统计样本和时间预算。
- [ ] 保存 T01 基线和报告模板。原始日志留在仓库外，交付记录只引用脱敏摘要与版本。

### T02 · P1 核验数据和失败原因

**交付**　可独立测试的结果解析器，覆盖 A04、A05、A07、B02。依赖 T01。

- [ ] 新增 `ReadEvidenceTest`。`rejectTodayForTomorrow` 要求目标日缺失时 `coverage=MISSING`，`rejectMismatchedMetrics` 要求实况与最高温不能比较，`midnightUsesFrozenAnchor` 要求跨日错位不触发条件。扩展 `McpToolSessionTest` 验证不明异常为 `UNKNOWN`。
- [ ] 执行 `./gradlew :skill-mcp:test --tests '*ReadEvidenceTest' --tests '*McpToolSessionTest'`，确认旧逻辑缺少核验和失败分类。
- [ ] 按第 2 节增加 `inspect`，按已批准的来源、版本选解析器。校验日期偏移、星期、时区、城市和指标。将 `FailureKind` 限定为 `INVALID_ARGUMENT`、`TRANSIENT`、`DENIED`、`UNKNOWN`。只从可信异常类型或错误码识别可重试错误。保留旧异常构造器和原安全拦截。
- [ ] 复跑同一命令，边界用例全绿。保存 T02，暂不改变模型可见内容。

### T03 · P1 增加两个兼容检查点

**交付**　未启用时行为等价的循环扩展，覆盖 A03、A06、A14、B03。依赖 T01。

- [ ] 在 `AgentLoopTest` 添加 `preflightRunsBeforeTerminal`、`directAnswerCanContinueOnce` 和 `lastRoundCannotContinue`。拒绝批次时断言终局钩子和执行器调用数均为 0。扩展 `RequestToolExecutorTest` 验证后发先回时结果仍按原顺序。
- [ ] 执行 `./gradlew :agent-loop:test --tests '*AgentLoopTest' --tests '*RequestToolExecutorTest'`，确认原无调用分支立即结束，不能纠正。
- [ ] 在 `AgentLoop.Adapter` 增加默认方法，`Review<R>` 作为 `AgentLoop` 内部类型。先判预算及禁用工具，再预检，之后才可进 `terminal`。无工具时先审答再 `finish`。`CONTINUE` 必须已经准备好合法的下一轮消息并消耗现有轮数。无余量时返回有依据的答复或沿用终局错误。
- [ ] 同命令全绿并执行 `./gradlew :llm:test --tests '*DeepSeekLlmLoopTest'`。确认默认适配器的调用顺序未变，保存 T03。

### T04 · P1 给后续决策设置硬边界

**交付**　连续决策不会重置时间窗，覆盖 A07、A13、A14、B04。依赖 T01。

- [ ] 新增 `ContinuationBudgetTest` 和扩展 `TurnOutputPermitTest`。`deadlineConsumedInQueue` 模拟出队后余量等于预留值，断言不能继续。`revocationBeforeRetry` 断言撤销后新增付费预约数为 0。
- [ ] 执行 `./gradlew :agent-loop:test --tests '*ContinuationBudgetTest' :gateway:test --tests '*TurnOutputPermitTest'`，先确认无法取得真实网关余量。
- [ ] 由 `GatewayConnection.Operations` 读取已绑定的 `TurnDeadline`，实现可选的剩余时间。`canContinue` 要求有效余量严格大于预留值，另检查模型轮数和工具预算。无网关时间时禁止可选补查和重试，隔离测试显式注入时钟。硬截止由原网关处理。
- [ ] 在 `ContinuationBudget` 增加 `tryBatch(int size)`、`tryCorrection()`、`tryRetry()`，返回布尔值。整批预占名额后仅在实际派发时计尝试数，未执行部分释放。排队后和每次实际付费前重新检查准入，避免重复预约。
- [ ] 复跑前述测试及 `./gradlew :agent-loop:test --tests '*ExecutionBudgetTest'`，验证每次尝试、每轮限额和取消传播，保存 T04。

### T05 · P1 接通单技能天气查询

**交付**　只启用天气核验也可单独运行。依赖 T02、T03、T04。覆盖 A04 至 A07、A11a、A14、B02 至 B05。

- [ ] 新增 `llm` 的 `ReadTurnAdapterTest`，用 MockWebServer 依次返回漏查、补查、再次漏答。`correctOnceThenAnswerKnownFacts` 要求只纠正一次，`sameMissingForecastIsNotFetchedAgain` 要求缺日期时同参只查一次。扩展 `PlatformEvaluationParityTest` 验证评测包装后视图、温度和释放回调仍在。
- [ ] 执行 `./gradlew :llm:test --tests '*ReadTurnAdapterTest' :app:test --tests '*PlatformEvaluationParityTest'`。先复现原有直接结束或丢失请求上下文的问题。
- [ ] 按第 2 节接入 `ReadTurn`。通过 `BusinessToolAssembly` 给生产与隔离评测提供同一策略，给 `RequestToolProjector.open` 传入输入、锚点、快照和限定工具。`EvaluationTrace` 包装请求时保留新字段，旧构造器保持可用。`VerifiedReadTurn` 仅覆盖明确、已授权且有解析器的天气查询。
- [ ] 在 `DeepSeekLlmProvider` 的适配器中按轮更新工具和提示。只在增强路径禁用成功缓存。将绑定参数与错误类型按调用 ID 隔离收集，线程汇合后按原顺序 `observe`。回填一条助手调用消息和每个 ID 一条结果。错误消息仅含受控原因，外部内容不得改变调用范围。
- [ ] 答案充分时按核验字段生成短答。漏答且有预算时只提示缺口一次。缺必要用户信息时追问并关闭请求。保留 `ActionPolicy`、原安全检查和取消传播。旁路模式只比较结果，不改变模型提示、工具选择、缓存或实际 I/O。
- [ ] 复跑原命令及 `./gradlew :llm:test --tests '*DeepSeekLlmBudgetTest' :skill-mcp:test --tests '*DeepSeekRegistryBindingTest'`。保存 T05，执行 T09 的 P1 验收后才允许单技能生效。

### T06 · P2 识别独立问题并隔离授权

**交付**　可预览的组合匹配与逐工具授权，默认不对模型开放。依赖 T05。覆盖 A01、A08、A09、A10、B05。

- [ ] 在 `SkillRoutingPolicyTest` 和 `SkillPlatformAuthorizationTest` 增加 `twoQuestionsWithoutComma`、`quotedOrNegatedInputDoesNotExpandScope`、`duplicateOwnerDenied` 和 `revokeAfterOpen`。单独测来源同名、撤权、版本漂移和动态选择器。
- [ ] 执行 `./gradlew :skill-mcp:test --tests '*SkillRoutingPolicyTest' --tests '*SkillPlatformAuthorizationTest' --tests '*SnapshotLeaseTest'`，确认现有多业务分支尚无组合视图。
- [ ] 新增 `ReadQuestionMatcher.match(String input, SkillRouter.Context context)` 返回 `Optional<Questions>`。只识别原话里能完整定位的日期与天气独立问题。保留 `SkillRouter.Decision` 的原结果供回退，禁止改写文本扩权。条件句先回落，不得误判为独立双查。
- [ ] 在 `SkillRequestAssembler` 按两个范围分别执行现有技能选择与授权校验。在同一租约内按唯一工具名绑定来源、工具、版本、技能、范围及各自的允许集合。由 `RequestToolProjector` 和 `McpSkillRegistry` 逐项检查归属、真实权限、凭证撤销和版本。没有唯一归属或需选择器时不开放组合。
- [ ] 复跑命令，检查失败请求零越权派发、正常请求仅一次获取和释放外层租约。保存 T06，组合执行开关保持关闭。

### T07 · P2 同一请求完成独立双查询

**交付**　能合并两个结果，也能保留一项并单独补另一项。依赖 T06。覆盖 A01、A06、A08、A11、B03、B04。

- [ ] 在 `DeepSeekRegistryBindingTest` 增加 `twoReadsOneReply`、`onlyMissingSkillRemainsVisible`、`partialFailurePreservesDate`。用屏障控制相反回包顺序，断言两个工具的真实参数、次数、后续可见列表和最终候选。
- [ ] 执行 `./gradlew :skill-mcp:test --tests '*DeepSeekRegistryBindingTest' :llm:test --tests '*ReadTurnAdapterTest'`，确认当前 P1 只能覆盖单技能。
- [ ] 在 `VerifiedReadTurn` 保存两项的所求、依据和缺口。`check` 验证整批调用及规范参数后再派发。只有两项均声明只读且可并行才复用原执行器并发，否则串行。预检失败整批零执行，执行中单项失败保留另一项。
- [ ] 首批只查一个时，下轮只开放缺失项。用一个普通 `Reply` 表达全部可核验事实或追问，禁止额外任务、动作和播报。复跑同一组测试并执行 T09 的 P2 验收，保存 T07。

### T08 · P3 按事实开放条件查询

**交付**　只支持明示的星期条件。依赖 T07。覆盖 A02、A03、A08、B02、B04。

- [ ] 在 `SkillRoutingPolicyTest`、`DeepSeekRegistryBindingTest` 添加 `wednesdayOnlyAfterVerifiedDate`、`falseAndUnknownBothSkipWeather`、`prematureBatchExecutesNothing`，分别断言每轮可见工具、实际调用序列和条件未知时的答复。
- [ ] 执行 `./gradlew :skill-mcp:test --tests '*SkillRoutingPolicyTest' --tests '*DeepSeekRegistryBindingTest'`，确认 P2 仍回落条件输入。
- [ ] 在 `Questions` 增加可选 `DayOfWeek` 条件。`VerifiedReadTurn.visibleTools` 首轮仅返回日期，证据满足再只返回天气。`check` 与实际派发前复核同一条件，阻止模型提前发起天气调用。条件假时结束，未知时说明未核实。保留“工作日”等不支持条件的澄清路径。
- [ ] 重跑上述命令及 T09 的 P3 验收。只关条件开关后，独立双问仍生效，条件句恢复原处理。保存 T08。

### T09 · 各阶段复用现有 DM 和仲裁做回归

**交付**　每个启用阶段独立出具通过、阻断或证据不足的结果，覆盖 A10 至 A15、B05、B06。

- [ ] 在 `RaceArbiterTest`、`TurnCompletionTest`、`GatewayTextEndpointTest`、`McpEndToEndGatewayTest` 复现传统优先命令、取消、迟到、文本替换和双业务候选风险。测试先注入第二次交付，确认计数器能捕获重复，随后恢复真实路径。
- [ ] Android 使用 `AutoVoice/engine/src/test/kotlin/com/autovoice/voiceengine/arbiter/OnDeviceRaceArbiterTest.kt`、`AutoVoice/dm/src/test/kotlin/com/autovoice/dm/VoiceBusinessServiceTest.kt` 和同目录 `dialog/TaskCoordinatorTest.kt`。加入 `lateCloudAfterLocalWin`、`queryDoesNotClaimTaskSlot` 和 `shortReplyCannotCrossSession`。检查采用次数、播报次数和任务版本。
- [ ] 按[验收执行清单](../../qa/agent-loop-react-acceptance.md)分别运行双后端、端侧 JVM 与设备回放。单独记录旧客户端、关闭开关、权限失效和故障回退的结果。若失败，回到所属 T 编号修复并重跑，不修改优先级或放宽断言。
- [ ] 每批保存对应测试变更和验收摘要。新能力未通过时关闭本级及依赖它的开关。已运行的读请求不得因降级重新进入原路由执行。

## 4. 开关与回退

建议由应用装配读取下列服务端设置，默认关闭，暂不要求配置中心热更新。配置变化对新的请求生效，撤权和取消仍立即遵循现有机制。

| 建议设置 | 值与依赖 | 关闭后的行为 |
|---|---|---|
| `react.verification` | `off / observe / enforce` | `off` 恢复原请求。`observe` 只旁路记录核验差异，组合一并关闭 |
| `react.independent-reads` | 默认 `false`，要求 `enforce` | 只保留单技能核验，条件自动失效 |
| `react.weekday-condition` | 默认 `false`，要求独立双查已开启 | 恢复条件句原路径，独立双查不变 |

发现越权、动作误触发、重复播报或旧轮输出时，直接关闭全部增强并保留脱敏证据。若只有条件分支异常，关闭条件。若组合增加完成时间或复问且无其他收益，回退至 P1。回退后先跑 A15 和 B06，再跑触发异常的场景。

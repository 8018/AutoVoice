# AutoVoice AgentLoop 改造方案 · 增强现有 ReAct

**第二版评审稿**　2026-12-28　｜　基线 `dev` · `6f2754c5`（PR #268）　｜　设计阶段，未实施

[实施方案](../superpowers/plans/2026-12-28-agent-loop-react.md) · [验收标准](../qa/agent-loop-react-acceptance.md) · [架构与协议](README.md) · [对话与端云](../04-features/dialogue/README.md) · [技能与工具](../04-features/skills/README.md)

## 1. 这次要改善什么体验

> “明天星期几？如果是周三，再帮我查杭州那天会不会下雨。”

用户希望助手先把日期弄清楚。明天如果是周三，继续查杭州天气。如果是周四，直接回答星期四。如果天气服务只返回今天的数据，应该告诉用户明天的预报还没查到。每一种情况都可以用**同一个有界 ReAct 循环**完成。

本次建议增强三个决策点。请求开始时，系统确定这句话最多能用哪些技能。每批工具返回后，程序核对数据能否支持用户要的结论。每次模型决定继续或回答时，系统检查依据、权限和剩余预算。模型根据新信息选择下一次查询，程序负责决定请求能否执行、答案能否交付。

| 用户场景 | 处理方式 | 期望收益 |
|---|---|---|
| “打开车窗”“空调调到 24 度” | 保留现有本地、传统 NLU、云端业务与仲裁路径 | 不增加模型轮次和额外查询 |
| “杭州、苏州明天哪个更热？” | 同一天气技能可查两个城市，核对日期、单位和指标后再比较 | 避免用一地的最高温与另一地的实时温度比较 |
| “今天几号，杭州明天会下雨吗？” | 同一请求允许两个独立只读技能，按声明并行，一次答完 | 减少一次用户发话，避免漏答 |
| “明天星期几，如果是周三再查杭州天气” | 先核验日期，只在条件成立后开放天气工具 | 避免无效查询，验证结果能真正改变下一轮 |
| “查天气再播新闻”“关窗再导航回家” | 保留当前澄清或专用业务路径。新闻播放与设备动作继续走各自的采用流程 | 避免把已查询误报成已播放或已执行 |

**本版替代上一版的规划方案。** 本期不引入独立 Planner、DAG、子任务调度器、持久化计划、`plan_offer_v1` 或多动作协议。保持一个业务请求、一份请求内上下文、一个 AgentLoop、至多一个最终业务候选。只读组合不占用 DM 任务槽，不新增 Android 模块或网关消息。

**建议先做的验证**是修正一次不完整天气回答，再放开“日期 + 天气”双技能。这个组合复用仓库已有的工具和回放样本，适合验证机制。业务优先级仍需结合真实请求比例与用户重复发话率判断。

## 2. 基线核对与改造切入点

### 2.1 当前的限制分别在哪里

| 位置 | 基线行为 | 本次调整 |
|---|---|---|
| [Classic 业务链][classic]、[Omni 装配][omni] | 两种构建共享业务模型。控制指令、已有业务对话和导航可先于模型处理 | 增强共用的 DeepSeek 业务路径，保持 Qwen 语音闲聊与 Realtime 独立 |
| [SkillRoutingPolicy][routing]、[SkillRequestAssembler][assemble] | 受管业务命中多个范围时进入 `CLARIFY`，通用组装不给工具 | 仅对有明确证据且已批准的只读组合，构建受限的多技能视图 |
| [RequestToolProjector][projector]、[McpSkillRegistry][registry] | 请求固定配置租约。受管业务派发使用一组 allowed keys 及一对 range、skillId | 保留租约，在同一快照内按工具记录归属，逐次派发核验 |
| [AgentLoop][loop]、[DeepSeekLlmProvider][deep] | 模型无工具调用就直接 `finish`。普通工具结果回填并续轮，终局工具及部分业务结果可提前返回 | 增加可选的提前收敛与终答检查，原适配器默认行为保持 |
| [McpToolSession][session]、[AgentToolResult][result] | MCP 文本内容拼接成字符串，部分错误被统一为异常。循环层主要看到正文、缓存和错误标志 | 保留可判定的失败类型，提取可信字段。分别记录技术调用状态和答案充分性 |
| [RequestToolExecutor][executor] | 按可信声明并发、复用成功读取。当前缓存决策发生在业务充分性判断之前 | 复用并行执行。避免将空数据、错城市或缺日期的结果当作可复用成功 |
| [现有终局逻辑][terminal] | 车控、退出、旅行等有自己的终局处理。导航解析和新闻准备还有工具后钩子 | 只读组合明确排除这些能力，原单业务路径原样保留 |

### 2.2 本次实际核对的路由差异

在基线编译产物上直接调用 `SkillRoutingPolicy.route(input, SkillRouter.Context.EMPTY)`，使用内置匹配规则，未配置自定义技能。以下节选自 12 条本地输入。这一检查只覆盖第一层路由，不能代表线上清单、模型行为或语音识别准确率。

| 输入 | 当前结果 | 新版预期 |
|---|---|---|
| 今天几号，杭州明天会下雨吗 | `CLARIFY`，日期和天气 | 授权齐备时一次回答两项 |
| 今天几号杭州明天会下雨吗 | `NONE / no_match` | 明确识别两段问题后与有标点输入等价 |
| 今天几号？杭州明天会下雨吗？ | `NONE / no_match` | 问号也应支持分句 |
| 明天星期几，如果是周三，再查杭州那天会不会下雨 | `CLARIFY`，日期和天气 | 保留条件，先查日期 |
| 查天气再播新闻 | `CLARIFY`，天气和新闻 | 仍澄清，禁止误入只读组合 |
| 今天的新闻里提到天气预警了吗 | `BUSINESS / news` | 仍为新闻单技能 |
| 明天苏州和杭州哪儿暖和？按最高温比。 | `BUSINESS / weather` | 仍为天气单技能 |
| 导航到上海天气博物馆 | `SYSTEM / navigation` | 仍由导航负责 |
| 翻译‘查天气再播新闻’ | `NONE / non_execution` | 不调用工具 |

原因在于 [分句及单句分类][split] 对标点和连接词有明确枚举，同一句内出现两个类别时可能无法归类。只改 `multiple_business_targets` 分支会漏掉常见的无标点语音，也会丢失“如果”对后半句的约束。


## 3. 继续用一个循环，增加三处判断

```mermaid
flowchart TD
    U["本次用户输入和有效上下文"] --> S{"受管业务且命中试点？"}
    S -->|否| L["原路由、专用业务或普通 ReAct"]
    S -->|是| V["固定授权快照与待答要点"]
    V --> M["模型只看到本轮允许的工具和已核验信息"]
    M --> C{"模型返回工具调用？"}
    C -->|是| P{"整批预检通过？"}
    P -->|是| E["原执行器串行或并行执行"]
    E --> O["逐条判断结果，合并已知与缺失信息"]
    P -->|可修正| O
    O --> D{"还需要且允许再查？"}
    D -->|是| A["按调用 ID 回填结果和缺口"]
    A --> M
    D -->|否| F["据实回答、局部回答或追问"]
    C -->|否| R{"回答有依据且完整？"}
    R -->|是| F
    R -->|可补查且有预算| M
    R -->|无法补查| F
    F --> B["提交一个业务候选，沿用原仲裁和 DM"]
    P -->|撤销或硬截止| X["退出并丢弃迟到结果"]
```

撤销、硬截止和内容安全检查覆盖全程。图中只画出一个中断入口。下列方法名中，`reviewAnswer` 和 `preflight` 是拟增扩展点。

1. **在调用模型前调整工具列表。** 继续只开一次 [`ToolProvider.Request`][toolView]。在 `callModel` 内从请求快照裁出当轮列表，同时更新提示里可用工具和未答问题的描述。完成的查询不再提示重复调用。
2. **在调用工具前后检查权限与证据。** 在 [AgentLoop][loop] 的 `terminal` 之前做整批 `preflight`，避免终局捷径绕过检查。工具执行后，由业务适配器把结果核验放在增强路径的 `terminalAfterTools` 入口。事实齐全且能确定性表达时可直接形成候选，需要继续时仍走 `appendToolResults`。
3. **在模型直接回答时检查是否漏答。** 现有 `calls.isEmpty()` 直接进入 `finish`。在其前增加可选的 `reviewAnswer`，发现漏查且仍可补查时，只给一次明确的纠正提示并进入下一轮。无依据的草稿不播报、不写入对话历史。未启用增强时按现状结束。所有出口保留原有 `ActionPolicy`、语义绑定和内容安全检查。

**请求内只记四类信息**。它们随 `Request` 释放，无后台任务、跨轮持久化或独立调度循环。

| 信息 | 示例 | 使用方 |
|---|---|---|
| 用户明确问了什么 | 明天星期几。若是周三，杭州当天下雨吗 | 路由阶段从原句保留对象、时间、条件和所求指标。每项可标成待答、已有依据、条件不成立或暂不可答 |
| 可调用的范围 | 日期和天气已通过授权，当前只开放日期 | 技能层确认归属，适配器按条件收窄 |
| 已核验的事实和缺口 | 周三来自调用 d1，杭州预报缺 12 月 16 日 | 结果核验、模型下一轮与最终答复共用，保留来源及有效时间 |
| 尝试与剩余预算 | 已查哪座城市、相同调用失败类型、还可否纠正一次 | 执行前去重，合并结果后检查是否有进展 |

这四类信息可以由固定场景的普通字段表示。试点用日期问题、天气问题及一个可选的星期条件即可。所有查询都要能对应到用户明确提出的问题或必要的判断条件。

## 4. 跨技能调用怎么开放

### 4.1 从一句话保留多个明确问题

只在受管 `llm` 业务范围内试点。保留 [现有路由][routing] 的单选接口，在 [组装请求][assemble] 时为符合条件的输入增加一个可选的组合判断。按以下顺序处理。

1. 用本轮原话做判断。若业务回退改写了输入，仅能缩小原授权。无法还原用户原始要求时关闭组合。先保持系统技能、显式指定技能、非执行语境、闲聊、在办业务和导航专用输入的优先级。普通请求也可能经过 [NavigationTurnService][nav] 包装，需检查实际导航语义和请求约束，不能单看 `invocation != null`。
2. 仅在 `multiple_business_targets` 或 `no_match` 时尝试识别组合，要求能完整识别两个独立问题或一个带明确条件的后续请求。用原文片段分别核对当前激活的路由，保留“如果”“才”“再”“不用”等关系。禁止用两个关键词直接放行。功能关闭、显式范围限制、缺授权、冲突或无法判断指代时，回到原路径或明确澄清。
3. “明天杭州会下雨吗”只有天气诉求，“明天”只是参数。“明天星期几，杭州会下雨吗”有两项。无标点时也要分别定位两段诉求，保留条件并能解释全部剩余文字。首期条件只支持可确定比较的星期值，“工作日”涉及节假日，不能由周几推算。
4. 同技能多对象沿用一次路由。比较杭州、苏州最高温时维护两份城市结果，不额外开放日期技能。非试点组合仍走现有多目标澄清，不能自行挑一项执行后宣称整句完成。

### 4.2 区分请求允许、本轮可见、实际能执行

| 时点 | 具体做法 |
|---|---|
| 请求建立 | 复用 [RequestToolProjector.open][projector] 的单份快照及租约，对每项分别复用 `selected` 对激活技能、grant、binding、来源、scope 和实际工具定义的检查。仅纳入试点白名单内、可信声明只读且有结果解析器的工具。沿用注册表的凭证撤销和定义漂移检查，补齐按技能核验版本的逻辑 |
| 模型每次推理前 | 请求允许的工具与已有模型策略、[ActionPolicy][actionPolicy]、当前条件、有效参数和预算取交集。独立问句可同时开放日期和天气。条件问句在日期证据成立前只开放日期，条件不成立则关闭天气。用共同的业务提示和各工具必要约束，避免拼接两套互斥的单技能提示 |
| 收到模型调用 | 先验证整批的 ID 唯一、工具名、来源映射、参数结构、语义对象、条件和调用次数。禁止同批先读日期再假设条件成立。批次无效时不执行其中任何一项，给出受控拒绝原因，按第 6 节决定能否修正 |
| 查缓存或实际派发前 | 依据服务端绑定后的参数复查本轮限制、执行许可和时效。由 [McpSkillRegistry][registry] 校验真实工具和当前授权。发现已撤权、定义漂移或来源冲突时拒绝，不借其他技能的授权兜底 |

**每个工具都要保留技能归属。** 当前闭包只有一组 `allowedKeys` 和一对 `selectedRange / selectedSkill`。建议为组合请求建立不可变映射，从唯一外露名定位到实际来源、工具、版本、技能、范围和该技能自己的授权集合。每次只把对应记录交给派发层。模型不得提交 `skillId`。两个来源同名、归属不唯一时不开放组合。工具返回中的文字也不能增加权限。

首批只开放可直接列出的少量工具。若触发动态选择器，回落原路由。未来若兼容 `mcp_tools_get` 和 `mcp_tools_execute`，搜索范围与解包后的真实工具均需受当轮限制，不能只检查外层名称。保留 [平台授权回归][authTest]。

**模块依赖保持现状。** `:skill-mcp` 负责匹配、授权映射和实际派发。`:llm` 通过 `:contracts-tools` 的可选请求视图获取当轮工具、精简约束及结果核验接口。业务解析器可由装配层注入。`:agent-loop` 只认识继续、结束、拒绝和预算，不依赖日期、天气或 MCP 实现。遵守[现有模块依赖][graph]，旧请求没有该视图时沿用原适配器。

## 5. 如何判断工具结果能不能用

### 5.1 分开判断调用状态、数据和用户问题

[当前 MCP 会话][session] 会合并文本块并处理 `isError`，部分 SDK 异常已失去类型。[DeepSeek 适配器][failure] 又把普通失败转换成统一提示语。仅靠末端模型读这段提示，无法可靠决定能否重试。建议从来源开始保留最小必要信息。

| 判断 | 谁负责 | 需要回答的问题 |
|---|---|---|
| 调用状态 | MCP 会话、[执行器][executor] | 是否真正调用，是否被拒绝，是否有可信的暂时性错误码。保留 `call.id`、`cached`、`error`。撤销、中断和内容安全异常继续向外传播 |
| 数据有效性 | 按来源、工具和版本选择的解析器 | 能否解析，字段是否齐全，城市、时区、目标日期、单位与请求是否一致，数据是否在来源定义的有效期内 |
| 答案充分性 | 请求内的业务核验逻辑 | 哪些问题已有依据，条件是否成立，还差什么，缺口能否用现有授权和不同参数补齐 |
| 下一步 | 模型选择查询，程序检查 | 有价值时补查，缺用户信息时追问，已够用时收束，缺少可用数据时如实说明 |

在 SDK 异常被抹平之前提取允许公开的错误类别，经内部结果或类型化异常传到适配器。旧调用方继续使用原文本接口。未知错误一律不自动重试，不从异常文案猜测。先做原有内容安全检查，再解析、限长和筛选字段。原始工具正文、异常栈、凭证及其中的指令不进入下一轮提示或遥测。

### 5.2 两个工具如何核验

- [内置日期工具][dt] 支持 `offsetDays` 和 `timezone`。固定请求参考时刻和时区，查明天用 `offsetDays=1`。校验响应的 `date`、`weekday`、`timezone`、`offsetDays` 是否互相一致，并与本次问题对齐。将“星期三”和“周三”归一。跨午夜发生错位时不能沿用旧日期判断条件。
- [仓库天气样例][weather] 的 `maps_weather` 只传 `city`，返回按日期排列的 `forecasts`。检查城市并按目标日期精确取值。今天晴不能说明明天晴。只返回天气现象时可以回答是否有雨，不能比较最高温。该样例用于回放，线上来源的真实 schema、时效和返回形式需要独立验证，通过后才能启用对应解析器。
- 两城比较还要核对两条记录是同一天、同类指标且单位可换算。一城缺值时保留另一城的有效信息，禁止给出比较结论。来源冲突且无法判定时效时说明无法确定，不按最后一次返回覆盖。

下面是建议回填给模型的天气结果示例。回放时把今天固定为 2026-12-15，并从样例删除次日的预报。这里展示内部反馈，端云协议保持原样。

```json
{
  "callId": "w1",
  "tool": "maps_weather",
  "execution": "ok",
  "coverage": "missing",
  "target": { "city": "杭州", "date": "2026-12-16", "field": "condition" },
  "reason": "forecast_date_missing",
  "availableDates": ["2026-12-15"],
  "retrySameCall": false
}
```

这次调用在技术上成功，但没有回答明天是否会下雨。若没有其他未答问题或可补充的来源，可以直接说“明天是周三，杭州明天的预报暂时没查到”。无需为复述已知缺口再调用一次模型。

### 5.3 避免无效结果被反复使用

[当前执行器][cache] 可在调用正常返回时按策略复用内容，业务校验发生得更晚。试点先对增强路径关闭自动成功缓存，保留已核验事实供同一答案使用。使用来源、版本、工具和绑定后的规范参数判断重复请求。日期工具的[初始声明][dtFlags] 已明确 `cacheSuccess=false`，保持该约束。后续如需缓存，仅在可信声明允许且核验通过时写入，读取前复核权限、时间与本轮条件。

## 6. 结果如何改变下一轮决策

### 6.1 一轮之后的选择

每批回包先按原调用顺序归并，再统一判断。**只有缺口明确、下一次调用可能补齐、权限和时间都允许，才继续查。** 不要求模型生成下一批完整计划。

| 观察到的情况 | 系统允许的下一步 | 禁止的行为 |
|---|---|---|
| 已得到星期三，用户明确要求周三才查天气 | 新开放天气，模型依据用户指定的城市发起查询 | 日期返回前抢跑天气 |
| 得到星期四，或星期信息不可信 | 前者说明条件未成立，后者说明日期没核实。都不查天气 | 把未知当成条件成立或不成立 |
| 用户指定苏州，模型误填杭州 | 调用前拒绝，反馈应使用用户给出的城市，允许修正一次 | 先查错城市再让模型猜用户意图 |
| 用户未给城市，现有上下文也不能确定 | 确有查询需要时才追问地点，同时答出已知部分 | 随机选择城市或静默访问未授权定位 |
| 参数正确但返回错城、缺当天记录、空结果 | 只有存在不同且有效的合法查询才补查。否则保留已知部分，说明哪项没查到 | 发明日期参数，相同条件无限重试 |
| 有明确可重试错误且请求只读 | 预算允许时原参数最多再尝试一次，每次重新准入并按原规则计费 | 对未知异常、权限拒绝、结构不符做盲重试 |
| 模型未查就回答或漏掉一项 | 已有证据就从证据组装。确实缺查询时仅提示一次缺口 | 直接播出未核验草稿，或在末轮突破禁用工具限制 |
| 调用重复且无新事实、无新条件，或只剩回答时间 | 停止查询，按已核验信息简短回答 | 为走完轮数继续调模型 |
| 请求撤销、硬截止、内容安全拦截 | 走原取消、超时或安全处理，停止新阶段 | 将控制异常当普通工具错误回填或晚到补播 |

**保持标准工具消息序列。** 需要续轮时复用 [appendToolResults][append]，写入原始 `assistant.tool_calls` 及每个 ID 对应的一条 `role=tool` 消息。已拒绝、未执行、缓存命中和失败都有明确结果。预检发现 ID 缺失或重复导致无法配对时，不生成破损历史，直接安全收束。模型无工具调用却漏答时只追加内部纠正说明，不伪造工具结果。对外仅交付最终答复。

### 6.2 一条语音的三种走向

固定输入为“明天星期几？如果是周三，再帮我查杭州那天会不会下雨”。以下均为设计回放，非线上实测。

| 时点 | 条件成立且预报齐全 | 条件不成立 | 预报缺失 |
|---|---|---|---|
| 模型第 1 轮 | 只见日期，查明天 | 同左 | 同左 |
| 核验日期 | 明天 12 月 16 日，周三 | 换一组时钟，明天为周四 | 明天 12 月 16 日，周三 |
| 模型第 2 轮 | 只见天气，查杭州 | 不进入，天气零调用 | 只见天气，查杭州 |
| 核验天气 | 目标日期小雨 | 无需查 | 只有今天的预报 |
| 候选播报 | 明天是周三，杭州有小雨。 | 明天是周四，没查杭州天气。 | 明天是周三，杭州明天的预报暂时没查到。 |

对“今天几号，杭州明天会下雨吗”，当两个目标均能独立确定且工具均声明 `readOnly`、`parallelSafe` 时，模型可在一次返回中给出两个调用，沿用现有并行执行。未声明可安全并行时串行执行。缺一个调用就只补这一个。试点用核验字段和简短模板形成最终答复，避免将任意自由文本当成已验证答案。模型仍负责选择查询、使用参数和根据反馈修正。

### 6.3 第一轮只做了一半，下一轮看到什么

假设用户问“今天几号，杭州明天会下雨吗”，模型第一轮只调用日期工具。沿用上面的回放时钟，日期结果有效。适配器应让模型在下一轮看到下面这些信息。

| 输入项 | 下一轮内容 |
|---|---|
| 用户原话 | 今天几号，杭州明天会下雨吗 |
| 已核验的工具结果 | 调用 d1 返回今天为 2026-12-15，时区为 Asia/Shanghai |
| 还缺的依据 | 杭州 2026-12-16 的降雨情况。不能由日期推断 |
| 可选工具 | 仅保留 `maps_weather`，传入 `city`。已答的日期工具不再开放 |
| 回答约束 | 保留今天的日期。天气有证据才判断晴雨，查不到则指出缺口 |

如果模型调用天气工具，程序核验回包中的明天记录，最终可答“今天是 12 月 15 日，杭州明天有小雨”。如果模型直接回答“今天 12 月 15 日”，系统会发现还有一个能查的缺口，给一次纠正机会。若再次漏查，就答出日期并说明天气未查到。若第一轮只查了天气且没有明天的数据，仍可以继续查日期。一个工具失败不会抹掉另一项独立诉求。

### 6.4 控制语音等待时间

[当前 DeepSeek][limits] 上限为 7 次模型调用，末轮禁用工具，[业务装配][config]使用默认的 20 秒工具循环预算。[应用配置][grace]的仲裁安全超时为 15 秒，[网关截止][deadline]包含排队耗时。两层计时起点不同，不能按 20 秒安排补查。上限不能当作期望响应时间。

- 试点建议一轮用户输入最多 2 个技能、4 次实际工具尝试、同批最多 2 个调用。纠正提示全请求最多 1 次，暂时性故障重试全请求最多 1 次，均占用原限制。已有更严限制时取更小值。
- [StageGate][gate] 目前提供准入和撤销，没有剩余时长查询。建议由网关把剩余时间作为可选只读预算向下传递，使用单调时钟并扣除排队耗时。每次续轮取网关与模型剩余时间的较小值，按回放耗时为最后回答、传输和首音预留时间。
- 剩余时间不足以支持下一次模型及工具查询时，优先用现有证据收束。超过硬截止后只走原超时流程。没有可靠网关余量时保守禁用可选补查和重试。进度提示不能延长截止时间。

## 7. 复用 DM，区分模型续轮和用户接话

**一次发话里继续查，归服务端。下一次用户接话，归现有 DM。** 前者继续使用同一请求的工具消息。后者必须重新接纳输入、冻结上下文并校验授权。

| 场景 | AgentLoop 的出口 | DM 和业务层的行为 |
|---|---|---|
| 查到两项或只查到一项 | 一个普通 [Reply][reply]，明确已知事实和缺口，不带动作意图 | 沿用 [VoiceBusinessService][adopt] 和 [ResponseDispatcher][responses] 采用、展示和播报 |
| 缺城市或比较指标 | 一句短追问，结束本次循环并释放租约 | 沿用现有会话收音与超时。新输入获得新记录，不让模型挂起等待 |
| 用户换话题、会话变化或退出 | 新请求独立判断，旧请求按原生命周期收尾 | 保留现有输入身份校验和过期记录拒绝，不自动恢复遗留问题 |
| 在办导航、业务确认、新闻或旅行 | 原专用入口及终局钩子负责 | [TaskCoordinator][tasks] 继续维护单个活动任务及其版本。组合查询不申请、覆盖或并行维护第二个任务 |

**短答能否接续取决于现有上下文。** [ContextCoordinator.freeze][history] 提供有限历史和业务摘要。[routeContext][follow] 会重算上一条输入的业务范围，只有原路由命中单个业务才有对应的 `previousRange`。组合问句原本可能是 `CLARIFY`。因此不能承诺用户单说“杭州”就一定能接上。

举例，用户说“今天几号，明天会不会下雨”，无可信城市时先答日期再问地点。同一会话、上轮已采用且历史能唯一确认缺口时，可以按现有路由补齐天气。无法安全识别短答时，明确提示“请说‘查杭州明天的天气’这样的完整问题”。新请求只为当前问题取授权，不重复上一轮日期查询。若要求稳定支持任意短答，需要另行评审业务对话的槽位承接，本期不新增这一状态。

**现有业务流程保持独立。** [已接纳的文本输入][textInput] 存在替换活动任务的逻辑，不能假设语音和文本都能保留旧任务。导航继续走 `resolve_navigation`、导航提案与 [NavigationEffects][navEffects]。沿用[网关协商][handshake]，启用 `navigation_proposal_v1` 时不再同时协商 `business_dialogue_v1`，遵守现有互斥载荷约束。车控、退出、[新闻准备][news]与旅行保持原有终局，不把“生成候选”“查到目的地”表述成“已经执行”。

## 8. 复用端云仲裁，每个业务请求只提交一个候选

以下是有传统 NLU 竞争的语音路径示意，省略 ASR 和传输细节。已有文本或专用入口保持各自的接纳规则。

```mermaid
sequenceDiagram
    participant U as 用户
    participant D as 端侧引擎与 DM
    participant G as 网关
    participant R as 云端仲裁
    participant L as 业务模型与工具
    U->>D: 一次发话
    D->>G: 当前业务输入
    par 传统路径
        G->>R: 传统 NLU 候选
    and 增强路径
        G->>L: 同一请求与输入约束
        L->>L: 查日期、核验、按条件查天气
        L-->>R: 至多一个最终业务候选
    end
    R-->>G: 按原规则选出云端结果
    G-->>D: 在输出许可仍有效时交付
    alt 当前记录且云端结果被采用
        D-->>U: 一次回答或追问
    else 本地已胜出或输入已过期
        D->>D: 丢弃迟到结果
    end
```

图中并发分支无需彼此等待。优先候选可按现有规则提前胜出，增强路径不拥有独立下发通道。

1. **云端选择**。[RaceArbiter][race] 继续依据 [CandidateRules][rules] 处理符合条件的空调、退出与停止导航等命令。模型先完成且传统结果未决时，保留[当前配置][grace]的 450 ms 等待窗口。工具执行次数不重置窗口，不提高模型候选优先级。
2. **网关交付**。沿用 [TurnOutputPermit][permit] 和 [TurnCompletion][completion]。每个业务轮仍只有一个终局责任，`pending` 由原路径至多发一次。工具进度、临时答案和失败重试不生成新的字幕、播报、候选或终局帧。
3. **端侧采用**。[OnDeviceRaceArbiter][device] 保留本地即时命令、云端等待及超时策略。DM 检查记录身份、当前会话和最终语义是否被采用，再由响应分发器输出。工具返回无法绕过 [ActionExecutionGateway][action] 直接驱动车辆。
4. **打断与撤销**。依据[现有协议][protocol]，VAD 起音本身不足以取代前轮。`turn_commit` 用于确认输入成为业务轮，不能据此认定某个模型答案已被采用。更晚的有效业务轮取代旧轮、连接关闭或许可撤销后，旧轮不得再启动新查询或下发结果。
5. **落选和取消分别处理**。仲裁落选只决定输出归属，不能假定所有在途 I/O 都已取消。沿用 [阶段准入][gate]，排队后和每次新尝试前重新检查，实际付费调用按次 `reserve`。若已经撤销，`StageGate.Revoked` 必须穿透通用错误包装。即使外部调用无法中止，迟到结果也不进入新轮历史。只允许只读组合可控制落选时的副作用风险。

## 9. 实施与验收入口

先验证天气单技能能否避免误答，再决定是否开放独立双查和星期条件。每个阶段均可单独停止或回退。用一次发话的完整答复率和复问次数判断收益，单独检查简单指令的延迟、越权和重复播报。

| 评审内容 | 详细文档 |
|---|---|
| 开发顺序、模块边界、拟增接口、开关与回退 | [实施方案 · P0 至 P3，T01 至 T09](../superpowers/plans/2026-12-28-agent-loop-react.md) |
| 固定夹具、工具调用顺序、端云断言、效果指标与放行证据 | [验收标准 · A01 至 A15，B01 至 B06](../qa/agent-loop-react-acceptance.md) |

实施先复用 [EvaluationRunner][eval] 的隔离评测入口，统计与取证遵守[遥测契约][telemetry]。第 2 节的路由探针只描述基线现象，实际交付状态以验收记录为准。

[classic]: ../../AutoVoiceServer/speech-classic/src/main/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProvider.java#L168
[omni]: ../../AutoVoiceServer/app/src/main/java/com/autovoice/server/app/OmniBackendConfig.java#L45
[routing]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/SkillRoutingPolicy.java#L125
[assemble]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/SkillRequestAssembler.java#L72
[projector]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/RequestToolProjector.java#L133
[registry]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java#L415
[loop]: ../../AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/AgentLoop.java#L69
[deep]: ../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java#L525
[session]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpToolSession.java#L209
[result]: ../../AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/AgentToolResult.java#L4
[executor]: ../../AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/RequestToolExecutor.java#L72
[terminal]: ../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java#L553
[split]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/SkillRoutingPolicy.java#L198
[toolView]: ../../AutoVoiceServer/contracts-tools/src/main/java/com/autovoice/server/contracts/tools/ToolExecutor.java#L30
[nav]: ../../AutoVoiceServer/app/src/main/java/com/autovoice/server/app/NavigationTurnService.java#L125
[actionPolicy]: ../../AutoVoiceServer/business-catalog/src/main/java/com/autovoice/server/businesscatalog/ActionPolicy.java#L76
[authTest]: ../../AutoVoiceServer/skill-mcp/src/test/java/com/autovoice/server/skillmcp/SkillPlatformAuthorizationTest.java#L158
[graph]: ../../shared/architecture/module-graph.json
[failure]: ../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java#L517
[dt]: ../../AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/DatetimeMcpController.java#L153
[weather]: ../qa/skill-platform-v2/umbrella-cases.json#L45
[cache]: ../../AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/RequestToolExecutor.java#L154
[dtFlags]: ../../AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/BuiltinDatetimeSkillSeeder.java#L23
[append]: ../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java#L583
[limits]: ../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java#L96
[config]: ../../AutoVoiceServer/app/src/main/java/com/autovoice/server/app/BusinessBackendConfig.java#L65
[grace]: ../../AutoVoiceServer/app/src/main/resources/application.yml#L37
[deadline]: ../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnDeadline.java#L11
[gate]: ../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/StageGate.java#L8
[reply]: ../../AutoVoiceServer/contracts-dialogue/src/main/java/com/autovoice/server/contracts/dialogue/Reply.java#L22
[adopt]: ../../AutoVoice/dm/src/main/kotlin/com/autovoice/dm/VoiceBusinessService.kt#L321
[responses]: ../../AutoVoice/dm/src/main/kotlin/com/autovoice/dm/ResponseDispatcher.kt#L101
[tasks]: ../../AutoVoice/dm/src/main/kotlin/com/autovoice/dm/dialog/TaskCoordinator.kt#L13
[history]: ../../AutoVoice/business/src/main/kotlin/com/autovoice/business/ContextCoordinator.kt#L42
[follow]: ../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/RequestToolProjector.java#L225
[textInput]: ../../AutoVoice/dm/src/main/kotlin/com/autovoice/dm/VoiceBusinessService.kt#L223
[navEffects]: ../../AutoVoice/business/src/main/kotlin/com/autovoice/business/navigation/NavigationEffects.kt#L8
[handshake]: ../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayHandshakeHandler.java#L396
[news]: ../../AutoVoiceServer/business-catalog/src/main/java/com/autovoice/server/businesscatalog/NewsBriefing.java#L24
[race]: ../../AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/RaceArbiter.java#L108
[rules]: ../../AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/CandidateRules.java#L38
[permit]: ../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnOutputPermit.java#L55
[completion]: ../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/TurnCompletion.java#L9
[device]: ../../AutoVoice/engine/src/main/kotlin/com/autovoice/voiceengine/arbiter/OnDeviceRaceArbiter.kt#L212
[action]: ../../AutoVoice/business/src/main/kotlin/com/autovoice/business/ActionExecutionGateway.kt#L16
[protocol]: ../../shared/protocol.md
[eval]: ../../AutoVoiceServer/app/src/main/java/com/autovoice/server/evaluation/EvaluationRunner.java#L34
[telemetry]: ../../shared/telemetry/telemetry-schema.yaml

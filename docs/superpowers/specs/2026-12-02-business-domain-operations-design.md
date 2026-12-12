# 业务域、操作 ID 与多轮确认设计

日期：2026-12-02。状态：供审阅的设计草案，未实施。关联 [DM 与上下文设计](2026-12-02-dm-context-boundaries-design.md) 和 [Engine / DOA 设计](2026-11-23-simulated-doa-design.md)。

## 1. 用户明确的要求

- 业务按域组织，例如空调控制、车窗控制，不以零散导航/车控指令分支作为最终架构。
- 每个具体操作都有操作 ID。
- 本期暂不新增执行前二轮确认流程。普通操作在参数明确且执行条件满足时直接提交；仅危险操作需要二轮确认。框架保留对应策略，危险操作接入时必须具备确认能力方可执行。导航沿用明确选择目的地后执行的既定规则。
- 延续现有边界：Engine 内含语音适配器与仲裁，DM 在外；业务、TTS、通信独立；UI 仅展示并提交用户事件。

以下 ID 编码、数据类型及各具体操作的确认策略是设计提案，未将示例视为已实现能力或用户已确认的产品规则。

## 2. 当前基础与差距

- business-core 已有 BusinessRouter，按 intent.domain 路由；BusinessCommand 只有 turnId 和 Intent。
- AppBusinessHandler 仍集中分支处理 conversation、travel、navigation 和 vehicle；MockVehicleState 在 app 内处理 climate/window，且引用厂商适配器的槽位常量。
- 当前车控模拟明确支持 climate 的 power_on / power_off / set_temperature 和 window 的 power_on / power_off。单窗、开度、风速等不能因为列入未来目录就宣称已支持。
- voice-core/BusinessDialogue.kt 已有 ASK_INFO / SELECT / CONFIRM / EXECUTE / RESULT / ERROR，但 DialogueCommand 的 type 固定为 NAVIGATE，参数固定为 destination；这不是通用域操作契约。
- 部分去重以 turnId 为键。通用操作不能把操作类型 ID 或整个语音 turn 当作每次执行唯一身份；需要独立 invocationId，并保留与 turn 的映射。

## 3. 业务模块结构

```text
DM
 │ Business API：准备、继续交互、授权执行、取消、结果/状态
 ▼
BusinessRuntime
 ├─ DomainRegistry
 ├─ OperationCatalog
 ├─ 参数校验 / 操作可用性 / 执行入口 / 结果归一化
 ├─ ClimateDomain（空调）
 │    ├─ 操作描述与领域策略
 │    └─ ClimateDevicePort
 ├─ WindowDomain（车窗）
 │    ├─ 操作描述与领域策略
 │    └─ WindowDevicePort
 ├─ NavigationDomain（导航）
 │    ├─ 检索、候选、路线、确认策略
 │    └─ NavigationDevicePort
 └─ 后续新增域

DevicePort → 模拟实现 / 真实车机 SDK / 领域远端适配器
领域远端适配器 → 独立通信模块
```

推荐在现有 BusinessRouter 基础上形成域注册表和版本化操作目录。继续在 AppBusinessHandler 增加分支无法满足统一协议；让每个域再拥有一套唤醒/播放/会话状态机会重复 DM。域实现提供领域规则，DM 保持唯一交互和活动任务拥有者。

business-api 定义中立 DTO 与端口，business-core 提供注册/执行基础设施，各域可保留独立模块。具体 Gradle 命名可复用现有工程，不能为目录命名重新引入对 Engine、UI 或厂商包的依赖。

## 4. 域 ID、操作 ID 与执行实例 ID

推荐保留现有域名作为稳定 domainId：climate、window、navigation。operationId 采用全局唯一语义键，例如 climate.set_temperature；不能使用可变枚举序号。若设备协议需要整数编码，维护显式映射，不把 SDK 指令号直接作为跨端业务身份。

| 身份 | 示例 | 含义 |
| --- | --- | --- |
| domainId | climate | 空调域 |
| operationId | climate.set_temperature | 操作类型，所有“设置空调温度”的调用共享此 ID |
| invocationId | 新生成的不透明 ID | 本次操作实例，同一次执行的重传/回执沿用；下一次操作另建 |
| conversationId / requestId | 不透明 ID | 所属连续对话及输入请求，沿用 DM 关联 |
| taskId / revision / expectationId | 不透明任务身份与版本 | 跨轮补槽、选择、确认的归属 |

操作 ID 不因同义说法、端云来源、DOA 或参数值改变。例如“空调调到24度”和“温度设为24度”映射同一个操作 ID；24 与 25 是参数值，不新建操作 ID。

旧 domain + intent 通过确定映射兼容到操作目录；operationId 与 domainId 不一致时拒绝，未知操作或不兼容 schemaVersion 明确返回 UNSUPPORTED。新增定义不能悄悄复用旧 ID 改变语义。

### 操作目录示例

| 域 | operationId | 参数示意 | 当前证据/范围 |
| --- | --- | --- | --- |
| 空调 | climate.power_on | 当前默认空调目标；分区 target 为后续能力 | 现有模拟开关可映射 |
| 空调 | climate.power_off | 同上 | 现有模拟开关可映射 |
| 空调 | climate.set_temperature | temperature、unit；可选目标需按能力声明 | 现有模拟调温可映射，真实范围需设备声明 |
| 车窗 | window.power_on | 当前整体车窗；分窗 target 为后续能力 | 现有模拟开窗可映射 |
| 车窗 | window.power_off | 同上 | 现有模拟关窗可映射 |
| 导航 | navigation.search_destination | query、必要检索上下文 | 既有检索能力需梳理映射，ID 为拟定 |
| 导航 | navigation.start | 已采用目的地/路线引用 | 既有执行能力需梳理映射，必须保留明确选择/确认 |
| 导航 | navigation.cancel | 实际运行目标引用 | 既有取消语义需按执行器支持情况映射 |

以上是目录格式样例，不是完整产品清单。实施前从现有产品需求和各执行器导出完整目录，保留旧用例，不用少量示例代替业务范围。

## 5. 每个操作声明什么

OperationDescriptor 至少包含：

- domainId、operationId、schemaVersion、用途说明。
- 参数 schema：类型、必填、单位、枚举、合法范围、缺失时的处理。范围来源于设备能力/产品定义；不能任意默认温度、目标车窗等执行参数。
- 可用条件：设备是否具备该能力、是否支持查询/执行；模拟支持与真实设备支持分别报告。
- 确认策略：NONE / REQUIRED / CONDITIONAL，条件与策略版本归领域定义；默认行为必须在目录中明确。
- 结果 schema：准备、已接受、已完成、失败及不确定结果如何表达。
- 执行约束：超时、取消能力、幂等/重试语义，以及需要在提交前重新检查的设备事实。
- 可展示反馈：结构化提示与必要领域信息，最终展示和 TTS 调度由 DM 决定。

业务域对“此操作在当前目标/参数下是否需确认”作确定判断。NLU 只提出操作及参数，不能通过 requiresConfirmation=false 跳过领域规则。NONE 仅表示无需额外二轮确认，不绕过参数、设备可用性及 DM 当前会话校验。

DOA 是声源，不等于身份或操作权限。音区默认目标映射如果需要，必须作为显式领域策略配置；不能直接把 doa=1 推断为驾驶员授权或主驾设备目标。

## 6. 准备与执行分离

业务公开端口草图：

```kotlin
interface BusinessService {
    fun describe(): BusinessCatalog
    suspend fun prepare(input: OperationInput, context: BusinessInputContext): BusinessDecision
    suspend fun continueTask(input: BusinessTaskInput, context: BusinessInputContext): BusinessDecision
    suspend fun execute(plan: PreparedOperation, permit: ExecutionPermit): ExecutionResult
    suspend fun cancel(invocationId: String): CancellationResult
}
```

这是职责示意，异步 API 形态及确切类型待计划细化。PreparedOperation/ExecutionPermit 应为受控对象或可验证句柄；普通 UI、NLU payload 不能自行构造 permit 或拿它绕过校验。

prepare/continueTask 可以查询设备状态、检索候选、计算计划，不能产生车窗/空调/导航执行副作用。返回 BusinessDecision：

| 决策 | 含义 | 后续 |
| --- | --- | --- |
| NeedSlots | 参数不全，例如调到多少度 | DM 建任务并补问 |
| NeedSelection | 有多个明确候选，例如目的地 | DM 展示选项，等语音或 UI 选择 |
| NeedConfirmation | 已形成确定操作，需要执行前确认 | DM 发布确认期待，保存待确认计划 |
| Ready | 参数和策略允许提交 | DM 校验归属并授予执行许可 |
| QueryResult | 查询已完成，无执行副作用 | DM 采用结果并反馈 |
| Rejected / Unsupported | 参数错误、状态限制或能力缺失 | DM 收口/澄清，不调用执行器 |

补问、选择、确认是不同语义。“温度多少？”后的“24度”补齐参数，不能自动充当“确定执行吗？”的确认；也不能把所有“好的”都当成对任意操作的执行许可。导航的明确候选选择可按其领域策略满足所需确认，不强加每次选择后再问一次“确定吗”。

## 7. 二轮确认生命周期

领域模块给出确认需求和待确认内容；DM 管理该期待的激活、提示、等待窗口、回答归属、超时和取消。

PendingConfirmation 是不可变快照，至少关联 conversationId、doa/输入作用域、taskId、revision、expectationId、operationId、schemaVersion、invocationId、目标与规范化参数、confirmationPolicyVersion、expiresAt。可以用 planId/fingerprint 绑定内容，但不能只凭文本提示相同就认定是同一操作。

建议流程：

1. 端云 NLU 结果经 Engine 仲裁后交 DM，领域模块准备操作。
2. 需要确认则返回 NeedConfirmation；DM 保存对应快照，展示/播报提示，此时不能执行。
3. 第二轮语义或 UI 确认事件携带任务/期待身份，DM 校验当前对话、音区作用域、版本和期限。
4. 领域策略解释回答：肯定、否定、修改参数、换目标或新操作。只有对原计划的有效肯定才能进入执行授权。
5. 执行入口再次检查计划及策略版本、设备必要条件，原子认领 invocationId。任一实质变化使旧许可失效，重新准备；需要确认的新计划必须重新确认。
6. 设备返回结果作为事件进入 DM，业务实际状态按事实更新，DM 决定反馈。等待回执不等于执行成功。

重要边界：

- “确认”不是一个空调/车窗通用执行 operationId，而是回应当前期待的 DM 事件；领域策略可识别具体回答，但最终绑定只在 DM 采用入口生效。
- 参数/目标修改提升 task revision 并撤销旧 confirmation。确认关全部车窗之后说“只关左前”，不能沿用对全部车窗的许可。
- 切 DOA、结束对话、任务替换、超时使旧确认失效。1→2→1 不恢复原许可。
- 多个语音/点击确认竞争时只允许一次执行提交；命令重复投递返回原执行状态，不再次动作。
- 提交前取消阻止执行；已提交外部动作是否能停止由设备能力决定。取消确认任务不能谎称已经撤销实际动作。
- 抢麦以 DM 校验通过并成功写入执行队列为分界。入队命令固定 operationId、invocationId、目标和参数。抢麦先发生则撤销旧对话的待提交计划；入队先发生则业务继续处理，即使设备尚未收到命令。执行器仍检查设备条件和重复提交，旧对话关闭本身不构成拒绝理由。回执更新实际业务状态，旧轮反馈不进入新区对话。
- 任务等待期间收到新域指令，由 DM 的任务切换策略处理；首版沿用一个活动任务、被新任务替换后旧确认失效。未来任务挂起/恢复是另一个明确能力，不隐式加入。

### 示例（确认策略仅用于说明）

以下仅演示未来某操作被明确定义为危险操作后的交互。示例中的 window.power_off 不代表已被列入危险操作清单：

```text
用户：关闭车窗
Engine → DM：operationId=window.power_off
业务域：参数确定，返回 NeedConfirmation(plan-A)
DM：要关闭车窗吗？               // 尚未执行
用户：确认
DM：确认绑定当前 plan-A 和任务版本
业务执行器：提交 invocation-X
设备回执：SUCCEEDED
DM：车窗已关闭
```

若第二轮说“取消”，计划结束，无执行；若说“改成打开”，旧关闭计划失效，按 window.power_on 的策略重新准备。这些流程对 climate/navigation 等域复用，不在每个域复制对话状态机。

## 8. 执行结果、异步设备与幂等

结果至少区分 ACCEPTED、RUNNING、SUCCEEDED、FAILED、CANCELLED、UNKNOWN/UNCONFIRMED，并携带 invocationId、结果版本及错误信息。重复请求不应把 DUPLICATE 当新的设备执行结果，而应关联原操作状态。

- 以受信调用方归属 + invocationId 防重；同 ID 不同 operation/参数为冲突，不能返回旧成功或执行新内容。
- operationId 是操作类型，不是幂等键；同一个操作可以在不同时间执行多次。
- requestId 是输入身份，也不等于执行身份。未来同一请求产生多个子操作时，每个子操作有独立 invocationId；复合命令需单独定义顺序/失败策略，当前不暗中扩展为并发执行。
- 设备 ACK 丢失或超时后结果为不确定，先通过业务端口查询/核对；不能盲目重发相对调整、切换等非幂等动作。
- 进程内去重不承诺跨重启 exactly-once；真实设备适配时结合设备命令 ID 或必要记录定义恢复，不能仅靠客户端 Map 声称动作只发生一次。

## 9. 与 Engine、DM、UI、通信的连接

- Engine 的 NLU 输出中立 OperationProposal 或可映射的既有 Intent；操作 ID/schema 来自版本化业务契约，不引用某个 ClimateDomain 执行类。未知/不支持操作由业务入口明确拒绝。
- Engine 内仲裁保持既定规则，输出胜出语义；仲裁胜出不授予操作执行许可。确认规则放在业务域，确认生命周期在 DM。
- DM 维护一个活动任务槽和对话上下文，调用业务准备/继续/执行端口；业务域不持有麦克风、TTS 或页面对象。
- UI 统一渲染询问、选项、确认和执行状态，提交带 task/ref/version 的事件。语音与 UI 确认走同一入口，不能 UI 按钮直接调用设备 SDK。
- 业务状态仓库保存实际空调/车窗/导航状态；DM 上下文只引用快照，不复制成另一个可变设备状态源。
- 领域远端适配器使用独立通信模块；通用通信不包含域操作表或确认策略。模拟与真实设备通过同一个 DevicePort 接口替换。
- conversation.exit_dialogue 等控制会话的语义转成 DM 控制事件，不经“未知域 fallback 到车控”处理。

## 10. 版本与迁移设计

先梳理全部现有 domain/intent/slots 与执行效果，形成版本化目录和旧语义映射；不改识别来源分工来冒充新业务能力。将 MockVehicleState 拆成域设备模拟适配，槽位与操作常量移入中立契约，移除业务对 RuleNluProvider 的引用。

现有 NAVIGATE-only DialogueCommand 需演进为带 operationId/schemaVersion 的类型化命令载荷；导航 destination 是该操作的参数，不是所有域的公共必填字段。端云通过版本/能力协商兼容，旧客户端不能收到无法理解的新命令，也不能把通用操作回退成导航。

域目录支持未来能力扩展，但声明支持必须有真实适配器和验收证据。参数范围、分区控制、查询、取消以及各操作是否二轮确认需逐项定义，不由示例默认开启。

## 11. 验收范围（设计用例，未绑定、未执行）

| ID | 类型/场景 | 预期动作与禁止行为 | 证据层 |
| --- | --- | --- | --- |
| BIZ-01 | 正常：空调/车窗/导航按操作 ID 路由 | 命中正确域和操作，公共入口不依赖厂商 | 实际目录/路由/域模块测试 |
| BIZ-02 | 失败：未知 ID、域 ID 不匹配、版本不兼容 | 明确拒绝，设备零调用，不 fallback 到其他动作 | 实际公共 API/适配测试 |
| BIZ-03 | 边界：缺槽、单位错误、越界、不支持目标 | 补问或拒绝；不得猜目标、静默截断参数后执行 | 实际 schema/领域策略测试 |
| BIZ-04 | 正常：NONE / REQUIRED / CONDITIONAL | 只有满足策略才执行，prepare 零执行副作用 | 真实业务准备/执行边界测试 |
| BIZ-05 | 多轮：确认、否定、取消、含糊回答 | 确认绑定当前计划；其他回答不能误执行 | DM + 域实际集成、公共语音/文本 |
| BIZ-06 | 多轮：补槽后仍需确认 | 补槽不是确认；两个阶段不混淆 | 实际 DM/领域策略测试 |
| BIZ-07 | 多轮：确认前改参数或换操作 | 旧计划/许可失效，新计划按策略重新确认 | 实际上下文版本/执行入口测试 |
| BIZ-08 | 边界：语音与点击重复确认 | 至多一次提交；同 invocationId 不同参数明确冲突 | 实际并发/设备端口测试 |
| BIZ-09 | 多轮：切 DOA、超时、任务替换、旧确认晚到 | 旧确认不可执行，切回原区不恢复许可 | Engine/DM/业务真实接线、真机 |
| BIZ-10 | 失败：设备拒绝、ACK 丢失、结果晚到 | 区分接受/成功/不确定，不盲重试、不误播成功 | 实际设备适配故障注入，真机层单列 |
| BIZ-11 | 边界：批准后设备条件或确认策略变化 | 提交前重校验，必要时重新准备/确认 | 实际领域执行入口测试 |
| BIZ-12 | 扩展：注册第二种域及操作 | DM/UI/Engine 无新增厂商或域专用执行分支 | 实际模块编译/集成测试 |

实施前将场景映射到产品 ID 和版本化架构/业务目录，并绑定实际模块观察有意义的失败。保留原有导航语料和基线，依照 AGENTS.md 完成每批离线与 dev 全量门禁；模拟设备结果不等于真实车控验收。当前仅设计，没有宣称新增域能力或二轮确认实现通过。

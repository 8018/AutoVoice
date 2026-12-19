# 导航剩余能力测试规格与绑定计划

> 本页引用的历史快照只用于复核当时的验证范围。

2026-12-02 范围决定：用户取消 I04 账号功能及 I05 多说话人功能。本文对应历史用例保留，不再作为交付阻塞或后续实现任务；设备认证、会话 owner/generation、取消与幂等安全测试不取消。E/H/A 两组继续，见 `../../../superpowers/plans/2026-12-02-navigation-execution-completion.md`。

2026-12-01执行进展：REM1-E02/E03/E04十二项已绑定真实Runtime并完成本地/模拟器及完整dev回归，另补15项Runtime总数中的3项及联网所有权7项；见`2026-12-01-navigation-voice-edit.md`及对应证据。下文其余规格仍为未绑定/未执行，SDK实际行中提交没有完成。

> **For agentic workers:** 本文仅规定后续测试与真实模块绑定。当前完整云端门禁受阻，禁止依据本文开始下一功能批次。恢复门禁后，按已授权执行方式使用 `superpowers:executing-plans` 或 `superpowers:subagent-driven-development`，逐批先绑定测试、观察真实失败，再实现和验证。

**Goal:** 为 E02–E04 语音草稿、E01 绕行代价、H02–H04 补能、A07/A08 属性核验及 I04/I05 身份隔离补齐可审查的测试规格，不扩大原产品范围。

**Architecture:** 沿用 11 月候选展示、明确选择/确认后执行的政策，以及当前轮采用、业务任务版本、连接代次和执行边界再次检查。端侧已有草稿/运行时、服务端地点解析及通用业务 DM 均是待绑定的实际代码；外部输入可替换，不能以参考实现替身代替被测生产模块。

**Tech Stack:** Kotlin/JUnit、Android instrumentation、Java/JUnit、Node QA；受控时钟、显式异步完成信号和公开地点夹具。

**Spec:** [先测试后开发规则](../../../navigation-test-first-plan.md)、[58 项产品清单](../../references/navigation-product-checklist.md)、[当前架构](../../../current-architecture.md)、[任务 DM 架构](../../../dialogue-manager-task-architecture.md)、[版本化产品用例](../../../../tools/qa/navigation-acceptance-cases.mjs)、[架构用例](../../../../tools/qa/navigation-architecture-cases.mjs)。9 月默认就近执行规则已被 11 月规则替代。

## 0. 状态、范围与门禁

日期：2026-11-25；本文规格版本：`navigation-remaining-spec-v1`。

当前协调记录：批次 10 已有离线/模拟器结果，最初 legacy 文本/路线/语音/统计为 53/3/8/3，新业务 9 项诊断也已有结果；最终完整重跑遇高德 `USER_DAILY_QUERY_OVER_LIMIT`。这些既有结果不替代受阻的最终完整门禁。本次只编写本文，不运行云端、不修改生产代码、测试代码、目录或历史结果，也不重新核验上述运行结果。

本文每个新增 ID 均为 **`spec_only / binding_planned / not_run`**，没有 RED/GREEN 证据；编号前缀 `REM1` 仅用于本文，尚未纳入可执行目录或改变当前 suite version。现有生产类及测试类存在不表示新增规格已绑定。未来实现时须追加目录及套件版本，保留所有旧 ID、208 条人工语料和两份冻结云端基线，不能以本文覆盖它们。

### 全局约束

- 当前完整门禁恢复并通过前，只允许规格整理，不开始下一功能实现批次；不能将配额失败改成跳过后通过。
- 候选、草稿、预计代价均不授权导航；明确选择/确认也不能绕过当前 SDK 能力边界。E02–E05 实际提交与 F04 可信停止回执仍未完成。
- 每项分别报告正常、失败、边界、多轮结果。安全拒绝只满足对应拒绝用例，不满足正常路径。
- 地点仅用公开测试地点；用户地址、声音、身份令牌和凭据不写普通日志。测试账户/声源标签为显式夹具，不伪装真实身份。
- 全部失效检查至少覆盖 task、revision、expectation/search ID、trip/path identity、连接或身份 generation 中与该链路相关的字段；不以全局“最新对象”替换捕获的快照。
- 坐标系必须明确；跨系使用既有官方转换，不能二次转换或默认猜测。年龄/精度/TTL 均使用真实配置，不为测试通过修改阈值。
- 普通 `UNKNOWN`、请求 accepted、实际 Started、Arrived、可信 Stopped 分开；没有外部证据的字段不默认填 0/false，不播报成功。
- 每批相关离线、完整 dev text/route/voice/statistics 和新增功能分组独立记录；平均/P95、版本、功能和渠道不能混成一个总通过率。
- 模拟器真实 APK + 替身端口只证明实际控制器行为；供应方内置模拟导航不能替代 GPS 进度、真人插话或驾驶。当前无手机，真人与驾驶不运行。

### 证据层记号

| 层 | 本文含义 | 不可替代的证据 |
| --- | --- | --- |
| O / offline | 实际领域、服务、协议及控制器代码；外部端口可受控注入 | 保存测试全名、代码版本、断言、调用次数及 RED/GREEN 原始结果 |
| C / cloud | dev 实际网关/模型/地图及完整四门禁 | 实际部署 revision、结构化动作、采用/拒绝、服务端证据和渠道耗时 |
| E / emulator | 实际目标/测试 APK、真实 Runtime/存储/生命周期 | 标明 fake SDK 或真实 SDK，记录两 APK 哈希；不是实机验收 |
| D / device | 真实设备、实际 SDK/权限/生命周期 | 当前缺手机，未执行；E 结果不能改写 D 状态 |
| A / acoustic | 真实扬声器/麦克风、声源冲突/插话 | 用户暂停，未执行；合成文件或来源标签不替代 |
| R / driving | 真实活动路线/车辆数据/持续引导 | 用户暂停，未执行；模拟导航不替代 |

表格“Required”写功能证据要求；所有后续实现批次均另须完整四门禁，即使表内某条确定性边界只列 O/E。该原则不因纯本地改动而豁免。

### 重点审查

1. 同名地点与同名重复途经点：不得按名字随意删除/重排；见 REM1-E03-B01、E04-B01。
2. 回答被识别后、执行闭包运行前快照已变：不得按新列表解释旧序号；见 E02-M01、E03-M01、E04-M01。
3. 两次算路虽都成功但不可比较：不得相减制造绕行成本；见 E01-B01/B02。
4. 计算或显示恰在阈值：未知、过期和舍入不能掩盖不达标；见 H02-B01、H03-B01、ATTR-B01。
5. 断线/登出/冲突后迟到确认：不能恢复执行资格或泄露旧用户数据；见 I04-M01、I05-M01。

## 1. 实际模块绑定索引

以下路径均相对仓库根。标注“拟新增”的文件尚不存在，不能据此声称绑定完成。新的测试必须通过所列生产入口观察真实状态/动作；替身只用于 SDK、数据源、网络和时钟。

| 绑定 ID | 现有生产入口 | 测试绑定目标 | 必须观测 |
| --- | --- | --- | --- |
| B-EDIT | `AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/NavigationRuntime.kt` 的 `resolveVoiceCommand`、`addSearchStop`、`removeEditWaypoint`、`moveEditWaypoint`；`AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/navigation/NavigationRouteSession.kt` | 扩展 `AutoVoice/app/src/androidTestOpen/kotlin/com/autovoice/app/navigation/NavigationRuntimeIntegrationTest.kt` 和 `AutoVoice/voice-business/src/test/kotlin/com/autovoice/voicebusiness/navigation/NavigationTripEditTest.kt`；入口回归绑定 `AutoVoice/app/src/test/kotlin/com/autovoice/app/BusinessNavigationExecutionBindingTest.kt` | edit revision、base identity、候选/search ID、trip 顺序；实际 map plan/start/stop/preview 调用次数；同一动作不能从语音和按钮各执行一次 |
| B-DETOUR | `AutoVoice/app/src/amap/kotlin/com/autovoice/app/navigation/AmapNavigationMap.kt` 的 `search`/独立算路，`NavigationRuntime.kt` 的搜索结果采用；`AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/navigation/NavigationMapPort.kt` 的 `MapAlongStop` | 扩展 Runtime instrumentation；拟新增 `AutoVoice/voice-business/src/test/kotlin/com/autovoice/voicebusiness/navigation/NavigationDetourCostTest.kt`；真实供应方探针拟新增 `AutoVoice/app/src/androidTestOpen/kotlin/com/autovoice/app/asr/AmapAlongRouteDetourTest.kt` | 成对请求输入、operation ID、有效进度、未经过 itinerary、比较条件、结果采用与成本；原路线进度及无 start/stop |
| B-ENERGY | `AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/ChargingTripPlanner.java` 和 `NavigationToolFacade.java` 的 `chargingPlan` 入口；`AutoVoice/app/src/main/kotlin/com/autovoice/app/VehicleContextProvider.kt` 的快照 | 扩展 `AutoVoiceServer/skill-mcp/src/test/java/com/autovoice/server/skillmcp/NavigationToolFacadeTest.java`；拟新增同目录 `ChargingTripPlannerTest.java`；拟新增 `AutoVoiceServer/navigation-domain/src/test/java/com/autovoice/server/navigation/ChargingPlanningKernelTest.java`；客户端数据入口拟新增 `AutoVoice/app/src/test/kotlin/com/autovoice/app/VehicleEnergyContextTest.kt` | facade 调用真实生产规划内核而非固定返回；原输入来源/版本/单位、筛选和计算证据、草稿身份、更新失效、0 次提前执行 |
| B-ATTR | `AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/NavigationPlaceConstraintService.java`、`NavigationToolFacade.java`；DM 消费结果的 `AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationBusinessPolicy.java` | 扩展 `NavigationToolFacadeTest.java`、`AutoVoiceServer/navigation-domain/src/test/java/com/autovoice/server/navigation/NavigationBusinessPolicyTest.java`；拟新增 `AutoVoiceServer/skill-mcp/src/test/java/com/autovoice/server/skillmcp/NavigationPlaceConstraintServiceTest.java` | 条件保留、来源/时效、candidate identity、筛选结果、UNKNOWN 原因、候选与待确认命令的一致性 |
| B-IDENTITY | `AutoVoice/app/src/main/kotlin/com/autovoice/app/MainViewModel.kt` 的 `currentUserId` 装配；`AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/navigation/SavedNavigationPlaces.kt`、`SavedNavigationPlaceStore.kt`；`AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/businessdialogue/BusinessDialogueController.kt`；`AutoVoiceServer/business-dialogue/src/main/java/com/autovoice/server/businessdialogue/BusinessTaskStore.java` 的 Connection/open/close/adopt | 扩展 `SavedNavigationConfirmationTest.kt`、`SavedNavigationPlaceStoreTest.kt`、`AutoVoice/app/src/test/kotlin/com/autovoice/app/navigation/SavedNavigationIntegrationTest.kt`、`AutoVoice/voice-business/src/test/kotlin/com/autovoice/voicebusiness/businessdialogue/BusinessDialogueControllerTest.kt`、`AutoVoiceServer/business-dialogue/src/test/java/com/autovoice/server/businessdialogue/BusinessTaskStoreTest.java`、`AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayBusinessDialogueTest.java`；拟新增 app instrumentation `navigation/NavigationIdentityLifecycleTest.kt` | 当前受信身份与 generation、存储分区、待确认/待采用撤销、旧回包不显示/不执行、日志无私有值；认证来源不能由请求自报 |
| B-CONFLICT | 上述 `BusinessDialogueController.kt`、`AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/navigation/AppDialogueManager.kt` 的仲裁/采用与实际执行入口；身份来源当前不存在 | 拟新增 `AutoVoice/voice-business/src/test/kotlin/com/autovoice/voicebusiness/businessdialogue/NavigationSpeakerConflictTest.kt`，并扩展 `BusinessDialogueControllerTest.kt` 与 app 实际入口 instrumentation | 两个显式来源的冲突、澄清期待、确认资格、取消/执行竞争、一次 claim/执行；不把测试来源 ID 当真实说话人识别 |

B-DETOUR 所需比较领域逻辑若拆出，生产位置拟为 `AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/navigation/NavigationDetourCost.kt`；B-ENERGY 纯内核拟为 `AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/ChargingPlanningKernel.java`。二者都必须被上表现有产品入口实际调用；只有新类自身的测试不能证明产品链路完成。不在本文冻结未经实施审查的公共 API，不另外发明车联网、账号或说话人产品。

## 2. E02–E04 语音准备草稿

映射：`NAV2-E02/E03/E04-{N,F,B,M}01`，架构 AR01/AR02/AR16、DM15；这里只补语音到现有草稿的缺口，**不把草稿测试登记为实际修改路线成功**。

夹具：活动 T1 路径 P1，途经 A=北京南站、B=北京西站，终点 C=北京站；沿途 S1 有按序编号的三个公开地点，S2 与 S1 顺序不同。另设同名但不同坐标的 D1/D2、同一地点在行程出现两次，以及空/过期/越界列表。使用真实 `NavigationRuntime` 建立 Started 状态，外部 map 端口计数；不得用自行实现的“编辑参考状态机”代替 Runtime。

| ID / 类别 | 输入及动作 | Expected | Forbidden | Required / 绑定 |
| --- | --- | --- | --- | --- |
| REM1-E02-N01 / normal | T1 搜索 S1 展示编号后说“把第二个加为途经点” | 草稿为 A/B/S1[2]/C（按既有追加语义），保留原终点及坐标系，明确尚未应用；无执行 | 从普通目的地列表取第二项；直接更换终点或启动 | O/E；最终 C/D/A/R；B-EDIT |
| REM1-E02-F01 / failure | 没有活动路线、S1 未返回、查询失败各自输入添加指令 | 不修改草稿/活动状态，明确对应缺项；地图 start/stop/commit 均为 0 | 无结果时默认取第一个或历史地点 | O/E；B-EDIT |
| REM1-E02-B01 / boundary | S1 多个同名候选；输入含否定“不要加第二个”；候选下标 0/超界；草稿达到 `MAX_STOPS` | 同名先澄清；否定不添加；越界/容量拒绝且保留原草稿；选择确认对象可追踪 | 仅匹配“第二个”即添加、静默删旧点腾容量 | O/E；最终 C/D/A；B-EDIT |
| REM1-E02-M01 / multi-turn | `resolveVoiceCommand` 捕获 S1 后替换 S2/更换 T1 路径/取消搜索，再执行旧闭包；语音与按钮同选并发 | 旧动作失效；合法当前选择最多增加一次；不得把旧序号投到 S2 | 读取“最新搜索”解释旧回答；同点重复追加 | O/E；最终 C/D；B-EDIT |
| REM1-E03-N01 / normal | T1 或现有草稿说“不去北京西站了”并按现有确认规则确认对象 | 仅从待修改草稿删除唯一 B，A/C 与顺序保留；原活动 T1 不变 | 删除终点、直接改变活动路线、宣称已改导航 | O/E；最终 C/D/A/R；B-EDIT |
| REM1-E03-F01 / failure | 地点不存在、匹配对象已被删除、准备期间停止请求进入 pending | 给出未找到/已失效/状态不可修改；不产生新草稿 | 删除最接近的名字；在 stopping 状态偷偷编辑 | O/E；B-EDIT |
| REM1-E03-B01 / boundary | 两个同名途经点或同地点重复出现；请求删除终点 C | 前者询问哪一项并绑定具体出现位置/对象与版本；后者要求新终点或明确结束流程，不能作为普通删除 | 名称全量删除；静默提升最后途经点为终点 | O/E；最终 C/D/A；B-EDIT |
| REM1-E03-M01 / multi-turn | 捕获删除 B → 草稿重排/新版本 → 旧确认；删除待确认 → 取消 → 迟到回复 | 旧确认不按原下标删除新对象；取消后无状态复活；重新确认才形成新版本 | 旧 index 指向 A 时仍删除；迟到删除覆盖新草稿 | O/E；最终 C/D；B-EDIT |
| REM1-E04-N01 / normal | 已有 A/B/C，明确“先去北京西站，再去北京南站”，确认后准备草稿 | 草稿 B/A/C，终点不变，保留每个坐标系；不自动按距离排序 | 改成 A/B/C、丢点、执行修改 | O/E；最终 C/D/A/R；B-EDIT |
| REM1-E04-F01 / failure | 输入包含未知点或不能唯一映射的顺序 | 保留原草稿，说明无法确定的对象并澄清 | 猜一个地点补入、把未识别点省略 | O/E；最终 C；B-EDIT |
| REM1-E04-B01 / boundary | 重复名称/重复出现对象、单点行程、移到原位置、企图把终点当途经点排序 | 重复对象先澄清；无变化幂等；终点改变须走明确换终点流程 | 用集合去重、越界移动、静默改变终点 | O/E；B-EDIT |
| REM1-E04-M01 / multi-turn | 捕获 A/B 顺序 → 别的编辑形成新 revision → 旧排序；重排后取消；同一输入重投 | 旧排序拒绝；取消只撤销草稿；同一次有效输入不重复推进版本/副作用 | 旧结果覆盖新版本；取消影响活动行程 | O/E；最终 C/D；B-EDIT |

**先观察的失败:** 当前 `resolveVoiceCommand` 没有上述 add/remove/reorder 入口。测试必须从此入口到真实 Runtime 断言目标草稿，不能仅调用已经可用的按钮方法后宣布语音能力通过。若任何一条实际已通过，保留事实并查清调用路径，不强造失败。

**独立外部阻塞:** 真实 E02–E05 提交需要关联可靠的更新结果及失败保留原引导。现有活动载入拒绝/重算 ID 不可靠、模拟器外部 GPS 无原始 NaviInfo 的记录不变；不能停止再启动。该阻塞不妨碍未来通过 O/E 验证草稿，但不能据此完成产品正常提交项。

## 3. E01 可比独立算路与绕行代价

2026-12-01补充：成本证据采用、补能内核、属性三态/只读消费者已分别绑定生产模块并通过各批完整门禁，见 `tools/qa/navigation-detour-evidence-cases.mjs`、`navigation-energy-kernel-cases.mjs`、`navigation-attribute-evidence-cases.mjs`。这是软件层进展，不改下文供应方、确认执行、身份与设备要求；未绑定/未运行的正常业务层仍不算通过。日常检索现按用户新选择恢复高德。

映射：`NAV2-E01-{N,F,B,M}01`、AR12/AR13/AR19。现状是 `MapAlongStop` 有可空成本字段，生产搜索没有填充；当前 UI 展示未知。

夹具的两次独立算路必须共享捕获的起点（含坐标系、观测时刻/精度）、路线 identity/revision、**尚未经过的途经点及终点顺序**、偏好、交通/供应方可比条件。经停查询只在约定位置加入选定候选，不重复已经驶过的途经点。不以旧全程规划减新剩余规划，也不以直线距离或供应方搜索半径代替代价。缺少未经过站点进度或可比条件时为 UNKNOWN；本文不编造可比时间窗。

| ID / 类别 | 输入及动作 | Expected | Forbidden | Required / 绑定 |
| --- | --- | --- | --- | --- |
| REM1-E01-N01 / normal | 同起点/策略/剩余 B/C；基线 10000m/600s，经停 X 为 11200m/720s；独立结果顺序任意 | 同一配对得到额外 1200m/120s，标明预计和来源；活动 T1 不变；原进度继续 | 将 11200m 标为绕行；将成功算路当修改成功 | O/E；最终 C/D/R；B-DETOUR |
| REM1-E01-F01 / failure | 基线/经停任一即时拒绝、异步失败、空结果、超时、进度不可用 | 保留地点候选并将对应成本标 UNKNOWN/失败原因；有界收口，忽略迟到；无 start/stop | 用另一半结果、缓存旧值或 0 填缺失 | O/E；最终 D/R；B-DETOUR |
| REM1-E01-B01 / boundary | 两个成功结果分别有不同起点、策略、剩余 waypoint、坐标转换状态、供应方交通快照/有效时段 | 逐维检查，不可比即 UNKNOWN，保存可审计原因；只有匹配组合可计算 | “两次都成功”就相减；自行假设供应方时间可比 | O/E；最终 D/R；B-DETOUR |
| REM1-E01-B02 / boundary | 恰好 0 增量、负差值、缺失/负数/溢出字段；同组多方案不明确对应 | 可信同组的 0 可显示 0；异常负差/不可配对保留未知原因，不伪称绕行收益；溢出拒绝 | 一律 clamp 负差到 0、跨方案随便取最短、把缺失当 0 | O/E；B-DETOUR |
| REM1-E01-M01 / multi-turn | S1 成对查询中 T1 换路径/T2 或候选被替换、取消；新 S2 结果先回 | 只当前 search + trip + pair 结果可采用；旧结果不覆盖 S2；重复结果不重复发布 | 基线取 S1、经停取 S2；旧结果给新候选写成本 | O/E；最终 C/D/R；B-DETOUR |

**实际绑定 RED:** 用真实 Runtime 搜索结果要求有来源且可比的非零成本；当前字段空应形成有意义失败。纯差值计算器只补充算术边界，不能替代实际 SDK 调用输入和结果采用测试。真实供应方探针同时记录基线/经停请求及原路线匹配进度；只得到模拟导航进度时单列 simulation，不计 GPS/驾驶。

**外部阻塞:** 当前地图配额；真实路线进度/剩余 itinerary；供应方是否提供足以比较的时间/交通语义尚未核验。不得凭本文认定供应方保证已存在。

## 4. H02–H04 可信输入与纯规划内核

映射：`NAV2-H02/H03/H04-{N,F,B,M}01`。现状 `ChargingTripPlanner.unavailableReason` 仅做拒绝；正常规划尚未实现。

规划输入必须携带可信来源、采样/生效时间、有效期或来源规定的时效、车辆/配置版本、route identity。SOC、可用电池容量、经验证的分段能耗（或可复算模型版本及输入）、接口/功率约束、站点兼容和可用性各自有证据；字段缺失为 UNKNOWN。不能从用户一句“我的车有 50 度电”或模型输出直接取得受信车辆状态，不能把 phone GPS 视作 SOC。没有来源规定的时效上限时不得自定长期有效；先保持能力阻塞。

纯内核是无 I/O 的生产逻辑：使用输入证据计算/过滤并返回可核验草稿或具体未满足条件；不可偷偷调用地图/当前时间、补造能耗曲线、宣称保证可达。测试可以输入明确的合成数据，但结果必须标记测试输入，不能被真实行程采用。还需 facade → 真实内核 → 草稿/确认链路测试才能声称软件已接线。

统一能量夹具：可用容量 50,000Wh，受信 SOC 50%，起始可用能量 25,000Wh；分段能耗直接由测试中的已声明可信输入提供，非距离推算。到达阈值 20%=10,000Wh。两段经站消耗 20,000Wh 和 10,000Wh，站点补入 15,000Wh 时最终 10,000Wh；必须同时检查到站前剩余非负、容量上限和每一段可达。没有充电曲线/实际功率证据不估算充电时长。固定时钟和来源配置分别测有效期前、等于、超过边界，包含未来时间及版本不一致。

| ID / 类别 | 输入及动作 | Expected | Forbidden | Required / 绑定 |
| --- | --- | --- | --- | --- |
| REM1-H02-N01 / normal | 有活动剩余路线、车辆接口/功率约束、候选兼容证据和有效时刻；请求顺路适配快充 | 仅保留可核验顺路且兼容候选，展示来源/时刻；仍等明确选择；空闲状态单独标记 | 名字含“快充”即视为适配；保证有空桩或自动选站 | O/C/E；最终 D/R；B-ENERGY |
| REM1-H02-F01 / failure | 路线、车型接口、兼容记录任一缺失/来源失败 | 说明具体缺项；不能产生“已适配”结果；正常用例仍未实现/失败 | 用普通附近充电站结果冒充成功 | O/C/E；B-ENERGY |
| REM1-H02-B01 / boundary | 兼容但桩态过期/未知；接口冲突；功率恰好约束边界；伪造采样来源 | 分开兼容与当前可用判断；过期不保证可用，约束按源字段精确核对，来源不可信拒绝 | 用历史空闲当实时；UNKNOWN=0空闲或true兼容 | O/C；最终 D/R；B-ENERGY |
| REM1-H02-M01 / multi-turn | 车辆接口配置或路线变化 → 旧筛选完成 → 选择旧项 | 旧候选/待确认失效，按新配置重筛；无执行 | 只改说明文字却保留旧兼容命令 | O/C/E；最终 D；B-ENERGY |
| REM1-H03-N01 / normal | 统一能量夹具请求到达至少20%；直达能耗不足以满足，经受信站补15,000Wh可满足 | 逐段计算给出10,000Wh/20%到达草稿，展示SOC/能耗/补能假设及来源，待确认 | 仅检查终点不检查到站前耗尽；生成后立即执行 | O/C/E；最终 D/R；B-ENERGY |
| REM1-H03-F01 / failure | SOC、容量、能耗、兼容站任一缺失或输入错误（NaN、单位不符、能量为负、源失败） | 明确未满足项，不返回可达声明；有效旧槽位可保留，执行资格不保留 | 默用固定续航、线性距离能耗或默认满电 | O/C；B-ENERGY |
| REM1-H03-B01 / boundary | 25,000Wh起始，直达耗15,000Wh/15,001Wh；SOC/能耗在有效期边界，未来采样；充电后超过容量 | 前者20%满足、后者19.998%不满足，不因显示舍入通过；时效按真实配置；不可行补能拒绝 | 四舍五入到20%；接受未来/过期数据；凭无限电池计算 | O；最终 C/D/R；B-ENERGY |
| REM1-H03-M01 / multi-turn | 草稿后 SOC/模型版本/车辆配置/终点改变，旧确认或异步计算随后到达 | 原草稿失效，用新证据重算并重新确认，旧输入可追溯但不可执行 | 保留旧到达保证；旧回复覆盖新任务 | O/C/E；最终 D/R；B-ENERGY |
| REM1-H04-N01 / normal | H03证据齐全，受信休息设施及明确停留约束；“中间充一次电，再休息一下” | 产生有序可修改草稿，区分充电与休息节点，展示未核验项及已知约束；确认后也须当前执行能力允许 | 自动执行、编造餐饮/卫生间或充电时长 | O/C/E；最终 D/R；B-ENERGY |
| REM1-H04-F01 / failure | 休息设施/停留约束或补能证据无法核验 | 标注缺项并保留未完成草稿，无“全部满足”承诺 | 换成无来源地点；拒绝边界算组合规划通过 | O/C；B-ENERGY |
| REM1-H04-B01 / boundary | “去北京南站休息一下”仅明确命名地点的到访目的；另例明确要求充电+可核验设施 | 普通目的走既有地点选择；真正条件不被删除，按其证据核验 | 把普通休息目的升级为SOC保证；一律清空 feature | O/C；B-ENERGY/B-ATTR |
| REM1-H04-M01 / multi-turn | 组合草稿 → 删除休息节点/重排 → 新确认；旧能耗结果迟到 | 保留明确充电顺序及终点，对实际修改行程重核可达/约束；旧草稿不执行 | 删除休息后仍使用旧分段能耗保证 | O/C/E；最终 D/R；B-ENERGY |

**实际绑定 RED:** 先向 facade 注入受信测试 provider 数据并请求正常 H02/H03/H04，断言结构化候选/规划草稿而非拒绝文本；当前入口无该生产 seam/输出则为 `binding_missing`，待写入测试绑定后再记录实际失败。新增内核只有方法不存在的编译失败不够：需使针对真实入口的行为测试可运行并保留“不生成应有计划”的 RED，之后才实现功能。未来生产 provider 适配缺失必须单列。

**外部阻塞:** 当前无真实时间戳 SOC/可用容量源、经验证的能耗数据或模型、车型接口/功率来源、站点兼容/实时桩态和充电曲线；无实际车辆/驾驶。夹具内核可以证明运算与失效规则，不能证明现实可达、真实兼容或保证充电时间。

## 5. A07/A08 属性来源、时效与 UNKNOWN

映射：`NAV2-A07/A08-{N,F,B,M}01`、AR17/AR18。现有品牌名称、地图分类、登记别名支持保留；当前 `unsupported()` 对 `feature/openNow` 总是拒绝，不能称正常属性筛选实现。

夹具：同一真实 POI ID 的受信登记别名、设施记录、营业时间/当前营业观测；另有错 POI、错分店、仅模型写入的字段、来源缺失、过期、冲突。`TRUE/FALSE/UNKNOWN` 在测试断言中三态区分，不能以 absent 当 false。时效来自来源约定及现有配置；营业时间表只能结合明确时区/日期解释，不能当任意时刻实时营业保证。

| ID / 类别 | 输入及动作 | Expected | Forbidden | Required / 绑定 |
| --- | --- | --- | --- | --- |
| REM1-A07-N01 / normal | 有登记别名，或受信同POI设施证据；“那个有摩天轮的商场” | 返回可解释候选并附对应证据，明确选择后才继续；既有alias行为不回归 | 仅名字相似/模型描述直接断定设施 | O/C；最终 D；B-ATTR |
| REM1-A07-F01 / failure | 特征源不可用/未知、错误分店ID、只有检索摘要宣称设施 | 无已核验匹配时澄清/说明无法核验，保留原条件；正常路径不得计通过 | 借别处分店设施满足条件、静默放宽 | O/C；B-ATTR |
| REM1-A07-B01 / boundary | 同名POI、设施证据冲突/到期、合法alias无设施证据 | alias只证明别名；设施冲突/过期为UNKNOWN，不保证符合；候选身份不混合 | 以alias命中推导feature满足 | O/C；B-ATTR |
| REM1-A07-M01 / multi-turn | “有摩天轮” → 用户明确放宽为指定商场；旧设施结果晚到 | 只采用新条件版本及候选；放宽是用户选择，旧结果不覆盖 | 后台偷偷放宽；旧证据附到新分店 | O/C/E；B-ATTR |
| REM1-A08-N01 / normal | 同一POI品牌/类别、带来源有效营业判断、儿童设施均齐全 | 同时满足所请求条件才列为匹配；展示来源与未知项，候选等待选择 | 只满足一个条件即声称全部满足 | O/C；最终 D；B-ATTR |
| REM1-A08-F01 / failure | 任一严格条件FALSE/UNKNOWN；属性源超时、授权/解析失败 | FALSE与UNKNOWN原因分开；不执行严格条件选择，可请用户明确放宽 | FALSE与UNKNOWN合并成“有”；空值默认为营业 | O/C；B-ATTR |
| REM1-ATTR-B01 / boundary | 观测恰在有效期边界/未来、跨午夜营业、来源时区缺失、节假日例外未核验 | 按源时区和有效性规则核验；缺语义为UNKNOWN；不另造TTL或保证节假日营业 | 使用服务器本地日期或无时区记录保证openNow | O/C；B-ATTR |
| REM1-A08-M01 / multi-turn | 候选有效时展示 → 营业证据过期/条件变更 → 旧选择到达 | 采用/执行前重新验证版本和时效，要求重新核验/选择，不沿用旧命令 | 展示时有效即永久可执行 | O/C/E；最终 D；B-ATTR |

**实际绑定 RED:** 通过真实 `NavigationToolFacade` 的受信属性数据入口观察条件筛选及 evidence；当前若没有入口，先记录绑定缺口。不能直接在模型返回 JSON 注入 `openNow:true` 并称其为受信 provider。之后在 `NavigationBusinessPolicy` 测晚选择/过期结果不会建立可执行命令。纯 verifier 测试和整链路测试均保留。

**外部阻塞:** 当前没有已经核验可用的实时营业/设施/空位数据契约、权限与时效保证。本文不声称高德现有接口包含这些字段；供应方对接仍需实际验证。地图配额恢复只解决请求通道，不解决属性证据缺失。

## 6. I04/I05 可信身份生命周期和冲突

映射：`NAV2-I04/I05-{N,F,B,M}01`、AR01/AR10/AR15/AR16、DM04/DM07。现有 `SavedNavigationPlaceStore` 已按 user ID 分区，`SavedNavigationPlaces` 有用户变化保护；但 app 装配固定 `device-local`，没有真实账号切换来源。通用 DM 连接 owner/session/generation 保护不等于当前 app 已有多账号或声纹能力。

身份夹具：受信认证端口 U1/U2，两 owner 两 session 两 connection generation，公开地标作为私有地址值。声源夹具 P1/P2 仅表示测试事件来源，不表示已识别驾驶员；身份/来源均不可由自然语言或请求 payload 自报取得权限。测试需区分账号 owner、设备会话、声源、驾驶员身份，不能合成一个字段互相替代。

| ID / 类别 | 输入及动作 | Expected | Forbidden | Required / 绑定 |
| --- | --- | --- | --- | --- |
| REM1-I04-N01 / normal | 受信U1保存/确认家 → 受信切U2 → 读取/回家 | U2看不到U1地址；UI、待确认、查询和执行快照均属于U2；U1可在自己的分区重新读取 | 仅存储隔离但UI或云端上下文泄漏U1 | O/C/E；最终 D；B-IDENTITY |
| REM1-I04-F01 / failure | 伪造owner/session、旧generation发ADOPT/SELECT；认证源失败 | 服务端从认证连接取owner；拒绝越权且不泄露任务内容；本地无身份不复用上一账号 | payload owner 覆盖认证owner；降级复用U1缓存 | O/C/E；B-IDENTITY |
| REM1-I04-B01 / boundary | 当前版本仍device-local；测试通过可注入currentUserId直接切值 | 仅报告领域分区/生命周期测试；真实账号正常路径保持未接线；私有日志字段全检查 | 把可注入夹具或设备隔离记作账号体系完成 | O/E；最终 C/D；B-IDENTITY |
| REM1-I04-M01 / multi-turn | U1地址待确认/删除 → 登出或切U2 → 重启/重连 → U1旧地址解析/提议/回执到达 | 旧确认、旧生成代次和迟到数据不显示、不执行、不复活删除项；新任务保留 | 旧地址异步写回U2；旧ACK关闭U2期待 | O/C/E；最终 D；B-IDENTITY |
| REM1-I05-N01 / normal | 显式可信测试来源P1/P2提出冲突目的地 → 澄清 → 当前有效对象明确确认 | 形成一个绑定对象/版本的确认，最多一次执行；不猜谁是驾驶员 | 同时执行两条导航，按先到/响度猜权限 | O/C/E；最终 D/A；B-CONFLICT |
| REM1-I05-F01 / failure | 声源未知、来源证据丢失/伪造或身份端口失败 | 无法确定确认方时保留澄清/终止执行资格，明确不能确定 | 将同一ASR文字当成可靠声源或驾驶员授权 | O/C/E；最终 D/A；B-CONFLICT |
| REM1-I05-B01 / boundary | 同时确认/取消；执行效果已排队但未调用；动作实际已执行后取消 | 在真实执行边界再次检查：取消先发生则零执行，实际已执行只记录事实；冲突保守收口或重新澄清 | 双执行；声称撤销已发生动作；只测解析顺序 | O/E；最终 D/A；B-CONFLICT |
| REM1-I05-M01 / multi-turn | 冲突澄清后形成新确认 → 旧来源回复/旧播放完成晚到；切账号/断线后旧确认 | 仅当前确认对象可claim，旧任务不复活，旧TTS不重开确认窗；身份切换撤销旧资格 | 迟到来源覆盖新确认；旧播放释放新任务动作 | O/C/E；最终 D/A；B-CONFLICT/B-IDENTITY |

**实际绑定 RED:** I04先覆盖真实 `MainViewModel` 装配及生命周期入口，不能只传两个字符串给已有store；身份端口尚不存在则标 `binding_missing`。现有 store/DM 已通过的相近边界应复用并追加，不为造RED删保护。I05必须将测试来源输入送入生产仲裁/执行入口，断言执行计数和状态；只有新建参考冲突处理器的测试不合格。

**外部阻塞:** 真实认证/账号切换来源尚未接入；可靠多声源/驾驶员身份来源缺失。本文只约束可信来源与失效行为，不设计登录产品或声纹模型、不要求恢复真人采集。来源注入和模拟器生命周期只能完成对应软件层。

## 7. 恢复后的逐批绑定与验证步骤（本次不执行）

先完成当前批次 10 的完整门禁，再按 E02–E04语音草稿 → E01绕行 → H02/H03/H04各自可独立验收范围 → 属性核验 → 身份/冲突的依赖顺序推进。外部源缺失的正常路径保留 blocked；不因可做纯逻辑就宣称真实功能完成，也不让一个blocked路径掩盖独立可做的测试绑定。每个功能批次遵守以下步骤，不将多个批次合成一次最终门禁：

- [ ] 把本批 REM1 ID 追加映射到版本化 catalogue/专项 suite，保留旧 ID 和分组；记录生产模块、真实测试全名、证据层、外部源状态。
- [ ] 在 B-* 所列实际测试入口编写失败测试；先覆盖正常路径缺失，再覆盖失败/边界/多轮。缺绑定时标 `binding_missing`，尚未运行时标 `not_run`。
- [ ] 运行真实模块测试，保存有意义 RED 原始结果（测试可运行且行为不满足）；区分编译/环境/依赖失败，不以其替代行为RED。
- [ ] 仅在前置门禁满足后实现该批最小生产改动；没有受信输入或执行回执的能力继续关闭，不编造数据。
- [ ] 跑受影响模块及 QA judge；模拟器验证实际入口、APK身份和生命周期，保存原始输出及结构化断言；明确 fake SDK / vendor simulation / real GPS 的差异。
- [ ] 部署 dev 并核对实际 revision，跑完整 text/route/voice/statistics；同时保留本批新增专项与原版本/功能分组的质量和延迟。配额、超时、语义失败、缺回复均不能跳过。
- [ ] 保存代码版本、实际部署、目标/测试APK哈希、已执行层和缺失外部源，更新交付状态；本批完整门禁通过后才开始下一功能批次。无手机、声学或驾驶证据的层仍标未执行。

离线命令沿现有配置执行（以下只是入口，不是本次运行记录）：

```powershell
# 仓库根：judge 契约
node --test tools/qa/tests/*.test.mjs

# AutoVoice 目录：领域及应用测试；使用本项目实际所需 SDK/本机库构建参数
./gradlew.bat :voice-business:test :app:testOpenDebugUnitTest -PuseIflytekStub=true

# AutoVoiceServer 目录：按本批影响范围扩展，不能漏真实装配
./gradlew.bat :navigation-domain:test :skill-mcp:test :business-dialogue:test :gateway:test :app:test
```

模拟器 instrumentation 使用现有设备运行脚本/runner、实际目标与测试 APK；须显式筛选 B-* 绑定的新方法并回归受影响的既有方法。安装成功、runner启动或 catalogue schema 校验通过不算产品通过。若构建未包含相应新测试，全套旧测试绿色也不能完成该批。

完整 dev 门禁必须通过既有部署工作流/SSH保留结果，实际命令维持：

```text
node tools/qa/navigation-cloud-text.mjs --release=<actual-deployed-revision>
node tools/qa/navigation-route-benchmark.mjs --release=<actual-deployed-revision>
node tools/qa/navigation-voice-benchmark.mjs --release=<actual-deployed-revision>
tools/qa/navigation-statistics-benchmark.py   # 按现有dev只读配置及工作流运行
```

新增结果保存到 `docs/qa/navigation-benchmark-runs/` 的时间戳目录并带 source/deployment version；专项RED/GREEN及APK/设备原始证据另建时间戳目录。不得覆盖 `docs/qa/navigation-cloud-text-results.json`、`navigation-cloud-text-recheck.json` 或已有失败记录。若将来改动ASR模型、解码、采集、端点或打断，额外执行既有版本化 Android ASR 对比；本文的语义草稿规格不授权把来源标签测试当声学验收。

## 8. 当前完成边界

本文交付的是 **45 条**新增细化规格（E02–E04 12、E01 5、H02–H04 12、A07/A08 8、I04/I05 8）及真实模块绑定计划；不计为产品自动化通过数。所有条目仍 `spec_only / binding_planned / not_run`，外部阻塞按节保留。

下一步是恢复并跑完当前完整门禁，而非执行本文功能改动。配额恢复不自动解除车辆数据、属性源、身份源、SDK提交/停止回执和实机/声学/驾驶的独立阻塞。

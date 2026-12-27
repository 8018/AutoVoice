# D1 至 D6 目标与回归矩阵

## #262 独立评审整改

**已结项。** [架构验收](../architecture/pr-262.md)记录 D1–D6 的结果及限制，[交付记录](../deliveries/pr-262.md)列出合并提交和 CI 证据。以下六组 P1 和五组 P2 来自对 `b2c64aab` 的独立评审，结项后继续作为回归条件。

| 目标 | 编号 | 验收与永久反例 |
|---|---|---|
| D1 通信与生命周期 | P2-3 | Omni 从打开流起按主体、会话、轮次和请求跟踪操作。关闭、按轮次取消、流和结果取消后，迟到的 ASR 结果不得触发业务。保留其他轮次与超时用例。见 `HybridBusinessChatSpeechProviderTest`。 |
| D2 导航下沉 | P1-3、P2-4 | 业务层要求一次性确认票据，地图协调器无裸提交入口。A21 拒绝直接调用、默认参数桥接和方法引用。搜索取消绑定可见的行程与操作，A 的旧回调不得清除 B。见导航边界、协调器和运行时测试。 |
| D3 契约与依赖 | P1-4、P2-2 | R15 禁止首次借消费者字段扩大导出，S17 独立限制可导出的契约。S05 检查生产编译器实际输入，包含延迟追加。见 `architecture-ratchet.test.mjs` 和 `test-server-boundaries.mjs`。网关从同一 TravelPlan 校验动作和文档许可，协议测试拒绝缺失、小数、越界及字符串天数。 |
| D4 包归属与生产代码 | P1-5 | S27 从模块图检查全部服务端生产输出，含独立应用中的包环。DM 解构、子包语音解析、生产 UI 的 testdrive 子包引用协议库均须被拦截。见 ServerArchitectureGuardTest、DmArchitectureTest、NavigationLaunchBoundaryTest 和 ClientArchitectureGuardTest。 |
| D5 资源与持续验证 | P1-6 | Classic、Omni 均执行完整 check 和三个 bootJar。覆盖率按模块图核对服务端报告，显式输入逐份核验。缺失、重复、零行或根计数无效均失败。四个 Android 变体分别从原始帧回放并验收 82 项。见覆盖率、回放与 CI 守护自测。 |
| D6 发布与职责拆分 | P1-1、P1-2、P2-1 | 离线观测即便没有改变业务字段也使旧轮询失效。写事务在读取前争取写锁，网关轮询在事务外，读快照可并行。管理端拒绝迟到的同序号回执，证据不全时保持冻结。见 ReleaseReadIsolationTest 与 ReleasePage.order.test.tsx。 |
| D1–D6 守护变更 | P2-5 | 原必过汇总检查另从受保护基线取自测，验证候选判定器。缺失基线或基线测试均失败。CI 摘要列出守护文件和策略差异。人工审批条件见[开发流程](../development-workflow.md)。 |

## #262 追加验收

| 范围 | 必须满足的条件 |
|---|---|
| P0 合并门禁 | dev 保留原有 6 项检查，另外要求架构、协议和导航回放。汇总作业核验路径标记，拒绝失败、取消及非预期跳过。仅改 Android 也须运行双后端、协议和回放。纯文档变更可以按路径跳过无关构建。 |
| P1 依赖许可 | R15 将三个策略文件锚定到同一基线提交。允许删除不再使用的依赖，禁止扩展模块、外部库或共享制品的使用范围，禁止撤销禁用组、纯 JDK 或本地库限制。 |
| P1 旅行与 DM | 工具、意图和播报共用 TravelPlan。天数须是 1 至 3 的整数值，泛问由模型显式给出 1。网关录制包含真实槽位，缺失和小数反例须被拒绝。DM 同时检查源码和生产字节码，普通转发、退出闲聊和过期事件处理保持原行为。 |
| P2 包依赖 | S27 检查服务端生产包环。通过 ServiceLoader 选择评测配置，网关与评测仍分别启动。遥测事件独立保存不可变 JSON。S14 对 payload 验证专用私有深拷贝路径，拒绝浅拷贝和其他字段借用。 |
| P2 装配 | 导航问题面板只接收摘要与事件回调，展示和操作绑定原面板身份。Omni 自己定义 BusinessSpeechDelegate，应用入口绑定 Classic 的业务处理、取消和旅行确认。共享语音契约保持 S13 原有的 15 个类文件上限。模块图删除 Omni 到 Classic 和 content-safety 的两项许可。 |

## #261 独立复核后的整改

基线为 `691b00a1`。按[原始计划第四、五节](architecture-guard-and-decoupling-plan.md)验收。以下编号对应本次独立复核，早期记录保留当时的范围与统计口径。

| 原始目标 | 当前实现与永久回归 |
|---|---|
| D1 通信端口与实现隔离（G1） | 在配置图之外，校验 JVM 测试任务最终加载的文件。独立配置、延迟提供的 JAR、任务执行前追加的输入和自定义测试任务都由 `tools/test-android-boundaries.mjs` 验证。原有配置图与真实组合根消费测试继续执行。 |
| D2 组合根和导航业务下沉（F6） | 地图按钮以类型化动作进入导航业务层。行程身份、候选、版本和预览由业务层校验。口语解析与按钮共用编辑行为。A22、面板点击、会话与真实导航运行时单测覆盖两条入口。 |
| D3 契约瘦身与冻结 | 核心预算仍为 16 个顶层类型、30 个 class，无具体类豁免。逐库检查外部消费编译、API 快照、传输值不可变性及依赖闭包。 |
| D4 包归属 | 双端生产、测试、夹具和编译输出均按所属模块检查。新增的发布写入与编解码类归属技能管理模块。用 `tools/test-source-ownership.py` 复验分裂包和跨目录挂载。 |
| D5 资源与 Web（F7、G2） | 校验 Android 变体的 assets、res 与本地资源处理任务，负例覆盖变量、Provider 和任务输入。`tools/test-android-boundaries.mjs` 先合并合法资源，再追加越界的变体目录。即使 Gradle 判断输入未变，B06 也必须在复用输出前拒绝。保留 SDK 与依赖制品的正常合并路径。删除未引用的 `quality.css`，由 `styles.test.ts` 防止旧样式回流。检查 APK、两个 Web 构建、bootJar 和 HTTP 返回资源。 |
| D6 发布与职责拆分（F1–F5） | 见下表。保留 600 行拆分类限制、800 行默认限制，以及生产源码包与行尾差异回归。 |

| 场景 | 不变量与验收 |
|---|---|
| F1 撤销、回执和成员并发变化 | `ReleaseReadIsolationTest` 暂停回包。回到写事务后比较发布、回执、投影、成员、指纹和撤销水位。变化时不写入旧 ACK、事件或时间戳。无关草稿不阻断有效回执。 |
| F2 发布管理页面 | `ReleasePage.order.test.tsx` 和 `Studio.test.tsx` 覆盖列表、详情、工作区、错误及命令回执交错。列表、详情或命令已见的最新发布不能被较低序号或缺失序号的列表覆盖。记录落后于工作区生效或期望序号时，普通发布和回滚保持冻结，重试同步后再按回执状态判断。 |
| F3 发布命令进度 | 仅串行化本地事务。慢刷新期间允许查询和创建候选。同一确认键并发提交只创建一次、通知一次。S24 检查命令与读取路径中的持锁网关调用和通知，含事务回调。 |
| F4 待发布成员漂移 | 列表与详情使用持久目标校验证据，同时报告 `membership_changed`。不一致时禁止下发和推进，恢复成员后才允许生效。 |
| F5 存储依赖方向 | `ManifestCodec` 负责解码，`ReleaseWriter` 在同一事务内冻结连接并插入发布。S16 检查存储类方法体和间接依赖。刻意制造重复目标，确认指纹、序号与发布证据一起回滚。 |

## #260 复核后的整改

基线为 `df08b8e1`。按[原始计划第四、五节](architecture-guard-and-decoupling-plan.md)核验。编号对应本轮六项复核发现。下文保留历次验收时的统计口径。

| 目标 | 当前边界和验收方法 |
|---|---|
| D1（4） | 业务、TTS 和引擎通过端口接入通信能力。模块图同时核对编译、运行和测试配置。业务层用 `BusinessGatewayBindingsTest` 验证替身，组合根的 `ContentEpochTest` 和 `GatewayTtsAdapterTest` 用实际连接验证租约与取消。用 `tools/test-android-boundaries.mjs` 验证实现和传输依赖越界会失败。 |
| D2 | 业务层持有导航协调、启动资格和单调时钟判断，应用负责 SDK、Intent 以及最后一次授权调用。核验启动边界、会话生命周期、过期授权与各构建变体的导航回放。回放不覆盖真车 SDK 行为。 |
| D3 | 核心仍为 16 个顶层类型、30 个 class 文件，具体类豁免为空。保留全量消费者编译、冻结快照、类型预算和模块依赖检查。测试夹具无须新增生产 API。 |
| D4（3） | 网关、导航、遥测分别提供测试夹具。五个集成测试归入 app 子包，地图夹具归入导航模块。S15 和源码归属检查覆盖测试与夹具，`tools/test-source-ownership.py` 验证跨模块分裂包和非默认源码集。 |
| D5（6） | 两个共享 JVM 子项目继续按制品接入。共享构建按用途发布测试夹具、导航基准、测试契约和气候 Schema，消费者只挂载模块内生成目录。其余 QA 文件按清单暂存。B01 检查脚本，B06 检查解析后的资源根和处理任务输入。核验 Web 打包及实际 HTTP 资源。 |
| D6（1） | 列表和当前详情在两个本地快照之间查询运行态。回包后复核发布记录、回执、成员、清单、连接和撤销水位，变化时只返回持久状态，舍弃过期的在线观测与构建建议。历史详情、空列表和缺失记录不请求网关。`ReleaseReadIsolationTest` 阻塞回包验证命令进度，S24 检查 GET 经持锁路径发起远程调用。 |
| D6（2、5） | R01 区分生成目录和生产包，包括名为 build、coverage 的包。按物理行计算，末尾换行不多算一行。`tools/source-size.test.mjs` 交叉覆盖 LF、CRLF、CR、末行有无换行及 599–601、799–801 行。拆分类上限 600 行，默认 800 行，原有豁免只收紧。 |

## #259 独立复核后的整改

以 `d2be450d` 为基线。按[原始目标第四、五节](architecture-guard-and-decoupling-plan.md)逐项核验。下方 #258 及更早记录保留当时的统计口径。测试数字、构建和覆盖率见本次 PR。

| 目标 | 验收依据 |
|---|---|
| D1 | 生产依赖和独立消费方继续检查两个端口与网络实现隔离。`GatewayTtsSynthesizerTest` 覆盖监听注册中断、过期首帧、断连和取消的两种次序。`ContentEpochTest` 在共享连接验证旧租约不能重发或留下等待者。 |
| D2 | 车控编码、常用地址、当前地址选择、行程编辑及地图协调在 JVM 业务层。应用持有 Geocoder、SDK 与 Intent 适配器。生命周期交由 VoiceSessionWiring。UI 协议例外为空。R3 验证实际提交前的最后一次授权。 |
| D3 | 严格消费方、快照、模块边界和类型预算见下文。 |
| D4 | 检查双端生产源码、编译输出归属及分裂包，例外为空。 |
| D5 | 两个 shared 组件仍由四个直接入口按制品消费。校验越界、重复、延迟挂载与导出负例。遥测 Web 覆盖率去除测试和初始化夹具，保持原有生产阈值。构建后比对 JAR 和 HTTP 输出。 |
| D6 | 七个指定服务及拆分协作者受 600 行守护。全仓第一方业务源码含样式、脚本及原生源文件受 800 行守护，测试、文档和构建产物单列。遥测样式按原顺序拆为九组。RNNoise 的两个生成表和 SIMD 头仅在路径和标准化内容摘要都匹配时识别为第三方，改动即纳入；大小豁免仍只含 OfflineRecognizer。 |

### D3 契约迁移与计数

对话、工具、ASR 各自只依赖核心项目。这样工具消费者不必引入回复模型，流式识别的取消和超时实现也不会进入核心。原有模块之间的禁边保持不变。模块图的 `allowedProjects` 限制传递闭包，`directConsumers` 列出实际需要直接声明的使用方。S26 对照 Gradle 声明与生产字节码，S17 检查 API 导出范围。

| 位置 | 顶层 / 具名 / 全部 class | 迁移方式 |
|---|---|---|
| `:contracts` | 16 / 30 / 30 | 保留跨域值、会话及遥测端口。WireSnapshot 封装传输值快照，Jackson 仅导出 annotations。 |
| `:contracts-dialogue` | 6 / 31 / 32 | 迁入 `contracts.dialogue`。改用 `Reply.fromCandidate` 和 `BusinessDialogue.parseMemory`。 |
| `:contracts-tools` | 4 / 13 / 13 | 迁入 `contracts.tools`。由 LLM 侧 `TerminalToolInvocation` 识别终态回复。 |
| `:contracts-asr` | 4 / 4 / 5 | 迁入 `contracts.asr`。保留流式 Future 的取消、超时语义。 |
| `:business-catalog` 的 `businesscatalog.speech` | 9 / 13 / 15 | 语音流、结果、音频和操作回调与已有语音端口同包。 |

S13、S14 按编译输出核算，匿名和编译器生成的 class 计入最后一列。核心三个阈值只降不升。S20 与隔离编译检查完整公开签名，R11 另用手写消费方验证实际调用。

### 本轮反例与永久回归

| 编号 | 验证入口与要求 |
|---|---|
| R1 | `ReleaseReplacementTest` 使用两个独立注册表、客户端和检查点，轮换先后到达顺序。普通发布和替换再次撤销均须绑定全部原目标、评测和直接父版本。离线、取消评测及链损坏时拒绝确认，重复确认不新增序号。 |
| R2 | `GatewayCheckpointTest`、`McpToolSessionCredentialTest`、`PublishedConnectionsTest` 检查 URL 与头凭据的首次验证、失联时限、恢复、重新引用、旧租约与匿名对照。 |
| R3 | `NavigationMapCoordinatorTest`、`NavigationEditCoordinatorTest`、`AmapNavigationMapTest`、`VoicePlatformTest` 检查权限回调跨过最后 1 ms、选路、改线、准备 URI、未知提交与清理失败。选配 SDK 使用模拟输入，未替代实机验收。 |
| R4 | `PublishedConnectionsTest` 核验同一序号内历史地址等字段变化，热实例和重启均拒绝。`GatewayCheckpointTest` 和 `SkillPlatformClientTest` 核验旧检查点升级所需的独立证据。 |
| R5 | `GatewayCheckpointTest` 在进程内替换、删除或损坏文件，检查持久化回执与磁盘、单调恢复和拒绝覆盖冲突。 |
| R6 | `ReleaseEvidenceIntegrityTest` 分别删除普通确认、构建确认和恢复事件，检查成员证据不可替代命令，新版确认快照不可降级。 |
| R7 | 同一套件单独破坏提示词原文、生效文本与修订。GET 仅诊断，显式重试恢复兼容设置并保留草稿。 |
| R8 | `SkillControllerTest` 和 `ConfigControllerTest` 检查管理会话、服务令牌与已启用查询参数的组合，含 URL 和认证值掩码。 |
| R9 | `ManagerReadBoundaryTest`、`ReadDispatchTest` 对真实字节码检查继承未覆盖的接收者、接口默认实现、方法引用与组合注解。 |
| R10 | `InviteJointWssTest.travelReplay` 在共享队列加入许可清理，按操作对象捕获旅行超时句柄。10 和 100 次重放核对创建、取消、出队、生产者、上游与计费。 |
| R11 | `ServerPublicApiTest` 对隔离类路径执行严格编译。真实消费者构造 Event、Read 和 SessionContext，修改内外层数据并重新读取。从编译路径拿掉注解包的负例须失败。 |
| R12 | `BuildReconciliation.test.tsx` 覆盖大小写十六进制、目标、基线及实例不一致。 |

升级及恢复参见[管理端试点手册](../qa/skill-platform-v1/dev-pilot-runbook.md)和[网关检查点说明](../../AutoVoiceServer/deploy/README.md#网关撤销与备份恢复)。

## #258 独立复核后的修复与验收入口

基线为 dev 的 `f7bc04b4`。按[原始目标第四、五节](architecture-guard-and-decoupling-plan.md#L121-L209)验收。下方各节是历史快照。本节列出行为判据，本轮实际构建、覆盖率、回放和未验证范围以对应 PR 的记录为准。

| 波次 | 验收内容 |
|---|---|
| D1 | 两个传输端口仍由应用组合根注入。检查生产编译和运行路径、两组独立 JVM 消费者及连接 epoch 失效行为。业务和 TTS 均不得解析到网络实现。 |
| D2 | 强类型车控、地址路由、行程编辑、启动、恢复与会话生命周期按客户端守护和 JVM 行为测试检查。业务模块的 TripDispatcher、NavigationMapCoordinator 负责派发与状态变更，行程编辑分离选择和草稿。应用保留地图、存储、线程及其他平台适配。SDK 和 URI 两条路径见 F6。 |
| D3 | 核心、技能、邀请计费、业务目录及遥测按限界上下文分开。原来 69 个文件的口径对应顶层类型，当前上限 33，低于 35。含嵌套具名类型另从 88 收紧至 87，未将 87 计作小于 35。具体类、分裂包与 UI 协议豁免均为空。对 21 个库的公开 API 编译独立消费者，另运行 F8 类型与快照测试。 |
| D4 | 对 Android、Server、shared 的生产源码及编译归属检查分裂包，导航模型、音频和评测代码继续各归模块。 |
| D5 | 两个 shared 组件由四个消费方使用制品。运行源码越界、延迟挂载与错误导出负例。两套 Web 执行 lint、测试、覆盖率、打包，再核对 bootJar 资源。遥测 v1 历史组件保持移除。 |
| D6 | 七个指定文件及其拆分职责按 600 行上限守护，其他业务源文件上限 800 行。遥测查询、发布证据、管理命令、网关会话和导航门面分别检查实际调用。第三方 OfflineRecognizer 仍为唯一大小例外。 |

### 故障矩阵

| 编号 | 永久回归与判据 |
|---|---|
| F1 | `PublishedConnectionsTest` 将期望指针置为不一致，覆盖 204 及 200 空响应。状态须未核验，连接读取拒绝，撤销仍可独立送达，修复投影前后旧租约均不可调用。 |
| F2 | `ReleaseAuthorizationTest` 在回执等待期间取消、更换评测批次、改变用例或删除证据，提交事务须拒绝。先确认后取消的对照保持幂等。网络读取在事务外。 |
| F3 | `PublishedConnectionsTest` 覆盖空构建迁移后的首次握手，以及连续对齐初始构建后立即发布，热、冷实例接受同一版本。只有首发可引用经核实的初始见证。未绑定构建的见证须另与迁移报告、已存清单、目录和双提示词摘要一致。撤销期间不可凭旧回执对齐。 |
| F4 | 单实例、多实例、缺失回执、不同构建、回退和轮换后重新评测分别验证。只有服务端返回核实后的构建，管理页面才提供对应操作。普通候选与回滚保持冻结，恢复候选也需要明确确认。若构建已确认但仍待激活时发生撤销，恢复须同时绑定生效基线和待激活版本，替换须重新评测，原待激活版本不得伪造成功。见 `ReleaseAuthorizationTest`、`PublishedConnectionsTest` 和 `BuildReconciliation.test.tsx`。 |
| F5 | 成对恢复旧清单和连接时，热实例及使用原持久文件的新实例都须拒绝。覆盖过期、损坏、写入失败、同序号不同摘要和更新版本。没有可信本地历史时须先核对管理端历史。见 `GatewayCheckpointTest` 及[部署约束](../../AutoVoiceServer/deploy/README.md)。 |
| F6 | `NavigationMapCoordinatorTest` 在纯业务模块验证主线程排队、权限恢复、操作重放、地图回执和外部行程过期。`NavigationRuntimeTest` 覆盖 SDK 写入时撤权、权限与清理异常、重入回执和关闭，也覆盖 URI 报告越期、切换 SDK、嵌套提交、资格异常和外部编辑预览过期。失去资格不得触发地图调用，不能确认清理结果时阻止重复启动。 |
| F7 | `BillingReceiptTest` 和 `TravelGuideServiceTest` 检查重复用量字段、重复帧、尾随 JSON、取消和正常结算。歧义回执不释放预留，合法回执只结算一次。 |
| F8 | `ServerArchitectureGuardTest` 使用真实导出的契约独立编译并读取具体返回类型，`EvaluationContractTest` 再验证嵌套、可变叶子与不支持的容器。 |
| F9 | `TelemetryV2QueryServiceTest` 对比含分隔符的两组筛选条件在概览和三种趋势粒度下的冷热读结果。首次和后续返回的嵌套容器均不可改写。 |
| G1 | `ManagerReadBoundaryTest` 追踪映射、接口、继承和方法引用。`ReadDispatchTest` 使用真实编译的反例，`ReadOnlyConnectionTest` 在 Spring MVC 请求中验证 SQLite 拒写和后续命令可写。只读连接限制适用于请求线程，不能替代跨线程调用图检查。 |
| G2 | `--full` 必做单向比较。`architecture-ratchet.test.mjs` 检查无效引用、缺文件、损坏、上调与收紧。CI 用 PR 基准 SHA 或推送前 SHA。首次从无策略文件的旧 main 提升时仅对该确切历史提交采用 #258 的已审核基线。 |

### 兼容性

- Java 调用方由 `TurnContext.parse/EDIT` 改用业务目录的 `BusinessTurn.parse/EDIT`，核心 `TurnContext` 只暴露历史与过滤接口。由 `RequestMemory.appendMessages` 改用 `TurnMessages.appendMessages`。JSON 值所有权由 `WireSnapshot` 取代 `DialogueJson`，不在契约保留映射器实例。旧 Java 调用方需要同步迁移并重新编译。
- 网关与技能管理端须配套更新，管理端先行。每个网关独占一个持久化检查点。每 15 秒独立轮询，连续 60 秒无法验证撤销状态时暂停带凭据调用。未持久化的撤销不计入已确认水位。不能使用管理端的同一份旧备份覆盖网关检查点。

## #257 独立复核后的验收

基线为 dev 的 `a07ef1bb`。按[原始目标与门禁](architecture-guard-and-decoupling-plan.md#L125-L209)逐项检查。下方历史记录保留当轮的模块数、接口和行数。

| 目标 | 本轮决策与验收入口 |
|---|---|
| D1 传输端口 | `:business` 和 `:tts` 继续通过 `implementation` 引用 `:common:api`。直接构造绑定或合成器的组合根需提供该端口库。`tools/test-android-boundaries.mjs` 用两个独立 javac 消费方验证缺少端口时的诊断和补齐后的编译，并验证坐标和本地 OkHttp JAR 均被拒绝。模块图同时扫描解析文件和类目录。 |
| D2 组合与导航 | 保留车控工厂、常用地址、行程编辑及生命周期接口的分层。`NavigationMapLifecycle` 负责预留、落盘后复核、恢复与停止。落盘跨过 60 秒或资格丢失时不得调用地图，清理失败要阻断重试。应用保留 SDK、URI、手势与存储适配。A21 按生产变体检查隐式接收者、方法引用及实际调用点。 |
| D3 契约 | 遥测、技能和业务目录归属沿用下方说明。账本、设备身份与报表由 `:contracts-invite` 持有，核心仅提供单次计量接口。核心由 35 收紧到 33 个顶层类型，另冻结含嵌套在内的 88 个具名类型。S14 逐个检查类型形状、集合及可变字段，覆盖 Date、Object、丢弃 clone 返回值与有状态枚举。`ReplyCompatibilityTest` 和 `EvaluationContractTest` 检查嵌套输入和读取别名。会话内部端口保留显式实时引用，数据按值复制。21 个库用各自 API 类路径执行 javac 严格编译，五个无关模块不得看到计费账本。 |
| D4 包归属 | 双端零分裂包、接口包和历史命名检查继续执行。用 `tools/test-source-ownership.py` 注入重复来源、越界目录和错误导出。 |
| D5 共享库与 Web | 两个 JDK 21 共享库经复合构建接入四个消费方。源码归属检查包含延迟 Provider 和直接编译输入。两套前端执行 lint、测试、覆盖率、构建及 `tools/verify-packaged-web.py`，资源由 bootJar 注入。 |
| D6 职责与规模 | `tools/source-size.mjs` 扫描 Android、Server 和 shared。技能管理、MCP、导航能力、网关及遥测查询按 600 行限制，其他业务源码按 800 行限制。新增、重命名、RequestToolProjector 及 shared ContentRules 超限由负例验证。 |

### D6 发布不变量

- 先处理独立于目录刷新的撤销信息。按连接记录已撤销的最高修订，执行时检查已有租约与新会话。仅在明确提供新凭据并完成正常评测发布后恢复授权，旧会话保持失效。
- 确认、重试、激活、恢复和回滚时只使用清单引用的连接历史。启用列表与平台配置必须匹配发布身份、修订及配置指纹。通过实际会话产生回执。见 `PublishedConnectionsTest` 的直连与 HTTP 回环，以及 `CredentialRevocationTest`。
- 确认保存期望发布和提示词修订，全部回执匹配后在同一事务内投影生效文本、原文和修订指针。失败后的技能候选沿用已恢复版本。历史库无修订指针时按已验证文本匹配历史，多个同文版本无法从旧清单唯一还原。见 `ReleaseReadIsolationTest`。
- 初装对齐由启动或创建候选执行。管理 GET 不写库、不通知。旧 Studio 查询也只展示实时观测。`ManagerReadBoundaryTest` 从 GET 入口检查间接调用和方法引用，SQLite 回归比较读取前后的表、事件、通知并注入写入失败。

### 兼容与边界

旧源码引用 `CostTicket` 或旧报价签名时需要随同迁移到 `AttemptTicket` 和邀请模块计费接口。受管连接的两个 HTTP 响应增加发布身份、撤销修订和指纹，网关与管理端需配套升级。回环验证使用本地数据库、模拟实例及可控工具，真实厂商、真机深睡与跨主机故障需另行实测。

## #256 合并后复核与修复

基线为 dev 的 `90775c30`。按[原始方案第四、五节](architecture-guard-and-decoupling-plan.md#L125-L209)验收。7 条断言先在基线失败，再在本轮测试中通过。早期章节中的行数和测试数量为当时快照。

### 发布一致性与异常矩阵

| 状态及证据 | 下发与新建 | 观察、推进和修复 |
|---|---|---|
| 初始态 | 发布表及自增高水位均为 0，活动清单、指针及 ID 必须指向 initial。期望清单可缺省，存在时必须等于初始清单。首次确认在写事务内重复下发校验 | 初次构建对齐先在事务外读取网关，再在同一事务内重新核实初始身份与投影。更高序号、错误身份和坏清单均不能被覆盖 |
| 在途且已投影 | 清单、指针、谱系、目标、提示词与在途状态一致才可下发。阻止普通新建 | GET 只观察。refresh 复核后才写回执。恢复前和创建恢复版本的事务内均检查完整投影 |
| 在途且期望投影缺失或停在前序 | 阻断下发和新建 | 只允许诊断和显式 retry 修复。即使所有实例回报新版本，refresh 也不能更改回执或激活。修复成功后才通知 |
| 已激活 | 最新行、两份投影、历史成员、逐实例 ACK 和唯一匹配的激活事件完整才可下发。新建另需实时核验 | 重试只接受缺失、当前值或确切前序值的组合。不根据相同摘要推断发布 ID，不生成第二条激活事件 |
| 证据冲突 | 停止下发和新建 | 错误身份、超前序号、无法解析的清单、缺失或重复的激活事件以及提前激活事件不能自动补齐。须先核实历史证据 |

`SkillPlatformV1Test` 使用临时 SQLite 库，枚举以下维度。组合数是循环内的独立输入数。单实例、汇总与恢复资格的 70 项测试沿用下方状态表。

* 初始态 7 种期望清单 × 5 种指针，共 35 组。另有正常缺省初始态和启动对齐用例。
* 在途 6 种状态 × 9 种清单 × 8 种指针，共 432 组，逐组断言可诊断、可修复和可推进范围。
* 已激活的活动清单、期望清单、两个序号及活动 ID 独立取当前、前序、缺失、冲突四类值，共 1,024 组。另测非初始父版本、同摘要异 ID、完整与部分回执、成员变更、历史缺行、事务回滚与重复操作。
* 真实确认夹具 `SkillPlatformReleaseTest.auditFirstReleaseCannotReplaceFutureProjection` 经候选评测和就绪检查后验证 HTTP 409，保留版本 9，不创建发布、不通知。其余三个 D6 原始断言在 `SkillPlatformV1Test.audit*`。S24 保持读写隔离，S25 限制宽松检查及修复调用入口。

### 原始目标逐项验收

| 阶段 | 当前职责与证据 |
|---|---|
| D1 | business、tts 生产依赖仍为 common:api，common 仅作为测试依赖。通信闭包、内容流租约和 PCM 接收测试通过 |
| D2 | 车控、常用地址、行程编辑、采纳和语音装配保持原分工。Android 组合根共用调度器 elapsedRealtime，覆盖输入、编辑、准备与执行。JVM 独立运行默认用单调时间。TripState.canOfferStart 同时约束展示及选择，仍需真实的展示许可。A20、NavigationInputSessionTest 及 NavigationDispatchTest 检查回拨、休眠、旧回调、重置与 24 组启动条件。适配器 112 行，业务输入会话 405 行，地图运行时 634 行 |
| D3 | 核心 35 个顶层类型，零具体类豁免。DialogueJson 提供公开的 JSON 快照入口，Jackson 树仍留在包内。导航和遥测递归复制 JSON 容器，拒绝非协议值。SessionContext 保留内部时钟等 SPI 引用，复制 Map、List 和 Set。Intent 与费用摘要复制集合，兼容旧响应省略列表。S14 追踪每个集合字段实际写入的值，检查嵌套浅拷贝、别名写入及可变视图。ReplyCompatibilityTest 与 ServerArchitectureGuardTest 保留两条原始反例。21 个库单独编译，独立复核 2,061 个公开调用 |
| D4 | 主构建 23 + 25 个模块及两个 shared 子项目。扫描 647 份生产 Java/Kotlin 文件，按构建和包未发现分裂归属。双端编译输出与源码归属均纳入守护 |
| D5 | 两端仍通过 includeBuild 引用共享库。telemetry-web 仅排除入口和测试目录。两个 Web 项目分别完成 lint、test、coverage、build，113 项测试通过，并校验 JAR 内入口资源 |
| D6 | 遥测查询 426 行，技能 Service、Store、Evaluation、ReleaseCoordinator 分别 186、575、522、422 行。发布查询、证据、转换分别 89、94、231 行。导航门面、MCP 注册表、网关协调器分别 120、497、572 行。指定拆分目标均 ≤600 行，通用 800 行限制仅保留第三方 OfflineRecognizer 豁免 |

### 本轮本地验证

2026-12-26 使用 JDK 21。先在 dev 基线复现 7 条失败断言，再在相同源码差异的独立副本中执行 `node tools/arch-guard.mjs --full --check-ratchet`，核对 7 项均实际执行且通过。快速守护和 22 项越界或错误导出反例通过。未修改模块图、冻结阈值或行数豁免。

* Classic、Omni 分别执行 check、模块边界、三个 bootJar 和包内 Web 资源校验。两次行覆盖率均为 22,274 / 25,559（87.15%）。早期并发运行的执行预算用例超时，限制构建并行度后原阈值通过。回放证据目录须全新，避免重复写入。
* Android check、JVM、8 组覆盖率、Lint、双 Debug APK 及内容、Release 网络配置和 33 项原生工具测试通过。补充提供后端帧，Iflytek 和 Open 的 Debug、Release 各自用独立目录通过 82/82 项回放。使用本地 JAR 的邀请制 TLS 联调通过。
* 共享测试 39 项通过，协议校验 13 个场景通过、9 个篡改样本被拒绝。使用本地夹具及 Iflytek stub，未提供外部安全语料，未执行两项专项负载测试、真机、在线付费服务或部署。

## #255 合并后复核与修复

基线为 dev 的 `8520fd45`。验收范围沿用[原始方案第四、五节](architecture-guard-and-decoupling-plan.md#L125-L209)。下文的文件行数按当前物理行统计，历史章节保留当时结果。

| 阶段 | 核对内容 | 验收依据 |
|---|---|---|
| D1 | business 和 tts 的生产代码通过 common:api 访问通信端口，组合根注入实现 | 通信依赖闭包、ContentEpochTest、GatewayStreamDecoderTest、PcmReceptionTest |
| D2 | 车控编码、常用地址、行程编辑、输入采纳与首次规划时效归 business。应用适配器负责地图、协议、界面和调度。语音装配沿用显式生命周期 | A13–A19、NavigationInputSessionTest、NavigationMapPortContractTest、NavigationRuntimeTest、NavigationInputParityTest、跨端回放 |
| D3 | 核心契约上限仍为 35，具体类豁免为零。遥测、技能、邀请和业务目录的分包及保留原因见下方历史差异 | S13/S14 冻结，S17 导出，S21 签名归属，S22 实际调用。SlotValue 按 intent schema 只保存标量，Reply 音频在输入与读取时复制 |
| D4 | 核对 dm、business、API、音频、navigationmodel 及评测包归属，无分裂包豁免 | 源码所有权、编译输出及双端包检查 |
| D5 | shared 的两个库由双端 includeBuild 引入，Web 入口与测试目录之外不恢复旧版排除 | test-source-ownership.py、两套 Web 门禁及 verify-packaged-web.py |
| D6 | 遥测查询 426 行，技能 Service / Store / Evaluation / ReleaseCoordinator 为 186 / 575 / 522 / 423 行。导航门面、MCP 注册表和网关协调器为 120 / 497 / 572 行。查询、证据与投影分离 | 600 行目标、通用 800 行上限、S16、S23、S24 及下表。保留第三方 OfflineRecognizer 豁免 |

### 本轮七项验收

| 复核问题 | 约束与反例 |
|---|---|
| 1. 读取导致历史回退 | 版本 2 丢行后保留高水位。依次列出、查看、刷新、重试版本 1，均不能改变投影或恢复旧版下发。在途发布即使收齐回执，GET 也不写 ACK 或激活 |
| 2. 目标集合残缺 | 新发布在创建事务中写 targets_bound。旧记录从 confirmed、build_confirmed、recovery_requested 读取原始集合。缺失、替换、额外、清空或缺少来源证据均停止下发。实例暂时离线独立上报，不篡改历史 |
| 3. 重载导致下游缺类 | 为每个 java-library 分别解析 Java API 类路径。保留手写调用，并按编译结果为公开字段、可实例化类的公开构造器和公开方法生成独立源码，显式使用声明参数的擦除类型。覆盖同名不可见重载。DeepSeekPricing 内部实现改用 encodeBody，未导出 Jackson。受保护成员、继承、泛型和异常继续检查签名。四个 Boot 入口由装配测试覆盖 |
| 4. 发布阻断原因丢失 | liveHealth.state 表示当前观测，feedBlocker 表示下发阻断原因。历史 ACK 缺失时即使实例全部正常也冻结普通发布与回滚。连续 partial 或 recovering 保留最新异常，内容相同不重复写事件。管理页面单测覆盖冻结和解除 |
| 5. 首次规划过期 | 单调时钟在 11,999 毫秒仍接受，12,000 毫秒起拒绝。覆盖时钟倒退、深睡、替换请求、延迟定时任务及单次回调 |
| 6. 输入决策归属 | NavigationInputSession 拥有采纳顺序、暂停恢复、常用地址行程和取消逻辑。测试插话、名称加序号、行程替换和过期。NavigationInputController 只适配表现、定时及线协议 |
| 7. 可变状态绕过冻结 | 在临时输出目录编译嵌套枚举、接口、record 反例。检查 final 字段保留的原子对象、集合、数组和擦除类型。区分方法局部变量与长期状态，对数组检查两端复制并运行行为测试 |

### 管理端行为变化

查询详情和列表只展示证据。需要持久化回执或推进在途发布时调用 POST /releases/{seq}/refresh。已生效版本的刷新只返回观测。修复投影通过 POST /releases/{seq}/retry 显式发起，须有完整的成员与确认记录，且不得覆盖更高序号、异源清单或未核实的发布身份。缺失原始证据时需先核对历史数据，不能根据当前在线实例推断历史确认。

### 本轮本地验证

2026-12-26 使用 JDK 21。生产源码扫描包含 647 份 Java/Kotlin 文件，按端和包分为 93 组，未发现分裂包。两端未增加模块图、契约冻结或文件行数豁免。

* Classic 和 Omni 的 check、三个 bootJar 及两套包内资源核验通过。两个后端聚合行覆盖率均为 22,212 / 25,509（87.08%）。状态转换套件 70 项、SkillPlatformV1Test 95 项通过。
* S22 对 21 个库分别编译，另用复核时的独立脚本验证 2,056 个公开调用。22 个错误导出、越界或重复挂载反例被拒绝。
* Android check、JVM、Lint、两个 Debug APK、Release 清单、8 组覆盖率及 33 项原生工具测试通过。四个变体各用独立目录回放两种网关的 82 个样本，全部通过。
* 两套 Web 的 lint、113 个测试、覆盖率及构建通过。网关协议 13 个场景及 9 个篡改反例通过。
* 使用本地测试夹具及 SDK stub。未执行真机、在线付费供应商、部署或全量压测。

## #254 合并后复核与修复

批次 `arch1226/consumer` 基于 dev 的 `0b5e5bce`。验收范围沿用[原始方案第四、五节](architecture-guard-and-decoupling-plan.md)。下文按 #254 之后的实现更新结论，上一批次的实测单独保留。

| 波次 | 复核项 | 证据和边界 |
|---|---|---|
| D1 | 内容流、语音合成与租约 | `ApplicationGatewayBindings` 在组合根注入端口。`business` 和 `tts` 生产依赖均为 `common:api`，对 `common` 的直接依赖仅用于测试。运行 `verifyArchitecture` 和两端口的失效租约、帧及取消测试。 |
| D2 | 车控、导航、语音装配 | 车控命令、常用地址、行程编辑、路线准备和会话装配沿用下表。新增 `NavigationVoiceCommand` 和 `NavigationTiming`，应用只执行指令、调度定时任务与显示文案。路线身份、搜索回调及过期规则在业务层判定。A18 和两组 JVM 测试保护边界。 |
| D3 | 契约归属、冻结、下游实际可见性 | 35 个核心顶层类型。遥测、业务目录、技能、邀请归属及保留项见下文。S13/S14 直接读取 contracts 的生产 class 输出，检查命名空间、总数、嵌套实现和可变字段。S17、S21、S22 分别检查精确导出、签名边界和独立消费方。 |
| D4 | 包归属 | 当前 644 份生产 Java/Kotlin 源码按模块扫描无分裂包。双端编译输出和源码归属检查继续运行，跨端口测试所用 TTS 客户端注入仅在 tts-gateway 的 testFixtures 中。 |
| D5 | 共享构建与 Web | 两端继续通过 includeBuild 引入 shared。telemetry-web 仅排除入口和测试目录。两套前端按 lint、test、coverage、build 验收，`verify-packaged-web.py` 核实生成资源随 JAR 交付。 |
| D6 | 发布、导航、遥测、MCP、网关 | `RuntimePlatformFeed` 负责原子读取，`ReleaseTransitions` 负责回执分类。导航门面 120 行，委托 `NavigationProposalAdapter`、`NavigationResolution`、`NavigationCandidatePolicy` 与 `NavigationToolPayloadMapper`。S23 约束依赖方向和响应写入。遥测查询、技能 Service / Store / Evaluation / ReleaseCoordinator、MCP 注册表、网关协调器分别为 426、183 / 574 / 522 / 458、497、572 行。 |

### 七项反例及验收口径

1. **下发快照**。在同一 SQLite 事务里比对最新行、活动与期望指针、清单、摘要、提示词、构建和确认记录。初始态允许没有期望投影，在途版本复用待发布校验，已生效版本缺失证据则停止下发。显式修复和只读拉取分开。覆盖历史回退、同序号替换、坏 JSON、丢行、提示词或确认损坏、并发提交。
2. **网关采用**。同序号只允许相同身份、谱系和发布内容，紧急撤销和无关草稿可变。普通相邻升级校验父 ID 与允许的基线。离线追赶和失败恢复允许越过未安装的版本，仍须命中明示的来源摘要。保留初始构建对齐。注册表冲突保留原快照并标记 rejected。HTTP 冷启动要求完整身份，离线评测使用隔离清单。
3. **生效后的漂移**。激活记录和 ACK 保持不变。最新详情、列表和刷新返回独立的 `liveHealth`，包含当前实例的观察时间、状态、原因和成员异常。管理页在异常时暂停普通发布和回滚。正常确认在服务端重新核对实际实例集合及身份。失败恢复、构建对齐沿用各自前置条件。
4. **独立消费方**。`:app:resolveConsumerPaths` 逐库解析 java-api 的 JAR 变体。每个库只使用自己及传递 API 的类路径，编译一个真实调用并核对公开和受保护签名引用。四个 Boot 入口检查签名和装配，不作为可发布库。序列化注解按元数据处理。21 个库均不得向消费方传递 OkHttpClient 或 JsonNode。
5. **冻结绕过**。在临时目录编译异包类型和嵌套有状态实现，调用同一生产输出检查并断言 S13/S14 拒绝。未提高数量上限、添加具体类豁免或调整模块图。
6. **导航时效**。进度在 30 秒整仍有效，搜索响应在 12 秒整失效，候选从收到结果起 30 秒整失效。读取和回调使用单调时钟，旧定时器不能清掉新搜索。语音命令覆盖行程替换、否定句、音量边界和沿途搜索取消。
7. **导航门面**。查询参数转换、站点筛选、交通枢纽扩展及响应提示分工独立。门面不依赖 Jackson，输出映射不访问供应商。使用原有黄金样本与跨端回放比较载荷、顺序和确认行为。

### 调用方迁移

* 业务目录以 `VehicleAgentTools.Arguments` 暴露命令字段和实际参数数目，`TaskContext.Publish.contextJson()` 返回已校验的紧凑 JSON，`SafetyPolicy.parse` 接收字符串。车控一致性检查同时约束字段提取、参数数目和动作枚举。
* 供应商模块内部复用各自的 HTTP 客户端。外部 Java 调用方须重新编译，去掉具体 OkHttpClient 参数。阿里云令牌、阿里云 TTS、Omni 语音及实时聊天使用 `create` 工厂。隔离导航通过路径和 JSON 文本回调访问评测数据源。WebSocket 网关公开 Spring WebSocket 接口，Spring Boot 启动器和 JSON 实现保留在内部。

### 本批次本地实测

2026-12-26 在 Windows、JDK 21 验证。原生脚本以 Git 中的 LF 行尾在 WSL 运行。发布链路的 8 个原始失败断言、10 个独立消费方编译失败均已转绿。

* 快速与完整架构守护含棘轮均通过。22 个错误导出或越界挂载反例全部被拒绝，32 个共享契约与回放工具测试通过。
* Classic 与 Omni 分别通过 check 和三个 bootJar，行覆盖率均为 22,131 / 25,420（87.06%）。发布状态策略 70 项、技能平台两个集成测试类共 100 项、网关发布身份 9 项通过。
* Android check、JVM 测试、8 组覆盖率门槛、Lint、双 Debug APK 和 Release 明文禁用检查通过。Iflytek、Open 的 Debug 与 Release 分别通过 82/82 个回放。原生工具 33 项通过。
* 两套 Web 的 lint、112 个测试、coverage、build 及包内资源核验通过。网关协议 13 场景通过，9 份篡改载荷全部被拒绝。邀请制本地 TLS 联调通过。
* 仅覆盖本地与模拟服务验证，未执行真机、付费供应商、线上环境验证或全量压测。本次交付到 PR。

## #254 历史验收

该轮基于 dev 的 `13a6344e`，批次 `arch1226/matrix`。对照[原始方案第四、五节](architecture-guard-and-decoupling-plan.md)，按实际职责、依赖和行为验收。旧方案中的文件名是拆分建议，下面列出当前入口。范围为本地构建与自动化验证，部署和真实供应商调用不在本轮范围内。

### 逐项核对

| 目标 | 当前实现 | 可重复验证 |
|---|---|---|
| D1 通信端口 | `:common:api` 的 `GatewayPorts.kt` 定义内容流和 TTS 端口。`:common` 的 `GatewayPortAdapters` 处理连接、帧、epoch 与错误。business 和 tts 仅依赖 API。 | `verifyArchitecture` 查闭包，`ContentEpochTest` 验证跨租约隔离，`GatewayStreamDecoderTest` 和 `PcmReceptionTest` 验证帧与取消。 |
| D2 车控与装配 | `ClimateAction`、内部编码器和 `ClimateContextSummary` 均已进入 business。`AppVoiceAssembly` 分开创建网关、引擎、播放与对话绑定，`VoiceSessionWiring` 统一激活回调。 | `ClientArchitectureGuardTest` 检查 UI 协议、直接调用和 DM 边界，双变体运行会话测试。 |
| D2 导航 | business 持有常用地址路由、行程编辑、路线准备和切换决策。app 保留 Android Geocoder、地图回调、线程调度和生命周期。 | `NavigationEditCoordinatorTest`、`RoutePreparationTest`、`NavigationLaunchBoundaryTest` 和双变体协议回放。 |
| D3 契约拆分 | 遥测五类归 telemetry。技能、邀请和业务目录分别在 contracts-skill、contracts-invite、business-catalog。核心 contracts 保留 35 个顶层类型，具体类豁免为零。 | `ServerArchitectureGuardTest`、`ServerPublicApiTest`、`verifyServerModuleBoundaries` 和生成器一致性检查。 |
| D4 包归属 | dm、business 与各 API 分包，音频引用、legacy 前端、navigationmodel 与安全评测各自归属独立。 | 双端分裂包检查、源码所有权和编译输出检查，不设历史包豁免。 |
| D5 共享源码与 Web | 两端通过 `includeBuild("../shared")` 使用导航和内容安全库。telemetry-web 覆盖率只排除入口和测试目录。两个 Web 包均从生成目录打入 JAR。 | `tools/test-source-ownership.py` 注入越界、重复源码和错误 API 导出。两个 Web 工程执行 lint、test、coverage、build，再用 `tools/verify-packaged-web.py` 检查包内资源。 |
| D6 遥测 | `TelemetryV2QueryService` 426 行，保留读取事务与限流，查询分到 Overview、Turn、DomainCompare 和 RowMappers。 | `TelemetryV2QueryServiceTest` 覆盖空库、游标、分页、原文权限和详情。 |
| D6 技能管理 | Service 183 行，Store 574 行，Evaluation 522 行，ReleaseCoordinator 499 行。目录、评测、持久化、清单、状态策略和投影写入分别维护。 | `PlatformArchitectureTest` 检查反向依赖和循环，发布矩阵见下。 |
| D6 导航、注册表、网关 | `NavigationToolFacade` 454 行，搜索、解析、约束与站点选择分离。`McpSkillRegistry` 497 行，轮询、会话退役、请求投影独立。`GatewayTurnCoordinator` 572 行，准入、段处理与 `GatewayTurnRetention` 分离。 | 导航回放、`McpSkillRegistryTest`、`RegistryLifecycleTest`、网关协议及篡改测试。核心目标上限 600 行，普通文件 800 行，仅保留第三方 OfflineRecognizer 豁免。 |

### D3 与最初假设的差异

* `DialogueJson` 仍被 TurnContext、RequestMemory、DialogueProposal 用于严格校验，保留为包内实现。CostLedger 和 CostTicket 是 StageGate 等核心 SPI 的签名依赖。CapabilityDescriptor 是 FunctionTool 的嵌套值类型。这些类型没有按原设想删除或搬到下游模块，以免引入反向依赖。
* 调用方给 DeepSeekLlmProvider 注入 `ModelTransport`，由网关和 Studio 适配各自的 HTTP 客户端。计费入口接收 `ProviderPricing.Usage`。旧 Java 调用方需重新编译并迁移参数。流式请求按帧一次解析，缺失、歧义和不一致的用量均不能用于释放预留。
* Gradle 检查 api、compileOnlyApi 和 apiElements。ASM 从各生产模块的编译输出检查公开与受保护的构造参数、字段、继承、泛型、异常及注解，并用隔离类路径编译消费方。组件入口和已有协议适配器可使用各自的框架类型，契约及通用模型接口不得暴露 Jackson 树、HTTP 客户端或业务目录。序列化注解单独处理。

### D6 发布状态矩阵

单实例先比对目标、序号、发布 ID、内容摘要和构建。只有精确匹配的 active 或 observed 能写确认。过旧为 pending，未来序号、错误 ID 或摘要为 mismatch，缺失、不可达或错误构建为 unverified。

| 当前状态 | 全不可核验 | 仅过旧 | 身份冲突 | 部分确认 | 部分确认且有冲突 | 全确认但多实例 | 精确全确认 |
|---|---|---|---|---|---|---|---|
| confirmed / deploying / pending / partial / unverified | unverified | pending | partial | partial | partial | partial | active |
| recovering | recovering | recovering | recovering | recovering | recovering | recovering | active |
| active | active | active | active | active | active | active | active |

* `ReleaseTransitionsTest` 逐状态执行 49 组汇总转换、12 组单实例分类、8 组恢复资格及非法输入检查。历史版本和已生效版本不会被迟到回执降级。
* `SkillPlatformV1Test` 在 SQLite 中验证重试、刷新、详情、列表、配置下发不能绕过基线校验。模拟事务中断、部分投影和重复重试，检查回滚、通知顺序与幂等性。
* 自动恢复只接受前序或失败发布的完整身份和相同目标集合。对 12 种异常证据逐一断言 HTTP 409、发布记录不变、无新序号、无通知。实例不可达时须先恢复可核验状态。
* `SkillPlatformReleaseTest` 覆盖确认、构建升级、部分生效、恢复、延迟回执、正常回滚与撤销。发布写入在同一事务内复核，通知在提交后发送。

执行入口为 [完整守护](../../tools/arch-guard.mjs) 的 `--full --check-ratchet`、双后端与 Android 的 Gradle `check` 以及原始方案第五节的打包和覆盖率命令。PR 的 CI 记录对应提交及每项运行结果。

### #254 本地实测

2026-12-26 在 Windows、JDK 21 上执行，原生工具测试使用 WSL。quick、full、棘轮检查均通过。19 组错误依赖或源码挂载均被拒绝。未提高基线、增加豁免或修改模块依赖白名单。

* Classic、Omni 分别通过 check 和三个 bootJar。两次聚合行覆盖率均为 22,019 / 25,291（87.06%）。发布策略 70 项通过，发布集成测试两个类合计 81 项通过。
* Android check、覆盖率门槛、Lint、双 Debug APK 和 Release 明文禁用检查通过。Iflytek 与 Open 的 Debug、Release 各自通过 82/82 个导航回放用例。原生工具 33 项通过。
* 两个 Web 工程共 111 个测试通过。网关 13 个协议场景通过，9 份篡改样本被拒绝。模型调用取消、队列、线程池及邀请制本地 TLS 联调通过。
* 遥测 V2 冒烟使用 1,000 条种子数据、4 个读者及 5 秒并发窗口，全部可见，丢失 0 条。未执行完整负载测试、外部安全语料、真机或真实付费服务测试。

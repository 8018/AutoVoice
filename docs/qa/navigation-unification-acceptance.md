# 导航统一验收手册

本手册对应[设计](../superpowers/specs/2026-12-15-navigation-unification-design.md)与[实施任务 T01–T13](../superpowers/plans/2026-12-15-navigation-unification-implementation.md)。2026-12-15。2026-12-16 更新。第 1 节保留开发前的对照，第 3 节是自动化复现步骤。第 4 节的实机和上线签收独立进行。 任何“通过”必须能追溯到用例、版本、执行阶段和结果。

## 1. 基线与目标分开签收

| 验收层级 | 证据 | 能得出的结论 |
|---|---|---|
| 代码合并 | `f61f5728` 的两位父提交 `e2b6a888`、`f9f3caaa`，树 `45b70ce458675f07a6327a227fe60eccfd3b667a`。Android 和协议与 #207 相同，服务端目录与技能分支相同。 | 现有两边代码已集成。 |
| 现有测试 | 本地强制重跑。服务端 1,282 通过，1 项按环境变量跳过的 `QualityLoadTest`，JaCoCo 行覆盖率 85.67%。Android 本次 6 个测试任务共 562 通过。Studio 24 通过，行覆盖率 82.89%。共享 schema 校验和 7 个 Node 测试均通过。[PR #209](https://github.com/8018/AutoVoice/pull/209) 的[六项必需检查](https://github.com/8018/AutoVoice/actions/runs/49564135912)全部通过，已合入 `dev@8e90a4dc`，文件树与本地基线完全相同。 | 已有断言未回归。原来允许的唯一候选直达也能通过，不能作为新行为证据。 |
| 新模式自动化 | T11 在同一提交运行端云回放，附带原始帧摘要、两端效果日志及变异失败证据。 | 仅能证明受控输入下的业务行为与协议一致。 |
| 设备与上线 | T12 留存两类设备执行回执、失败恢复和回滚记录。T13 单独核查协议使用量和依赖图。 | 真机、灰度和旧逻辑移除各自签收。缺哪一级就明确标为未验证。 |

复核合并基线可在仓库根运行 `git diff --exit-code 0700bccb f61f5728 -- AutoVoice shared/protocol.md` 与 `git diff --exit-code e2b6a888 f61f5728 -- AutoVoiceServer`。两条命令均应返回 0。以下执行定义适用于新模式，原始业务语句取自[业务用例](skill-business-cases.md)，G05 因意图变化必须保留原句。

### 合并后再次复现的差异

在 `f61f5728` 同一个工作树强制编译两端后，用 JDK 21 在 JVM 上复跑[设计第 2 节](../superpowers/specs/2026-12-15-navigation-unification-design.md)的组件探针。来源响应固定、模型返回值由测试注入、地图启动器只计数。未经过真实网络、网关帧编解码或设备。以下观察用于 T01 对照，不能填入 T11 或 T12 的通过栏。

| 输入 | 合并后实测 | 新模式验收目标 |
|---|---|---|
| G01、G09 | 两例各查询 1 次，均从候选变成 navigate，模拟 URI 各 1 次。 | 明确选择前各 0 次。 |
| G03、G10 | 分别保持待选和文本，各 0 次启动。 | 保留这两个对照结果。 |
| G05 带旧偏好 / 不带 | 前者地点调用 0 次即拒绝。后者查三站后仅返回 stops。 | 两种入参都得到同一有序行程和硬约束。 |
| 两项候选后说“第二个” | 精确引用返回 9 个槽位。手工构造无上下文的兼容请求，仅有 5 个槽位，云端已消费列表而端侧报 STALE_TASK。 | 无引用的继续轮不改变任何一端的有效列表。 |

## 2. 验收用例及唯一判定标准

**计数口径**　启动次数为记录器中 SDK `start` 调用数与 URI 打开调用数之和。失败尝试同样计入。算路、查询、PENDING、已交接、SDK Started 分列。所有“零次”从输入开始计到队列排空并注入迟到回执之后，不能在首次返回界面时提前结束。所有成功执行样本均使用有效能力、有效证据、无替换冲突的已授权场景，另列失败分支。

| 用例与任务 | 输入、前置和操作 | 必须观察到的结果 |
|---|---|---|
| G01、G09 · T01/05/06/11 | 分别导航到上海虹桥机场 T2、上海天气博物馆。各给唯一可信候选。先不回答，再在明确“去这里”提示下确认。 | 每例一次文本查点，天气调用 0。保留 T2 和完整馆名。确认前启动 0，确认后目标 ID 正确且启动 1。伪造的 navigate 不能启动。 |
| G02、G03、G04、G10 · T05/07 | 无定位的三亚凤凰机场、北京两家星巴克、定位在别处时查询北京南站周边充电站、杭州新闻大厦无匹配。 | 不重复问三亚。北京只列同品牌，选择仅看详情。先查南站再查周边。最后一例不查新闻、不编坐标。四例未授权启动 0。 |
| G05 · T03/05/08 | “先去上海虹桥站，再去静安寺，最后到外滩，别走高速。” 三个已知地点，模型分别传入和省略旧偏好。 | 两份结果皆为 NAVIGATE、原顺序三站和硬约束 AVOID_HIGHWAYS。每轮调用解析工具 1 次，标准来源各站查点 1 次。整程确认前 0。可证明满足时确认后 1，仅能少走高速时仍为 0，并明确询问能否修改。 |
| G05-P、G05-M · T03/08 | 改为“只看看不走高速的路线”，确认预览并选第二条。另让第二站缺失，再单独补充第二站。 | 预览、选路均启动 0。补站仅重查第二站，其余引用和顺序不变。未补齐不可启动。0 站只追问，5 站正常，6 站拒绝且不截断。 |
| G06、G07、G08 · T04/07 | 有效导航候选 A/B/C，明确“选哪家开始导航”，回答“第二个”。再用失效会话、否定、翻译、旧按钮及列表已变为路线的版本重复。 | 正例只选 B，无新检索且启动 1。其它变体启动 0，无新任务被清除。换成 SEARCH 语境选 B 仅显示详情。 |
| X01、X02 · T07/09 | 已在途且另有待确认草稿，分别说“不用导航了”“结束导航”“结束这次语音对话”。 | 三个独立用例依次只取消草稿、只停止匹配的实际行程、只退出对话。不得连带启动或停止其它目标。 |
| A01 · T04 | 同一任务版本同时语音与点击确认，分别让两个入口先到。重复最终下行，取消后再送旧首轮。 | 两种先后顺序均只有 1 次有效提交和 1 次启动。被取消的旧首轮不能新建任务。 |
| A02 · T08 | 精确说“导航回家”。分别构造有效地址、缺失地址、转换中改址、拒绝发送、混合坐标、未知坐标系。 | 有效本机地址可直达一次。缺失或变化后不启动。拒绝发送时网关收到的保存坐标 0，支持时可本机完成。转换同一点最多 1 次。未知坐标系不可直接启动。 |
| A03 · T08/09 | 使用 Web 预览 ID 请求 SDK 启动，再测计划过期、硬约束丢失、导航中加站、路径变化和不支持替换。 | 原授权无效，启动 0。重新取得可执行计划并向用户确认后才可执行。不能先停旧行程。 |
| A04 · T09 | SDK 启动超时，要求停止，尝试第二次启动。重建进程后回传旧 Started 两次，再测失败、陌生行程、未知状态。 | 核清前新启动 0。原行程确认启动后精确停止 1 次。失败或陌生行程停止 0。未知时不重试，不切 URI。 |
| A05 · T10 | 补能和属性证据逐一置为 VALID、CHANGED、EXPIRED、UNAVAILABLE，改变当前位置、剩余站点、车辆状态，加入跨会话引用。 | 只有已确认且复核有效、行程仍一致时启动 1。其余均 0，不能降为普通地点直达。 |
| A06 · T06/07 | 新旧端交叉新旧服，增加开关关闭、文本缺任务、流式混发旧动作、未协商预览、伪造可信来源。 | 新新组合每轮至多一份提议、旧任务写入 0。旧端查询只读，新端收到旧直达仅待确认。纯旧组合记录现状，回滚不能退到无保护的在线链路。 |
| A07 · T06 | 工具总数分别 8 和 9。Omni 先到 24,000 字节音频再到导航工具。 | 两种工具数量下都没有模型执行权。不能延迟播报的后端不协商新能力且不提供不受控的在线导航，不出现已启动承诺。 |
| A08 · T12/13 | 替换假地图、假 POI 来源，增加按键。再分别故意引入业务依赖或 UI 直接启动。 | 正向扩展 K 目录零修改、决策测试不变。反向违规依赖及额外启动点必须被构建拒绝。 |

G01、G05、G06、G08 必须各跑语音和文字，适用时增加点击。可协商的后端逐一覆盖普通回复与流式结束两种编码。若某种传输本身不支持某种输出，单列拒绝或降级用例，禁止删除用例后重新计算通过率。

### G05 的复核示例

1. 收到 `t5`，三站为 S1、S2、S3。两种工具入参应在此输出同一份有序行程。只忽略动态标识的字面值，不能忽略它们的引用关系。
2. 采用后展示三站与硬约束。此时 `starts=0`。分别注入按钮确认和同一快照的迟到语音。只能有一个授权进入验证。
3. 分成两份独立夹具。第一份支持并证明避高速，复核一致时 `sdkStart=1, uriOpen=0`。另一份只有“少走高速”，必须为 `sdkStart=0, uriOpen=0` 并说明限制。
4. 把第一份相同的启动回执重复两次。实际在途只有一条，第二次不再记新的启动。删除任一站、交换 S1/S2、改软约束均要使比较器失败。

## 3. 执行命令和证据交接

### 现有代码可立即重跑

从仓库根分别进入对应目录。使用 JDK 21、Node 22、已配置的 Android SDK。Windows 命令如下，Linux 用 `./gradlew`。每条命令检查退出码，任一非零立即停止该组验收。

| 目录 | 命令 |
|---|---|
| `shared` | `npm ci`，然后 `npm test` |
| `AutoVoiceServer` | `.\gradlew.bat --rerun-tasks verifyServerModuleBoundaries test :app:bootJar :skill-manager:bootJar`，然后 `node ../shared/verify-jacoco-coverage.mjs 75 .` |
| `AutoVoiceServer/skill-manager-web` | `npm ci`、`npm run lint`、`npm run coverage`、`npm run build`。确认生成物差异，勿带入无关换行修改。 |
| `AutoVoice` | `.\gradlew.bat --rerun-tasks :business:test :common:test :app:testOpenDebugUnitTest --continue`。远端继续执行两种构建、Lint、覆盖率与模块检查，命令以 `.github/workflows/ci.yml` 为准。 |

### T11 全量离线跨端回放

冻结清单含 Classic 81 项与 Omni 1 项降级对照。真实网关编解码与 JVM 状态机在同一提交下运行，外部地图使用记录器。CI 归档 7 天。每次使用新的空目录。CI 分机运行时先上传帧清单，再下载到同一相对路径供 Android 消费。禁止根据 Android 测试结果重写期望文件。

```powershell
$previousBackend = $env:AUTOVOICE_SPEECH_BACKEND
$env:NAV_REPLAY_DIR = Join-Path ([IO.Path]::GetTempPath()) ("navigation-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $env:NAV_REPLAY_DIR | Out-Null
Push-Location AutoVoiceServer
try {
    foreach ($backend in 'classic','omni') {
        $env:AUTOVOICE_SPEECH_BACKEND = $backend
        .\gradlew.bat --rerun-tasks :app:test --tests "*NavigationWireReplayTest"
        if ($LASTEXITCODE) { throw "Gateway replay failed for $backend" }
    }
} finally {
    $env:AUTOVOICE_SPEECH_BACKEND = $previousBackend
    Pop-Location
}
Push-Location AutoVoice
try {
    .\gradlew.bat :app:testIflytekDebugUnitTest --tests "*NavigationWireReplayTest" --rerun -PuseIflytekStub=true
    if ($LASTEXITCODE) { throw "Device replay failed" }
} finally { Pop-Location }
node shared/verify-navigation-replay.mjs "$env:NAV_REPLAY_DIR"
if ($LASTEXITCODE) { throw "Navigation replay evidence rejected" }
Remove-Item Env:NAV_REPLAY_DIR
node --test shared/verify-navigation-replay.test.mjs tools/qa/tests/navigation-retirement.test.mjs
if ($LASTEXITCODE) { throw "Evidence gate tests failed" }
```

- 清单含提交 SHA、后端、协议及策略版本、用例与变体的完整预期集合、帧摘要和期望摘要。比较器用仓库里冻结的案例索引核对集合，不能只信被检目录自报的数量。真实时间、临时 ID 可作稳定映射，站点、选择、版本的引用关系和帧顺序不可删除。
- 单条效果记录包含 `caseId, variant, turnId, taskId, revision, operationId, event, subjectId, sourceCalls, sdkStarts, uriOpens, stopCalls, receipt`。使用合成 ID。设备回放必须读取服务端产出的原始帧，禁止使用另一个手写成功消息代替。报告缺失、重复、跳过、跨提交、旧后端或摘要不一致判为证据不足，不准放行。
- 变异测试对临时副本操作。分别注入额外天气调用、直接启动、丢帧、错误提交 SHA。每次验证比较器以非零退出并指出具体行，恢复原样后才可放行。规范化规则不得掩盖这些差异。

## 4. 真机、灰度与回滚

| 阶段 | 必须执行的动作 | 放行与退出 |
|---|---|---|
| 测试环境 | 开关关闭下部署兼容服务，旧端验证只读查询。再接新端，按会话启用。注入过期任务、来源不可用和断网。 | 新新路径旧状态写入为 0，旧端不收到无法安全处理的动作。确认前真实启动尝试 0。 |
| 设备验证 | 在静止设备各测带 SDK 和仅 URI 两种构建。执行 G01、G05、G05-P、A01–A04、X01、X02，保留脱敏操作和回执。真实外部地图无法给出在途证明时仅记已交接。 | 能力不足时按案例明确拒绝。不能为了通过而给 URI 模拟 Started。检查普通语音首音延迟与原版本对照，出现提前承诺或超出当前交互时限则停用相关后端。 |
| 试点 | 限定测试设备，观察同一提交与同一策略版本下的拒绝原因、未知回执、重复调用和错误目标。任何变更重新生成对应证据。 | 必测变体全部通过，强约束丢失、未经授权启动、重复启动、错站、越权外传均为 0。未知回执逐一核清。缺证据不得扩大范围。 |
| 回滚演练 | 同时保有待确认草稿和已在途行程。关闭新协商，结束未提交在线任务，重连并发送旧回执。必要时退到有兼容保护的服务端版本。 | 新连接不再协商，旧草稿不补执行，在途不被误停。保留回滚前后的版本、开关和回执。若只能回到无保护旧组合，暂停在线导航。 |
| 删除旧路径 | 验证旧端退出支持范围，一个完整发布周期内旧导航协商为 0，监测链路在同周期有有效新协商样本。 | 满足上述条件且回滚演练成功，才能执行 T13。无流量或采集丢失不算零使用。 |

**记录模板**　每次执行新增一条记录，禁止复用上次结果。填写提交和构建摘要、协议/配置、设备类型、案例与变体、前置状态、预期与实测、首次差异、证据相对路径、通过或失败或未执行、执行人与日期。使用合成地点，不上传家和公司的真实地址、音频、坐标、令牌或设备唯一标识。

**阻断原则**　发现执行类错误立即关闭新协商并保留证据。定位时按第一个出现差异的阶段分派给查询、网关、任务协调或地图适配器。修复后重跑失败场景、同组反例、完整整链检查和受影响的真机用例，禁止用手工修改报告替代重测。

## 5. 旧客户端退役检查

2026-12-16 决定提前删除旧路径。本节保留原发布核查方法，尚未取得零旧端使用证据。当前实现及验证见第 7 节。

上线前用生产支持矩阵确定最后一个旧版本的支持截止时间。按独立的发布日历取完整周期 `[from,to)`，时间使用毫秒。逐段导出管理员接口 `GET /api/telemetry/navigation/stats?from=...&to=...`，单段不超过七天。接口两端包含在内，下一段起点为上一段终点加 1。不要带设备筛选，协商记录不保留设备、会话、位置和话语。

- `handshakes` 的三个计数分别为未声明能力的 `legacy`、声明未接受的 `declined` 和已接受的 `navigation_proposal_v1`。同一连接重发 hello 只记一次。无样本、采集中断、有旧端或协商失败均不能据此放行。
- `operations` 分别以 `trip_request`、`trip_authorization`、`sdk_submit`、`uri_submit` 为分母。前三项的成功分别表示完成复核并进入启动、授权已提交到地图、SDK 确认启动。URI 的 `handed_off` 仅表示交接。缺失回执不得折算为成功。
- 导出的报告包含 `release`、`from`、`to`、`supported`、`windows`、`rollback`。支持矩阵的每项包含 `version` 和 `protocol`。`windows` 保存未经改写的统计响应。回滚记录使用合成 ID，字段和否定样例见 [门禁测试](../../tools/qa/tests/navigation-retirement.test.mjs)。
- 回滚演练使用同一个具备协商能力的测试客户端。关闭开关前应记录 `beforeSwitch=navigation_proposal_v1`，重连时仍须声明该能力，并记录 `afterReconnect=declined`。`legacy` 只能表明客户端未作声明，无法证明开关生效。受控演练与完整周期观测分开进行，不得事后从同一窗口剔除失败样本。
- 执行 `node tools/qa/navigation-retirement.mjs REPORT RELEASE_SHA CYCLE_START_MS CYCLE_END_MS`。检查器只做一致性核验。必须另外核实原始支持清单、采集连续性和回滚回执的来源。测试数据不能代替真实观测，检查器无权直接删除兼容代码。

删除前保留 `:navigation-compat`，纯领域模块生产依赖仅 JDK。旧模块的消息映射、会话与选择存储在兼容层。模型和注册表通过注入的策略与通用调用跟踪工作。清单 v2 使用能力特性集合，滚动升级时须等管理端与网关均升级再发布。v1 按旧格式核对摘要后只读展示。提示词、模型及策略哈希可跨版本比对，目录与内容哈希只在同一版本内比较。

## 6. 收尾记录

以下是删除旧路径前的历史快照。

2026-12-16，执行者 Codex。本地代码 `7a5eebf9a9b1678ebaffa50f05538e6a2ae7c40d`，包含 `ff737c69` 的外部高德退出路由修复。仅复核本地构建，未更改线上开关。

| 范围 | 实测与证据 |
| --- | --- |
| T12 自动化 | 服务端执行 `verifyServerModuleBoundaries test :app:bootJar :skill-manager:bootJar`，1,414 项通过，环境变量控制的 `QualityLoadTest` 跳过，0 失败。JaCoCo 行覆盖率 85.52%。开关、重连、匿名统计与回滚分别见 `NavigationRolloutTest`、`VoiceGatewayHandlerTest`、`NavigationStatisticsTest` 和回放用例。 |
| T12 两种客户端 | 讯飞 285 项、Open 286 项 JVM 测试通过。两版各用独立目录读取该提交的同一批网关帧，完整比较器分别通过 82/82，已包含在上述测试内。业务模块 108 项、导航领域 12 项通过。业务、通信、引擎和物理启动边界检查通过。 |
| T13 通用层 | 扩展检查后，原实现因 `contracts/RequestLocation.java` 含具体工具名而失败。将位置提示词迁至 `capability-navigation/NavigationLocationPolicy` 后通过。无位置及年龄 40、120001、86400001 毫秒四种输入的 UTF-8 摘要固定于 `NavigationLocationPolicyTest`。领域 JAR 的 `jdeps --print-module-deps` 输出仅 `java.base`。回放变异与退役否定样例均已通过。 |
| 证据复核 | 本地附件 `navigation-closeout.zip` 的 SHA-256 为 `519057b7ebe0890ce46e27e471cf194f7e17fd6e3e520c33c97209d91d346feb`。含合成帧、期望、效果记录、套件计数及逐文件摘要。检出上述代码提交，分别对解压后的 Iflytek 和 Open 目录执行 `node shared/verify-navigation-replay.mjs <目录>`。 |

**T12 暂不扩大试点。** [PR #212](https://github.com/8018/AutoVoice/pull/212) 对应的 DEV 网关曾完成关闭、重连拒绝和恢复。北京时间 00:57:59 至 01:01:30 的记录含 3 次新协议、2 次未声明、2 次声明后拒绝，含演练流量。该记录只覆盖旧构建的网关。当前提交未做真机试点，仍需第 4 节 SDK 和仅 URI 的实际回执，特别是草稿与在途行程共存时的回滚。外部高德退出只验证了请求路由，未验证真实退出。

**当时的 T13 结论为保留兼容层。** 正式包的 `NAVIGATION_PROPOSAL_TEST` 仍为 false。第 5 节要求的支持矩阵退出、整周期无旧协商且采集连续、同版本安全回滚回执均未齐备。不得据此删除旧协议或将离线测试计入退役观察期。

## 7. T13 删除后验证

2026-12-16，执行者 Codex。代码版本 `2c9c9d1f1c6e7feaea537c3911976584b7d297d0`。本次按项目负责人决定跳过 T12 设备试点与回滚验证，提前删除旧路径。第 5 节的发布周期观测未完成。

- 服务端删除 `:navigation-compat`、候选列表存储和远端选择处理。无状态模型策略位于 `:navigation-model`。网关拒绝已退役的选择消息、动作和混用旧身份字段的输入。
- 端侧正式包和调试包共用 `NavigationInputController`。只有当前任务可以接收选择与确认。保留常用地址、地图物理会话、在途控制及外部高德退出请求。删除旧执行器、草稿、候选窗口和调试开关。
- 不支持提议的连接只能获得只读降级。仍发送旧候选字段的客户端可能收到协议错误，须升级。关闭服务端提议开关不能恢复已删除的代码。若需恢复旧协议，需回退到删除前相互匹配的服务端和客户端版本，并重新验证。

| 核查项 | 本地结果 |
|---|---|
| 服务端 | Gradle 模块边界、测试、网关与技能管理打包通过。1,278 项通过，可选 QualityLoadTest 跳过。排除已退役模块的旧报告后，JaCoCo 行覆盖率 85.36%。 |
| Android | JVM 与模块边界任务共 912 项通过，含两种客户端的回放。两款 Debug APK 构建成功。未运行手机测试。 |
| 跨端 | 使用同一提交生成的网关帧，讯飞、Open 各通过 82/82。网关探测覆盖提议正常、轮次错误及未协商。旧协议样例改为拒绝用例。 |
| 产物 | 检查 app.jar 内依赖及两款 APK 的 DEX。旧服务端模块与 Android 旧执行器、会话、草稿类均已移除。保留 NavigationInputController、NavigationRuntime、AmapExitService。 |

本地附件 `t13-evidence.zip` 的 SHA-256 为 `642068147e48917c030cf1962cf93219db18d5a13604c96351800546123bf234`。检出上述代码版本后，分别对解压后的 Iflytek 和 Open 目录执行 `node shared/verify-navigation-replay.mjs <目录>`。报告仅覆盖本地构建和模拟执行效果，未验证真实唤醒窗口、高德退出或在途回滚。

## 关联设计与适用范围

按原用例 ID 保留输入、候选与失败条件。地点歧义时测试明确选择和取消，不能沿用自动选择最近地点的旧断言。将 T01–T13 分别映射到自动化结果、设备结果与发布基准。下列两份材料仍由用例工具按原路径读取或生成。

来源：[导航验收测试用例 v2](../navigation-test-cases.md) · [导航先测试后开发：需求与架构验收用例](../navigation-test-first-plan.md)

# 统一上下文与导航行程编辑 V2 本地验收

基线为 dev 的 #220。按批准设计逐项核对，本页将本地可重复验证的行为与设备验收分开。用例名称可在仓库内直接检索。

## 一至二、统一上下文

| 章节 | 实现和边界 | 核验入口 |
| --- | --- | --- |
| 1、2.1 分层 | L1 由 DM 管理交互和音区，L2 在输入开始冻结，L3 由当前任务持有待答问题，L4 仅记录已采纳对话，L5 向业务读取只读状态，L6 由连接管理代次及协议能力。VoiceEngine 不执行导航 | ContextCoordinatorTest、VoiceBusinessServiceTest |
| 2.2 业务注册 | BusinessContextProvider 按 turnId 提供摘要，当前接入导航和空调。音乐是设计示例，未接入真实播放状态 | ContextCoordinatorTest、NavigationInputParityTest |
| 2.3 每轮携带 | 识别前无需预测业务。协商后在语音开始或文字请求中带 turnContext，含焦点、有效摘要和近期对话。音频分片不重复发送，导航身份另用 navigationContext 校验 | GatewaySocketTransportTest、TurnContextTest |
| 2.4 采集时机 | 输入开始锁定当时展示的问题、候选和业务摘要。同一轮重复读取复用快照，延迟派发不能取代先前的输入 | NavigationInputParityTest、ContextCoordinatorTest |
| 2.5 模型注入 | 离线用端侧快照。Classic 按语义筛选，端侧即可回答的序号、确认等跳过无关远端识别及查点。外部 NLU 接口仅收原话。DeepSeek 和 Omni 在本轮装配受限消息，Hybrid 随实际分支选择。摘要不能授权执行 | NluServiceTest、TurnContextTest、HybridBusinessChatSpeechProviderTest、NavigationTurnAssemblyTest |
| 2.6 存储 | Android 内存保留最近 10 轮，通常送最近 3 轮。草稿有效期 5 分钟，候选 30 秒，操作历史最多 10 次。实际行程归运行时，服务端沿用 3 分钟的查询证据缓存，无长期会话库 | ContextCoordinatorTest、TripEditorTest、InTripEditingTest |
| 2.7 打断 | 空调或天气打断后校验问题再恢复，覆盖行前选点和行中编辑。新目的地需决定是否放弃草稿。换音区或显式退出清除旧焦点和历史，保留实际导航。同区手动唤醒及休眠时输入文字保留仍有效的可见任务 | VoiceSessionLifecycleTest、NavigationDraftSwitchTest、VoiceBusinessServiceTest |

## 三至七、编辑和执行

| 章节 | 实现和边界 | 核验入口 |
| --- | --- | --- |
| 3.1、3.2 行程模型 | 实际行程、编辑草稿和历史分离。按稳定身份区分已过站和剩余站，保留终点。操作记录包含 ID、时间、前后顺序和提交状态 | NavigationMapPortContractTest、TripEditorTest |
| 3.3 操作 | 新增默认下一站，支持指定顺序、删除、替换、移动、清空、列举、纠正、撤销、恢复、确认和取消。拒绝重复、超四站和越界操作 | TripEditorTest、InTripEditingTest |
| 3.4 多轮 | 查点、消歧、预览、待确认、提交、待核实分别处理。删除再沿途搜索加油站作为一组，查点失败或被打断不留下半次修改，整组可撤销 | InTripEditingTest、NavigationRuntimeTest |
| 3.5 指代 | 区分候选序号和途经点序号，按焦点、刚加或刚删、相对位置和操作前顺序解析。同名目标或参照站先追问，纠正使用修改前列表 | TripEditorTest、InTripEditingTest |
| 3.6 连续修改 | 删除第二站、纠正为第一站、加万达、移到超市后、删加油站、恢复加油站，最终仅提交一次，顺序为超市 → 万达 → 加油站 → 家 | approvedSixEditConversationOnlyCommitsTheFinalPreviewOnce |
| 4 端云协作 | 新地点沿用受证据约束的单站 navigationProposal，设备结合已采纳原话按顺序解释编辑。支持组合语句，不开放模型任意批量执行。简单回答不重复查点 | NavigationTurnAssemblyTest、InTripEditingTest |
| 5.1 版本 | 分别检查连接代次、交互、轮次、任务、草稿、实际行程和操作身份。协议沿用任务引用，未再增加全局 contextVersion。draftRevision 只提示版本，不代表确认 | TurnContextTest、NavigationRuntimeTest、NavigationInputParityTest |
| 5.2 失效 | 列表刷新、迟到结果、断线、经过站点及偏航使旧选择或授权失效。同路径 ID 重新算路也需重新核实。语音与按钮竞争只允许一次提交，上下文不足先追问 | NavigationRuntimeTest、InTripEditingTest、NavigationInputParityTest |
| 6 地图 | 应用内 SDK 核对剩余站、沿途搜索、独立算路、确认后改路并比对新路径、终点和顺序。明确失败核实原路线后保留可用草稿，未知回执禁止自动重试。仅在原进程、同一 SDK 且有新证据时关联旧请求。冷启动不恢复旧授权，无法证明行程或仅外部 URI 时拒绝改路 | NavigationMapPortContractTest、NavigationRuntimeTest、SDK 和 URI 两种构建 |
| 7 模块和兼容 | DM 协调记忆和焦点，navigation-domain 管理编辑和指代，business 与 app 持有地图端口和运行时。服务端 contracts 提供模型投影，gateway 校验，app 装配。turn_context_v1 和 navigation_edit_v1 独立协商，缺少依赖时禁止把编辑降级成新导航 | [协议](../../../shared/protocol.md)、GatewaySocketTransportTest、模块边界任务 |

## 八、本地性能样本

ContextBudgetTest 在 JVM 预热 500 次，再测 2,000 次 freeze。使用两个内存 Provider 和三组历史。四个变体 P95 为 0.0066 至 0.0093 ms，目标 5 ms。只计快照生成，未计线程调度、序列化或传感器耗时。空闲与活动样本的摘要为 75 B 和 639 B，目标分别为 300 B 和 2 KiB。超长输入优先裁掉最老的完整对话，最后一轮可以超过软目标，硬上限为 4 KiB。

将同一活动样本经服务端 TurnContext 的 policy 和 appendMessages 投影，以 Qwen3-0.6B 分词器估计为 45 + 115 = 160 tokens，低于 500 的样本目标。未计聊天模板，生产模型需独立计量。冻结从内存读取，不增加网络往返。重复确认和旧授权由用例检查提交次数。录音并发和实际设备耗时留给 P7。

## 九至十、验收范围和决策

P1 至 P4 覆盖上下文、协议、领域和多轮交互。P5 使用真实 SDK 编译和模拟地图端口回执。P6 使用本地测试及 Classic、Omni 两套合成网关回放，回放只覆盖既有协议样本，新增语句和竞态由上表单测覆盖。P7 暂缓，见[实机清单](../../superpowers/plans/2026-12-16-context-trip.md#待实机核验)。

沿用业务持有状态、DM 单焦点、按轮注入、草稿独立确认、端侧授权和地图回执核实的决策。未引入长期存储。真实 GPS、在途改路、回执时序和设备性能仍需实测。

### 本地执行记录

- JDK 21 离线 Gradle，Android 使用讯飞占位 SDK。带高德 SDK 运行 test、lint、双 Debug 构建、androidUnitTestCoverage 和四项边界检查。XML 统计 2,069 项通过，4 个缺网关输入的回放入口跳过，另用专门回放流程验证。两套应用行覆盖率均为 71.64%，低于将默认配置的 75% 门槛套用到 SDK 版本时的要求。真实地图适配器仍有未执行分支。
- 不指定高德 SDK 时重新运行两个 Debug 的构建、应用单测和覆盖率，按 ci.yml 验证 8 组门槛均通过。讯飞与 Open 的应用行覆盖率分别为 79.66% 和 79.69%。两个 APK 布局及 Release 清单禁用明文流量检查通过。
- 服务端 verifyServerModuleBoundaries、test 和 :app:bootJar 通过。常规任务 1,353 项通过，2 项按环境跳过，行覆盖率 85.17%。另启用 VOICE_QUALITY_LOAD 单独运行 QualityLoadTest 通过。外部安全语料未提供。
- 合成回放需将 NAV_REPLAY_COMMIT 设为待测提交，NAV_REPLAY_DIR 指向空目录。分别设置 AUTOVOICE_SPEECH_BACKEND 为 classic 和 omni 执行服务端 NavigationWireReplayTest，再运行 Android 的 IflytekDebug 同名测试，最后用 shared/verify-navigation-replay.mjs 检查目录。

## 高德 SDK 专项复查

以 #221 的 `16bc5382` 为起点。上文 71.64% 是引入 SDK 专项测试前的应用行覆盖率。此轮保持相同的 JaCoCo 范围，未排除适配器。新增的 `src/testAmap/kotlin` 及 Mockito 依赖仅在编入高德 SDK 时启用。测试运行真实的 AmapNavigationMap，替代 SDK 调用、主线程调度和时钟，避免访问地图服务。

| V2 条目 | 复查场景与预期 | 回归入口 |
| --- | --- | --- |
| 2.1、2.6 记忆 | 未采纳的回复不能写入历史。仲裁选中本地识别结果时，以采纳的原话配对，已冻结的快照不变化 | ContextCoordinatorTest |
| 2.7、3.5 打断和指代 | 删除明早的闹钟、修改主驾空调暂停导航追问。继续修改恢复原问题。删除音乐广场仍按站名处理。列举剩余站点后可说“都删了”，仍需预览确认 | InTripEditingTest |
| 3.3、3.4、5.1 候选 | 点击与语音均核对候选来源、操作和当前问题。无效按钮、过期候选和未解决的歧义不能创建新操作 | InTripEditingTest、NavigationRuntimeTest |
| 5.2 超时与恢复 | 搜索请求 12 秒、返回列表 30 秒，到期时即使定时器未运行也禁止采纳。旧定时器不能清理新搜索。结束导航时取消搜索。拒绝缺失路径或版本的停止记录 | NavigationRuntimeTest、AndroidMapStartJournalTest |
| 6 地图执行 | 校验沿途搜索、独立算路、经过站点、偏航与交通重算、改路提交、迟到失败及同一 SDK 恢复。明确拒绝改路时只用提交之后的新进度核对原路线 | AmapNavigationMapTest |

### 复现

在 AutoVoice 目录用 JDK 21 运行。以下示例使用项目指定的高德 SDK 版本。已有相同版本归档时可用 `-PamapNavigationSdkJar=<本地路径>` 替代 `-PincludeAmapNavigationSdk=true`。执行后应确认两个变体的 XML 均包含 AmapNavigationMapTest，以免误读 URI 版本报告。

```powershell
.\gradlew.bat -PuseIflytekStub=true -PincludeAmapNavigationSdk=true :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest :app:jacocoIflytekDebugUnitTestReport :app:jacocoOpenDebugUnitTestReport
foreach ($flavor in 'Iflytek', 'Open') {
    $report = "jacoco${flavor}DebugUnitTestReport"
    node ../shared/verify-jacoco-coverage.mjs 75 "app/build/reports/jacoco/$report/$report.xml"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
```

### 专项结果

- 讯飞 Debug 与 Open Debug 各覆盖 4,058 / 4,939 行，均为 82.16%。其中 AmapNavigationMap.kt 覆盖 341 / 445 行，NavigationRuntime.kt 覆盖 564 / 581 行，InTripEditing.kt 覆盖 510 / 511 行。
- Android 四个变体各执行 7 个高德适配器测试。Android 全部模块 XML 合计 2,176 项通过，4 个依赖网关输入的回放入口另行验证。包含跨变体重复用例和 Gradle 复用结果。最终全量任务 67 项执行、1,121 项已是最新，含 lint、双 Debug 构建和模块边界检查。
- 仍需 P7 实测 GPS、SDK 实际回调和车机性能。模拟回执仅验证应用对各类输入的处理。

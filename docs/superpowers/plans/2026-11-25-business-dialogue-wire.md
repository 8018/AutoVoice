# 通用业务对话协议接线计划

沿用已批准端云DM架构及11月明确选择后执行政策；用户要求连续完成所有当前任务，每批完整门禁通过后直接继续。此文件固定内部实现细节，无需重复产品决策。

## 批次9：类型化传输及采用边界

正常：六种directive在Java Reply→OnlineSpeechResult→SegmentResult→GatewayDownlink→Kotlin Reply中完整保留。ASK_INFO/SELECT/CONFIRM不进入BusinessHandler；通过当前轮检查交业务DM入口。失败/边界：字段缺失、非法坐标、重复候选、超限载荷、未协商和混合旧身份拒绝。多轮：旧连接能力清空、旧轮不交DM，控制事件回包不伪造segment或ASR。

绑定真实contracts、GatewayCodec、SegmentPipeline、GatewayTextEndpoint、GatewayPayloadParser、ResponseDispatcher测试，先观察RED。共享fixtures用于双端一致性，不代替真实模块测试。新能力默认不广告，直到批次10/11实际服务及客户端采用链路接通。旧协议全套门禁不减少。

- [x] Java/Kotlin类型、Codec、真实回复/候选/分发端口；55共享样例。新增拒绝回执关联与Unicode边界测试，先RED后修复。
- [x] 独立审查CLOSE.reason不一致2项RED→GREEN；完整回归hello清理竞态另2项确定性RED→GREEN，锁外效果不变，复审通过。
- [x] server802/Android JVM542/QA57，模拟器Runtime20+SDK启动2通过；实际dev b67bd953f2626ebef67030d3372b83bb88fa3e50四门禁53/3/8/3通过。证据 `docs/99-archive/qa/navigation-completion-runs/20261125-dialogue-wire/README.md`。
- 本批只完成传输及接入口，立即进入后续业务服务/应用采用链路；不结束整个开发任务。

## 固定v1格式

- 新回复payload：kind=dialogue, dialogue=下述proposal；语音回复保留segmentId/asrText。事件回复带inReplyToEventId，不能同时带segmentId/requestId/asrText。外层旧扩展规则不变；dialogue内部严格类型和大小校验（UTF-8最多65536字节）。
- proposal字段：businessTaskId、baseRevision、nextRevision、proposalId、expectationId（交互型必填，其他可省略）、domain、expiresAtMs、directive。身份为`[A-Za-z0-9_-]{1,128}`；revision非负安全整数，next=base+1；expiresAtMs正安全整数。domain为同样身份格式。
- directive公共字段type、prompt（非空且最多2048字符）；completion为RETURN_TO_CLOUD、LOCAL_EXECUTE或NONE。除对应分支字段外不接受其他行为字段。
- ASK_INFO：slot（身份）、answerType=PLACE/CITY/DATE/TEXT，completion=RETURN_TO_CLOUD。
- SELECT：candidateSetId、candidates（1..20，不可变且candidateId唯一）；每项candidateId、label（1..512）、可选command。completion=RETURN_TO_CLOUD或LOCAL_EXECUTE；后者每项必须含command，commandId唯一。
- CONFIRM：objectId、可选command；completion=RETURN_TO_CLOUD或LOCAL_EXECUTE，后者必须有command。
- EXECUTE：command，completion=LOCAL_EXECUTE；只是类型化命令，不因收到回复就执行，仍由DM检查当前任务与明确确认事实。
- RESULT：completion=NONE，无附加字段。
- ERROR：code（身份），completion=NONE，无附加字段。
- command：commandId、type=NAVIGATE、destination={label,latitude,longitude,coordinateSystem}。label1..512；坐标有限、合法范围；coordinateSystem=WGS84/GCJ02。暂不以任意Intent或字符串槽位包装命令。
- businessContext：businessTaskId、businessRevision、expectationId，固定于输入开始；不与旧navigationTask/selection字段并用。
- dialogue_event payload公共字段sessionId、eventId、event、businessTaskId、baseRevision。ADOPT_PROPOSAL加proposalId；SELECT加expectationId/candidateSetId/candidateId；CONFIRM/REJECT加expectationId/objectId；CLOSE加reason；EXECUTION_RESULT加proposalId/commandId/result（HANDOFF_ACCEPTED/STARTED/FAILED/UNKNOWN）。
- dialogue_event_result：inReplyToEventId、businessTaskId、status、可选proposalId/committedRevision；status=ACCEPTED/DUPLICATE/STALE_REVISION/EVENT_CONFLICT/CONTEXT_MISSING/TASK_CLOSED/EXPIRED/BUSY/INVALID_REQUEST/UNSUPPORTED_CAPABILITY。控制回执不能伪造语音回复。
- 能力business_dialogue_v1必须双方交集且本地消费者已安装才启用。旧客户端/旧服务端继续旧协议。未接线阶段不发布此能力，Codec支持不等于已启用产品。

## 后续连续任务

10. BusinessDialogue端口与服务、Navigation策略、GatewayDialogueEndpoint连接所有权/输出许可/采用/固定上下文；classic及omni共用。
11. 端侧复用TaskDialogueCoordinator的ASK_INFO/SELECT/CONFIRM期待、选择/关闭/超时/断线、事件去重与执行结果；AppDialogueManager及输入快照接线。不得创建第二套麦克风/播放状态机。
12. 缺目的地补槽、多轮修正、选择后执行、测试机票多槽位策略（不出票）、只读工具限制和迟到结果，补齐实际集成用例及完整dev基准。
13. 模拟器最终回归；实际SDK行中提交/停止确认仍按证据处理。真实人声/驾驶、车辆能源和实时充电信源等外部条件缺失时明确阻塞，不用假数据宣称完成。
14. 审计补充：E02–E04现有草稿新增/删除/重排入口仅UI可达，需补绑定搜索/行程/草稿版本的语音路由及歧义处理；E01当前绕行成本始终未知，需补同起点/策略/剩余行程的独立对照计算与失效机制。
15. H02–H04补可信、带时间戳的车辆/站点输入契约和可测试规划核心；A07/A08补属性证据校验契约；I04/I05核对可信身份/冲突处理边界。实际车辆能耗、实时站点/属性、账户和说话人来源仍缺，不能把夹具或能力拒绝计为端到端支持。
16. 收尾修订陈旧交付文档（navigation-map-runtime-report等），逐项记录真实绑定和证据层，不批量将目录定义改为通过。

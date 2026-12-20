# 轮次核心封板实施计划 · turnseal

基线 codex/turn-lifecycle @ a5775dfd015b8f26a03ae903cf947643af1e5364，dev 对照 7e1401c2，兼容旧版沿用 ea83ea0c。总控为本批登记对话。开发均用中级思考，每卡独立 codex/turnseal-<小写卡号> 分支和工作树。仅总控验收后按依赖本地合入候选。禁止合 dev、推送、部署和真实车辆动作。

## 范围与顺序

冻结第二次评审 F01–F11。P1 为 F01–07，P2 为 F08–11。沿用原 [验收册](acceptance.md)、[首轮修复要求](repairs.md) 及原默认开关。T15–21、T23、通用重构、性能换索引、匿名兼容 TTL、同连接双裸流协议、导航查询换代、未送达提案回滚另记。出现可复现的核心数据串扰、越权、无终态、资源失控或本批回归才重新开启相关卡。正常同轮落败的在途计算策略不变。

- A　F01/F02 录音拒绝统一封口，排空和坏信封不串音。前置为本计划。
- B　F03 最终识别有序发布，流式及批量不丢不泄露。前置为本计划。
- C　F04/F05 精确旅行操作和撤权后禁止新工作。前置为本计划。
- D　F06 业务 CLOSE 按权威裁决清理。前置为本计划。
- E　F08/F10 端侧上传清理与慢订阅故障隔离。前置为本计划。
- F　F09 断开新闻发送引用并验证连接可回收。前置为本计划。
- G　F11 外部证据负样本与可信验收。前置为本计划。
- H　F07 旅行生成与真实排空状态一致。前置 C、F。
- I　同版双后端账本、故障注入及兼容矩阵。前置 A–H 全部集成并固定同一 SHA。
- J　同版双后端压力及隔离回归。前置 A–H 全部集成并固定同一 SHA。
- K　同版核心用例与首轮16项定向复验。前置 A–H 全部集成并固定同一 SHA。

A–G 并行。A 独占 VoiceGatewayHandler 与拒绝路径，B 负责 GatewayTurnCoordinator 的 ASR 监听和 SegmentPipeline 的发布顺序，C 负责 provider 与操作登记，D 负责 dialogueEvent 和业务裁决，F 负责新闻端点。共用文件只能在各自方法内修改，由总控串行合并并复查。H 复用 C 的句柄。I/J/K 在同一冻结 SHA 并行，只交各自 docs/qa/turnseal-<卡号>.md。运行输出在仓库外。候选代码或验证工具改变，受影响的验证必须重跑，最终签收统一版本。

## 单卡实现及可证伪验收

每卡先用受控交错在基线上复现，再提交生产改动与永久回归。记录真实失败断言、修复后正反例、命令、测试统计和未测边界。并发测试用屏障、真实处理器和可观察结果，禁止只数内部标志。资源取得、移交、释放各有唯一所有者。保留匿名兼容、重传、内容安全、截止与降级行为。

### A · 网关采集
VoiceGatewayHandler.dispatch、GatewayCodec 和采集锁。确认类型后将排空拒绝、缺 channels、非法 businessContext、采样率异常统一封存，不从坏信封继承 ID。扩展 CaptureLifecycleTest 或同级测试。B=[1] 后拒绝 A 再交 [9,9] 和 end，B 实收仅 [1]，A 零调用，B 一次结算。合法替换仅 [9,9]，同元组重传和普通坏文本不影响 B。流式、批量及终态开关均测。

### B · 最终识别
GatewayTurnCoordinator.onResult、SegmentPipeline.fork 和 transcript。合法可见 final 先获得 FIFO 写位置再释放依赖仲裁，正常退槽不丢，撤权仍拦截。FinalOrder 回归暂停 final_result 记录器、同步 NLU 命中、阻塞 writer，验证 started、唯一 final、decision、reply 相对顺序。覆盖批量、流式、隐藏文本、空文本、重复回调、取消，无锁内等网络。

### C · 操作身份与启动授权
GatewayConnection、OperationSink、TravelGuideService、ClassicOnlineSpeechProvider、HybridBusinessChatSpeechProvider。prepare、admit、generate、cancel 绑定精确操作，禁止先覆盖再校验。撤权与后续阶段启动、会话修改互斥。TravelGW 同逻辑键重连旧 A 晚到不得取消 B，异会话对照，B 完整文档一次，任务与票归零。Edge 在 finish 后阻塞 ASR，显式取消、有效取代、超时或断连后放行，新增模型、工具、旅行与会话修改为零，下一轮路由不变。正常落败不追加取消。交接 H 所需异步结束信号及释放语义。

### D · 业务关闭
GatewayTurnCoordinator.dialogueEvent、GatewayDialogueEndpoint、BusinessDialogueService、BusinessTaskStore。按业务域实际任务关闭结果、连接绑定及原操作清理，禁止按回调时新槽重查。CloseCheck 真实业务状态机验证 EVENT_CONFLICT、拒绝和重放无新增副作用，获准旧 revision 与普通首次 CLOSE 各清理一次，其他任务及重绑实例不受影响，回执仍能送达。

### E · 端侧
GatewayBusinessSpeechChannel、TurnWaitRegistry、GatewayClient、GatewayBridge。以开始发出且尚未结束为清理责任，溢出等本地失败后原代可写则精确取消一次，竞争断连不跨代。Overflow 验证首段后阻塞再加 140 段、worker 取消、异常、换代及真实回环清理。BP 验证正式装配和额外慢观察者，明确必需有序流与可选订阅边界。可选订阅不拖垮业务或 TTS，必需流无法交付允许有界退代，旧等待退出、PCM 不乱序、新代可用。不得静默丢业务帧。

### F · 连接释放
GatewayStreamEndpoint、NewsStreamEndpoint、GatewayConnection。切断关闭后新闻发送能力对连接的持有。PendingRetentionTest / Weak2 正反对照，去掉替身自身 sink 引用，外部强持有未完成 future，新闻开关、取消、超时、取代与断连下验证 PCM 和已关连接可回收，正常新闻仍送达。保留堆或引用链证据。

### G · 证据
tools/qa/turn-lifecycle 下 gate.mjs 及测试、说明。保留 ledger/load/compat 和完整矩阵硬失败。按类型解析可机验原始材料，绑定候选、后端、渠道、用例。未能自动证明的必须显式待人工核验，不得自动 PASS。验证 57 行同一 FAIL 0 tests 文件、空包、零执行、全跳过、失败 XML、错 SHA、跨后端复用、只有消息无动作均不能冒绿，同时保留真实正样本与合法共享原始报告。

### H · 排空
GatewayStreamEndpoint、GatewayDrain、TravelGuideService、HealthController。投递前计入生产者，终止或拒绝准确释放，末帧回执仍计入。TravelDrain 和 GatewayHealthDrainTest 用真实健康 HTTP 接口验证首帧后暂停、远端挂起、尾帧待写、异常、撤销、拒绝。活动工作不能 SAFE，正常完整 start/delta/complete 后可 SAFE，超时只能 FORCED，关闭路径与健康口径一致。

## 封板判据

1. 总控逐卡核分支、ready SHA、差异、负对照及正例，gate 通过才串行合并。最终 batch check 对目标全 INCLUDED，工作树干净。保留被测 SHA 和仅增验收文档的交付 SHA。
2. I 按工具 README 跑 Classic、Omni 的 ledger、inject、旧新端云四组合 compat，核实错配必失败。J 按原 N 的负载口径复跑两后端常规和性能 load、WAIT-07、IO-04/06，保留原始数据与阈值，不沿用旧版通过结论。
3. K 在冻结实现复跑 A–H 新用例及首轮 01–16 适用回归，列测试名、数量、遗漏和证据，至少涵盖 gateway、两 provider、业务域、应用健康与 Android common/engine 受影响测试。总控复查集成调用和关键反例，汇总本次工具证据，缺项不得写已通过。
4. 核心代码封板要求以上均通过，P1 零未结、F08–11 有可复核结果且无资源失控或自动假绿，首轮原有保护无回归。失败按原卡返工，不扩大范围。候选、完整实验室签收与发布分列。完整 LAB 另需同版 133 键及原始材料核验，发布另需 160 个真实设备键、生产库来源、CI 与发布回退授权。未达标记录阻断，不得用历史数据、诊断包或模拟设备代替。

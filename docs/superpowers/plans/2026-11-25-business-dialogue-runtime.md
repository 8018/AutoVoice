# 通用业务DM运行时批次

2026-11-25 执行状态：本批代码、878 服务端/594 Android/58 QA/23 模拟器测试已完成；dev `4a4359b336ec0f5b1e7df1a0c96e26e6dffeddcb` 已实际部署。最终完整门禁因高德 `USER_DAILY_QUERY_OVER_LIMIT` 失败，**本批不打完成勾，下一功能批生产代码尚未开始**。之前同一部署版本的原四门禁和新增9条业务协议通过材料保留，不能覆盖最新失败。详见 [证据](../../99-archive/qa/navigation-completion-runs/20261125-dialogue-runtime/README.md)。

恢复外部额度后先跑 `SDK/run-dialogue-runtime-dev-gate.ps1 -EvidenceDirectory docs/qa/navigation-completion-runs/20261125-dialogue-runtime`（会保留上一轮日志并核对实际部署SHA）；通过后更新 `summarize-dialogue-runtime-gate.py` / `finalize-dialogue-runtime-evidence.py` 的材料，再连续执行剩余功能，不以本批通过为整个任务结束。

前置批次9完整门禁已通过。将原10/11服务及消费者合为一个端到端功能批次，分别测试、统一启用和门禁，避免发布只有一端可用的协议。执行中持续推进，不以单批完成结束整个任务。

## 验收用例（绑定真实模块后先RED）

1. DM01/02/07/08：未获输出许可的纯草稿不能采用、占据或覆盖活动业务任务；stage后才成为可采用pending；同base竞争只提交一次。断线/旧代/取消/过期不能stage或复活，所有暂存和去重有界。
2. DM05/10：两语音后端同一BusinessDialogue端口；audio_start/text_request固定businessContext；ADOPT先处理或明确ADOPTION_PENDING，不能读最新任务或重放PCM。未协商和legacy字段互斥检查在网关入口。
3. DM15/16：帮我导航返回ASK_INFO；采用后回答北京南站属于同任务；返回SELECT候选，未经选择不能EXECUTE。第二个只取已采用第二项的真实坐标/ID。改目的地使旧候选/命令失效，拒识/无结果/超时收口。
4. DM03/04/06/14：eventId同内容回原结果、异内容拒绝；CLOSE精确优先；重复选择/语音点击并发至多一次本地执行；执行回执可合并采用，ACK丢失不补执行。旧回执不动新期待。
5. DM11：AppDialogueManager复用TaskDialogueCoordinator和现有续听生命周期；保存云端业务身份与本地窗口身份，不另建麦克风/播放状态机。ASK_INFO/SELECT/CONFIRM经采用入口，EXECUTE仅有对应当前确认事实才可执行。退出/后台/闲聊/断线同时终止对应业务期待。
6. DM12/13：SET/CLEAR/REPLACE失效依赖，纯准备阶段只读，不能把模型输出当远端写操作许可。第二种机票测试策略验证日期/出发地补槽、候选、确认和更正；必须明确测试行程未出票，不接真实支付/出票。

证据：真实store/service、navigation policy、classic/omni、GatewayHandler/endpoint、Android controller/channel/dispatcher/app模块；新增公共dev业务协议文本门禁，同时保留原完整文本53/route3/voice8/statistics3。模拟器验证真实接线；真人/驾驶继续暂停。

## 端口约定与兼容

contracts新增BusinessDialogue端口，NONE兼容。建议方法available、connect(SessionContext,String connectionId)→SessionContext、disconnect(SessionContext)、complete(SessionContext,String,BiFunction<SessionContext,String,CompletableFuture<Reply>>)→CompletableFuture<Reply>、stage(SessionContext,DialogueProposal)→boolean、validateInput(SessionContext,BusinessContext)→状态、event(SessionContext,DialogueEvent)→CompletableFuture<EventResponse>。EventResponse含receipt及可选proposal。固定ATTR_CONNECTION=`businessDialogueConnection`、ATTR_CONTEXT=`businessContext`、CAPABILITY=`business_dialogue_v1`；具体方法签名落地后先告知集成方。

connect只由已协商的真实连接调用，连接ID服务端生成；客户端不能指定。业务服务不持有WebSocket。网关输出许可通过后调用stage，只有stage成功才发新reply；事件回复也复查当前连接并stage，按eventId回包，不能借用语音segment。

服务应将纯draft与stage分离，扩展现有BusinessTaskStore而不另造参考fake。服务内部未stage草稿有容量及TTL，不能成为已采用状态；领域策略通过contracts端口注入，不引入模块依赖环。旧业务/多站/路线预览等尚未迁移的action保留独立legacy适配；每次输入只能携带一种任务引用，新旧待选交互互相替换/关闭，不能并存为两个活动在线任务。

Android业务控制器提供纯业务期待和事件端口，具体网络由app层GatewayBusinessDialogueChannel负责；普通Reply仍经过当前轮采用边界，事件reply走单独等待。本地执行命令必须来自当前提议且用户明确选择/确认，坐标系不能丢失。默认不开启，组合根确认服务+消费者都接通后才声明能力。

## 任务分工

- 服务端业务模块：BusinessDialogue契约、store draft/stage、业务服务及领域策略、测试机票策略和对应测试。
- Android业务模块：复用任务协调器的通用期待、选择/确认/采用/回执/关闭/断线、单次执行，和真实模块测试。
- 主线程集成：GatewayDialogueEndpoint/handler/两语音后端/app组合、Android channel/组合/UI/输入快照、公共云端门禁及最终模拟器自测。所有测试失败先修复再进入下一功能批次。

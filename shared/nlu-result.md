# AutoVoice 统一 NLU 结果协议 1.0

**统一的是一次理解的最终候选。** 端侧命令词、云端 NLU、云端 LLM 可以表达同一件事，也可以诚实地表达自己没听懂、需要追问或服务失败。只有仲裁后的一个候选能交给对话状态机。动作成功由业务执行结果决定。

沿用 [Intent 1.0](contracts/intent.schema.json)、[网关帧](protocol.md) 和业务处理器。外层 [Schema](contracts/nlu-result.schema.json) 独立版本化。业务代码仍只消费已获准的 Intent。

| 接入点 | 内部表示及兼容投影 |
| --- | --- |
| OnDeviceRaceArbiter.submitLocal | DeviceCandidate 覆盖车窗、停止导航、会话和未命中。错误按旧 unknown 策略等待云端，其他本地引擎仍走旧路径 |
| SegmentPipeline、GatewayTextEndpoint | NluService.candidate 绑定请求轮次，validated 只把合法动作投影为 NluHit，空结果和失败均让位给在线回答 |
| Classic、Hybrid 会话控制 | DialogueControlNlu.reply 在短路 LLM 时保留 cloud_nlu 来源 |
| DeepSeek、Qwen Omni | 有轮次的终局回复附带 SemanticCandidate，纯音频无语义时和独立业务对话仍用原通道。无轮次的旧接口不构造候选 |
| RaceArbiter | 比对已绑定候选和本轮 ID，拒绝错轮结果。保留现有优先策略，来源与分数不决定优先级 |

## 1. 先定义可观察的等价性

对同一轮、同一上下文，比较结果种类。动作再比较领域、意图和按领域解码后的参数。对象键顺序无关，动作数组顺序有意义，单位必须一致。忽略来源、分数、原文和播报措辞。这个比较用于差分测试，禁止拿它跨轮去重。

| 输入 | 应观察到的结果 | 足以推翻等价性的反例 |
| --- | --- | --- |
| 退出当前对话 | 三路若都命中，均为 conversation.exit_dialogue，空槽 | “退出导航后回家”被截成退出会话 |
| 主驾调到 24 度 | 已同步且两侧 21°C 时，执行后主驾 24°C、副驾 21°C、同步关闭 | 只检查主驾，漏掉副驾也变成 24°C |
| 不要打开车窗 | 自由转写不得产生开窗动作 | 用 legacy 的子串匹配处理自由文本 |
| 再升高两度 | 相对调整保留增量，同轮重发只调整一次 | 按来源各执行一次，或把下一轮相同指令去重 |

三路覆盖范围可以不同。例如端侧支持“退下”，云端 DialogueControlNlu 的词表没有该短语。未命中与相反动作要分别统计。线上云端规则命中后可以短路 LLM，无需为了协议一致性额外请求模型。

## 2. 最小对象

~~~json
{
  "version": "1.0",
  "turnId": "turn-7",
  "origin": "device_command",
  "result": {
    "kind": "action",
    "intent": {
      "schemaVersion": "1.0", "domain": "conversation",
      "intent": "exit_dialogue", "slots": {},
      "confidence": 1.0, "source": "rule.nlu"
    }
  }
}
~~~

由调用方在发起请求时绑定 turnId，回调只能使用原绑定。网关通过已有请求或 segment 映射找回该轮。无绑定、已取消、过期或版本不支持时丢弃并记诊断，禁止用收到回调时的当前轮补齐。origin 由可信适配器填写，取 device_command、cloud_nlu 或 cloud_llm。模型参数不能声明来源。旧帧无法区分云端两路时沿用旧链路，不从 source 猜测。

| result.kind | 唯一附加字段 | 仲裁和消费 |
| --- | --- | --- |
| action | intent | 通过领域校验后可参选。由业务路由决定展示、只读查询、会话控制或执行 |
| answer | text | 最终回答，可展示或播报，永远不反解析成动作 |
| clarify | text | 明确追问，胜出后等待新一轮。旧 text 没有追问标记时按 answer 处理 |
| miss | 无 | 本路正常结束但没有匹配，不占用本轮输出，可继续回退 |
| error | code | timeout、unavailable、invalid_result、unsupported、ambiguous。仅更新本路状态，禁止把异常文本当答案 |

partial、pending、流式片段、非终局工具调用、音频和执行回执走原有通道。一次工具循环只能产出一个终局候选。Intent.source 仅诊断，缺失沿用 protocol.unspecified。confidence 保留 1.0 协议要求的 [0,1] 值，既有工具映射的 1.0 仅代表确定映射，不是模型正确概率。禁止跨路按分数排序。新适配器没有有效分数或既有映射约定时不得伪造置信度，先拒绝动作并记录 invalid_result。

## 3. 适配顺序

1. 端侧将 NluResult 中的 unknown 转成 miss。封闭命令词使用对应规则，自由转写使用 LocalCommandRules.strict。不得把未知词拼装成动作。
2. 云端 NLU 从已验证的 NluHit 取 Intent。正常空结果为 miss，解析损坏为 error。供应商 answer 不证明动作成功。原始语义留在诊断边界。
3. 云端 LLM 在工具循环结束后才适配。纯文本为 answer，显式补槽请求为 clarify。车控和退出工具按注册名严格解析参数。每批只允许一个终局工具，不能混入其他调用。混合调用按 ambiguous 拒绝，当前 LLM 接口通过异常完成让位给其他候选。普通查询工具仍可并行。
4. 先验外层结构，再验能力、必填槽、类型、单位、取值和上下文。未知动作返回 unsupported，损坏参数返回 invalid_result。用户确实没说明必要信息且可追问时用 clarify。来源丢失了用户已给的限定条件时，拒绝该映射，禁止扩大作用范围。

### 首批可验证映射

| 领域动作 | 可表达的来源 | 附加约束 |
| --- | --- | --- |
| conversation.exit_dialogue | 三路 | 空槽。LLM 必须是已注册的终局工具 |
| window.power_on / power_off | 三路 | 空槽，LLM 只允许 domain 和 action 两个参数。云端传统 NLU 的车窗命中仍不享有空调命令优先权 |
| navigation.stop_navigation | device_command、cloud_nlu | 空槽。退出导航、停止导航、关闭导航、结束导航整句匹配。保留语音对话，执行结果由设备报告 |
| climate.apply | 云 NLU | actions 唯一字符串槽，解码后按 [动作表](contracts/climate-actions.schema.json) 整批验证 |

该表限定参考测试范围。其他已上线动作保留原通道，逐项验证后接入。例如导航 choose_destination 只能展示候选，navigate 仍需原有任务与选择校验。服务端核验普通单目的地唯一结果后可直接生成 navigate，现代客户端沿用 start_new 校验。机场和铁路站先核实子地点，多个进出点仍走 choose_destination。路线预览、多站草稿和只读条件不自动启动。

### 主驾调温的无损条件

[旧网关样例](fixtures/gateway-reply-action.json) 携带 celsius、24 和 driver。云端 ClimateIntent.normalizeTarget 将其转为 [共享候选](fixtures/nlu-driver.json)。端侧 ClimateHandler.setTarget 收到旧版分区指令时也按相同步骤执行。无分区旧消息保留原有默认行为。

~~~json
[{"op":"temperature","value":24,"zone":"driver"}]
~~~

只有温度为受支持的整数摄氏度、对象可精确表达且无其他未消费参数时才允许该转换。禁止四舍五入、臆测分区或隐式丢弃参数。zone 缺省表示跟随当前同步状态，与显式 driver 不等价。动作字符串长度最多 2048，解码后 1 至 8 步，任一步非法都拒绝整批。JSON Schema 的 contentSchema 注解不能替代显式解析。

[讯飞样例](fixtures/iflytek-semantic-ac.json) 有“主驾”。[DeepSeek 样例](fixtures/deepseek-llm-tool-call.json) 没有 zone，也没有同轮原话，无法证明两者同义。DeepSeek 的 climate 分支生成 clarify，Qwen 将越界动作作为工具失败交回模型。端侧没有调温词表，返回 miss。

## 4. 竞争、重放与迁移

云端先完成自身回退，端侧仍用 SemanticArbitration 的本地与云端两路竞争。仅 action、answer、clarify 参与最终选择。某一路 miss 或 error 不抢占其他候选，全部耗尽走既有无结果策略。pending 继续沿用原等待策略。不得合并不同来源的槽，也不允许迟到的高分结果覆盖已选结果。

胜出后由 SemanticEmissionLedger 按轮限制输出，DialogueStateMachine 再检查当前轮，业务副作用经过 ActionExecutionGateway 原子占位。失败也消耗本轮执行机会。只有业务成功后才可播报“已完成”。账本是进程内有限缓存，默认各保留 64 轮，不能承诺跨重启恰好一次。重连不恢复未完成动作。

先旁路记录新旧结果的差异，不向两个执行器同时投递。按领域切换唯一输出路径。旧 reply.action 继续承载 Intent，answer 和 clarify 降为 reply.text 时会丢失追问标记，miss/error 留在仲裁侧。需要跨网关保留来源或追问语义时，须先协商新帧能力。在此之前不得向严格旧帧直接增加字段。

## 5. 可复验证据

在 shared 运行 npm test。参考测试覆盖构造的三路退出候选、旧网关调温对照、嵌套 JSON 反例、来源限制及互斥分支。它没有调用真实供应商。用 JDK 21 在对应目录运行以下命令。

~~~powershell
# AutoVoice
.\gradlew.bat :business:test --tests '*ClimateTest' --tests '*ActionExecutionGatewayTest'
.\gradlew.bat :engine:local-command-rules:test --tests '*LocalCommandRulesTest'
# AutoVoiceServer
.\gradlew.bat :contracts:test :climate-domain:test :nlu-gateway:test :llm:test :arbitration:test :gateway:test :speech-classic:test :speech-qwen-omni:test
~~~

上线前还需同轮脱敏回放。每条记录保存原话、前置状态、各路原始结果或短路原因、归一结果、获胜轮次、执行调用次数和最终状态。独立标注预期作用对象与禁止副作用。对同一记录交换到达顺序、重复投递、取消后迟到、换轮再说四种变体逐条断言。同轮执行次数至多一次，过期轮为零，新轮独立，明确指定的非目标区域保持不变。任何反例都阻止对应映射切换。覆盖率与误执行分开统计，不能以全部 miss 通过验收。

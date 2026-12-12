# 模型循环与导航提示词审查

审查日期：2026-11-21。依据当前工作区源码（HEAD `339a1599b250ac73728891c73ea31a1de9e6b4d2`，存在未提交修改）与公开地点基准产物。初始审查没有访问线上配置；后续只读核对 dev 平台导航提示词，补充见末节。本报告不使用私人日志、用户录音或私人位置；位置修复和其公开基准另行记录。以下“确定”指代码行为可确认；实际触发频率和用户感受仍须设备验证。并行进行的位置快照修复不属于本报告实施范围。

核心判断：当前主要问题是**多轮任务信息断层、规则路由过窄、配置改变执行语义及端云生命周期不一致**，不能仅通过继续加长导航提示词解决。现有候选身份、输出采用和执行结果校验应保留。

## 实际链路

- 业务语音：ASR → `HybridBusinessChatSpeechProvider.route` → `NavigationDialog.complete` → 未命中确定性选择规则才调用 DeepSeek。业务文本同样进该 route。默认模型为 `deepseek-flash`，关闭 thinking、非流式，每请求最多 7 轮，单模型调用 10 秒、模型与工具共享 20 秒预算。[业务路由](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProvider.java:236)、[模型循环](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:318)。
- 普通 direct 工具路径：模型发 `resolve_navigation` → 地图检索 → 服务端直接生成候选/草稿/澄清回复，通常不需要第二轮模型润色。选“第二个”等后续操作由候选状态机处理。旧注释所说“resolve → navigate 两轮”已不准确。[确定性终止](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/NavigationCandidateReplies.java:32)。
- Qwen realtime 是显式进入后的闲聊域，只提供 `exit_chat`，没有导航工具。它与业务模型、工具、提示词隔离；不能把 Qwen 闲聊质量等同于业务导航模型质量。[realtime 配置](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/QwenOmniRealtimeChatProvider.java:246)。
- 实际业务 prompt 来自运行时平台 `SystemPromptStore`，再拼接代码中的固定规则。仓库的 `docs/prompts/qwen-omni-navigation.txt` 是参考文本，不能据此断言线上正在使用该版本。[拼装入口](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:588)、[配置更新](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java:177)。

## 优先问题

### P1：模型只记得本次工具循环，不记得上一轮澄清

**确定**：每个 `chat` 重新创建 messages，只有 system 和当前 user；工具结果只追加到本次列表。导航服务只为 `choose_destination` 保存候选，不保存“缺城市/缺入口/条件未知”的文本澄清任务。[messages 初始化](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:318)、[只保存候选](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationDialogService.java:119)、[缺城市分支](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/NavigationToolFacade.java:205)。

因此“找咖啡店”→“请说城市”→“上海”时，最后一次模型只看到“上海”；原目标“咖啡店”已经丢失。“营业无法核验”→“那就不限营业时间”同样没有原请求可修改。具体回复由模型决定，但无法可靠恢复原目标是确定的数据缺失。补定位可减少第一类澄清，不能解决所有后续澄清。

建议：保存最小的结构化待澄清请求（目标、已确认条件、缺失字段、有效期、任务身份），在用户补充后合并；不要直接把所有历史或未采用的模型提案重新送入执行链。

### P1：候选纠正被误当城市纠正；自然续句会跌回无历史模型

**确定**：`不是…是…` 一律映射为 REFINE；后续只判断结尾是否“区/县”，否则填入 city。候选存在时说“不是第一个，是第二个”，会把“第二个”当城市重新查原目标，并非选择第二项。[纠正规则](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationSelectionPolicy.java:17)、[城市赋值](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationDialogService.java:367)。

“第二个，不走高速”“就那个近一点的”等不匹配完整序号/名称规则，会 NO_MATCH，然后模型只收到这一句话，没有候选内容。“不走高速”还先走 preview 分支；生成不了受支持的动作时，已有错误或澄清文本会被统一改成“请说要查询的具体地点”。[选择规则](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationSelectionPolicy.java:40)、[预览包装](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationDialogService.java:280)、[覆盖文本](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/navigation-domain/src/main/java/com/autovoice/server/navigation/NavigationDialogService.java:323)。

建议：把序号纠正、地点修正、行政范围修正分开；复合“选择+路线偏好”绑定当前已采用列表。无法唯一判断时只澄清，不从句中的被否定目标或未验证坐标执行。

### P1（条件触发）：工具超过 8 个时，selector 会改变导航安全与交互语义

**确定**：超过 8 个业务 MCP 工具时只注入 `mcp_tools_get/execute`。导航 resolver 被包进 execute 的内层参数；但定位绑定、禁止模型直接 navigate、候选结果直接终止都只识别顶层 `resolve_navigation`。此时还额外增加查询 schema 的模型轮次。[自动切换](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/ToolInjectors.java:16)、[内层执行](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java:285)、[顶层绑定限制](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/NavigationRequestContext.java:12)、[结果过滤](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/NavigationCandidateReplies.java:32)。

线上工具数量未核实，不能认定这是当前设备问题的主因。建议把导航 resolver 固定为业务一等工具，或在 selector 归一化后统一运行绑定、结果转换与执行校验；加 8→9 个工具边界测试。不要靠 prompt 约束来补偿协议路径差异。

### P1：服务端可合法等待 20 秒，设备 10 秒已关闭本轮采用

**确定**：`VoiceBusinessService` 默认 processingTimeoutMs=10000；`VoiceEngine` 未覆盖。超时会关闭本轮；迟到语义通过 current-turn 检查前即被丢弃。DeepSeek 总预算 20 秒、单次调用 10 秒，且模型工作队列等待不在其 `callAndParse` 内预算计时中。地图详情/编码还有 400ms 间隔及一次 QPS 退避。[设备预算](C:/Users/Neo/code/AutoVoice/AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/VoiceBusinessService.kt:36)、[超时处理](C:/Users/Neo/code/AutoVoice/AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/VoiceBusinessService.kt:254)、[迟到拒收](C:/Users/Neo/code/AutoVoice/AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/VoiceBusinessService.kt:171)、[地图等待](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/NavigationToolFacade.java:594)。

**体验假设**：慢搜索或并发排队时出现“云端最终有结果，设备却没有回应”。当前公开基准最快的一轮不能证明这个尾延迟问题已经解决。建议端到端统一 deadline，并测排队、ASR、模型、地图、输出采用、TTS 首声各阶段；不能通过允许过期任务执行来修复。

### P2：提示词约束重复且有真实冲突，成功回复又绕过提示词

默认 prompt 要求“取得坐标再调用 navigate”，追加规则又要求本轮绝不 navigate；resolver 启用时 `requiresResolution` 会拒绝每一次模型 navigate，报错却说“请先调用 resolver”，没有表达“本轮只展示候选”。默认工具列表仍包含 navigate。最后一轮强制无工具，与“必须调用工具”指令也可能冲突；工具失败后没有单独的语义修复模式。[默认提示](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:97)、[追加规则](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:600)、[拒绝分支](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:325)、[循环停止条件](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/AgentLoop.java:67)。

另一方面，成功候选直接拼接最多三个完整名称、地址、条件，再要求报序号；它不经过模型，因此“回答两句/简短”不会缩短这段播报。[固定播报](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/agent-loop/src/main/java/com/autovoice/server/agentloop/NavigationCandidateReplies.java:91)。长地址让用户难记是体验假设，代码无播报长度上限是确定事实。

建议按任务阶段提供最小工具与一致指令；详情留在屏幕，语音保留编号、名称和必要区分点。不能删掉编号，不能以短播报掩盖候选差异。

### P2：闲聊转导航没有自动交接；混合工具请求只完成第一项终局动作

realtime 只支持退出闲聊，用户在闲聊中直接说“导航去北京南站”无法进入业务导航。这是明确能力边界，不是调整导航 prompt 可修复的问题。可单独设计“转业务”意图与任务交接，维持域隔离。

DeepSeek 开启 parallel_tool_calls，但只要工具批次含 car_control 等终局工具，就先返回第一个终局动作，未执行其他读工具。例如模型同时返回车控和 resolver 时，导航搜索可能被丢下。[终局抢先](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:353)、[只取第一项](C:/Users/Neo/code/AutoVoice/AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java:477)。是否有真实混合请求触发尚未测；应明确一次多业务请求的产品行为，再单独扩展。

## 基准为何不能覆盖目前全部体验

已有最新公开完整文本产物 `2026-11-21T05-28-18.238Z-339a159.json`：部署版本 `b8a9f275b7792a4e0ff68b20741ea313654e7c47`，源工作区 dirty，33 请求中 29 个功能规则通过、4 个能力边界通过、0 失败；均值 1091ms、P95 2177ms。4 个边界是当前营业、补能、常用地址、实时 ETA，不能称为这四项能力已经实现。[产物](C:/Users/Neo/code/AutoVoice/docs/qa/navigation-benchmark-runs/2026-11-21T05-28-18.238Z-339a159.json)。

当前文本客户端发 protocol 1.2、空 context，通过旧 `navigation_selection_start` 自动采用候选，不覆盖设备 task/revision/interaction 采用生命周期；固定场景中没有缺城市后只补城市、条件放宽、序号纠正、序号加偏好、闲聊转导航或 selector 阈值。合成语音只有找点、第二项、候选 TTS 三条；其自身已注明不证明每个名字实际可听、手机麦克风/中断/播放/地图执行成功。[文本客户端](C:/Users/Neo/code/AutoVoice/tools/qa/navigation-cloud-client.mjs:26)、[场景](C:/Users/Neo/code/AutoVoice/tools/qa/navigation-scenarios.mjs:1)、[语音限制](C:/Users/Neo/code/AutoVoice/tools/qa/navigation-voice-benchmark.mjs:22)。

端侧 `ResponseDispatcher` 以真实业务执行反馈覆盖导航话术，迟到动作和候选版本由任务状态机校验，这些是必要保障，不应删去来让云端文本表面通过。[执行后反馈](C:/Users/Neo/code/AutoVoice/AutoVoice/voice-business/src/main/kotlin/com/autovoice/voicebusiness/ResponseDispatcher.kt:67)。

## 建议下一批范围与验收

先完成当前定位批次及完整门禁；下一批仅做“结构化澄清续接与候选纠正”，同步消除该阶段 prompt/工具歧义。selector 路径和端云 deadline 如被本批实测触发，应先独立修复并重新过门禁，再开展新能力。不要一次把闲聊转域、多业务执行、播报重做全部混入。

新增 versioned 场景保留旧用例，映射 A03/B01/B02 等既有产品 ID，并报告新旧分组质量与各通道延迟：

| 类别 | 最小用例 | 严格预期 |
| --- | --- | --- |
| 正常澄清 | 无定位“找咖啡店”→“上海” | 原目标保留，只补城市；候选前不执行 |
| 条件修正 | “找北京现在营业的咖啡店”→“不限营业时间” | 仅删除明确放宽条件，不编造营业状态 |
| 序号纠正 | 已采用三项→“不是第一个，是第二个” | 绑定同列表第二项身份，绝不 city=第二个 |
| 复合续句 | 已采用列表→“第二个，不走高速” | 保留精确候选与偏好；遵守预览/启动边界 |
| 失败 | 地图失败或条件未知后继续补充 | 原原因保留，有明确重试/澄清行为；不假成功 |
| 边界 | 到期、取消、换列表后再补“上海/第二个” | 不恢复过期目标，不执行旧候选 |
| 采用生命周期 | 重连、未采用提案、晚到旧回复 | task/revision/interaction 精确匹配 |
| 配置边界 | 同导航分别配置 8/9 个工具 | 定位绑定、候选转换、选择校验不因 selector 变化 |
| 延迟 | 9s/11s/20s 模型+工具、队列拥堵 | 各层 deadline 一致；过期任务不采用且有明确终态 |

每个实施批次都需相关离线测试、`node --test tools/qa/tests/*.test.mjs`，dev 部署后按真实 revision 完整执行 cloud text、route、statistics、synthetic voice 门禁；新产物用时间戳保存，冻结初始基线。涉及采集/端点/打断时额外执行版本化 Android ASR 对比；合成文件不能替代真实麦克风双讲验收。本报告仅为分析，未重新运行门禁，也不宣称当前设备体验已修复。

## Dev 只读配置复核补充

当前平台业务提示词为 461 字，SHA-256 为 `1e55fef798d7268e818f1ac50b0dec9b720c892fa51a8fb9443f645aaff20f60`；包含 navigate、位置、坐标与简短要求，不包含 resolve_navigation。这证明仍使用较早的导航工具表述，实际策略还会叠加代码规则。未改动平台配置。

启用配置有 9 个高德源工具。当前代码会将其中 5 个搜索/地理编码源工具收进 resolve_navigation，推算交给注入器的是 5 个工具，低于 selector 切换阈值。因此 selector 问题是配置边界缺陷，不能据此认定当前 dev 正在触发；配置数不等于最终注入数。此处未读取私人会话或用户语音。只读摘要见 `docs/qa/navigation-location-runs/20261121-location-context/dev-prompt-review-metadata.json`。

实际导航段落进一步确认三处冲突：

- 平台要求调用 `maps_text_search/maps_geo`，而当前业务注入将这些源工具隐藏在 `resolve_navigation` 后。
- 平台要求“命中后必须立即调用 navigate”，代码却要求当前轮只展示候选。
- 平台要求“多个候选取最匹配的第一个”，与候选编号和用户明确选择机制相反。

这不是默认提示词推测，来自 dev 当前只读配置。下一批应同时更新平台业务提示词与代码默认/追加规则，使模型只负责当前阶段的解析与澄清，选择和执行继续由受约束的任务流程管理。此批未擅自修改该提示词；完整位置门禁仍需通过。

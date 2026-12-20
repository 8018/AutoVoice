# AutoVoice 轮次生命周期测试与验收册

**QA-TURN-01**　2026-12-20 · 待执行 · [实施计划](README.md) · [任务分派](tasks.csv) · [基线证据摘要](baseline.md)

从任务卡找到测试编号和命令组。每个编号是一组场景，包含多种顺序或参数，不能等同于 JUnit 方法数。多个任务共同引用同一用例时，前置任务只交付其负责层的断言和夹具。末个集成任务完整跑通跨层路径。例如 T05 验 WIRE-01 的 schema 与编解码，T07 验端侧关联，T09 再验服务端握手及发送。下表是拟定验收标准。候选版本每次运行的实测结果记录在独立验收报告中。

## 1. 历史对照与测试分层

| 项目 | 基线中实测的现象 | 新测试要固定的证据 |
|---|---|---|
| R-1 | Classic 和 Hybrid 中旧模型 future 的取消状态相反。53 秒后两者均 READY、预留 2、槽 2、下一次 BUSY | [复核摘要](baseline.md#wait)。保持连接，先让转交完成，再查 D 是否被接纳。抓资源快照后再提交 D，避免 D 本身计入余额 |
| 旧轮反向撤销 | 只增加一次 A 原提交，A+B 两条回复变为只有 A | 相同输入、相同屏障，逐个核验 B 的输出、许可与取消次数 |
| 语音悬挂 | 3 个已录完的等待持有 96,000 字节 PCM | 堆引用链与资源余额联合验收，不以单次强制 GC 或 WeakReference 的结果定案 |
| R-2 / R-4 | 两条慢写使健康连接等待约 700ms，断连后 TTS 回调令登记从 0 变回 1 | [第二次复跑](baseline.md#io)。新的负载门槛另测。4 MiB 是缓冲上限，不能作为每条残留会话实占 |
| R-3 | 4 个工作线程继续占用，第 5 个请求等待约 720ms | [模型池对照](baseline.md#pool)。固定负载再看排队、上游退出和收益，不推断生产故障频率 |

原基线使用真实回环 WebSocket、生产网关和 Kotlin 通道、可控模型和 TTS。原始 559 个选定测试不覆盖所有新反例，实验未覆盖完整 Android UI、完整 DM、真实云厂商和设备。旧基线脚本锁定旧提交，只用于历史复现。不得把其退出码或固定反射字段当成新版本验收。

| 层次 | 适用场景 | 必留证据 |
|---|---|---|
| JVM 确定性 | 身份、所有权、计时、计数、竞争 | 输入次序、伪时钟与种子、失败断言、JUnit XML。使用屏障与单调时钟，禁止靠 sleep 猜测顺序 |
| 真实传输 | gateway handler ↔ Tomcat ↔ OkHttp ↔ Kotlin 通道 | 合成帧元数据、实际套接字代次、provider 类、阶段快照、超时保护和进程退出状态 |
| 压测与堆 | 慢写、断连、实际工作线程 | 负载配置、每轮原始时序、JFR、线程栈、对象支配路径、计数与字节差额 |
| 渠道与设备 | DM、效果执行、权限、恢复 | APK SHA-256、后端 SHA、设备/系统、开关、动作接收器计数、脱敏回执。应用内 UI 或服务日志单独不足以证明车辆动作次数 |

## 2. 可验收场景


### BASE · 基线

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="base-01"></a>**BASE-01** | [T01](README.md#t01) · 记录校验 | 加载正常、双终态、负余额和跨代误投四份合成记录 | 只有正常组通过，错误精确到事件索引。测试输出不含正文、音频、令牌或明文设备号 |
| <a id="base-02"></a>**BASE-02** | [T02](README.md#t02) · 回环 | 固定 ea83ea0c 运行 WAIT-01、TURN-02、WAIT-07、IO-01、IO-06。在同一条连接上加帧屏障 | 五项分别能暴露旧缺陷，对照组绿。对不同 SHA 运行时报告真实提交和后端类 |

### TURN · 准入与输出资格

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="turn-01"></a>**TURN-01** | [T03](README.md#t03) [T04](README.md#t04) · 状态＋网关 | A 已确认，B 只 audio_start，再分别送合法 turn_commit、ASR 有效最终结果、已接纳文本 | 只有正式证据推进，A 最多撤权一次，B 正常完成 |
| <a id="turn-02"></a>**TURN-02** | [T04](README.md#t04) [T10](README.md#t10) · 回环 | 语音 A 已交付，文本 B pending。对照不发 A，实验组重发原 A 提交。以独立 TTS 应答确认已消费该帧，再完成 B 并等第二个屏障 | 两组 A、B 各一条有效回复。B 未遭 SUPERSEDED、未被 cancel。按 ID 断言，不能只数 reply |
| <a id="turn-03"></a>**TURN-03** | [T03](README.md#t03) [T04](README.md#t04) · 状态＋网关 | 分别在 B 处理中、B 已结束、TTL 清理后重复 A 100 次，插入未知 ID、A 的 utterance 配 B 的 segment、旧 ASR final | 最大已确认序号不变，B 及后续 C 的撤权、取消和二次业务执行均为 0 |
| <a id="turn-04"></a>**TURN-04** | [T03](README.md#t03) [T04](README.md#t04) [T08](README.md#t08) · 状态＋端 | VAD、单独 audio_start、空 ASR、stop、候选中止、仅发 asr_turn_started | 不取代原轮。原轮仍可回复，已录完上传保持等待至合法出口 |
| <a id="turn-05"></a>**TURN-05** | [T03](README.md#t03) [T04](README.md#t04) · 状态＋网关 | 满队列再送文本或带提前确认的语音。另测错会话、坏输入、重复请求。放空后重试被拒请求 | BUSY 或匹配输入错误，连接可用。无新增 order/permit/去重占用，无原轮撤权。拒绝未消耗重试资格 |
| <a id="turn-06"></a>**TURN-06** | [T04](README.md#t04) · 网关 | 同 utterance 的第二段在第一段处理时入队，另测完成后重发、无 segmentId 的旧音频 | 保持现有排队与幂等回放约定，业务执行最多一次。无充分标识不接受新式精确提交或控制帧 |
| <a id="turn-07"></a>**TURN-07** | [T04](README.md#t04) [T06](README.md#t06) · 双连接 | 两设备使用相同 turn 和 segment，另一组同设备新物理连接重用逻辑 session，送旧 close/ASR/取消 | 撤权只在目标连接代次。原主体级文本去重仍生效，其他主体不被取消 |
| <a id="turn-08"></a>**TURN-08** | [T04](README.md#t04) [T08](README.md#t08) [T13](README.md#t13) · 端云集成 | 导航提案、车控或对话动作在确认前、入队后未写、已写未执行、已执行四点分别插入新轮 | 旧轮不再新增可见输出或业务副作用。已提交动作总次数保持 1，不反向补偿，活跃轮执行恰好一次 |
| <a id="turn-09"></a>**TURN-09** | [T03](README.md#t03) · 模型 | 固定 11、23、47、89、131，每个种子 2 万事件，重排 register、offer、confirm、cancel、complete、cleanup、close | 逐步对照独立参考模型。每代最多 1 处理加 1 候选，最大序号不回退，关闭后无复活，失败保存种子和最短前缀 |
| <a id="turn-10"></a>**TURN-10** | [T04](README.md#t04) [T09](README.md#t09) · 网关 | 空 PCM、超长 PCM、流异常、执行器拒绝、对话 CLOSE、取消队列项、旧清理定时器与同 ID 新对象交错 | 精确释放当前对象并正确推进下一项。原处理者和其他任务不受无效输入影响。无遗漏许可或重复 provider.cancel |

### WAIT · 端侧回收与内容流

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="wait-01"></a>**WAIT-01** | [T07](README.md#t07) [T08](README.md#t08) [T10](README.md#t10) · 回环＋DM | 文本 A pending、B pending，语音 C 确认后完成，放行旧模型，同连接提交 D。分别在通道直驱、完整 onTurnAdmitted 和旧服务端回退下执行 | 新新组合在本地确认或终帧后 1 秒内旧预留及槽为 0，D 被接纳。旧云无证据路径最晚在本地截止后 1 秒恢复。旧轮零播报和动作 |
| <a id="wait-02"></a>**WAIT-02** | [T07](README.md#t07) [T08](README.md#t08) · 端 JVM | 保留两个有效文本预留再申请第三个，分别取消未提交、确认先于 commit、提交失败、旧任务迟启动 | 第三个应 BUSY。每项精确还账。当前预留不能被自己确认清除，已失效任务零发包 |
| <a id="wait-03"></a>**WAIT-03** | [T07](README.md#t07) [T08](README.md#t08) [T09](README.md#t09) · 伪时钟 | 控制 ready 未到、排队、处理、反复 pending、无结果和流头无尾。测截止前 1ms、恰好到期、到期后 1ms | 相同截止只结算一次，pending 不续命。20 秒时仍有效的长文本可完成，硬截止后资源清空。DM 超时后的迟到结果不可重新激活对话 |
| <a id="wait-04"></a>**WAIT-04** | [T06](README.md#t06) [T07](README.md#t07) · 通信 | 旧连接的 ready、error、reply、binary、bye、failure 在新连接握手后到达。填满共享事件缓冲再断开 | 旧代全部退出，新代不受影响，失去连接不自动重放。不同 Lease、TTS、chat 仍各自归属 |
| <a id="wait-05"></a>**WAIT-05** | [T07](README.md#t07) [T09](README.md#t09) · 通道＋网关 | reply、关联 error、控制终态、主动取消、超时和 close 两两先后及同时发生。另测迟到成功 | 等待者只结算一次，清理一次，无二次仲裁。只有显式取消按原约定发 cancel_turn，静默退出零用户错误 |
| <a id="wait-06"></a>**WAIT-06** | [T07](README.md#t07) [T08](README.md#t08) · 端 JVM | 已录完的上传遇到新录音和 stopAll，然后分别给旧轮合法回复及正式取代。另测非流 PCM | 保留原用例 finalized streaming reply survives a newer upload and stop all。正式取代才精确退休原已确认等待 |
| <a id="wait-07"></a>**WAIT-07** | [T07](README.md#t07) [T08](README.md#t08) [T14](README.md#t14) · 堆＋回环 | v0 正常，v1–v3 各 32,000 B 已上传并被取代，v4 正常。扩展至各 1,000 次文本和语音交错 | 旧 turnSinks、uploads、pendingReplies、textRequests 和对应 job 为 0。堆中没有由旧 reply 协程支配的 PCM，下一轮成功 |
| <a id="wait-08"></a>**WAIT-08** | [T07](README.md#t07) [T08](README.md#t08) [T13](README.md#t13) · 集成 | 流头后正常尾帧、尾帧导航、提前终止、缺尾、正文 reply 后新闻或旅行流、聊天/TTS 同时进行 | 区分等待和内容生命周期。流尾可到达，无二次业务提交。关闭一条流不清空其他消费者 |
| <a id="wait-09"></a>**WAIT-09** | [T06](README.md#t06) [T08](README.md#t08) · 端集成 | DM PROCESSING 默认计时、RESPONDING 流式或普通、SPEAKING、外部流各单独推进，混入新的正式准入 | 各时钟只兑现各自职责。仍有效的当前轮保留产品语义，过期轮不复活，硬回收不靠 DM 或仲裁器启动 |

### WIRE · 协议与兼容

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="wire-01"></a>**WIRE-01** | [T05](README.md#t05) [T07](README.md#t07) [T09](README.md#t09) · schema＋解码 | 有效语音/文本样本，再删除标识、空白 ID、未知原因、文本漏 requestId、错 ID、非法上行方向 | 结构非法时拒绝。客户端伪造的下行事件在网关忽略。依赖运行态的错配不命中任何等待，不退化成最近槽广播 |
| <a id="wire-02"></a>**WIRE-02** | [T05](README.md#t05) [T09](README.md#t09) [T10](README.md#t10) · 握手 | 首次 hello 双方支持、单边支持、服务端开关关、重复 hello 改能力、重连后重新协商 | 只在双向确认的当前物理连接收到新帧。首帧冻结，下一代重新协商 |
| <a id="wire-03"></a>**WIRE-03** | [T09](README.md#t09) [T10](README.md#t10) · 网关录制 | 分别触发 SUPERSEDED、CANCELLED、TIMED_OUT、DISCARDED。另测有兜底回复、已回复和未被接纳 | 每个仍欠结果的协商请求恰好一条匹配终帧。正常回复、已有错误及已回复的内容撤权不再补控制帧 |
| <a id="wire-04"></a>**WIRE-04** | [T05](README.md#t05) [T10](README.md#t10) [T13](README.md#t13) · 契约 | 新旧黄金帧与真实录制比较，故意错 requestId、双终态、删除协商声明 | 原有场景全绿。每份错误样例均能被校验器拒绝，记录场景数、失败原因及 SHA |
| <a id="wire-05"></a>**WIRE-05** | [T10](README.md#t10) [T14](README.md#t14) [T22](README.md#t22) · 兼容 | 执行四格新旧端云矩阵，各覆盖能力开关切换、断连、乱序、旧请求和再提交 | 逐格满足下表。协商关闭后绝无新帧，旧端历史限制单列 |

### IO · 下行与连接

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="io-01"></a>**IO-01** | [T11](README.md#t11) [T13](README.md#t13) [T14](README.md#t14) · 屏障＋线程栈 | 阻塞两个连接的 pending 写，确认均已进入传输层后让健康连接完成仲裁。旧版持锁 700ms 作对照 | 健康连接在放行前收到结果。gateway-arbiter 栈无 sendMessage、socket close、阻塞获取业务锁或等待 writer |
| <a id="io-02"></a>**IO-02** | [T11](README.md#t11) [T12](README.md#t12) · 单元 | 用中文、Base64、二进制测试上限减一、恰满和加一字节。再按 255、256、257 个含在途帧测试 | 绝不超限。只有过期可替代帧可合并。关键帧或独立大帧无法提交时有明确错误或断连 |
| <a id="io-03"></a>**IO-03** | [T11](README.md#t11) [T13](README.md#t13) · 单元＋集成 | 同连接多生产者并发，混入 pending、流头、块、尾、reply、撤权、对话回执及聊天 | 按入队提交顺序交付。无交错二进制、无终态后旧 pending、无第二条并发物理写 |
| <a id="io-04"></a>**IO-04** | [T11](README.md#t11) [T12](README.md#t12) [T14](README.md#t14) · 真传输 | 单个 send 阻塞且无后续发送，另测超时与关闭同时发生、模拟 close 自身阻塞 | 10 秒写时限到达触发隔离，不依赖下一帧。1 秒内失效摘表，实际退栈后预算才归零。真实链路超时后 5 秒仍有写线程则失败 |
| <a id="io-05"></a>**IO-05** | [T12](README.md#t12) [T13](README.md#t13) · 网关 | 未接纳连接、重复注册、握手超时、鉴权失败、shutdown 时某个上游 cancel 抛异常 | 登记与注销严格成对，拒绝不创建 writer。其他连接和配额照常回收，握手错误顺序保持约定 |
| <a id="io-06"></a>**IO-06** | [T12](README.md#t12) [T14](README.md#t14) · 堆＋回环 | TTS 成功、失败、流式三种路径在回调前断开。先证实连接表 1→0，再放行迟到回调。混合重复 10,000 次 | 始终 1→0→0。静置后旧 writer、会话、队列和配额净差为 0。堆中无从存活注册表通往旧会话的强引用 |
| <a id="io-07"></a>**IO-07** | [T13](README.md#t13) [T14](README.md#t14) · 负载 | 按 PERF 比较 32 个健康连接与 30 健康加 2 慢连接，分后端重复 | 健康连接的仲裁偏差 p95 增量 ≤20ms、p99 增量 ≤50ms，无健康请求丢失、错序或超时增加 |
| <a id="io-08"></a>**IO-08** | [T12](README.md#t12) [T13](README.md#t13) · 网关 | 队列已满时分别送终态、TTS、导航、对话回执和音频结束。让其中一次发送失败 | 无静默成功，不会写出半条新流接在旧流后。客户端由明确失败或断连退出，无重复副作用 |

### ML · 计算与取消

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="ml-01"></a>**ML-01** | [T02](README.md#t02) [T15](README.md#t15) · HTTP 对照 | 4 个 Classic 管线取得 nlu_won，MockWebServer 仍扣住 HTTP，再提交第 5 个请求 | 基线重现 4 忙、1 排队、放行后 5 完成。记录每个请求的提交、开始和释放时间。不把一次 720ms 当成线上 SLO |
| <a id="ml-02"></a>**ML-02** | [T15](README.md#t15) [T16](README.md#t16) · 单元＋HTTP | 分别调用 provider.cancel、取消结果 future、停止等待。对照 Classic 和 Hybrid 的阶段登记与底层请求 | 输出资格、结果 future、HTTP 调用、工作线程分别判定。基线落败候选保护测试继续通过 |
| <a id="ml-03"></a>**ML-03** | [T15](README.md#t15) [T16](README.md#t16) · 测量 | 分事件重放命中、超时、替代、断连与仍被消费的后台工作 | 每个已启动任务具有完成或在途证据，未知用途不计入浪费。按事件输出 ADR 决策依据 |
| <a id="ml-04"></a>**ML-04** | [T17](README.md#t17) · 竞态 | 仅限获批行为。排队前后、上游登记前、阶段切换、重复取消、工具已提交、多个消费者和同 ID 不同会话 | 批准对象至多取消一次，其他任务零误伤，已发出的外部操作不重做，释放点有底层证据 |
| <a id="ml-05"></a>**ML-05** | [T17](README.md#t17) · A/B | 按 PERF 的固定到达、命中、时延和随机种子回放，交换策略顺序 | 达到获批收益门槛，输出、动作和必须保留的诊断一致，关开关后恢复原行为 |

### DOM · 职责边界

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="dom-01"></a>**DOM-01** | [T18](README.md#t18) · 云 JVM＋构建 | 新旧城市匹配语料、分组与打包资源比较。单独改变一条匹配规则再回退 | 语义等价。仅策略变化不改 contracts，无反向依赖、重复资源或错误加载 |
| <a id="dom-02"></a>**DOM-02** | [T19](README.md#t19) · 云 JVM | 系统、天气、时间、新闻、追问、聊天、澄清、跨会话和未知范围逐项比较 | 路由决定、原因和候选顺序一致，平台与运行时相同。模块依赖白名单不变 |
| <a id="dom-03"></a>**DOM-03** | [T20](README.md#t20) · 端 JVM＋渠道 | 逐一比较编辑、指代、列表选择、过期版本、预览失效、重复点击和提交失败后重试 | 有效动作一次，过期操作零次，纯 Kotlin 模块无 SDK 依赖，导航回放全过 |
| <a id="dom-04"></a>**DOM-04** | [T21](README.md#t21) · 生成器 | 连续生成两次。分别改优先级集合、增删标识、删除手写工具映射、制造不允许的枚举值 | 第二次零差异。每次反向篡改均被 check 或独立一致性测试捕获，现有 13 项按子集一致 |

### REL · 交付

| 用例 | 任务 / 层次 | 前置与动作 | 必须观察到的结果 |
|---|---|---|---|
| <a id="rel-01"></a>**REL-01** | [T22](README.md#t22) [T23](README.md#t23) · 持续集成 | 同一 SHA 的全量构建、协议录制、82 个冻结导航变体、模块边界与渠道检查 | 逐一核 manifest 中的后端、提交及产物。没有用其他提交或缓存报告代替当次结果 |
| <a id="rel-02"></a>**REL-02** | [T22](README.md#t22) [T23](README.md#t23) · 设备 | 两后端 × 两渠道，每格连续 20 轮文本和 20 轮语音，含抢话、弱网、重连、导航、车控、TTS、回前台 | 真实渠道包及设备留证，无旧播报、误动作或未退出的等待，记录每次动作接收器计数及 APK 哈希 |
| <a id="rel-03"></a>**REL-03** | [T23](README.md#t23) · 回滚 | 在有存量连接时关闭能力，排空重连。演练 writer 版本回退与恢复。按实际部署回执复查 | 新握手不再启用，原能力存量按约定排空。请求无重复执行。能按回执精确定位运行版本并复测 |

## 3. WIRE-05 四格逐项判定

旧版本固定 `ea83ea0c`。新版本固定候选 SHA，双后端均测。在相同物理连接重放，额外在重连后再重放一次。明确区分“正式准入已在本地发生”和“仅远端知道取代”。

| 客户端 / 网关 | 旧云 | 新云 |
|---|---|---|
| 旧端 | 保留历史对照。记录可复现的旧缺陷，不要求旧代码自行修复 | 不发新帧，正常业务无回归。新准入保护生效，旧客户端缺少可靠回收，统计剩余风险 |
| 新端 | 未协商。正式本地取代后 ≤1s 回收，远端静默时等独立兜底。旧云的反向撤销仍可能存在 | 双向协商时精确终态，正常交付和退役互斥。关能力时按新端兼容路径，仍保有网关准入保护 |

老端未解决的请求残留必须单列版本占比和升级计划，不允许用新端的统计平均掩盖。若老端业务本身发生新回归，停止发布。兼容场景中的旧缺陷按预期差异记录，不把未修复项标成已通过修复验证。

## 4. PERF 负载、资源与收益口径

下列时限为建议起始门槛。T01 冻结，T14 不得用已跑出的候选结果反调门槛。若环境不够，标记阻塞并记录环境限制。

1. **固定条件**　同一主机配额、JDK、堆、上游延迟和录音样本。32 条预热完成的连接，使用不同测试设备主体以避开每设备限额。标记其中 30 条为恒定的观测组。两条干扰连接仅在受压时阻塞写入。健康组、受压组按 AB/BA 交换次序，至少各 3 次，每次预热 60s 后采集至少 10,000 个健康事件。记录 CPU、GC、丢样和失败请求。
2. **慢写**　先完全受控地用 latch 扣住 2 个 send，直到健康连接收到回复才放行，设独立失败上限。再用真实 WebSocket 慢读客户端压满实际发送缓冲，服务端记录阻塞已发生，持续到 10s 超时并重新建立干扰连接。未证实 send 被阻塞的样本无效。两个后端分别报告数据。
3. **延迟**　正常对比至少三对，建议四对。仲裁调度偏差取 `max(0, 实际回调起点 − 计划触发点)`，端到端取客户端提交至首个有效结果，两者分别上报。每次按原始样本算 p50/p95/p99，比较同轮受压与健康的分位差，禁止平均各连接 p99。每对试验要求偏差增量 p95 ≤20ms、p99 ≤50ms。健康端到端 p95/p99 同时报，建议增量不超过基线 10% 或 20ms 中较大值。超时计入失败率，不删除慢样本。健康连接不得新增丢帧、错序、超时或业务重复。
4. **内存与线程**　起始空闲快照、压测峰值、关闭后静置、最长业务截止及缓存 TTL 过后分别采样。下行注销无须等 TTL。预先声明保留的去重缓存，在过期后检查。对比存活对象支配树、引用根、计数器和 writer 的真实退出。用 JFR 看阻塞与排队，取至少 3 份慢写期间线程转储。真实设备用 Memory Profiler 获取合成业务的堆证据。仅在隔离测试环境转储，堆文件留在受控目录，交付脱敏摘要。
5. **守恒**　对每代每种资源计算 `期初 + 新增 − 已释放 = 期末`，每笔转移有唯一对象。请求、预留、sink、upload、job、输出许可、注册项、队列字节、在途字节、模型工作分别记账。无负数、双结算或不明差额。预热服务允许常驻对象，已结束轮次残留必须为零。
6. **模型资源对照**　固定 4 个工作线程、32 队列及默认预算配置。建议 1、3、5 请求/秒三档，NLU 命中 0%、50%、90%，模型延迟 0.2/1/4s 按 60/30/10 混合。每格同种子与到达时间表跑三次，预热 60s、采样 5 分钟，动作均隔离。先用 MockWebServer 固定可重复试验。按网关/后端/原因分层，分开报告排队取消、工作中止和自然完成。
7. **计算收益**　排队时长 = 开始 − 入队。无后续用途的工作时长 = `max(0, 线程释放 − max(线程开始, 失去用途时刻))`。有消费者或用途未知的任务单列，不算浪费。有效完成率分母为仍有业务需求的请求，分子为按期取得可用结果的请求。另报总到达量、被取代量和被拒量，防止通过拒绝掩盖排队。仅在 T16 批准后比较策略。建议主负载下每千次请求浪费的线程毫秒下降 ≥50%，有效请求的排队 p95 不增、有效完成率不降，零额外副作用，诊断完整。零浪费基线不算比例，不作为推翻原设计的证据。

```powershell
# 仅供隔离实验，先用 jcmd -l 确认目标 JVM，再指定其进程号
$serverProcessId = Read-Host '隔离网关的 JVM 进程号'
jcmd $serverProcessId JFR.start name=turn settings=profile
jcmd $serverProcessId Thread.print -l
jcmd $serverProcessId Thread.dump_to_file -format=json "$evidence/threads.json"
jcmd $serverProcessId JFR.stop name=turn "filename=$evidence/turn.jfr"
jcmd $serverProcessId GC.class_histogram
jcmd $serverProcessId GC.heap_dump "$evidence/turn.hprof"
```

## 5. 命令组与执行时点

PowerShell 7，仓库根执行。Java 21、Node 22 和项目 Gradle Wrapper。准备 Android SDK 34、Build Tools 34.0.0 及仓库要求的 NDK。所有脚本使用干净的候选提交和独立证据目录。历史复现实验的目录由仓库外的 reproduce.ps1 另建。命令组是定位与复跑入口，完整合入检查以 [ci.yml](https://github.com/8018/AutoVoice/blob/ea83ea0cfebedd1e3af518d1e9904a66980bd1cd/.github/workflows/ci.yml) 为准。

```powershell
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$base = 'ea83ea0cfebedd1e3af518d1e9904a66980bd1cd'
$sha = git rev-parse HEAD
$evidence = Join-Path $env:TEMP ("av-turn-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $evidence | Out-Null
git status --short --branch
git diff --stat $base $sha -- AutoVoice AutoVoiceServer shared .github
Push-Location shared
try { npm ci } finally { Pop-Location }
```

### BASE · LAB

旧实验仅按基线回放。下列 `tools/qa/turn-lifecycle` 是 T01/T02 **新交付物**，当前 dev 尚无这些脚本。T01 负责第一条，T02 实现其余命令并对断言失败返回非零码。单卡用 `-Cases TURN-02,TURN-03` 等清单过滤，先验证红灯，修复后验证绿灯。不加该参数时运行整个套件，T14 起所有核心断言必过。每组输出到独立子目录。compat 需分别构建两个 SHA，不能让客户端和网关都引用同一份工作区。

```powershell
node --test tools/qa/turn-lifecycle/scenarios.test.mjs
$runner = './tools/qa/turn-lifecycle/run.ps1'
foreach ($backend in @('classic','omni')) {
    & $runner -ServerRef $sha -ClientRef $sha -Backend $backend -Suite smoke -Out "$evidence/$backend-smoke"
    foreach ($server in @($base,$sha)) {
        foreach ($client in @($base,$sha)) {
            & $runner -ServerRef $server -ClientRef $client -Backend $backend -Suite compat -Out "$evidence/$backend-$server-$client"
        }
    }
    & $runner -ServerRef $sha -ClientRef $sha -Backend $backend -Suite load -Out "$evidence/$backend-load"
}
& $runner -ServerRef $sha -ClientRef $sha -Backend classic -Suite pool -Out "$evidence/pool"
```

### SV · ML · DOM

```powershell
Push-Location AutoVoiceServer
try {
    # SV 网关主链与集成
    .\gradlew.bat :gateway:test :arbitration:test :app:test --tests '*EndToEndGatewayTest*' --tests '*MultiDeviceGatewayTest' --tests '*AppConfigGatewayTest' --rerun-tasks
    .\gradlew.bat verifyServerModuleBoundaries
    # ML 仅测量的批次仍须通过原有取消保护测试
    .\gradlew.bat :contracts:test :llm:test :speech-classic:test :speech-qwen-omni:test :arbitration:test :gateway:test
    # DOM 依赖边界与云端策略
    .\gradlew.bat :contracts:test :navigation-domain:test :navigation-model:test :capability-navigation:test :skill-mcp:test :skill-manager:test verifyServerModuleBoundaries
} finally { Pop-Location }
```

### CL · APP

```powershell
Push-Location AutoVoice
try {
    # CL 快速反馈，不能替代 FULL
    .\gradlew.bat --configure-on-demand :engine:test :common:test :dm:test -x :engine:jacocoTestReport -x :common:jacocoTestReport
    .\gradlew.bat :business:test "-PuseIflytekStub=true"
    # APP 通道测试位于 app 源集，不能只运行 common
    .\gradlew.bat :engine:android:testIflytekDebugUnitTest :engine:android:testOpenDebugUnitTest :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest "-PuseIflytekStub=true"
    .\gradlew.bat :navigation-domain:test :business:api:test verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary "-PuseIflytekStub=true"
} finally { Pop-Location }
```

### SC · OPS

```powershell
# SC
Push-Location AutoVoiceServer
try {
    .\gradlew.bat :gateway:test --tests 'com.autovoice.server.gateway.GatewayProtocolConformanceTest' --rerun --no-watch-fs
} finally { Pop-Location }
node shared/validate-protocol-conformance.mjs AutoVoiceServer/gateway/build/protocol-recordings
node shared/validate-fixtures.mjs

# OPS 首条在 dev 已有，其余两条待 T21 创建
node shared/verify-operations-consistency.mjs
node --test shared/generate-operations.test.mjs
node shared/generate-operations.mjs --check
```

### FULL · NAV

在独立环境或同样干净的两次 server 运行中产生不同后端的录制。先生成同一 SHA 的两套记录再运行 Android 回放。CI 产物为最终依据。不要复用历史 NAV_REPLAY_DIR。若修改 CI，保留原有覆盖率、lint、渠道原生依赖和部署工作流检查。

```powershell
$env:NAV_REPLAY_DIR = Join-Path $evidence 'navigation-replay'
$env:NAV_REPLAY_COMMIT = $sha
New-Item -ItemType Directory -Path $env:NAV_REPLAY_DIR | Out-Null
Push-Location AutoVoiceServer
try {
    $env:AUTOVOICE_SPEECH_BACKEND = 'classic'
    .\gradlew.bat :speech-classic:test :gateway:test :app:test --rerun-tasks
    $env:AUTOVOICE_SPEECH_BACKEND = 'omni'
    .\gradlew.bat verifyServerModuleBoundaries test :app:bootJar --rerun-tasks
} finally { Pop-Location }
Push-Location AutoVoice
try {
    .\gradlew.bat jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary "-PuseIflytekStub=true"
    .\gradlew.bat :app:testIflytekDebugUnitTest --tests '*NavigationWireReplayTest' --rerun "-PuseIflytekStub=true"
} finally { Pop-Location }
node --test shared/verify-navigation-replay.test.mjs
node shared/verify-navigation-replay.mjs "$env:NAV_REPLAY_DIR"
node shared/verify-operations-consistency.mjs
```

额外核对 Android 端 82 个冻结变体没有因环境变量缺失而被跳过，后端、manifest 和设备断言可相互追索。两后端运行时都要给出实际装配标识。CI 的 Iflytek 桩 APK 不作真实引擎验收，REL-02 使用具备渠道依赖的测试包。SDK 缺失、上游不可用或设备不可用时标记 BLOCKED。

## 6. ROLL 灰度与回退

建议按内部设备、1%、10%、50%、100% 的设备群逐步扩大，按主体稳定分组。每档建议至少观察 30 分钟和 1,000 个已接纳请求，覆盖两条输入和两类后端。低流量时延长观察。门槛由发布负责人在首档前确认。本计划没有启动部署。

1. 服务端先兼容接收，能力关闭。部署带本地硬截止的新版端，验证旧云组合。启用能力后仅对新握手生效。writer 与能力扩展分开记录版本，保留上一个已验收的兼容构建。
2. 上一档的实际身份、请求分母、分位数、异常率、未结余额、断连原因与动作次数齐全才进入下一档。跨轮动作、跨连接错投、重复业务执行、旧回调重建登记任一出现立即停止。任何已超硬截止仍未释放的可归属等待均阻断扩量。
3. 协议异常先关云端协商，在途连接按既有协商排空，必要时有序断开。确认新握手不再回显后再停端侧 offer。保留客户端本地清理。writer 回退至兼容版本时同步验证不再协商该版本不能交付的语义。R-3 异常单独关闭策略。准入保护失效时隔离受影响版本并回退到最近已验证版本，明确历史风险。
4. 回退后重测 TURN-02、WAIT-01、WIRE-05、IO-06、REL-03，按版本组合判定。记录实际响应实例的 SHA、APK 哈希、流量比例和审批回执。未验证部署时不得宣称已上线。

## 7. 交接报告

每个 TC 记录 PASS / FAIL / BLOCKED / NOT_RUN，条件卡未获批用 NOT_APPLICABLE 并附决策。任何核心必测场景没有 PASS 均不准放量。旧版对照以“符合已声明的预期差异”打分并保留原始故障标记。

| 任务 / TC | 基线与候选 SHA | 后端 / 渠道 / 设备 / 开关 | 预期与实际 | 证据相对路径 | 结果 / 主责 / 时间 |
|---|---|---|---|---|---|
| 填编号 | 端云分别填 | 含 APK 哈希及装配类 | 数值、分母和边界 | JUnit、录制、JFR 摘要、堆引用、回执 | 填状态 |

提交评审时一并交付失败前缀、修复后结果、未运行项、残余风险、回退版本和重测记录。建议目录为 `<sha>/<task>/<backend>/<channel>/<run>/`，目录内保存参数、版本清单和脱敏结果，原始堆与敏感日志不随普通报告分发。

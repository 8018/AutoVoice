# T16 轮次计算取消决策

**用户决定（2026-12-20）**　总控说明最小实验后，用户明确答复“维持现状”。所有事件沿用原行为，不新增取消对象。**T17 本轮关闭、未启动，也不启动最小实验。** 核心交付照常进行。

**技术评估**　现有证据不足以支持跨后端或在途取消。此前评估过的最小实验仅涉及 Classic 完整语音业务路径中云端空调指令胜出后的独占队列项。在每秒 5 次、命中 50% 的对照中，2199 项从管线返回到线程开始至少间隔 2.42 秒。真实可移除比例、动态收益和生产发生率仍未知。

| 适用范围 | 决定与来源 | 署名 | 决定日期与签认时间 | 授权边界 |
|---|---|---|---|---|
| 本文全部事件及最小实验 | 用户选择维持现状，由总控转达 | 未提供签名，仅记录用户答复 | 2026-12-20，未提供具体时刻 | 未批准任何策略变更，最小实验也未获授权。未来重议须由用户重新明确授权，逐项确认范围、诊断差异及门槛，并另核 [T22](../superpowers/plans/2026-12-20-turn-lifecycle/README.md#t22) 前置和独立任务授权 |

## R01 阶段启动边界（2026-12-20）

正式撤权包括显式取消、已准入新轮取代、原物理连接关闭。网关在登记处理任务时绑定原轮的单调时钟截止时间。即使定时器迟到，截止后也禁止启动新阶段。网关到期时以 COMPLETE 退槽、标记输出许可 CANCELLED，保留在途候选和一次兜底。旅行文档独立准入不能延长模型截止。普通 COMPLETE、同轮落败、单独的仲裁 `safety_timeout` 和 `stopWaiting` 本身均不撤计算授权。模型预算及关闭清理沿用各自路径。

[StageGate](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/StageGate.java) 随原操作传递。取得一次启动权即为该阶段的启动点，和原操作取消、原输出许可撤销互斥。锁外执行远端调用。模型、预算及并行读工作线程出队后重新取权，每轮 HTTP、工具实际调用、导航查询（含退避后重试）和候选快照发布分别取权。拒绝时终止本次循环，清理共享读占位，不把撤权格式化成工具结果回问模型。已启动调用照原约定收尾，已提交写入按原 ID 结算，不补偿、不重放。独立消费者不因其他等待者退出而失权。T17 保持关闭。

[ProviderAuthorityTest](../../AutoVoiceServer/app/src/test/java/com/autovoice/server/app/gateway/ProviderAuthorityTest.java) 用真实网关、本机 HTTP 和隔离工具检查双后端。首个响应前撤权时，旧轮只发出首次 HTTP，工具启动零次。工具已排队时检查实际出队，工具完成后检查无第二次请求。1.4 秒截止例另核原时钟、撤权原因及兜底。对照组单工具、两次 HTTP、一次回复。下文 T15 数据保留原测量版本及适用边界。

## 依据和复核方法

[T16 任务](../superpowers/plans/2026-12-20-turn-lifecycle/README.md#t16) · [ML-02](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md#ml-02) · [ML-03 与 PERF](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md#ml-03) · [封板保护](../superpowers/plans/2026-12-20-turn-lifecycle/seal.md)

- 固定 T15 测量提交 `95079e7abe1c5c62220d6351083a2d10f56f3c20`。以 T15 交接包的 `HANDOFF.md` 定位，核对三目录 `sha.txt` 和三份 `*-meter.exit`（均为 0）。`SHA256SUMS` 的 SHA-256 为 `0b98ae0ab9d219e1165f0a52070d56a5fd782eee6b506cc8436c41dfb632d28d`，清单 64 项一致。仅用最终目录。原始包独立留存，不进仓库。
- 依 [MeterIT](../../tools/qa/turn-lifecycle/meter/MeterIT.java) 的字段从 `events/{events,queue,saturation,tool}.json` 及 `{classic,hybrid}/<后端>-<每秒请求>-<命中百分比>-<重复号>.json` 独立复算。按文件和行 ID 关联，不能跨格拼同名 `u0`。再对照 `report.json` 的 20 行事件与 54 组、`summary.csv` 的 18 个合并格，计数和取整精度内的指标均相符。用[仓库对账器](../../tools/qa/turn-lifecycle/meter/audit.mjs)复核。T15 五次重复与本次同 SHA 重放的事件输出、许可、诊断、future 与 HTTP 分类相同。
- ML-01 对照 `old / baseline / pool`，分别为 `ea83ea0c / 07068f03 / 95079e7a`。Classic 的四个模型候选输给 NLU 后，夹具继续扣住 HTTP。第五项排队，放行后五项完成。第五项的排队时间分别为 23.9836 / 27.1036 / 44.5119 ms。屏障决定等待，`releasedByNs` 只给释放上界，不据此推断趋势或线上时延。

### 怎样确认一份工作已结束

各次用同一 JVM 的单调时钟计纳秒。`submitted` 取调用模型前，`started` 取工作线程的 queue 遥测，`lost` 取相应事件标记（NLU 为决策日志时刻）。这些时间无法精确指示真正入队、出队或最后一个消费者离开。`returned` 是等待者返回，`modelDone` 是模型 future 结算。`cancelRequested` 只记录请求。另查 OkHttp 的 `upstreamStopped`（`callEnd` 或 `callFailed`）、执行器任务返回后的 `workerReleased`（`afterExecute`）和独立的 `toolExited`。HTTP 与工作线程谁先结束都可能。客户端调用失败不证明远端停算、停止计费或外部动作撤销。

事件对照共 **63 = 55 次 HTTP 正常结束 + 6 次受控中止 + 1 个队列移除 + 1 个执行器拒绝**。前两类共 61 条均有工作线程退出。后两类各自无开始、无 HTTP、无工作线程释放。正常结束按 HTTP 分类，包含模型被取消时 HTTP 已结束的工具例。

| 独立对照 | 可核验的边界 | 处置 |
|---|---|---|
| `queue-5` | Classic 四个 HTTP 仍被扣住，直接取消第五个结果后真实队列 1→0，取消到确认移除 0.0856 ms。只有前四个请求到达服务器 | 维持现有显式取消能力。这次没有与出队竞争，不能据此把普通落败直接接到 `cancel(true)` |
| `load-36` | 4 忙、32 排队，第 37 项收到执行器拒绝，前 36 项均退出并消费 | 保留失败原因与到达分母。拒绝没拿到工作线程，不能算撤队或节省 |
| `tool` | HTTP 先结束，再进入隔离读工具。取消后模型线程先退，工具被中断仍等到放行，晚 0.8608 ms 才退出 | 工具单独结算。提交后的外部动作按原 ID 跟踪，不重做、不自动补偿，读工具不能代表写操作 |

## 逐事件审计

[协议 §3.5、§3.6、§4.10、§5–6](../../shared/protocol.md) 约束轮次和输出。[OnlineSpeechProvider](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/OnlineSpeechProvider.java) 的类注释及按话语取消注释仍描述胜出取消，与 §5 和实际保护测试不一致。同轮仲裁只拦输出，保留真实迟到诊断。§3.5 对在途调用的描述也不能保证所有实现都自然结束，下面单列 Hybrid 的差异。§4.4 的旅行操作有自身所有权，不推广到一般候选。

[SegmentPipeline](../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/SegmentPipeline.java) 区分停止等待、拒绝音频、兜底和仲裁异常。[RaceArbiter](../../AutoVoiceServer/arbitration/src/main/java/com/autovoice/server/arbitration/RaceArbiter.java) 选唯一赢家并撤定时器。[Classic](../../AutoVoiceServer/speech-classic/src/main/java/com/autovoice/server/speechclassic/ClassicOnlineSpeechProvider.java) 的 `cancel(ctx,id)` 转给旅行服务，本例无模型索引。直接取消结果可沿[位置补全阶段](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/LocationContextEnricher.java)向底层模型传播。[Hybrid](../../AutoVoiceServer/speech-qwen-omni/src/main/java/com/autovoice/server/speechqwenomni/HybridBusinessChatSpeechProvider.java) 在业务路径登记 `TurnIndex`（HTTP 屏障时 1，结束 0），绑定精确操作，取消会转给当前阶段。索引清空不能代替释放证据。

下表均为**维持**。每行按 Classic / Hybrid 排列。许可指夹具操作是否仍有效，和本次等待者能否得到结果分开看。`ok/end` 表示语音结果成功、HTTP 正常结束，`取消/end` 表示语音结果取消、HTTP 正常结束，`取消/failed` 表示结果取消、HTTP 在屏障放行前失败。成本列为单次独占夹具的失用线程毫秒，排除排队时间。未知或已消费用“排除”，不宣称零开销。各行均沿用原清理路径，无新增取消及开关，签认状态同首表。

| 事件 | 许可、输出和诊断 | 结果 / HTTP（先 Classic，后 Hybrid） | 失用 ms | 依赖与边界 |
|---|---|---|---|---|
| NLU · `nlu_won` | 有效，指令一次。NLU 优先胜，迟到模型 `RECEIVED → LOST/command_already_won` | 两者 ok/end | 7.0802 / 15.5784 | 保留同轮落败计算。Classic 已排队项也照常保留，不改 S2S、对话退出或已开始任务 |
| CONSUMER · 同样 `nlu_won` | 同上，独立订阅者实际读取模型正文 | 两者 ok/end | 排除 | 共享、可能晚到的订阅或用途不明均保留，不能从当前无人读取推断独占 |
| DEVICE · 端侧本地胜 | 有效，端侧只输出本地结果。云仍 `llm_reply`，迟到提交得到 `AlreadyOutput` | 两者 ok/end | 1.2606 / 1.8725 | 两级独立，云端无可靠失用信号，不为本地胜出发送取消 |
| STOP · `stopWaiting` | 有效，等待返回空，拦住音频，后台仍 `llm_reply` | 两者 ok/end | 排除 | 仅释放等待者。标记后仍占 2.5951 / 1.2596 ms，用途未知，不能升级为撤权 |
| TIMEOUT · `safety_timeout` | 有效，兜底一次，`WON/llm/llm_timeout` 后有迟到 `RECEIVED` | 两者 ok/end | 1.7870 / 1.3471 | 1 s 仲裁对照。若已有输出流，按原测试中止该流。区分网关截止撤权、模型自身预算和仲裁超时，不新增 provider 取消 |
| CANCELLED · 显式作废 | 失效，等待无输出，内部 `online_failed` | 取消/end，取消/failed | 9.9500 / 0.9310 | 只清匹配原轮操作。缺失、歧义或重复取消不扩散，不回送二次取消 |
| SUPERSEDED · `superseded` | 失效，旧等待无输出，内部 `online_failed` | 取消/end，取消/failed | 4.5100 / 0.5077 | 仅更晚且正式准入的新轮撤旧许可。VAD、录音开始、pending、旧提交无此权。保留新轮、独立流和已提交任务 |
| CONNECTION_CLOSED · 断连 | 失效，无输出，内部 `online_failed` | 取消/end，取消/failed | 1.3908 / 3.1613 | 只释放本物理代的登记和操作，不补发、不按同名 ID 取消重连后的任务 |
| PROVIDER · 直接 `provider.cancel(ctx,id)` | 仍有效。Classic 返回模型结果 `llm_reply`，Hybrid 兜底 `online_failed` | ok/end，取消/failed | 排除 | 前者已消费，后者无独立失用时点。取消到线程退出为 15.0892 / 1.3182 ms。保留会话与阶段边界 |
| RESULT · 直接取消结果 future | 仍有效，两者兜底 `online_failed` | 两者取消/failed | 排除 | 无独立失用时点。取消到工作线程退出为 2.1883 / 0.4696 ms，到 HTTP 结束为 3.9709 / 1.3503 ms，禁止用结果状态结账 |

单次 NLU 对照中，Classic 在模型提交后、线程开始前胜出，Hybrid 在提交前胜出。CONSUMER 同样有 `lost`，却另有 `usedByConsumer`，所以不能只凭仲裁结果判定失用。

[撤权夹具](../../tools/qa/turn-lifecycle/meter/Admission.java) 使用真实准入变更、唤醒和原对象 `Operations.cancel`。三种撤权的内部失败诊断均为 `WON/llm/llm_failed`，须与各自的撤权原因分开记录。Classic 已启动的模型正常返回后，许可检查使语音结果呈取消。Hybrid 已登记阶段在 HTTP 屏障内被取消。该对照没有走完整 WebSocket 下行，不推断已经送达控制帧。正式撤权仍禁止启动后续阶段。协商终态与普通结果互斥，已交付流头的内容流另结，独立 TTS、新闻、旅行和业务 CLOSE 沿用各自许可。

## 负载复算与不确定性

两个后端均走业务路由。每个实例 4 个工作线程、队列 32、模型预算 20 s。种子 122015，每十项中 6/3/1 项延迟 0.2/1/4 s。每次去掉 60 s 预热，保留 300 s，共 2 后端 × 3 到达率 × 3 命中率 × 3 次。相同档位到达计划、命中和延迟序列一致。固定负载中没有替代、撤队或 HTTP 中止。

- 到达 **48600 = 48094 实际退出 + 506 拒绝**。拒绝全在每秒 5 次。其中 232 个 NLU 命中仍交付指令，274 个未命中只能兜底。拒绝保留在到达总数中，未命中时计有效需求失败，不补零排队样本，不记失用工作。未命中需求中，已开始的全部按实验时限返回，完成缺口均为拒绝。
- 有效完成率 = 未命中且在到达后 15 s 内取得可用模型结果数 / 全部未命中数（含拒绝）。Classic 为 12817/12960（98.90%），Hybrid 为 12829/12960（98.99%）。有效排队取已开始的未命中项 `started − submitted`，合并三次样本后升序取第 `ceil(0.95 × n)` 项，不平均分位数。
- 失用量仅计合成场景中已证实无后续用途的命中。每项取 `max(0, workerReleased − max(started, lost))`。纳秒之和除以 `1000 × 总到达数` 得每千次到达的线程毫秒。占用时间包含阻塞，无法换算 CPU、账单或实际可节省量。

### 每秒 5 次，每行合计 4500 次到达

| 后端 | 命中 | 拒绝（命中 + 未命中） | 按期有效 / 需求 | 有效排队 p95 ms | 失用线程 ms / 千次 |
|---|---:|---:|---:|---:|---:|
| Classic | 0% | 0 + 94 | 4406/4500 | 6624.936 | 0 |
| Classic | 50% | 51 + 44 | 2206/2250 | 6599.523 | 426735.59 |
| Classic | 90% | 77 + 5 | 445/450 | 6500.990 | 742193.82 |
| Hybrid | 0% | 0 + 67 | 4433/4500 | 6546.316 | 0 |
| Hybrid | 50% | 44 + 56 | 2194/2250 | 6635.462 | 432042.92 |
| Hybrid | 90% | 60 + 8 | 442/450 | 6467.200 | 741562.50 |

零命中时也有 161 次拒绝。仅按响应头延迟估算，均值 0.82 s × 5 次/s 已相当于 4.1 个线程持续忙，超过 4 个工作线程。落败取消无法消除纯有效需求下的容量压力。每秒 1、3 次两档均无拒绝、有效完成率 100%，各合并格有效排队 p95 最高 2.066 ms。以每秒 3 次、命中 50% 为例，Classic / Hybrid 每千次失用线程仍有 437488.18 / 437415.88 ms，有效排队 p95 仅 0.279 / 0.913 ms。高占用未必伴随长排队。

### 失用发生在哪个阶段

先剔除拒绝和实际消费者。对后来确实开始的命中任务，严格按 `lost < submitted`、`submitted < lost < started`、`started < lost < workerReleased` 分组。与提交或开始同刻的单列，两后端都没有释放后才标记失用的样本。每格给出**项数 / 每千次到达的失用线程毫秒**，时间四舍五入。各后端合并全部档位，含零命中。

| 后端（各 24300 次到达） | 提交前 | 提交后、开始前 | 已运行 | 同刻 |
|---|---:|---:|---:|---:|
| Classic | 0 / 0 | 7382 / 256499 | 3816 / 136932 | 14 / 717 |
| Hybrid | 8322 / 293668 | 1742 / 60174 | 1170 / 41136 | 2 / 50 |

**排队阶段**　每秒 5 次、命中 50% 时，Classic 的 2199 个非拒绝命中都在提交后、开始前失用，且管线返回到开始的最短间隔为 2420.24 ms。Hybrid 的 2206 个中仅 573 个在此区间，贡献 116995.03 ms/千次（27.08%），另 1633 个在提交前已失用。命中 90% 时相应区间为 Classic 3973/3973、Hybrid 922/3990，分别贡献该格失用量的 100% 和 22.03%。胜出时尚未提交的任务，若要阻止提交或在登记后补取消，均需另行授权。

**已运行阶段**　两后端在每秒 5 次、命中 50% 或 90% 时，失用发生在运行中的样本均为零。每秒 1、3 次时，Classic 的 3816 个、Hybrid 的 1170 个已运行样本贡献上表全部在途失用。低压下，在提交后、开始前失用的任务中，Classic 有 1036/1210、Hybrid 有 213/247 项离开始不足 1 ms。若等到管线返回再观察，每秒 3 次、命中 50% 的 Classic 样本中仍早于开始的从 354 项降为 96 项。直接取消此时可能误伤已运行的任务。

**解释限制**　`submitted < lost < started` 只给出基线时序下的候选上界。`submitted` 在执行器接纳之前，`started` 在出队之后。原始行没有胜出瞬间的队列成员或独占证明，能确认可原子移除的数量下界仍为零。移除也可能让后续请求更早开始，使原本可撤的一部分转为在途。不能把 100% 当成预计降幅。三次同种子重复共享主机，每后端 27 个池并发，预热与其他作业重叠。每秒 5 次、命中 50% 的单次拒绝数为 Classic 25–38、Hybrid 29–38。有效排队 p95 分别为 6537–6636 和 6581–6684 ms（取整）。各次到达偏差 p95 为 1.74–6.88 ms。重复范围不能当作独立置信区间或后端排名。JFR 有 Windows PDH 告警。固定 ASR/NLU 和本地 MockWebServer 仅验证业务路由。没有测生产分布、远端计费、语音全链路或策略 A/B。

## 备选方案与本轮未采纳的最小实验

| 选项 | 收益依据与成本 | 技术结论 |
|---|---|---|
| 保留原行为 | 保持输出、独立消费、迟到诊断和封板边界。承担高压排队、拒绝和上表线程占用 | 当前全部事件采用 |
| 只撤仍排队的独占项 | Classic 高压时有较长的时间窗口。需要精确任务句柄、独占证明、原子移除和独立诊断。无法补救此前的拒绝 | 本轮不执行。排除 Hybrid，不能暗含跳过提交 |
| 中止已运行任务 | 高压命中样本未显示额外覆盖。低压存在占用，但需跨阶段追踪 HTTP、线程、工具、共享消费和不可逆提交。现有取消可连带中断执行 | 不建议纳入。继续原有正式撤权、期限和关闭清理 |

**历史技术建议（未获授权）**　以下仅为本次评估过的最小范围，留供将来复核。

> Classic 批量 PCM 业务路径中，已校验的云端 `climate.power_on` 以 `nlu_won` 唯一胜出。仅尝试移除同轮已入队、尚未出队、无后续消费者的独占 DeepSeek 模型任务。排除所有在途工作。实验不含上线。

只有未来获得新的明确授权，才可按重新确认的范围开展实验。下列约束用于复核原建议，不构成本轮实施计划。

1. **对象与竞争。** 主体、会话、物理代、轮次与分段、精确任务实例全部匹配。只接受胜出时已登记且能证明没有其他或未来消费者的任务。未登记、提交前、已取走、已运行、阶段切换、用途不明、重连同 ID、已有工具或外部提交，一律不动，不在后续阶段补取消。排除 Hybrid、文本、流式、闲聊/S2S、其他指令和表中其他事件。禁止按裸 ID 或会话批撤。
2. **执行证据。** 仅允许对真实队列中该对象做一次与出队互斥的移除。失败或输给出队便让原任务继续。移除成功后才由撤队方结清该任务的 future、计时和队列账，要求零开始、零 HTTP、零工具、零线程释放记账。不得先取消结果 future 试探。[DeepSeek 现有异常清理](../../AutoVoiceServer/llm/src/main/java/com/autovoice/server/llm/DeepSeekLlmProvider.java)可先取消 HTTP 和工作线程再尝试移除。仲裁线程不等待网络，锁内不触发回调。
3. **先定规范与断言。** 若获批，先在协议 §5 第 6 点和 provider 契约明确上述唯一例外，并同步澄清注释中的同轮仲裁规则。保持指令、顺序、唯一 `WON`、动作次数、终态、其他候选及真实迟到的 `RECEIVED/LOST` 不变。仅对成功移除且从未生成回复者，另记脱敏对象标识、原因、请求、移除结果和时点，不伪造迟到回复或 `online_failed`。若必须保留真实迟到模型结果，直接维持现状。无新增线上帧。
4. **永久回归。** 保留 [SegmentPipelineTest](../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/SegmentPipelineTest.java) 的 `cloudOfflineHitInterceptsWithoutCancellingS2sCandidate`、`safetyTimeoutInterceptsProviderAndAbortsStartedAudioStream`、`stopWaitingReturnsNullWithoutCancellingProvider`、`stopWaitingNeverReleasesBufferedAudioPastGate` 保护。[RaceArbiterTest](../../AutoVoiceServer/arbitration/src/test/java/com/autovoice/server/arbitration/RaceArbiterTest.java) 的 `commandHitWinsThenLateLlmLoses`、`offlineDialogueExitWinsWithoutWaitingForLlmAndDoesNotCancelProducer`、`safetyTimeoutEmitsWonOnly` 原断言不变。[ProviderAuthorityTest](../../AutoVoiceServer/app/src/test/java/com/autovoice/server/app/gateway/ProviderAuthorityTest.java) 的 `edge` 仍要求撤权后零新增工作，`ordinaryNluWinLeavesModelRunning` 仍要求在途模型可完成。若获批，另设撤队正例和抢先出队、重复请求、延迟登记、跨会话、工具已提交、晚到订阅及关闭开关的负例，配合 `TurnIndexTest`、`ExactOperationTest`、`RaceArbiterDrainTest` 和 [T15 对账负例](../../tools/qa/turn-lifecycle/meter/audit.test.mjs)。
5. **收益与回退。** 未来独立 R-3 实验开关默认关闭，本卡未创建。先确认主负载和诊断约定，再按 [ML-04](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md#ml-04)、[ML-05](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md#ml-05) 在同一候选固定 4/32、预算、种子、到达与延迟，交换开关顺序重跑全矩阵。建议用 Classic 每秒 5 次、命中 50% 作压力对照，同时看低压和零命中。该档不能代替经确认的主负载。按冻结口径主负载每千次失用线程毫秒下降 ≥50%，有效排队 p95 不增、有效完成率不降，单列拒绝、替代、移除和真实退出，不靠多拒绝获益。零基线不算比例。输出或动作差异、误伤、诊断不齐、余额不闭合或收益不达标均保持关闭，回到原路径复测，不重放已结算操作。重跑 ML、LAB、FULL、SC、NAV 与 T22，独立验收。

本次没有策略或配置需要回退。撤回本记录即可回到 T15 文档状态。根据用户选择，[T17](../superpowers/plans/2026-12-20-turn-lifecycle/README.md#t17) 本轮关闭，ML-04/05 记为 `NOT_APPLICABLE`，不得据本文改动保护测试、启动实施或扩大封板范围。

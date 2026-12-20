---
id: TEST-TURN
title: 轮次生命周期端云测试契约
type: acceptance-cases
module: dialogue/gateway
owner: 端云 QA
updated: 2026-12-20
status: review
related: [IMP-TURN-01, QA-TURN-01]
---

# 轮次生命周期端云测试契约

适用 [实施计划第 2 节与 T01](../superpowers/plans/2026-12-20-turn-lifecycle/README.md#t01)，基线 `ea83ea0c`。沿用[验收册](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md)的用例编号和分层判据。本页固定测试输入与观察点，协议扩展默认关闭，端云独立复核待总控完成。

## BASE-01 复跑

仓库根用 Node 22 执行 `node --test tools/qa/turn-lifecycle/scenarios.test.mjs`。四份[匿名样本](../../tools/qa/turn-lifecycle/scenarios.json)由[测试](../../tools/qa/turn-lifecycle/scenarios.test.mjs)分别断言。[对账器](../../tools/qa/turn-lifecycle/reconcile.mjs)导出 `reconcile(events)`，输入一侧同一单调时钟上的完整事件数组，按原序处理。成功返回 `{terminals, objects, bytes}`，后两项为未归还余额。首个违规抛出带 `code, index, epoch, turnHash, event` 的 Error。索引从 0 起，缺终态定位到打开事件，未释放定位到申请事件。空记录索引为 -1。

| [BASE-01](../superpowers/plans/2026-12-20-turn-lifecycle/acceptance.md#base-01) 样本 | 预期 | 代次 / 轮 / 事件 |
|---|---|---|
| normal | 2 个请求各结算一次，余额 0 个、0 B | 1 / u1 文本和 u2 语音 |
| duplicate | DOUBLE_TERMINAL | 1 / u1 / [2] terminal |
| negative | NEGATIVE_BALANCE | 1 / u2 / [3] release |
| crossEpoch | CROSS_EPOCH | 2 / u1 / [3] deliver，来源为 1 |

### Trace 字段

- 每行有 `event, epoch, turnHash, segmentHash, order, monoNs`。`requestHash` 对文本必填，语音可省，后续保持一致。用例内将 utteranceId、segmentId、requestId 分命名空间一一映射为 u、s、r 加 1–9 位正整数，无前导零。两侧用同一合成映射，按用例、连接配对序号与匿名 ID 关联。禁止收集正文、位置、音频、凭据或设备号。只在隔离测试使用这些别名。[生产遥测](../telemetry-v2/04-implementation-contract.md)保持原契约，指标维度限低基数来源、后端、原因、结果。
- `epoch` 为本地物理连接代次，`order` 为代内首次有效注册的业务顺序。两者为正安全整数。打开事件按注册顺序输出，同一业务轮不同段共用 order。一次对账只覆盖同代完整元组不复用的记录。预留早于分段或连接绑定时，先按本地对象记快照，绑定后才可归入对应元组，不补造线上 ID。
- `openText / openVoice` 打开一次待结算请求。`deliver` 表示实际投递到该等待，`sourceEpoch` 必须取自本侧原监听器，与目标 epoch 相等。已拦截的旧帧另计。`terminal` 结算一次，`reason` 为 REPLY、ERROR、SUPERSEDED、CANCELLED、TIMED_OUT、DISCARDED 或 DISCONNECTED。断连是本地出口。流头已兑现结果时，后续尾帧或流撤权只结束流。
- `acquire / release` 按 `epoch + resource + object` 申请和归还给原请求。object 为代内该类对象的正整数编号。frame、pcm 两次都带相同 `bytes`，单位 B，非负安全整数。逐代逐类按期初 + 申请 − 归还 = 期末核对，禁止跨对象抵消。BASE-01 只核验零起点、应清空的请求和关联资源。常驻对象、独立连接登记、缓存 TTL 和峰值另留快照，不能从请求结算推断释放。
- `monoNs` 是本地相对起点的非负安全整数纳秒，允许相同时间按数组索引决胜。伪钟从 0 开始，样本每步 1 ms。禁止跨端相减。对账器只检查顺序、关联、唯一结算和守恒，准入、时限、容量、真实传输与副作用由对应卡断言。

## 准入和资源归属

[采集与业务轮分离](../conversation-event-order.md)。VAD、audio_start、停止录音、pending、单独 asr_turn_started 均不推进业务轮。[网关](../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)的 onTurnEstablished 只发通知。T05 需澄清[协议 §3.6](../../shared/protocol.md)的措辞。合法 turn_commit、有效 final ASR 或校验通过且已接纳的文本才可确认，安全拦截沿原路径。

T03 在同一同步域核对精确句柄、容量、证据和重复状态。提前确认的语音先占名额，audio_end 转交原名额。仅 `order > highWater` 推进并撤销更旧许可。清理不降低 highWater。拒绝不消耗重试资格，旧提交、未知、跨代、过期或已完成对象无副作用。锁内标记并取一次性动作，锁外通知与清理，按原对象比较删除。

| 唯一负责人 | 申请或接管 | 释放条件 |
|---|---|---|
| DM | onTurnAdmitted 取得可见效果资格 | 正式取代或退出。已提交动作按自身 ID 结算 |
| 端请求持有者 | reserveText 取得 reservation，最多两份。提交或开始上传取得 slot、sink、upload、timer、job、pcm | 未提交撤回、失败、结果、正式退役、取消、截止或断连，逐对象清理。已录完的等待跨新采集和 stop 保留 |
| 网关准入器 | 接纳后持有 candidate 或 processing，每代各最多一个，单独登记 permit | 完成、拒绝回滚、取消或关闭归还名额。新闻或旅行仍可持有输出许可至结束或撤权 |
| 内容订阅者 | 流头或订阅取得 stream | 尾帧、撤权、无进展到期或断连。其他 Lease、聊天与独立 TTS 分开结算 |
| 模型或工具执行器 | 提交时登记 model | 排队移除或实际工作退出。future 完成不证明退出，同轮仲裁不取消输家 |
| 连接及其 writer | 接入登记 registration，入队申请 frame 和编码后字节 | 断连先失效再摘表，清空队列，在途 send 返回后归还最后预算。迟到回调不可重建 |

## 截止点与兼容复核

各截止用本地伪钟测前 1 ms、恰好到期、后 1 ms。到期即触发，竞态只结算一次。以下为计划验收口径。

- 端等待上限 60 s。文本从 commitText 含等 ready，非流从 submitTurn，流式从 finishStreamingTurn。pending 可更新交互提示，不续硬截止。明确取代、主动退出或断连立即收尾，目标 ≤1 s。无证据时最晚本地截止后 1 s 回收。流头交接后无进展上限 20 s，仅有效内容刷新。尾帧仍欠结果时原硬截止保留。DM 普通 10 s、流式响应 20 s、外部流 60 s、普通响应 PlaybackTimeouts 和播放状态各自独立，仲裁持有本地候选的 50 s 不负责回收文本。
- 云从文本接纳或语音 audio_end 入队计时。文本总保护 45 s，保留各路径更短有效期限。排队、同步前置和异步等待共享预算，出队不重置。T11 每代单写，含在途最多 256 帧、4 MiB，入队至写毕 10 s 或更短配置，独立看门狗无需下一帧。
- T05 核对文本三 ID。[现端](../../AutoVoice/common/src/main/kotlin/com/autovoice/common/GatewayBusinessTextChannel.kt)传入相同 requestId 和 utteranceId，测试须允许不同。保留主体级文本去重。旧音频缺 segment 时用本地独立句柄，不能据此精确撤权。旧端同代去重过期后复用完整元组，线上无法区分。单独 commit 不得重新注册。
- T06 核对每次 open 前绑定独立 epoch，收发、缓冲消费和关闭均复验。两侧代次无需相等，禁止序列化或以 sessionId 替代。断连只清本代，不自动重放。
- T05 核对每代首次 hello 申请且 ready 回显 turn_terminal_v1 才允许新下行。正常 reply、关联 error 或含结果的 audio_reply_end 与控制终态互斥。未写旧结果可用同一令牌转换，已提交写入后失败走断连。控制原因限 SUPERSEDED、CANCELLED、TIMED_OUT、DISCARDED。未接纳沿 BUSY 或输入错误，未协商零新帧。按验收册 §3 四格判定，旧端残留和旧云反向撤销单列。总控需独立核验上述身份、时限和兼容结论。

## 重放和证据

T02 同连接以独立 TTS 应答作帧屏障。A 已交付、B pending 后，实验组重放 A 提交，对照组省略重放。等第一道应答再放行 B，第二道应答后按 ID 核对。慢写用 latch 确认进入 send，健康回复后放行。禁止用定长睡眠猜顺序。T03 的 TURN-09 固定种子 11、23、47、89、131，各 20,000 步，失败保留最短前缀。

沿用验收册 §4 PERF 的负载、阈值和判定，冻结于计划提交 `ba946c07`，不得按候选表现调整。按 §5 在仓库外 `%TEMP%/av-turn-<GUID>/<后端>-<套件>/` 分组，兼容组再区分双方 SHA。保存实际 SHA、后端类、用例号、种子、屏障顺序、匿名轨迹、快照、退出码及适用的 JUnit XML。BASE-01 仅需 Node 测试结果。堆与日志不入库。

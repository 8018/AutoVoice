# 飞飞长文本打字机一期 Implementation Plan

> 本期覆盖逐字显示与界面生命周期。后续补丁及实际构建开关见验证记录。新闻流属于二期。 参见 [飞飞长文本上屏 · 节点验证与放行表](../../qa/long-text-typewriter-2026-12-15.md)、[飞飞新闻真流式二期 Implementation Plan](2026-12-15-news-streaming.md)。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Android 的攻略、新闻和普通长回答平滑出字，可跳过、可打断，语音与动作维持现状。

**Architecture:** 保留业务原文，新增轮次明确的展示事件。稳定 Markdown 块与当前尾块分开处理，纯 Kotlin 时钟只决定可见边界，Compose 在前台交互面绘制。此版本可单独发布。

**Tech Stack:** Kotlin、Jetpack Compose、Markwon 4.6.2、Android TextView、协程、JUnit 5，设备侧沿用 AndroidJUnit4。

**Spec:** [长文本上屏设计](../specs/2026-12-15-long-text-typewriter-design.md) · [验证表](../../qa/long-text-typewriter-2026-12-15.md) · [二期计划](2026-12-15-news-streaming.md)

## Global Constraints

- 从集成分支开始。已核对的 `origin/dev f9f3caaa` 包含本地导航优先、完成后新轮隐藏攻略、对话退出关闭窗口等行为。当前工作区旧分支不能替代该基线。
- 不改服务端、WebSocket、模型、TTS 输入或云端胜出条件。Iflytek 最低 API 26、Open 最低 API 27。沿用现有依赖。
- 攻略上限 24,000 个 UTF-16 单元。源文只由会话层更新，动画进度不写回 `lastReplyText`、`TravelGuideSnapshot` 或语音状态。逐字绘制不得重启窗口倒计时。
- 先完成 [G0](../../qa/long-text-typewriter-2026-12-15.md#g0)。下列命令在 `AutoVoice/` 下运行，JDK 21。每个节点单独提交，只暂存对应文件。测试任务退出码为 0、目标类实际执行、失败和错误为 0 才算绿灯。

## Review Focus

1. A1 两次说同一句，第二轮仍能正常启动；同轮主界面切换助手窗不从头播放。
2. A2 网络停顿后一次到达长包，不补打一整屏；时间、温度和组合 emoji 在任何帧都完整。
3. A3 Markdown 分包落在链接地址、标题、表头或加粗标记中间，已完成段落不跳动。
4. A4 服务端已结束但 UI 仍在收尾时插话、关窗或切天，旧内容不会重现。
5. A5 新闻播放超过 15 秒、滚动阅读或触发“立即显示”，既不提前关窗也不重复 TTS。

---

## 文件定位

以 `AutoVoice/` 为根。`APP` = `app/src/main/kotlin/com/autovoice/app`，`UI` = `APP/ui`，`DM` = `dm/src/main/kotlin/com/autovoice/voicebusiness`，`BIZ` = `business/src/main/kotlin/com/autovoice/business`。相应测试路径将 `/main/` 替换为 `/test/`，设备测试替换为 `/androidTest/`。下表新增类均放入同名 `.kt` 文件。

| 节点 | 新增 | 修改 |
|---|---|---|
| A1 展示事件 | DM/ReplyPresentation，APP/ReplyDisplayState | DM/ResponseDispatcher、VoiceBusinessService，APP/AppVoiceAssembly、MainViewModel |
| A2 计时 | UI/TypewriterController、RevealUnit | 纯逻辑，无 Android 依赖 |
| A3 排版 | UI/StreamingMarkdownRenderer、MarkdownBlocks | UI/GuideDocument、GuideReader 的 MarkdownBody |
| A4 攻略 | UI/TypewriterText、ReadingPosition、RevealTrace | UI/GuideReader，APP/AssistantService、MainViewModel，app/build.gradle.kts |
| A5 普通回复 | UI/ReplyBody | APP/AssistantService、MainViewModel，UI/VoiceScreen、GuideReader |

### A1 · 先保留轮次和回复类型

**接口**　`ReplyPresentation(turnId: String, source: ReplySource, markdown: String, complete: Boolean)`，来源为 `TEXT / CAPTION / DIRECT`。`ReplyDisplayState.accept(event: ReplyPresentation): ReplyDisplayState` 只接受本轮事件。新会话改变 `generation`。展示键为 `(generation, turnId, surfaceKind)`，`surfaceKind` 取 `GUIDE/REPLY`，不随窗口或内容变化。

- [ ] 在 APP 测试 `ResponseDispatcherTest`、`MainViewModelSessionTest` 增加 `sameTextNewTurn`、`staleTurnIgnored`、`navigationOverrideIsDirect`。断言 `assertNotEquals(first.key, second.key)`、`assertEquals(second, second.accept(lateFirst))`、`assertEquals(DIRECT, event.source)`。同一云端 TextReply 只播原 `speakText` 一次。
- [ ] 运行 `.\gradlew.bat -PuseIflytekStub=true :app:testOpenDebugUnitTest --tests "*ResponseDispatcherTest" --tests "*MainViewModelSessionTest" :dm:test --tests "*VoiceBusinessServiceTest"`，先确认缺失类型或旧事件无轮次导致失败。
- [ ] 在 A1 四个接线文件增加 `onPresentation: (ReplyPresentation) -> Unit`，保留老回调默认适配，生产装配只走一次 UI 更新。将 `onCommandAdmitted` 改为接收 turnId，覆盖清空、重连、对话退出和所有直接写入旧文案的入口。只有采用的 `TextReply` 发 TEXT。原字幕仍用累计快照覆盖，导航、本地回复和错误走 DIRECT。攻略继续消费已有快照。
- [ ] 重跑上一条命令，确认三类测试通过。检查相同内容跨轮能重启，同轮重组不重启，迟到旧消息无效。
- [ ] 独立提交 `Preserve turn and source for reply presentation`。

### A2 · 用可控时钟验证速度和取消

**接口**　`RevealUnit(text: String, atomic: Boolean, pauseMs: Int)`。每个展示键创建一个 `TypewriterController`，输入 `offer(units: List<RevealUnit>, complete: Boolean)` 为当前块累计目标。`tick(nowMs: Long): Int` 返回可见单元数，`skip()`、`cancel()` 均幂等。不得直接用下标截断 UTF-16。

- [ ] 新建 UI 测试 `TypewriterControllerTest`。用无标点单字序列检查 `assertEquals(8, firstTick)`、`assertEquals(11, after100ms)`（20 字目标，按 10 ms 步进）。检查 `assertEquals(listOf(30,50,50,90), listOf(40,41,100,101).map(::rate))`。覆盖空输入、两字短包、首帧即终帧、重复快照、跳过后追加、取消后再投递。
- [ ] 执行 `.\gradlew.bat -PuseIflytekStub=true :app:testOpenDebugUnitTest --tests "*TypewriterControllerTest"`，预期类或速率函数缺失。
- [ ] 实现 `rate(pending: Int): Int` 及控制器。按模拟时间积分，首段只发一次 8 字额度。普通推进每帧 ≤4 字，原子单元整组出现。用光标之后的剩余量判速。等待数据、后台恢复清空累计时间。逗号、句号、段末分别停 60/120/180 ms，积压 >40 时跳过停顿。完成只封口，清空进度由取消负责。
- [ ] 补 `stallThenBurst` 和 `atomicUnits`。断网 2 s 后送 200 字，断言 `assertTrue(next - previous in 0..4)`。按 16/33/50 ms 三种帧间隔跑到终点，逐帧验证前缀单调、停顿边界、`09:30`、`24°C` 和组合 emoji 不被拆分。重跑 A2 命令全绿。
- [ ] 独立提交 `Pace visible text with a bounded monotonic clock`。

### A3 · 分开解析和绘制

**接口**　`MarkdownBlocks.update(raw: String, complete: Boolean): List<DisplayBlock>`。`DisplayBlock` 包含稳定块 ID、类型、源文范围和可见单元。`StreamingMarkdownRenderer.render(block: DisplayBlock, visible: Int, guide: Boolean): CharSequence` 仅改变已解析文本的可见前缀，按格式化字符位置映射单元。`eligible(source: ReplySource, blocks: List<DisplayBlock>): Boolean` 判定普通回复是否动画。

- [ ] 在 UI 的 `MarkdownBlocksTest`、`GuideDocumentTest` 做逐字符分割重放。覆盖 59/60 字、标题加两段、来源日期、跨包 `**西湖**`、`[孤山](https://example.org)`、表格、混合天数、未闭合语法。断言 `assertEquals(parseGuide(raw), finalGuide)`、`assertEquals(1, stableBlockParseCount)`，每帧无裸网址或孤立标记。
- [ ] 运行 `.\gradlew.bat -PuseIflytekStub=true :app:testOpenDebugUnitTest --tests "*MarkdownBlocksTest" --tests "*GuideDocumentTest"`，预期增量块接口缺失。
- [ ] 实现 A3。完整块以起始偏移和类型定位，未定稿尾块保留必要前文，例如表格分隔线的上一行。对可能未闭合的链接先显示可见名称，隐去地址。对非前缀修订从第一个变化块重新排版。用 Android ICU 分字素，JVM 测试注入确定性分词器。以 Markwon 定稿，缓存 Spanned，绘制阶段不重新解析 Markdown。普通回复去掉可点击跨度。原有 `parseGuide` 仍作最终一致性基准。
- [ ] 重跑 A3；新增 UI 设备测试 `StreamingMarkdownRendererTest`，实际 TextView 检查 `assertEquals(staticText.toString(), finalText.toString())`、普通链接可点击跨度数 0、攻略链接数 1。设备命令见验证表 D1。
- [ ] 独立提交 `Render stable Markdown blocks and reveal only visible content`。

### A4 · 攻略接入和阅读位置

**接口**　`TypewriterText(block: DisplayBlock, visible: Int, showCursor: Boolean, guide: Boolean)` 用现有 TextView 绘制。`ReadingPosition` 管理跟随、脱离和跳转。前台阅读面按展示键共用单一时间驱动，列表项不各自开计时器。每次切换正文块，重置该块的可见单元计数，首帧 8 字额度仅首个正文块享有。

- [ ] 在 UI 的 `ReadingPositionTest`、BIZ 的 `TravelGuideSessionTest` 增加 `scrollBackKeepsAnchor`、`dismissDuringDrain`、`completedGuideThenNavigation`。断言 `assertFalse(afterDrag.following)`、`assertEquals(anchor, afterDelta.anchor)`、`assertFalse(afterNewTurn.visible)`，纯 VAD 不停止。
- [ ] 运行 `.\gradlew.bat -PuseIflytekStub=true :business:test --tests "*TravelGuideSessionTest" :app:testOpenDebugUnitTest --tests "*ReadingPositionTest" --tests "*GuideDocumentTest"`，先确认缺少阅读状态。
- [ ] 增加构建属性 `-PenableLongTextReveal=true`，默认关闭。开启后在 `GuideReader` 用 `withFrameNanos` 和最新目标替代 160 ms 全文采样，按展示键启动。`generating=false` 时允许收尾，已完成的源文不能泄漏到正在动画的同一段。只在允许阅读时显示光标和操作。跳过、切天、上滑、恢复跟随按设计稿处理。关闭仅停止 UI 动画，沿用已有攻略任务取消语义。
- [ ] 测试构建增加 `RevealTrace.record(key: String, stage: String, count: Int, atNanos: Long)`，只保留匿名序号和计数。用同一个 `elapsedRealtimeNanos` 时钟采集本地输入结束、首个原始增量、首段可显示、正文实际绘制、后续增长、首次播放和终态。在 TextView 绘制完成处记录可见字数，状态、标题与正文分开计数。发布构建关闭跟踪。
- [ ] 重跑 A4，开启构建属性执行 D1 和验证表 V1、V3、V4。确认快速切天不跳回第一天，完成后切换新轮不再出现旧攻略。
- [ ] 独立提交 `Reveal travel guides without moving the reading anchor`。

### A5 · 普通长答与两个显示入口

**接口**　`ReplyBody(state: ReplyDisplayState, allowMotion: Boolean, onSkip: () -> Unit)`。保持 `ReplyMarkdown` 静态回退。普通回复按 A3 的 `eligible`，受限主驾、减少动效、读屏和历史恢复优先走静态策略。

- [ ] 在 APP 的 `AssistantWindowTest` 和 `MainViewModelSessionTest` 增加 `typingDoesNotRestartTimeout`、`restoreDoesNotReplay`、`skipDoesNotSpeakAgain`。断言 `assertNull(WindowPhase.SPEAK.timeout)`、`assertEquals(10_000L, WindowPhase.DONE.timeout)`、`assertEquals(1, speakCalls)`。重复授予前台显示权也不能重复创建动画。
- [ ] 运行 `.\gradlew.bat -PuseIflytekStub=true :app:testOpenDebugUnitTest --tests "*AssistantWindowTest" --tests "*MainViewModelSessionTest"`，确认旧版缺少会话展示状态。
- [ ] 将 `AssistantService` 普通回答和 `VoiceScreen.ConversationCard` 接入同一组件。助手窗监听阶段、展示键和候选版本，防止以逐字内容为倒计时键。状态文案、导航卡片、系统错误仍直接绘制。前台失去可见性时注销帧回调，恢复显示现有快照。为测试提供可注入的受限显示和减少动画开关。
- [ ] 重跑 A5 和验证表 D1、V2～V6、R1。两个变体均需通过。复用 A4 的 `RevealTrace` 记录两处入口的首字时延。另存 TTS 次数、稳定块解析次数及录屏，任何旧轮泄漏都阻止开启。
- [ ] 独立提交 `Enable turn-scoped long replies on both Android surfaces`。一期可单独验收，二期保持关闭。

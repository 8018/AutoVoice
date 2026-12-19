# 飞飞长文本上屏 · 节点验证与放行表

> 在 dev 基准 7e1401c2 中，提交 e631f6e5 已引入逐字播放和独立的浮窗认领。原分支的 df221a2c 并非该基准的祖先。debug 默认值取决于 demo-dev.json，enableLongTextReveal 可显式覆盖。验收仍需记录实际 APK、构建开关及主界面与浮窗同时显示的设备结果。此处仅核对代码，不补记真机通过。 参见 [飞飞长文本上屏设计](../superpowers/specs/2026-12-15-long-text-typewriter-design.md)。

2026-12-15 · [设计稿](../superpowers/specs/2026-12-15-long-text-typewriter-design.md) · [一期任务](../superpowers/plans/2026-12-15-long-text-typewriter.md) · [二期任务](../superpowers/plans/2026-12-15-news-streaming.md)

**当前结论**　两期开发已在独立分支 `codex/long-text-reveal` 落地。自动化回归通过，真机及发布验收待做。下列阈值是验收目标，不能当作实测性能。

## 2026-12-15 开发验证

| 范围 | 通过次数 | 证据和边界 |
|---|---:|---|
| Android | 505 | business 89、common 55、dm 42、Open 160、Iflytek 159。两变体有重复用例。四项模块边界检查和两种 Debug 打包通过，讯飞使用编译桩 |
| 服务端 | 136 | app 6、llm 24、gateway 106。覆盖模拟模型、语音网关握手和授权、攻略和 MCP 回归。模块边界检查和 bootJar 通过 |
| shared | 7 | npm.cmd test 和协议样例校验通过 |

以上三个范围共 648 次，报告中失败、错误、跳过均为 0。Gradle 结果在各模块 build/test-results 下，未提交构建产物。G0 另列，不重复计入。复现时在对应目录分别执行以下命令。

```powershell
# AutoVoice
.\gradlew.bat --offline -PuseIflytekStub=true -PenableLongTextReveal=true -PenableNewsStream=true :business:test :dm:test :common:test :app:testOpenDebugUnitTest :app:testIflytekDebugUnitTest verifyBusinessBoundary verifyEngineBoundary verifyTtsBoundary verifyCommunicationBoundary :app:assembleOpenDebug :app:assembleIflytekDebug --continue
# AutoVoiceServer
.\gradlew.bat --offline :gateway:test --tests "*NewsStreamEndpointTest" --tests "*VoiceGatewayHandlerTest" --tests "*GatewayCodecTest" :llm:test --tests "*DeepSeekLlmProviderTest" --tests "*DeepSeekLlmLoopTest" verifyServerModuleBoundaries :app:test --tests "*TravelGuideServiceTest" --tests "*McpEndToEndGatewayTest" :app:bootJar
# shared
npm.cmd test
```

**并行开发**　基线为 origin/dev f9f3caaa。已将导航结果处理与新闻收尾拆开，消除 DeepSeekLlmProvider.java 的冲突。中间版本与技能运行时的试合并树 65976f59 通过上述服务端定向测试和打包。最新快照另做 Git 试合并，未改动其他工作区。主工作区未提交的 DefaultBusinessHandler.kt、DeepSeekLlmProvider.java、protocol.md 与本功能逐文件试合并通过。主工作区与开发基线另有 OnDeviceRaceArbiter.kt、DialogueControlNlu.java、NluService.java 文本冲突风险，三者均不含本功能改动。其他任务提交后需重新试合并和联测。

**未验证范围**　ADB 无设备，尚未验证 D1、V1～V10 和真实模型及播报联调。当前会在章节正文变化时重新解析该章节，动画帧复用解析结果。稳定块增量解析、长文帧耗时、自动跟随和车速限制策略尚未完成验收。已接入系统动画和触摸探索判断。测试包显式启用两个客户端开关，默认构建关闭。服务端默认关闭，启用新闻增量需配置 NEWS_STREAM_ENABLED=true 并重启，旧端仍可对完整长答做本地动效。

## G0

本地 `origin/dev f9f3caaa` 与干净工作树 `SDK/nr` 的 `0700bccb` 具有同一 Git 树 `d1e11290446b8c4c716ec2c4a4d45bf0bdca79b7`。在该工作树以 Windows、JDK 21.0.2、Gradle 8.9 验证，Android 使用讯飞编译桩。以下为测试报告 XML 和 Node 结果，失败、错误、跳过均为 0。

| 本次执行 | 通过次数 | 覆盖范围 |
|---|---:|---|
| Android 业务、引擎、DM | 21 | TravelGuideSession 6，ReplyCaptionArbiter 1，VoiceBusinessService 14 |
| Open Debug | 16 | GuideDocument 3，AssistantWindow 4，ResponseDispatcher 8，MainViewModelSession 1 |
| Iflytek Debug | 16 | 同一组 16 项在另一变体再跑一次 |
| 服务端应用、LLM | 23 | TravelGuideService 5，DeepSeekLlmProvider 18 |
| 服务端网关 | 97 | MarkdownSpeech 2，TravelDocumentInterceptor 3，SegmentPipeline 19，GatewayTextEndpoint 3，VoiceGatewayHandler 70 |
| 共享协议 | 7 | Node 测试 7，另有 Schema、正反样例、协议索引一致性校验 |
| 合计 | **180** | 按执行次数统计，含两变体重复测试，未覆盖新增代码或实际设备动画 |

从目标检出的根目录开始。PowerShell 的每组命令独立运行，先设置 JDK 21 的 `JAVA_HOME`。本机已有 Gradle 缓存，空缓存首次构建去掉 `--offline`。共享依赖按锁文件安装一次。

```powershell
Push-Location AutoVoice
.\gradlew.bat --offline --console=plain -PuseIflytekStub=true :business:test --tests "*TravelGuideSessionTest" :engine:test --tests "*ReplyCaptionArbiterTest" :dm:test --tests "*VoiceBusinessServiceTest" :app:testOpenDebugUnitTest --tests "*GuideDocumentTest" --tests "*AssistantWindowTest" --tests "*ResponseDispatcherTest" --tests "*MainViewModelSessionTest" :app:testIflytekDebugUnitTest --tests "*GuideDocumentTest" --tests "*AssistantWindowTest" --tests "*ResponseDispatcherTest" --tests "*MainViewModelSessionTest"
Pop-Location

Push-Location AutoVoiceServer
.\gradlew.bat --offline --console=plain :app:test --tests "*TravelGuideServiceTest" :llm:test --tests "*DeepSeekLlmProviderTest" :gateway:test --tests "*MarkdownSpeechTest" --tests "*TravelDocumentInterceptorTest" --tests "*SegmentPipelineTest" --tests "*GatewayTextEndpointTest" --tests "*VoiceGatewayHandlerTest"
Pop-Location

Push-Location shared
npm.cmd ci --ignore-scripts --no-audit --no-fund
npm.cmd test
Pop-Location
```

逐条核对退出码，Gradle 需输出 `BUILD SUCCESSFUL`，各模块 `build/test-results/<任务名>/TEST-*.xml` 中应包含指定类。Node 需显示 `Schema validation passed` 和 `fail 0`。仅有编译成功、任务名存在或没有匹配到测试，均不能替代执行证据。

## 节点验收

| 节点 | 如何验证 | 必须通过的结果 | 证据 | 状态 |
|---|---|---|---|---|
| G0 原有链路 | 上述命令 | 180 次执行通过，协议样例有效 | 上表 | 通过 |
| A1 事件与轮次 | 两轮同文案，旧轮消息晚到，导航本地覆盖 | 展示键跨轮变化，旧轮更新 0，导航直显，TTS 输入和次数不变 | 单测报告 | 已接入，待跨轮联调 |
| A2 字速 | 虚拟时钟，余量 40/41/100/101，停流后突发 | 速率依次 30/50/50/90，普通单帧新增 ≤4，等待不积攒时间，原子单元完整 | 逐帧断言 | 时钟单测通过，待设备验证 |
| A3 排版 | 对样例每个位置切分并重放，含 24,000 单元极限 | 终态与原静态渲染逐项一致，稳定块只解析一次，无裸链接和标记闪烁 | 单测、D1 和截图 | 部分切分单测通过，待 D1 |
| A4 攻略 | V1、V3、V4 | 末包不跳全文，按天跳转有效，无滚动抢占或旧轮重现 | 录屏及帧时间 | 已接入，待录屏 |
| A5 普通长答 | V2、V5、V6 | 两个入口一致，受限显示无动效，短答不延迟，关窗和播报正常 | 录屏、播放事件 | 已接入，待双入口实测 |
| B1 协议 | 新旧握手及消息正反样例 | 合法样例全通过，非法样例全部被拒绝，协议索引一致 | npm 测试输出 | 样例通过，待新旧端联调 |
| B2 搜索与生成 | MockWebServer 记录调用顺序与次数 | 搜索 1 次，未获准前最终生成 0 次，获准后最终生成 1 次，无工具执行 | 模型请求计数 | 模拟测试通过 |
| B3 网关 | V7、V8，覆盖语音和文字 | 未授权显示 0 字，首帧早于最终生成结束，正常只发一个终态，任务全部释放 | 网关帧序列 | 语音模拟通过，待文字联调 |
| B4 接收 | V8、V9 | 不串轮、不重复拼接，缺帧或终稿不一致时 TTS 次数 0 | 会话测试报告 | 会话单测通过，待断网实测 |
| B5 播放 | V9、V10 | 仅完整正文播一次，生成计时独立，播放结束才开始延时聆听 | DM 与播放时间线 | 播放预算单测通过，待实机 |

## D1

设备测试应在 A3 新增测试类后执行。使用专用静止测试设备或模拟器，先确认只选中了目标设备。讯飞桩仅用于编译和本地单测，讯飞真机语音需正常 SDK 与授权环境。Open 可先独立验收。

```powershell
Set-Location AutoVoice
adb devices -l
.\gradlew.bat -PenableLongTextReveal=true :app:connectedOpenDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.autovoice.app.ui.StreamingMarkdownRendererTest"
.\gradlew.bat -PenableLongTextReveal=true :app:connectedIflytekDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.autovoice.app.ui.StreamingMarkdownRendererTest"
```

判定时核对指定测试类、执行数和实际设备。两个变体需要各自报告。覆盖手机窄屏和车机横屏、系统字体 1.0 与 1.3 倍。缺设备、缺厂商授权或任务未运行均记“未验证”。

## 可复现的场景

共用模拟稿，使用控制时钟或本地 MockWebServer 按指定节奏重放。新闻内容为测试数据。终稿与原静态入口用同一输入比对，标题不计作新闻首条正文。

```markdown
# 杭州两日游
## 第一天 · 西湖
**上午** 09:30 从断桥出发，沿白堤走到[孤山](https://example.org/lake)。
预计气温 24°C，预算 ¥128.50。
## 第二天 · 运河
先逛街区，再去运河边散步。👨‍👩‍👧‍👦
```

```markdown
## 杭州新闻（模拟）
**周末地铁延时运营**
本周六起，部分线路将延长末班车运营时间，方便市民夜间出行。
来源：示例日报 · 2026-12-15

**城市书房开放**
运河边新增一处公共阅读空间，设有儿童阅读区和自习区。
来源：示例电台 · 2026-12-15
```

| 用例 | 操作或注入 | 观察和判定 |
|---|---|---|
| V1 正常与突发 | 攻略按 2 字/60 ms、40 字/500 ms、静默 2 s 后 200 字三种节奏发送，最后一包紧接 complete | 首段不足 8 字立即出，等待仅光标变化，恢复不跳屏，完成后无光标。不将不可分割的标题或原子词算作普通字突发 |
| V2 整包新闻 | 直接发送新闻全文，静态/动画开关各一次，再发 59 和 60 字无标题纯文本 | 标题整体出现、正文逐步显示、来源整行。59 直显，60 启用。开关前后口播稿相同，无网址和标记 |
| V3 主动阅读 | 延长第一天内容至可滚动，第二天标题完成即点击，再上滑、选文、点“回到最新”“立即显示” | 切天不等待，新增字不抢位置。恢复后才跟随。跳过后新包直接显示，播放不重启 |
| V4 切轮与关闭 | 生成中先仅注入 VAD，再给有效语音或文字“空调调到 24 度”。在未显示完、complete 后收尾、关闭、窗口重建四种时点注入旧帧 | VAD 不自行取消。新轮采纳后旧轮新增可见字为 0，旧弹窗不复活。车控直接显示，重建不重播 |
| V5 直显与可访问性 | 交替送导航选项、错误提示、音频累计字幕、时长 16 s 以上的新闻。切换读屏、减少动效及模拟主驾限制 | 导航仍可选、累计字幕不叠字。播放到第 10 s 窗口仍在，播放结束才进入后续状态。未逐字朗读，受限时无自动滚屏 |
| V6 长文压力 | 用上述攻略正文重复到 23,999 / 24,000 / 24,001 单元（用汉字补齐），单独测跨包 emoji、空稿、半截链接和断线 | 遵守现有接收上限，拒绝越界增量，不崩溃。完整稿按静态排版核对；错误保留有效部分并标识不完整 |
| V7 协商与收益 | 新新、新旧、旧新、关闭开关四种组合。语音与文字各测。搜索模拟固定 300 ms，生成首段后暂停 1 s 再发其余内容 | 仅双端启用走新流。首条正文在暂停期间可见，其他组合只有旧文本回复。无结果、位置未知、网页搜索和多工具不得误入 |
| V8 仲裁及异常 | 模拟端侧胜出、重复 start、错连接、错轮、错 segment、跳序、重复序号、超限、错误终稿、EOF 缺 DONE | 胜出前无正文。重复帧不叠加，错误流无播报及重试，终态后任务数归零。未确认任务 5 s 后回收 |
| V9 竞态 | 新一轮分别插在首包前、正文中、complete 和播放入队之间。另测断线重连、用户关闭和重复 complete | 旧文字及旧语音不泄漏，重连不重放。成功时只有一个有效 Ready 和一个播报请求 |
| V10 超时边界 | 虚拟时间模拟 17.9 s 生成、12 s 音频准备、16 s 播放。再测服务端 18 s 超时、客户端 20 s 无终态和 TTS 失败 | 成功场景不受原 25 s 等待误杀。超时和失败能退出等待，能继续下一轮交互。临界时刻的竞争只能有一个终态 |

## 测量方法与放行

每种方案、设备和输入通道各预热 3 次，正式跑 30 次，比较使用相同设备、字体、语料、网络脚本及模型。按升序第 29 个样本取 P95。错误或超时单列，不用成功样本稀释失败。记录配置、提交、轮次匿名编号、时间、帧序号、字数、终态及错误类别。只在本机测试构建以单调时钟采集，跨端按匿名轮次对应，不能把两台机器的绝对时间相减。

| 指标 | 采集和通过标准 |
|---|---|
| UI 首字 | Android 收到首个可安全展示的正文片段到首次包含正文的绘制回调，P95 ≤100 ms。单独记录从首个原始增量到可展示的等待，禁止用标题或状态文案充数 |
| 首条新闻等待 | 从文本发送或本地语音输入结束到首次绘制新闻正文，分输入方式对比。固定回放下二期中位数较一期提前 ≥500 ms，P95 不劣于一期，正常样本全部在 complete 前绘出正文 |
| 动画连续性 | 连续供数、排除明确标点停顿、首帧、跳过和原子块后，两次正文增长间隔 P95 ≤80 ms，普通单帧最多 4 字。记录停顿和上游断供时长 |
| 渲染开销 | 用帧时间追踪和录屏复核。60 Hz 目标设备动画期间帧耗时 P95 ≤32 ms，无超过 100 ms 的 UI 停顿。已定稿块每版解析一次，不以每字全文解析换取效果 |
| 内容与打断 | 成功稿源文和静态可见内容分别一致。受理新轮后旧字更新、重复 TTS、错动作、未获准正文均为 0，任一发生即阻断 |
| 真实环境复核 | 固定回放达标后，在可用的开发环境同条件对照两版首条正文和首声等待。记录检索、生成、网络、播放各阶段。首条正文无稳定改善或首声明显变慢，二期继续关闭 |

## 发布与回退

以下为实施后的放行命令。设备测试、双变体 lint、打包及边界任务名称已用 Gradle dry-run 核对，未以此代替真机或发布验证。

**R1 一期**　保留 G0、A1～A5、D1、V1～V6 证据。先以默认关闭跑回归，再开启动画复测。示例为开启状态，关闭时置 `-PenableLongTextReveal=false`。若失败，使用关闭动效的构建或回退到上一版 APK，保留现有静态 Markdown 入口。构建属性变更需要重新构建。

```powershell
Set-Location AutoVoice
.\gradlew.bat -PuseIflytekStub=true -PenableLongTextReveal=true test :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest :app:lintIflytekDebug :app:lintOpenDebug :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary
```

**R2 二期**　B1～B5、V7～V10 通过后，重跑一期所有回归和 shared 校验。服务端先以 `NEWS_STREAM_ENABLED=false` 验证兼容；客户端以 `-PenableNewsStream=true` 加入 R1 构建命令。仅在测试环境双方启用后验收。回退先关闭服务端开关并重启相应实例，重连确认 ready 不再声明新能力，再按需回退 APK。已经在进行的任务须按取消路径清理，不重放。

```powershell
Set-Location AutoVoiceServer
.\gradlew.bat verifyServerModuleBoundaries test :app:bootJar
```

**记录模板**　每项一行，状态取“通过 / 失败 / 未验证”。未验证不得记为通过。每次复测追加新行保留原始失败证据。

| 节点或用例 | 提交与开关 | 设备及入口 | 样本数与失败数 | 实测值或事件序列 | 证据路径 | 状态 |
|---|---|---|---|---|---|---|
| G0 | f9f3caaa 同树，原有实现 | Windows 本地 | 180 / 0 | 另含协议样例校验 | 本页 G0 | 通过 |

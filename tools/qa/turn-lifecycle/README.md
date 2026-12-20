# 轮次验收工具

在本目录运行。Windows PowerShell 7.4+、JDK 21、Node 22+、Python 3.12+，需 Android SDK 和离线 Gradle 缓存。每次用新的仓库外证据目录。构建取 git archive 的端云快照，探针和门禁取当前工作树。签收时在已冻结的干净工具版本运行，另存工具提交号。不要混用不同候选的运行目录。

## 固定候选和双后端账本

```powershell
$sha = git rev-parse HEAD
$old = 'ea83ea0cfebedd1e3af518d1e9904a66980bd1cd'
$out = Join-Path $env:TEMP "turn-$sha"
node --test scenarios.test.mjs
foreach ($b in 'classic','omni') {
    pwsh -File ./run.ps1 -ServerRef $sha -ClientRef $sha -Backend $b -Suite ledger -Out "$out/$b"
    if ($LASTEXITCODE) { throw "ledger failed $b" }
}
node gate.mjs ledger $sha "$out/classic" "$out/omni"
node inject.mjs $sha "$out/classic" "$out/omni"
```

ledger 有 16 项。每个后端用真实 GatewayConnectionOwner、两个 Lease、业务文本和语音通道、Spring/Tomcat 回环分别测双开、云关、端关。Classic 和 Hybrid 走真实 provider，Hybrid 聊天委托为 QwenOmni，指向本机未启用的地址。本组走业务路由，ASR、LLM 和 TTS 为本地替身，未验证外部聊天服务。DM 另在 compat 运行，沿用引擎端口适配器和真实 CandidateCoordinator，记录 BusinessHandler 次数及播放次数。

- *.frames.json 只保存实际信封中的字段和合成 ID 的一致别名，另记二进制入站连接与字节。*.trace.json 是旧 T01 投影，顺序和关联由输入推定，只供旧入口对照。
- BASE-01-*.observed.json 来自单连接独立 JVM。采集 TurnRef.order、真实仲裁计划到期和执行纳秒、写前提交、写毕回执、帧对象与字节、客户端 await 返回、剩余槽和收到的动作帧数。客户端首代与网关首个物理连接在此样例都从 1 开始。写回执完成后才取账本。期望在 gate.mjs 中独立定义。动作帧数不代表实车执行次数。
- IO-08 在真实 GatewayDownlink 和 ConnectionWriter 上用受控 WebSocketSession 逐类发控制终态、TTS、导航、对话 ACK 和音频尾帧。尾帧前实际写入流头及二进制。每类检查正常写毕、256 帧占满和发送异常，失败回调摘除 writer，核对原因与交付。此处测网关断开边界，真实客户端断连退出另看 WAIT 和 IO 回环。
- instrument.py 从归档源码编译测试侧覆盖类，定位点缺失或重复时直接报错。IO-07 扣住 NLU，使在线结果经实际 1ms grace 到期释放。CSV 增加 dueNs 和 firedNs。门禁按 3 对 × 10020 样本重算每组 p95/p99，检查增量上限 20/50ms。旧独立计时器数据不能用于新签收。
- inject.mjs 先验正常双后端，再在临时副本逐个篡改 ID、final、终态、PCM 代、资源释放、order、用例缺失与重复、SHA、跳过状态。每个子进程必须退出 1 且诊断匹配。原证据不变。

## 子集、压力和兼容

保留 smoke、pool 和 -Cases。ledger、compat、load 在运行成功后自动复核本次子集。SUBSET 不证明齐套。基线 smoke 的既知失败保留原退出码，不能直接作为通过的运行目录。

```powershell
pwsh -File ./run.ps1 -ServerRef $old -ClientRef $old -Backend omni -Suite compat -Cases TURN-02 -Out "$out/probe"
node gate.mjs subset "$out/probe"
$loads = @()
$compat = @()
foreach ($b in 'classic','omni') {
    $loads += "$out/load-$b"
    pwsh -File ./run.ps1 -ServerRef $sha -ClientRef $sha -Backend $b -Suite load -Out $loads[-1]
    if ($LASTEXITCODE) { throw "load failed $b" }
    foreach ($s in $sha,$old) { foreach ($c in $sha,$old) {
        $compat += "$out/$b-$s-$c"
        pwsh -File ./run.ps1 -ServerRef $s -ClientRef $c -Backend $b -Suite compat -Out $compat[-1]
        if ($LASTEXITCODE) { throw "compat failed $b $s $c" }
    }}
}
node gate.mjs load $sha @loads
node gate.mjs compat $sha @compat
```

load 要求候选 HEAD，保留 JFR、堆和直方图，需充足磁盘。compat 共 52 项，旧端不运行 DM。20 项 KNOWN 必须命中各自旧故障，不能计为修复。允许把同一套件按用例拆到多个目录，缺项、重复、跳过、失败、提交或后端不符均非零退出。

## 集成汇总

```powershell
node gate.mjs plan $sha lab
node gate.mjs plan $sha full
node gate.mjs lab $sha "$out/classic" "$out/omni" @loads @compat "$out/lab.json"
node gate.mjs full $sha "$out/classic" "$out/omni" @loads @compat "$out/lab.json" "$out/device.json"
```

lab 共 133 个键，含 76 个工具运行键及 57 个外部证据键。full 再加 REL-02 的双渠道、双后端、文本和语音各 20 轮，共 293 键。未执行设备验收时 full 必须失败。T15–T21 后续策略和领域改造、T23 发布回滚不在本批签收范围。BASE-02 和 ML-01 只收固定旧版对照。

### 外部原始材料与退出码

ledger、load、compat 的完整矩阵通过返回 0。lab、full 核对原始材料、外部键和总矩阵，缺项、重复、错版、失败或无法解析均硬失败（退出 1）。机验全部通过也只输出 `PENDING_MANUAL`、档位、候选 SHA 和逐行待核验键，退出 **2**。按验收册复核来源、业务断言和覆盖范围，另记签收人及结论。无自动转绿开关。

清单为 UTF-8 JSON 数组。每项包含 plan 的完整 key、status（PASS）、artifact（相对清单的原始报告路径）和 sha256（文件字节摘要，小写十六进制）。采集端须将运行版本、实际后端、渠道、用例及适用的输入方式和轮号写入原始材料的完整键。可共享报告，须分别匹配其中的记录。禁止用清单回填旧材料。摘要只能证明内容一致。

- 普通 JVM 用例可交 UTF-8 JUnit `.xml`。由 Python 标准库解析，禁止 DTD。每个 testsuite 的 tests 必须与实际执行数一致且大于零，全报告无失败、错误、禁用或跳过。testcase 的 name 用完整键或参数化方法名 `method[完整键]`。仅在日志或注释里出现键无效。
- 其他材料为 UTF-8 JSON 数组。按键唯一匹配含 key、exit（0）、status（PASS）的记录，并按下述类型提供实测数据。保留原件、命令和运行日志供复核。
- BASE-02 和使用回环记录的 JVM 用例提供 frames，沿用工具的 direction（in/out）、type、epoch 和非递减 monoNs。至少有 text_request 或 audio_start 及同代后续出站帧。另核五项旧缺陷与对照、帧归属、时序及业务断言。
- ML-01 提供 PoolIT 的 busy、queued、completed（4、1、5）和 samples 数组。每个 id（u1 至 u5）分别记录 submitNs、startNs、releasedByNs。复查 HTTP 屏障与 nlu_won。
- REL-01 清单另填 variants 数值 82。原始记录的 variants 数组需 82 个不同非空字符串 id，逐项 status 为 PASS。复查冻结名单、构建、协议、模块边界与渠道包。
- REL-02 清单另填 apk（包 SHA-256）、actions 和 expectedActions。原始记录含相同 apk、对应输入的 frames 和 receiver 数组。接收器实际执行事件含 type（executed）、轮内唯一非空字符串 id 和整数 monoNs。事件数须与清单两项一致。预期零动作的轮次可交空数组，每个后端和渠道组合须保持同一包且有实际执行。复查设备及包来源、连续轮次、动作内容与预期、漏播误播和等待清理。消息不能替代执行记录。

在本目录运行 `node --test gate.test.mjs scenarios.test.mjs`。隔离夹具只验证工具，不计入产品签收。

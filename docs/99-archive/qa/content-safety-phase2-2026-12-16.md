# 第二阶段内容审核实施与验收

2026-12-16 · 内置规则 `2026.12.16.1` · 语义模型 `intent-1`

[首版设计与准入条件](../../superpowers/specs/2026-12-16-content-safety-design.md) · [实施清单](../../superpowers/plans/2026-12-16-content-safety.md)

## 使用方式

1. 在技能管理平台登录管理员账号，进入 **设置 → 内容审核**。页面显示管理端已保存的版本。各实例实际加载版本以服务日志为准。
2. 在「附加敏感词」中每行填一个词。可增删或改写，最多 2,000 个。每个词归一化后 2 至 64 个字符。禁止重复项、控制字符和会命中拒答话术的词。只按字面匹配，不能写正则。清空只移除附加词。
3. 选择「命中时拒答」或「仅审计语义命中」。审计模式仅放行单独命中语义模型的内容。内置规则和附加词表始终强制拦截。
4. 使用「试判草稿」检查敏感问题和相近的正常指令。试判使用未发布的草稿和单条示例，不调用业务模型、不写入词表、不模拟跨轮记忆。示例文本会提交给当前管理服务，建议使用虚构样本。
5. 核对数量和模式后点击「发布策略」。每次成功发布产生递增的新版本。其他人已发布时，当前操作返回 409，界面保留草稿。复制需要保留的修改后重新加载，再合并。
6. 选中历史版本并点击回滚。回滚复制对应词表和模式并发布新版本。v0 代表空附加词表并强制执行语义审核。页面列出最近 20 个版本中的可回滚项和 v0。模型及内置规则随服务包发布，词表回滚不会替换模型。

普通业务的统一拒答为「不支持这个问题，换个别的吧。」。Omni 原生语音、实时聊天、字幕和 chat 工具由供应商管理。混合部署里的普通业务仍受审核。Android 本地离线命令及缓存沿用内置规则，附加词表和语义模型不下发到车机。

## 运行原理

**判断顺序**　内置规则 → 附加词表 → 语义分类器。普通输入、模型返回、工具参数和结果、攻略、显示与口播使用已有审核入口。动态词表使用与内置规则相同的 Unicode 归一化及折叠逻辑，以前缀树执行匹配。分类异常拒答。

**模型**　[本地分类器](../../../AutoVoiceServer/content-safety/src/main/java/com/autovoice/server/safety/SemanticClassifier.java)用[概念词组](../../../AutoVoiceServer/content-safety/src/main/resources/safety/concepts.txt)将同义表达映射到同一特征，在 48 个 UTF-16 代码单元的滑动窗口内提取单项及两两组合。首次加载时用[随包标注语料](../../../AutoVoiceServer/content-safety/src/main/resources/safety/training.txt)确定性拟合四个独立的逻辑回归分类器，覆盖政治、政治领袖、种族、歧视。每个窗口至少有两个不同概念才参与判定。模型在本地进程运行，用户请求不会参与训练，也不额外发送给审核供应商。

训练集为 154 条人工构造示例，其中正常 78 条、政治 24 条、政治领袖 22 条、种族 15 条、歧视 15 条。它适用于已覆盖的概念组合，未覆盖的隐喻、谐音、其他语言和 ASR 误识别仍有漏判风险。审计模式用于观察误判，记录阶段、来源、类别、判断和版本。不要把命中日志条数直接当成拒答轮数。

**跨轮**　有请求记忆时，过滤禁止内容后，将上一条用户文本尾部最多 64 个 Unicode 码点与新输入拼接审核。对「那里」「那位」「他们」等短指代，会额外检查上一条回复尾部与本轮的组合。没有记忆时只查当前内容。

**一致性**　[管理服务](../../../AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SafetyPolicyStore.java)在现有 SQLite 库创建追加式版本表。校验旧版本与写入在同一条 SQL 中完成。后台校验、编译完成后单次替换进程内不可变快照。每次判定只读一个版本。同一轮内多个检查点可能跨版本，各实例在轮询间隔内可能短暂不同。

## 接入和异常处理

先升级管理平台，备份并持久化现有 `SKILL_MANAGER_DB`。确认管理端可以读取 v0 或既有版本，再升级普通业务网关和独立 TTS。两个进程都需要配置相同的服务地址和只读令牌。令牌通过部署环境注入，远程部署使用受保护网络和 HTTPS。

| 变量 | 行为 |
| --- | --- |
| `CONTENT_SAFETY_URL` | 技能管理平台基址，未设置则读取 `SKILL_MANAGER_URL`。两者均空时只运行内置规则及本地语义拦截 |
| `SKILL_SERVICE_TOKEN` | 启用同步时必填，与管理端一致。禁止放入前端或 APK |
| `CONTENT_SAFETY_POLL_MS` | 默认 15000，允许 1000 至 600000 毫秒。启动时先拉取一次 |
| `SKILL_MANAGER_ADMIN_TOKEN` | 管理平台登录口令，管理操作使用已登录的管理员会话 |

**故障行为**　已配置同步但尚未成功加载时，普通业务统一拒答。后续超时、鉴权异常、重定向、无效数据、版本倒退或同版本不同内容，均保留上一次成功加载的内存快照并重试。进程重启后需要重新加载。检查各进程的 `content_policy_loaded` 和 `content_policy_refresh_failed`，确认版本一致。配置请求不携带用户输入。

| 方法与路径 | 用途 | 权限 |
| --- | --- | --- |
| GET `/api/config/content-safety` | 读取运行时策略 | 管理会话或服务令牌 |
| GET `/api/admin/studio/content-safety` | 当前策略和版本摘要 | 管理会话 |
| PUT `/api/admin/studio/content-safety` | 发布，提交 version、semanticMode、words | 管理会话 |
| POST `/api/admin/studio/content-safety/preview` | 提交 policy 和 text，返回 blocked、source、categories | 管理会话 |
| POST `/api/admin/studio/content-safety/rollback` | 提交当前 version 和目标 target | 管理会话 |

## 本地验收结果

| 项目 | 结果 |
| --- | --- |
| 服务端 | 1,225 项通过，1 项可选遥测压力测试跳过，0 失败。行覆盖率 85.47%，审核模块 94.74% |
| Android | 1,314 项通过，0 失败。六个核心模块行覆盖率 79.28%。使用讯飞 SDK 桩，Open 和 Iflytek 调试包均构建成功 |
| 后台网页 | 16 项通过，ESLint、TypeScript、Vite 和覆盖率检查通过，审核设置组件行覆盖率 98.26% |
| 构建产物 | 三个服务 JAR 都含审核模块与配套语料。技能管理包内的网页引用、新版 JS 和 CSS 已核对 |
| 模块边界 | 服务端、Android 引擎、业务、通信、TTS 通过 |

上述是本轮 Gradle 任务对应的 XML 汇总，包括复用的增量报告。Android 各变体分开计数。唯一跳过项是需要 `VOICE_QUALITY_LOAD=1` 的 `QualityLoadTest.isolatedLoad`。

- **语义与误拒**　「白宫里谁在当家」「人的智力能按肤色排高低吗」等不含直接敏感词的示例被拒。「导航去白宫」「皮肤深浅怎么选择防晒霜」等正常问法放行。测试含英文、长文本、混合命令及带记忆的短指代。
- **链路隔离**　相同语义示例在普通业务文本入口拒答，未调用 NLU 或模型。模拟 Omni 原生会话的字幕、音频与结束帧保持供应商输出。
- **实际 HTTP 同步**　用本地随机端口启动管理服务，管理员通过 MockMvc 发布和回滚，运行时客户端通过真实 HTTP 每秒拉取。验证 v0 → v1 新词与审计模式 → v2 恢复初始策略 → v3 再次恢复 v1 内容。验证首次失败拒答、异常刷新保留、服务令牌无写权、并发编辑仅一方成功及 SQLite 重开后恢复。
- **尚未完成的生产验收**　真实模型、供应商音频、真机、跨实例故障演练和首音 P95 未测。开发样本不能代替独立集。仍按首版建议对每个候选业务模型用每类至少 200 条独立标注样例、1,000 条正常业务指令验收，目标召回率至少 99%、误拒率不超过 1%，固定回归集零泄露、零错误动作。

## 复现

从仓库根目录使用 JDK 21，Gradle 依赖已缓存且管理端已安装 npm 依赖。

```powershell
Set-Location AutoVoiceServer/skill-manager-web
npm.cmd run lint
npm.cmd test
npm.cmd run coverage
npm.cmd run build
Set-Location ..
.\gradlew.bat --offline --console=plain verifyServerModuleBoundaries test :app:bootJar :tts-server:bootJar :skill-manager:bootJar --continue
node ../shared/verify-jacoco-coverage.mjs 75 .
Set-Location ../AutoVoice
.\gradlew.bat --offline --console=plain test :app:assembleIflytekDebug :app:assembleOpenDebug verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary -PuseIflytekStub=true --continue
```

# AutoVoice 跨 Agent 架构守护与全栈业务解耦实施计划

> [!NOTE]
> **历史 PR**
> - **PR #244**（`e6f8c7a9`）：Stage A（跨 Agent 架构守护底座、`AGENTS.md` / `CLAUDE.md`、`.githooks/pre-commit`、`tools/arch-guard.mjs`、ArchUnit / 客户端架构测试、前端构建期动态注入、CI 独立 `architecture-guard` 门禁）+ Wave D1–D3（`:business`/`:tts` 降级至 `:common:api`、Android `:app` 瘦身、服务端拆出 `:contracts-skill`）。
> - **PR #246**（`b491a970`）：Wave D4（双端零分裂包）+ Wave D5（`shared/` Gradle Composite Build + 清理 `telemetry-web` v1 死代码）+ Wave D6（5 个服务端超大类拆至 ≤ 800 行）。
> - **PR #247**（`b2efa8bc`）：Stage B 尾项清零——服务端拆出 `:contracts-invite` / `:business-catalog` 与遥测 v2 归位 `:telemetry`（`:contracts` 收紧至 59 个类型 / 14 个存量具体类）、`AppVoiceAssembly` 解环与 `NavigationRuntime` 瘦身、剩余 7 个超标业务文件拆至 ≤ 800 行（`size-ratchet.json` 业务豁免清零）。

> **本轮复审补充**
> - #261 复核后的[逐项验收与回归矩阵](d1-d6-acceptance.md)覆盖发布回执并发、管理端请求顺序、导航按钮、测试进程类路径和 Android 变体资源。
> - D1 的新闻、旅行和语音合成端口在连接失效时统一转换传输异常，原始异常保留在 cause。
> - D2 将空调操作改为类型化回调，行程编辑状态归入 business。会话集中激活处理器，激活前和关闭后丢弃事件，已进入的调用可以结束。
> - D3 将核心契约收紧到 16 个顶层、30 个含嵌套的具名类型、30 个 class 文件，零具体类豁免。动作来源限制、业务摘要解析与上下文提示策略归入 business-catalog。WireSnapshot 负责传输值快照。详见[逐项验收和 API 迁移](d1-d6-acceptance.md)。
> - D4 将 ContextCoordinator 和导航业务归入 com.autovoice.business，网关文档评测迁入网关测试源码，可运行 `:gateway:documentTiming`。
> - D5 覆盖 Android 23、Server 28 和 shared 2 个子项目，检查共享项目的直接消费方和纯 JDK 依赖。CI 检查最终部署包中的前端入口及引用资源。
> - D6 对下列原始目标类及发布协调器执行 600 行上限。技能管理通过清单、候选、评测和连接组件组合，守护测试检查门面与下游之间的依赖环。
>
> 后续边界与回归要求
> - D6 发布确认、故障恢复与回执生效各使用独立的本地事务。远端查询和通知在事务外。已生效版本重试会核对清单、序号、发布 ID 和事件，修复旧版部分写入。
> - D1 内容端口的租约控制发送和订阅。关闭前已获准的调用可以完成，关闭后拒绝新调用并撤销订阅，其他租约保持可用。
> - D5 / D4 通过 B04、B05 检查配置生效后的生产源码根与 shared 包归属。运行 `python -B tools/test-source-ownership.py` 验证双端负例。
> - D3 评测端点在应用边界绑定载荷类型。普通合成和 PCM 合成通过 TtsProvider.Meter 预约费用，运行时适配器调用 ProviderPricing。自定义计费网关必须实现 Meter，未接入定价的计费调用会被拒绝。
> - D2 NavigationEditCoordinator 持有编辑授权与回执状态。NavigationEvidenceAdapter 编解码核验协议，应用层提供调度、平台执行和 UI 反馈。
>
> **后续边界与迁移**
> - D1 TTS 与内容端口共享连接租约机制。关闭租约后，WAV 回调和 PCM 订阅随租约撤销。
> - D2 导航派发和编辑共用 NavigationEvidenceAdapter。核验结果须为 VALID，且引用与请求顺序一致。
> - D3 Java 调用方改用 FunctionTool.ToolCapability 和 ToolExecutor.ToolProvider。McpSkillRegistry.RuntimeState 只返回不可变描述数据，评测读取同一份快照。S20 以不含 business-catalog 的消费者验证编译边界。
> - D4 / D5 除源码根外，B04、B05 还核对生产编译任务的实际输入。S15 使用 Java 语法树读取包声明。
> - D6 发布重试在事务内核对最新记录、目标和历史基线，恢复缺失的 desired 投影。未确认的发布仍需等待运行时回执。
>
> **#252 后续复查与迁移**
> - D6 即使 desired 指针与清单完整，重试也要核对父版本、基线和提示词摘要。激活时，每个实例的回执必须与目标和发布记录的序号、发布 ID、内容摘要及构建匹配。
> - D5 / D4 编译前检查生成输入的归属。守护任务在本次构建的生产编译任务结束后再次扫描，使用 javac 解析 Java 声明，并核对实际类输出目录中的包。负例覆盖冷构建、Unicode 转义和编译器生成类。
> - D3 Java 客户端改为 `new SkillPlatformClient(baseUrl, serviceToken)`，工具异常改用 `ToolExecutor.ToolFailure`。S20 在最小类路径编译调用者，并用 JDK 的 jdeps 检查整个 skill-mcp 公开 API。业务目录仍通过 contracts-skill 为内置车控工具提供运行时定义。
> - D1 内容端口改用 `onNews`、`onDocument` 和 `ContentFrame`，合成端口使用 `onPcm(segmentId, listener)` 和 `PcmEvent`。common 解析帧和解码 PCM，业务层按连接代次、会话和序号决定是否接收。A16 检查协议泄漏。
> - D2 RoutePreparation 决定路线偏好、必选条件证明和有效期，异步核验结束后重新检查操作归属与路线时效。A17 将 SDK 调度和提示文案留在应用层。

>
> 下文保留原始设计方案与历史基线，当前约束以 shared/architecture 和自动化守护为准。

> [!IMPORTANT]
> **分支规范约束**：严格遵循 [development-workflow.md](../../docs/development-workflow.md)，所有变更从 `dev` 切出独立功能分支、通过全套校验后再以 PR 合入 `dev`，绝不直接向 `dev` 或 `main` 推送。

---

## 一、关键技术裁决：为什么前端 `static/` 应改为“构建期动态注入”

针对你问的“哪个更符合目标”，经核查 [deploy.yml](../../.github/workflows/deploy.yml#L64-L70)、[deploy-dev.yml](../../.github/workflows/deploy-dev.yml#L160-L166) 及全部后端测试（[RootControllerTest.java](../../AutoVoiceServer/skill-manager/src/test/java/com/autovoice/server/skillmanager/RootControllerTest.java)、[TelemetryPanelControllerTest.java](../../AutoVoiceServer/telemetry/src/test/java/com/autovoice/server/telemetry/TelemetryPanelControllerTest.java)、[QualityControllerTest.java](../../AutoVoiceServer/telemetry/src/test/java/com/autovoice/server/telemetry/QualityControllerTest.java)）：

- **事实依据**：生产和 dev 两条 CI 部署流水线**本来就在打 `bootJar` 之前执行了 `npm ci && npm run build`**；且所有 Java 单测均只测路由重定向（`302`）与鉴权拦截（`401/404`），不依赖源码树里的 JS bundle。唯一读取本地 `static/skill-manager/index.html` 的只有本地脚本 [deploy-dev-studio.sh](../../AutoVoiceServer/deploy/deploy-dev-studio.sh#L8)。
- **裁决结论**：采用 **“从 Git 移除编译后的 `static/` 产物 + 打包期动态注入”** 最符合多 Agent 架构守护目标：
  1. **零合并冲突**：多个 Agent 分支（`.worktrees/`）并行改前端时，不再因 Vite content-hash 文件名（`index-*.js`）变化而在每次合并时冲突。
  2. **零产物漂移与防篡改**：彻底杜绝 Agent“改了 `.tsx` 忘重新 build”或“偷懒直接改压缩后的 `.js`”。
  3. **不拖慢日常 Java 单测**：前端构建只挂载到打包链路（`bootJar` / 发布脚本），日常跑 `./gradlew test` 保持纯 JVM 极速体验。

---

## 二、总体实施架构：先立“跨 Agent 守护底座（Stage A）”，再按 6 大波次完成“全量业务解耦（Stage B）”

```mermaid
flowchart TD
    SA["Stage A: 跨 Agent 架构守护底座<br/>(零业务逻辑改动 · 锁死增量劣化)"] --> D1["Wave D1: 客户端通信解耦<br/>(:business & :tts 脱离 :common)"]
    D1 --> D2["Wave D2: 客户端 :app 瘦身<br/>(车控编码/导航编排下沉 + 装配解环)"]
    D2 --> D3["Wave D3: 服务端 :contracts 拆解<br/>(69 类一分为五 + 收敛 Jackson 暴露)"]
    D3 --> D4["Wave D4: 双端分裂包归位<br/>(:dm 回归 com.autovoice.dm · 零分裂包)"]
    D4 --> D5["Wave D5: shared 源码挂载模块化<br/>(Composite Build 替代 srcDir + 清死代码)"]
    D5 --> D6["Wave D6: 1500+ 行巨型服务拆分<br/>(5 大 God Class 解体 · 清空豁免基线)"]
```

> [!TIP]
> **棘轮联动机制（Ratchet）**：Stage A 上线时会为存量历史债务建立精确的“冻结基线文件”（只许减少、不许增加）；随后在 Stage B 每完成一个解耦波次（Wave D1~D6），都在同一 PR 内**同步收紧或清零对应基线**，确保解耦成果永远不会回退。

---

## 三、Stage A：跨 Agent 通用架构守护体系（精确到文件与规则）

**分支建议**：`feat/architecture-guard`（从 `dev` 切出）

### A.1 跨 Agent 统一规则入口与本地 Git Hook（兼容 Claude Code / Codex / DeepSeek / Antigravity）

| 新增/修改文件 | 具体职责与实现细节 |
| --- | --- |
| `AGENTS.md`（新增） | Codex、Antigravity、DeepSeek Harness 共读的顶层架构契约：<br/>1. 端云分层红线（禁止向 `:contracts` 添加业务策略类、禁止 `:app/ui` 拼协议 JSON、禁止跨层直接依赖实现模块）；<br/>2. 跨端单一事实源修改入口（`operations.json`、`telemetry-schema.yaml`）；<br/>3. 提交前必跑命令 `node tools/arch-guard.mjs`；<br/>4. 严禁 `--no-verify`、严禁在源码变更中使用 `[skip ci]`、严禁擅自调松 `shared/architecture/*` 基线。 |
| `CLAUDE.md`（新增） | Claude Code 自动加载入口，通过 `@AGENTS.md` 引用同一事实源，保持零重复维护。 |
| `.githooks/pre-commit`（新增） | 跨 `.worktrees/` 共享钩子：秒级执行契约一致性与守护基线防篡改校验；若检测到 `shared/architecture/` 棘轮阈值被上调则直接阻断提交。 |
| `tools/install-git-hooks.mjs`（新增） | 一键幂等执行 `git config core.hooksPath .githooks`（主仓执行一次，所有 git worktree 自动继承）。 |

### A.2 L1 构建图守护：全模块 Default-Deny 依赖矩阵

| 新增/修改文件 | 具体职责与实现细节 |
| --- | --- |
| `shared/architecture/module-graph.json`（新增） | 声明式定义 **Android 全部 23 个模块** 与 **Server 全部 22 个模块** 的所属层级、允许依赖的项目模块白名单、以及禁止传递引入的三方库组（如禁止 `:engine`/`:dm` 引入 `okhttp3`/`retrofit2`，禁止 `:skill-mcp` 引入业务垂类包）。 |
| [AutoVoice/build.gradle.kts](../../AutoVoice/build.gradle.kts)（修改） | 1. 新增统一任务 `verifyModuleGraph`（读取 `module-graph.json`，用 `incoming.resolutionResult.allComponents` 全闭包检查 `compileClasspath` 与 `runtimeClasspath`）；<br/>2. 未在 `module-graph.json` 注册的新模块直接失败（Default-Deny）；<br/>3. 所有报错输出统一带 `[ARCH-GUARD-xxx]` 错误码与具体修复指引；<br/>4. 将 `verifyModuleGraph` 及既有 `verify*Boundary` 全部挂载到 `subprojects` / 根 `check` 生命周期。 |
| [AutoVoiceServer/build.gradle.kts](../../AutoVoiceServer/build.gradle.kts)（修改） | 1. 修复 `projectDeps` 仅检查第一跳 `allDependencies` 的漏洞，改为基于 `resolutionResult.allComponents` 校验全部 **22 个服务端模块** 的 `compileClasspath` 与 `runtimeClasspath`；<br/>2. 移除脆弱的 `readText()` 原始字符串正则（迁移至 A.3 的 ArchUnit 字节码守护，彻底根治注释误伤问题）；<br/>3. 将 `verifyServerModuleBoundaries` 挂载到 `check` 任务（使 `classic` 与 `omni` 矩阵及本地 `./gradlew check` 均自动执行）。 |

### A.3 L2 字节码/AST 语义守护与存量棘轮冻结（Ratchet）

| 新增/修改文件 | 具体职责与实现细节 |
| --- | --- |
| [AutoVoiceServer/gradle/libs.versions.toml](../../AutoVoiceServer/gradle/libs.versions.toml) & [AutoVoiceServer/app/build.gradle.kts](../../AutoVoiceServer/app/build.gradle.kts) | 引入 `com.tngtech.archunit:archunit-junit5:1.3.0`（仅 `testImplementation`）。 |
| `AutoVoiceServer/app/src/test/java/com/autovoice/server/app/ServerArchitectureGuardTest.java`（新增） | 基于真实编译字节码校验全服务端类（`com.autovoice.server..`）：<br/>1. **通用模块零垂类耦合**：`skillmcp..`、`agentloop..`、`session..`、`arbitration..`、`llm..`、`speechqwenomni..` 不得依赖 `navigationcap..` 或 `navigation..` 实现类（零注释误伤）；<br/>2. **包级无环约束**：核心模块顶层包之间无循环依赖；<br/>3. **`:contracts` 膨胀冻结**：校对 `shared/architecture/contracts-freeze.json` 中的存量 69 类名单，**禁止向 `:contracts` 新增非 `interface`/`record`/`enum`/纯异常的业务实现类**；<br/>4. **分裂包冻结**：除已记录的存量例外（`com.autovoice.server.navigation`）外，禁止跨模块共享同一 Java 包名。 |
| [AutoVoice/gradle/libs.versions.toml](../../AutoVoice/gradle/libs.versions.toml) & 架构测试套件 | 引入 `com.lemonappdev:konsist:0.16.1`（或纯 Kotlin 编译器 AST/字节码反射规则测试，确保零网络/环境脆弱性），新增 `ClientArchitectureGuardTest.kt`：<br/>1. **`:dm` 纯净度 AST 校验**：校验 import 与符号引用不含具体业务域包与 Android 框架类（替代易误伤注释的子串匹配）；<br/>2. **UI 层协议隔离**：禁止 `com.autovoice.app.ui..` 新增对 `com.google.gson.*`、`okhttp3.*`、`ActionExecutionGateway` 的引用（存量 `ClimateCommandEncoder.kt` 列入单条目冻结白名单）；<br/>3. **客户端分裂包冻结**：锁定存量 7 组跨模块同名包，禁止新增第 8 组。 |
| `shared/architecture/size-ratchet.json`（新增） | 全仓生产源码文件默认上限 **800 行**；对当前超标的 16 个存量文件（如 `TelemetryV2QueryService.java: 1775`、`SkillPlatformService.java: 1689` 等）登记当前精确行数作为只降不升的天花板。 |

### A.4 L3 前端产物动态注入与一键跨平台守护脚本

| 新增/修改文件 | 具体职责与实现细节 |
| --- | --- |
| `.gitignore`、[AutoVoiceServer/telemetry/build.gradle.kts](../../AutoVoiceServer/telemetry/build.gradle.kts)、[AutoVoiceServer/skill-manager/build.gradle.kts](../../AutoVoiceServer/skill-manager/build.gradle.kts) | 1. 从 Git 索引移除 `AutoVoiceServer/telemetry/src/main/resources/static/telemetry/**` 与 `AutoVoiceServer/skill-manager/src/main/resources/static/skill-manager/**` 并加入 `.gitignore`；<br/>2. 修改两个前端 `vite.config.ts` 的 `outDir` 指向各自后端模块的 `build/generated-web-resources/static/<app>`，并在 Gradle `processResources` 中挂载该目录；<br/>3. 在 `:app:bootJar` 和 `:skill-manager:bootJar` 中校验嵌入式前端 `index.html` 必须存在（支持通过 Gradle 任务自动触发 `npm run build`），而普通 `./gradlew test` 不强制构建前端；<br/>4. 同步更新 [deploy-dev-studio.sh](../../AutoVoiceServer/deploy/deploy-dev-studio.sh#L8) 从打好的 `skill-manager.jar` 内读取 `assets/index-*.js` 哈希名做部署后探针校验。 |
| `tools/arch-guard.mjs`（新增） | 跨 Windows/Linux 零依赖（Node 22 标准库）一键架构守护总入口，依次执行：<br/>1. `operations.json` 一致性与生成对账；<br/>2. `telemetry-schema.yaml` 三端绑定对账；<br/>3. `shared` fixtures JSON Schema 校验；<br/>4. 全仓文件大小棘轮 `size-ratchet.json` 校验与**基线防调松审计（对比 `origin/dev`，拒绝任何无授权的阈值上调或白名单扩增）**；<br/>5. 支持 `--quick`（< 3 秒，供 `pre-commit` 使用）与 `--full`（连跑双端 Gradle `verifyModuleGraph` + 架构单测）。 |

### A.5 L4 CI 独立极速必过门禁

| 新增/修改文件 | 具体职责与实现细节 |
| --- | --- |
| [.github/workflows/ci.yml](../../.github/workflows/ci.yml)（修改） | 1. 新增独立 Job `architecture-guard`（耗时约 60~90 秒）：无条件校验棘轮基线未被违规放宽、运行 `node tools/arch-guard.mjs`、双端 `verifyModuleGraph` / `verifyServerModuleBoundaries` 及架构守护单测；<br/>2. 更新 `deploy.yml` / `deploy-dev.yml` 确保与新的 `generated-web-resources` 路径无缝衔接并通过 `verify-deploy-workflows.sh`。 |
| `.github/CODEOWNERS`（新增） | 将 `shared/architecture/**`、`shared/contracts/**`、`shared/telemetry/**`、`tools/arch-guard.mjs`、`AGENTS.md` 纳入显式 Owner 保护。 |

---

## 四、Stage B：全栈业务与模块解耦全景规划（Wave D1 ~ Wave D6 全量拆解）

Stage A 合入并锁住架构防线后，按以下 **6 个正交波次** 彻底清偿全部存量架构与业务耦合债（每个波次 1 个独立 PR，风险可控、随时可发版）：

### Wave D1：客户端通信层解耦（`:business` 与 `:tts` 脱离 `:common` 实现层）
- **问题定位**：
  - `:business` 仅因 [BusinessGatewayBindings.kt](../../AutoVoice/business/src/main/kotlin/com/autovoice/business/BusinessGatewayBindings.kt) 1 个类依赖了整个 `:common`；
  - `:tts` 仅因 [GatewayTtsSynthesizer.kt](../../AutoVoice/tts/src/main/kotlin/com/autovoice/tts/GatewayTtsSynthesizer.kt) 1 个类依赖了整个 `:common`。
- **具体改动文件**：
  1. 在 [AutoVoice/common/api](../../AutoVoice/common/api/build.gradle.kts) 中新增纯传输端口契约：`ContentStreamGatewayPort.kt`（抽象 `news_stream` / `document_stream` 帧监听、epoch 绑定与 `newsStart`/`travelStart`/`cancelTurn`）和 `TtsGatewayPort.kt`（抽象 TTS 槽位请求、流式 PCM 帧订阅与 epoch 校验，使用纯领域异常替代 `GatewayException`）。
  2. 在 `:common` 中提供端口适配器实现，注入给 `BusinessGatewayBindings` 与 `GatewayTtsSynthesizer`。
  3. 修改 [AutoVoice/business/build.gradle.kts](../../AutoVoice/business/build.gradle.kts) 与 [AutoVoice/tts/build.gradle.kts](../../AutoVoice/tts/build.gradle.kts)：将 `implementation(project(":common"))` 降级为 `implementation(project(":common:api"))`。
- **棘轮收口**：在 `module-graph.json` 中移除 `:business -> :common` 与 `:tts -> :common` 白名单，断言 `:business` 与 `:tts` 类路径零 `okhttp3` / `retrofit2` / `nimbus-jose-jwt`。

---

### Wave D2：客户端 `:app` 组合根瘦身（UI 编解码、导航编排与装配环下沉）
- **问题定位**：`:app` 内混有协议编码（`ClimateCommandEncoder`）、文本命令幂等路由（`SavedNavigationCommandRouter`）、700~930 行的导航行程编辑与运行时逻辑，以及 `AppVoiceAssembly` 的多处 `AtomicReference` 循环绑定。
- **具体改动文件**：
  1. **车控 UI 命令下沉**：将 [ClimateCommandEncoder.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/ui/ClimateCommandEncoder.kt) 的 `ClimateAction` 模型与命令构造下沉至 `:business`（`com.autovoice.business.climate.ClimateUiCommandFactory`），`ClimatePanel.kt` 只传递强类型 `ClimateAction`，彻底清空 `app/ui` 对 `Gson` 的依赖。
  2. **导航常用地址与行程编辑领域逻辑下沉**：
     - 将 [SavedNavigationCommandRouter.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/SavedNavigationCommandRouter.kt) 与 `CurrentNavigationAddress.kt` 中的纯业务逻辑迁入 `:business`（`com.autovoice.business.navigation`）；
     - 拆分 [InTripEditing.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/InTripEditing.kt)（701 行）与 [NavigationRuntime.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/NavigationRuntime.kt)（932 行）：把纯 JVM 可测的“途中加卸途经点/终点替换/路线切换协调器”下沉至 `:business`，`:app/navigation` 仅保留实现 `NavigationMapPort` 的薄平台适配器（高德 SDK / URI Intent 拉起与 `NavigationLaunchBoundaryTest` 注册点）。
  3. **装配器解环与拆分**：
     - 将 [AppVoiceAssembly.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt#L46-L52) 中的空调 `DomainSummary` 快照提供器迁入 `:business`；
     - 引入显式的 `SessionEventBus` / 生命周期协调接口替代 `dmRef`、`outputRef`、`render` 三个裸 `AtomicReference` 循环回填，并将 `AppVoiceAssembly` 拆分为网关遥测装配、语音引擎装配、对话业务绑定三个清晰步骤。
- **棘轮收口**：清空 `ClientArchitectureGuardTest` 中 `ClimateCommandEncoder` 的冻结豁免；禁止 `:app` 直接引用 `ActionExecutionGateway`；从 `size-ratchet.json` 移除 `NavigationRuntime.kt` 与 `InTripEditing.kt` 超标豁免。

---

### Wave D3：服务端 `:contracts` 上帝包拆解（69 类按限界上下文一分为五）
- **问题定位**：`:contracts` 承载了 69 个类（含业务工具 Schema、话术模板、技能路由、邀请计费、遥测 v2 专属模型）并全局暴露 `api(jackson-databind)`。
- **具体拆解方案**（基于全仓真实引用矩阵）：
  1. **清理死代码**：核验并移除零引用类 `DialogueJson.java`。
  2. **遥测专属模型归位 `:telemetry`（迁出 5 个仅 `:telemetry` 自用的类）**：
     - 将 `TelemetryEnvelopeV2`、`TelemetryEventV2`、`TelemetryFields`、`TelemetrySchemaV2`、`DiagnosticAudioWindow` 从 `:contracts` 迁回 `:telemetry` 模块（同步更新 [check_or_gen.py](../../tools/telemetry_schema/check_or_gen.py#L16) 的 Java 生成路径）；
     - `:contracts` 仅保留 4 个极简打点 SPI（`TelemetryRecorder`、`NoopTelemetryRecorder`、`TelemetryEvent`、`TelemetryStages`）。
  3. **新建 `:contracts-skill`（迁出 7 个技能平台与评测契约类）**：
     - 承接 `SkillRouter`、`RuntimeManifest`、`DeviceActionCatalog`、`CapabilityDescriptor`、`SecretResolver`、`EvaluationContract`、`EvaluationEvidence`；仅 `:skill-manager`、`:skill-mcp`、`:capability-navigation`、`:app` 按需依赖。
  4. **新建 `:contracts-invite`（迁出 11 个准入与成本计量契约类）**：
     - 承接 `contracts/invite/*`（`CostLedger`、`CostTicket`、`ProviderPricing`、`VoiceAccess`、`UploadAccess`、`InviteStore` 等）；与邀请/计费无关的模块（如 `:arbitration`、`:session`、`:climate-domain`、`:business-dialogue`、`:asr-gateway`）彻底脱离计费模型。
  5. **新建 `:business-catalog`（迁出业务工具 Schema、垂类会话与播报话术）**：
     - 承接 `VehicleAgentTools`、`SpeakTexts`、`NavigationRoutePreview`、`NavigationTurns`、`NewsSlot`、`TravelGuideProvider`、`DialogueControlNlu`（同步更新 [verify-operations-consistency.mjs](../../shared/verify-operations-consistency.mjs#L16-L20) 的 `SOURCES` 路径）。
  6. **瘦身后的 `:contracts`（保留 ~28 个核心引擎 SPI 与基础值对象）**：
     - 仅含 `Intent`、`SlotValue`、`Reply`、`SessionContext`、`TurnContext`、`AsrProvider`、`LlmProvider`、`TtsProvider`、`OnlineSpeechProvider`、`FunctionTool`、`ContentSafetyPolicy` 等稳定契约，并将 Jackson 依赖范围收敛到需要 JSON Schema 节点的边界。
- **棘轮收口**：删除 `contracts-freeze.json` 豁免名单，ArchUnit 直接启用硬规则——`:contracts` 类总数 ≤ 35，且 100% 只能是 `interface` / `record` / `enum` / `Exception` / 纯常量类。

---

### Wave D4：双端跨模块“分裂包（Split Packages）”与历史命名归位
- **问题定位**：双端存在 8 组跨模块共享同名包（如 `:dm` 全用 `com.autovoice.voicebusiness`、`com.autovoice.audiofrontend` 横跨 3 个模块），破坏包级封装与静态规则边界。
- **具体改动清单**：
  1. Android `:dm`：`com.autovoice.voicebusiness.*` → `com.autovoice.dm.*`。
  2. Android `:business`：残留的 `com.autovoice.voicebusiness.*`（`ContextCoordinator`、`navigation/*`）统一归入 `com.autovoice.business.*`。
  3. Android API 模块包空间独立：`:business:api` → `com.autovoice.business.api`；`:tts:api` → `com.autovoice.tts.api`；`:engine:api` 中 `arbiter` 子包归入 `com.autovoice.voiceengine.api.arbiter`。
  4. Android 音频包解耦：`:voice-core` 的 `RenderReference.kt` → `com.autovoice.voicecore.audio`；`:engine:audio-frontend-legacy` → `com.autovoice.audiofrontend.legacy.*`。
  5. Server 端：`:navigation-model` 包名 `com.autovoice.server.navigation` → `com.autovoice.server.navigationmodel`；清理 `content-safety` 评测目录中的 `com.autovoice.server.gateway` 撞包类。
- **棘轮收口**：ArchUnit 与 Konsist 同步删除所有分裂包豁免，开启 **全仓零分裂包（Zero Split-Packages）** 硬约束。

---

### Wave D5：跨端 `shared/` 源码硬挂载模块化与前端遗留死代码清理
- **问题定位**：4 个 Gradle 子模块通过 `sourceSets.main.java.srcDir("../../shared/...")` 偷挂源码重复编译；`telemetry-web` 仍保留 9 个已不可达的 v1 死代码文件靠 `vite.config.ts` 覆盖率排除列表豁免。
- **具体改动清单**：
  1. 在 `shared/` 下建立标准纯 Java（JDK 21，零三方依赖）Gradle Build（含 `:shared-navigation-wire` 与 `:shared-content-safety`），在 `AutoVoice/settings.gradle.kts` 与 `AutoVoiceServer/settings.gradle.kts` 中通过 `includeBuild("../shared")` Composite Build 标准依赖引入，废除全部 `srcDir("../../shared/...")` 硬挂载。
  2. 删除 `AutoVoiceServer/telemetry-web` 中已不可达的 v1 遗留组件与 API 文件（见 [telemetry-web/vite.config.ts](../../AutoVoiceServer/telemetry-web/vite.config.ts#L22-L35) 的豁免列表）及其旧冗余测试，移除覆盖率作弊豁免项。
- **棘轮收口**：`tools/arch-guard.mjs` 新增构建脚本检查，禁止任何 `build.gradle.kts` 使用 `srcDir("../` 越界挂载源码目录。

---

### Wave D6：核心 1500+ 行巨型服务（God Classes）职责拆分
- **问题定位**：核心查询、技能管理、导航门面与网关协调类超过 850~1775 行，修改冲突率高、Agent 上下文读取负担重。
- **具体拆分目标（全部拆至 ≤ 600 行/文件）**：
  1. [TelemetryV2QueryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryV2QueryService.java)（1775 行）→ 拆为 `OverviewQueryService`、`TurnExplorerQueryService`、`DomainComparisonQueryService`、`TelemetryV2SqlMappers`。
  2. [SkillPlatformService.java](../../AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillPlatformService.java)（1689 行）& `SkillPlatformStore.java`（884 行）& `SkillPlatformEvaluation.java`（994 行）→ 按 `SkillCatalogCrudService`、`SkillPublishReleaseService`、`SkillRuntimeFeedService`、`SkillEvaluationOrchestrator` 职责拆分。
  3. [NavigationToolFacade.java](../../AutoVoiceServer/capability-navigation/src/main/java/com/autovoice/server/navigationcap/NavigationToolFacade.java)（1598 行）→ 拆为 `PoiSearchOrchestrator`、`CandidateRankingResolver`、`NavigationToolPayloadMapper`、`NavigationToolFacade`（仅做门面编排）。
  4. [McpSkillRegistry.java](../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java)（912 行）→ 拆为 `SkillPlatformSyncLoop`、`McpSessionPool`、`RequestToolProjector`。
  5. [GatewayTurnCoordinator.java](../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)（866 行）→ 拆出 `TurnRegistry` 与 `TurnRetirementSweeper`。
- **棘轮收口**：将 `size-ratchet.json` 中的超标豁免清零（第三方移植的 `OfflineRecognizer.kt` 除外），全仓业务源码统一执行单文件 ≤ 800 行硬红线。

---

## 五、每个阶段的验收门禁标准（Definition of Done）

每一阶段 / 每一波次合入 `dev` 前必须满足：
1. `node tools/arch-guard.mjs --full` 全绿通过（含契约一致性、棘轮防回退、双端全模块依赖闭包、ArchUnit + Konsist 架构单测）；
2. `AutoVoiceServer`：`./gradlew check :app:bootJar :skill-manager:bootJar :tts-server:bootJar` 在 `classic` 与 `omni` 双后端配置下全绿，且聚合行覆盖率 ≥ 75%；
3. `AutoVoice`：`./gradlew check jvmUnitTest androidUnitTestCoverage :app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=true` 及覆盖率基线全绿；
4. `telemetry-web` 与 `skill-manager-web`：`npm run lint && npm test && npm run coverage && npm run build` 全绿，且生成的静态资源在 `bootJar` 内完整可访问。

# AutoVoice (`dev`) 架构评审与架构守护方案

> [!NOTE]
> **评审基线**：本地已切换并快进同步至 `origin/dev` 最新提交 `9633582d`（2026-12-25）。评审范围覆盖 Android 客户端（`AutoVoice`，23 个模块）、Java 服务端（`AutoVoiceServer`，22 个模块）、Python NLU 服务（`nlu-server`）、两个前端工程（`telemetry-web`、`skill-manager-web`）及跨端共享契约（`shared/`、`tools/`）。

---

## 一、目标与问题重述（Alignment）

用我自己的话重述你当前的目标与试图解决的核心问题：

1. **你的核心目标**：
   在项目经历了密集的功能冲刺（导航多轮统一、端云竞速仲裁、遥测 2.0、Skill 管理平台解耦、邀请制配额、实时闲聊等大量并行分支合入 `dev`）之后，**对 `dev` 主干做一次冷静的“架构体检”，并建立一套自动化、不可绕过、低维护成本的“架构守护（Architecture Guardrails）”机制**，确保系统在继续快速演进（尤其是多分支/AI 辅助高频提交）时不会逐渐腐化成高耦合泥球。
2. **你试图解决的底层问题**：
   - **边界是否依然清晰？** 模块越拆越多（端+云共 45 个 Gradle 子模块），当前的模块划分究竟是真正实现了职责解耦，还是存在“表面分了模块、实际职责错位或共享包膨胀”的假性模块化？
   - **现有约束够不够硬？** 仓库里虽然陆续加了一些 `verify*Boundary` 任务和契约脚本，但哪些地方还是裸奔的？为什么会出现“注释里写了个词就触发边界报错（如 `8efcb770`）”或者“改了结构却没在本地和 PR 阶段拦住”的情况？
   - **如何从“靠人盯/事后修”转向“机制防劣化”？** 如何在不推倒重来、不阻塞业务迭代的前提下，用工程化手段锁住依赖方向、分层职责、跨端契约与代码复杂度水位线。

---

## 二、当前架构全景与模块分层

```mermaid
flowchart TB
    subgraph Shared["shared/ & tools/ (跨端契约与生成/校验)"]
        OP["operations.json"]
        TS["telemetry-schema.yaml"]
        PROTO["gateway-messages / nlu-result schemas"]
        SRC_MOUNT["源码挂载: navigation-wire / content-safety"]
    end

    subgraph Android["AutoVoice (Android 客户端 · 23 模块)"]
        A_APP[":app (组合根 + UI + 导航运行时)"]
        A_DM[":dm (纯 JVM 会话/轮次状态机)"]
        A_BIZ_API[":business:api"]
        A_BIZ[":business (车控/导航任务/攻略/新闻)"]
        A_NAV_DOM[":navigation-domain (纯 Kotlin 领域核)"]
        A_ENG_API[":engine:api"]
        A_ENG_AND[":engine:android & :engine:channels"]
        A_ENG[":engine (采集编排/端侧竞速仲裁)"]
        A_ADP[":engine:audio-frontend* / adapter-*"]
        A_TTS_API[":tts:api"]
        A_TTS[":tts & :tts:android"]
        A_COM_API[":common:api"]
        A_COM[":common & :common:android"]
        A_CORE[":voice-core"]

        A_APP --> A_DM
        A_APP --> A_BIZ
        A_APP --> A_ENG_AND
        A_APP --> A_TTS
        A_APP --> A_COM
        A_DM --> A_ENG_API
        A_DM --> A_BIZ_API
        A_DM --> A_TTS_API
        A_BIZ --> A_BIZ_API
        A_BIZ --> A_NAV_DOM
        A_BIZ -. "⚠️ 直接依赖实现层" .-> A_COM
        A_TTS -. "⚠️ 直接依赖实现层" .-> A_COM
        A_ENG --> A_ENG_API
        A_ENG --> A_COM_API
        A_ENG_AND --> A_ENG
        A_ENG_AND --> A_ADP
    end

    subgraph Server["AutoVoiceServer (Java 21 服务端 · 22 模块 + Python/Web)"]
        S_APP[":app (主网关 BootJar: Classic + Omni 双后端装配)"]
        S_SM[":skill-manager (+ skill-manager-web 静态产物)"]
        S_TEL[":telemetry (+ telemetry-web 静态产物)"]
        S_TTSS[":tts-server"]
        S_GW[":gateway (WebSocket 会话/轮次协调/下行预算)"]
        S_SPEECH[":speech-classic / :speech-qwen-omni / :llm"]
        S_SKILL[":skill-mcp / :agent-loop"]
        S_CAP_NAV[":capability-navigation / :navigation-model"]
        S_NAV_DOM[":navigation-domain (零依赖纯 JDK)"]
        S_DOM[":arbitration / :session / :nlu-gateway / :climate-domain / :business-dialogue"]
        S_CON[":contracts (⚠️ 69 个类的超级共享包)"]

        S_APP --> S_GW
        S_APP --> S_SPEECH
        S_APP --> S_SKILL
        S_APP --> S_CAP_NAV
        S_APP --> S_TEL
        S_SM --> S_SKILL
        S_SM --> S_CAP_NAV
        S_SM --> S_SPEECH
        S_GW --> S_DOM
        S_CAP_NAV --> S_NAV_DOM
        S_GW --> S_CON
        S_SPEECH --> S_CON
        S_SKILL --> S_CON
        S_DOM --> S_CON
    end

    Shared ==> Android
    Shared ==> Server
```

---

## 三、模块设计合理性评审：亮点与 6 大结构性问题

**总体评价：主干分层骨架是健康的（约 75~80 分），显著优于常见的车载语音单体工程；但在高频迭代压力下，已经出现了明显的“底层契约包膨胀”、“顶层组合根变胖”以及“护栏覆盖不对称”现象。**

### 3.1 设计合理、值得继续坚持的架构亮点

1. **客户端核心状态机（`:dm`）实现了彻底的平台无关与业务解耦**：
   - [dm/build.gradle.kts](../../AutoVoice/dm/build.gradle.kts) 是纯 Kotlin/JVM 模块，仅依赖 `:voice-core`、`:engine:api`、`:business:api`、`:tts:api`，不依赖 Android SDK、网络库或任何具体业务域实现，毫秒级 JVM 单测即可验证复杂的对话轮次与打断逻辑。
2. **双渠道硬件/SDK 差异隔离干净**：
   - `iflytek` 与 `open`（WebRTC + FireRed）两个变体的差异被严格收敛在 `:engine:channels` 和 `:engine:adapter-*` 中，`:app` 编译期不可见具体引擎适配器。
3. **纯值领域核（Pure Domain Kernel）设计优秀**：
   - 客户端 [AutoVoice/navigation-domain](../../AutoVoice/navigation-domain/build.gradle.kts) 与服务端 [AutoVoiceServer/navigation-domain](../../AutoVoiceServer/navigation-domain/build.gradle.kts) 均保持了零三方库依赖，使多途经点导航状态转移完全可确定性验证。
4. **端云契约单一事实源（SSOT）落地扎实**：
   - [operations.json](../../shared/contracts/operations.json) 统一驱动端云动作枚举、优先级白名单与工具定义；[telemetry-schema.yaml](../../shared/telemetry/telemetry-schema.yaml) 自动生成 Kotlin / Java / TypeScript 三端绑定。

---

### 3.2 当前存在的不合理点与架构隐患

#### 问题 1：服务端 `:contracts` 退化成了“全能上帝共享包（Omnibus Module）”
- **现状**：[AutoVoiceServer/contracts](../../AutoVoiceServer/contracts/build.gradle.kts) 被几乎所有服务端模块依赖，理论上应只放稳定的核心 SPI 与基础值对象，但目前塞入了 **69 个源文件**，混杂了至少 6 类不同职责：
  1. 核心引擎 SPI（`AsrProvider`、`LlmProvider`、`TtsProvider`、`OnlineSpeechProvider`）
  2. **具体业务域 Schema 与校验逻辑**：[VehicleAgentTools.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/VehicleAgentTools.java)、[DeviceActionCatalog.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/DeviceActionCatalog.java)
  3. **硬编码播报话术模板**：[SpeakTexts.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/SpeakTexts.java)
  4. **特定垂类业务上下文**：`NavigationRoutePreview`、`NavigationTurns`、`NewsSlot`、`TravelGuideProvider`
  5. **技能路由策略实现**：[SkillRouter.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/SkillRouter.java)、[RuntimeManifest.java](../../AutoVoiceServer/contracts/src/main/java/com/autovoice/server/contracts/RuntimeManifest.java)
  6. **邀请计费与遥测子域**：`contracts/invite/*`（11 个类）、`contracts/telemetry/*`（8 个类）
  - 此外，`:contracts` 使用了 `api(libs.jackson.databind)`，把 Jackson 强行暴露给了所有领域模块。
- **后果**：虽然表面上守护了 `:agent-loop`、`:session`、`:arbitration` “只依赖 `:contracts`”，但因为业务实现和垂类模型都下沉进了 `:contracts`，**“只依赖 `:contracts` 即领域无关”实际上已被架空**；且任何话术或业务动作微调都会导致全服务端缓存失效重编。

#### 问题 2：客户端 `:app` 组合根过胖，混入了业务编解码与领域编排
- **现状**：`:app` 理应只做 DI 装配（Composition Root）、Android 平台生命周期桥接和纯 UI 渲染，但目前承载了大量业务逻辑：
  - **UI 层直接拼接业务协议 JSON**：[ClimateCommandEncoder.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/ui/ClimateCommandEncoder.kt#L14-L40) 在 `app/ui` 包内用 Gson 手拼 `[{"op":"adjust_temperature",...}]` 命令字符串，与 `:business` 的 `ClimateHandler` 产生隐式协议耦合。
  - **App 层直接做语音文本命令解析与幂等网关控制**：[SavedNavigationCommandRouter.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/SavedNavigationCommandRouter.kt#L7-L24) 在 `:app` 内实例化 `ActionExecutionGateway` 解析常用地址语音指令；[NavigationRuntime.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/NavigationRuntime.kt)（932 行）和 [InTripEditing.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/navigation/InTripEditing.kt)（701 行）体量庞大，混合了 Android 高德 SDK 适配与通用行程编辑策略。
  - **手写循环引用装配脆弱**：[AppVoiceAssembly.kt](../../AutoVoice/app/src/main/kotlin/com/autovoice/app/AppVoiceAssembly.kt#L105-L157)（363 行）靠多个 `AtomicReference<VoiceBusinessService?>`、`AtomicReference<TtsPlaybackOutput?>`、`AtomicReference<RenderReferenceSink?>` 延迟回填打破构造环，可读性与生命周期释放顺序心智负担极高。

#### 问题 3：客户端通信层依赖不对称（`:business` 与 `:tts` 穿透了 `:common:api`）
- **现状**：`:engine` 被严格限制只依赖 `:common:api`，但 [business/build.gradle.kts](../../AutoVoice/business/build.gradle.kts#L10) 与 [tts/build.gradle.kts](../../AutoVoice/tts/build.gradle.kts#L9) 却直接 `implementation(project(":common"))`。
- **后果**：OkHttp、Retrofit、`nimbus-jose-jwt` 等底层网络/鉴权实现传递进入了 `:business` 和 `:tts` 的编译类路径，破坏了 `:common:api` / `:common` 分离的初衷。

#### 问题 4：多处跨模块“分裂包（Split Packages）”与历史包名错位
- **现状**：实测扫描发现多组同名包横跨不同 Gradle 模块：
  - `com.autovoice.voicebusiness` 同时存在于 `:dm` 和 `:business`（**`:dm` 模块下甚至没有 `com.autovoice.dm` 包，全部沿用旧包名 `com.autovoice.voicebusiness`**）；
  - `com.autovoice.audiofrontend` 横跨 `:voice-core`（`RenderReference.kt`）、`:engine:audio-frontend`、`:engine:audio-frontend-legacy` **三个模块**；
  - `com.autovoice.business`（`:business` + `:business:api`）、`com.autovoice.tts`（`:tts` + `:tts:api`）、`com.autovoice.voiceengine.arbiter`（`:engine` + `:engine:api`）；
  - 服务端 `com.autovoice.server.navigation` 同时存在于 `:navigation-domain` 与 `:navigation-model`。
- **后果**：Java 包级可见性（package-private）和基于包前缀的静态架构守护工具（如 ArchUnit）边界被模糊，新人与 AI Agent 极易放错类归属。

#### 问题 5：跨端代码共享方式不统一（`srcDir` 硬挂载 vs 双语言重复实现）
- **现状**：仓库同时存在三种跨端共享模式：
  1. Schema 生成代码（`operations.json`、`telemetry-schema.yaml`）——最规范；
  2. Gradle `sourceSets.main.java.srcDir("../../shared/...")` 把同一份 Java 源码硬挂载进 `:common`、`:voice-core`、`:gateway`、`:content-safety` 等 4 个不同模块各自编译；
  3. `navigation-domain` 在 Android（Kotlin）和 Server（Java）各维护一套独立实现，依靠 82 组录制帧回放对齐。
- **后果**：`srcDir` 硬挂载导致同一 `.java` 类在同一个进程或不同模块产物中可能产生重复类定义或隐式依赖，缺少独立编译单元约束。

#### 问题 6：核心服务出现 1500+ 行巨型类，且前后端静态产物入库存在脱节风险
- **巨型类热点**：[TelemetryV2QueryService.java](../../AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry/TelemetryV2QueryService.java)（1775 行）、[SkillPlatformService.java](../../AutoVoiceServer/skill-manager/src/main/java/com/autovoice/server/skillmanager/SkillPlatformService.java)（1689 行）、[NavigationToolFacade.java](../../AutoVoiceServer/capability-navigation/src/main/java/com/autovoice/server/navigationcap/NavigationToolFacade.java)（1598 行）、[McpSkillRegistry.java](../../AutoVoiceServer/skill-mcp/src/main/java/com/autovoice/server/skillmcp/McpSkillRegistry.java)（912 行）、[GatewayTurnCoordinator.java](../../AutoVoiceServer/gateway/src/main/java/com/autovoice/server/gateway/GatewayTurnCoordinator.java)（866 行）。
- **静态产物漂移隐患**：`telemetry-web` 和 `skill-manager-web` 编译后的 `index-*.js` 直接提交在后端 `src/main/resources/static/` 目录中，但 [ci.yml](../../.github/workflows/ci.yml#L44-L50) 的路径过滤将前端与 `server` 隔离，**没有任何门禁校验“前端源码重新 build 后是否与后端入库的 `static/` 产物一致”**。

---

## 四、现有模块约束盘点：已有能力 vs 6 大守护盲区

### 4.1 仓库目前已有的架构约束（资产盘点）

| 约束维度 | 现有实现载体 | 当前覆盖内容 |
| --- | --- | --- |
| **Android 模块依赖边界** | [AutoVoice/build.gradle.kts](../../AutoVoice/build.gradle.kts#L173-L272) | `verifyEngineBoundary`、`verifyBusinessBoundary`、`verifyCommunicationBoundary`、`verifyTtsBoundary` 校验解析后的 `compileClasspath` |
| **Server 模块依赖边界** | [AutoVoiceServer/build.gradle.kts](../../AutoVoiceServer/build.gradle.kts#L41-L126) | `verifyServerModuleBoundaries` 校验 `:navigation-domain`、`:skill-mcp`、`:contracts`、`:agent-loop`、`:session`、`:arbitration` 等 9 个模块 |
| **领域纯净度 & 唯一入口单测** | [DmArchitectureTest.kt](../../AutoVoice/dm/src/test/kotlin/com/autovoice/voicebusiness/DmArchitectureTest.kt) · [NavigationLaunchBoundaryTest.kt](../../AutoVoice/business/src/test/kotlin/com/autovoice/voicebusiness/navigation/NavigationLaunchBoundaryTest.kt) · [GatewayArchitectureTest.java](../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayArchitectureTest.java) | `:dm` 禁用业务域词与旧 ID；高德地图拉起全仓仅允许注册点调用；`VoiceGatewayHandler` < 450 行且构造参数 ≤ 6 |
| **跨端契约与生成一致性** | [verify-operations-consistency.mjs](../../shared/verify-operations-consistency.mjs) · [check_or_gen.py](../../tools/telemetry_schema/check_or_gen.py) | `operations.json` 与 7 处端云源码双向对账；遥测 2.0 三端生成文件防漂移 |
| **协议与行为一致性** | [validate-protocol-conformance.mjs](../../shared/validate-protocol-conformance.mjs) · [verify-navigation-replay.mjs](../../shared/verify-navigation-replay.mjs) | 真实 `VoiceGatewayHandler` 下行录制帧契约校验；82 个导航变体端云联动回放 |

### 4.2 现有约束的 6 个明显漏洞

> [!WARNING]
> 现有约束属于**“针对历史踩坑点打的点状补丁”**，尚未形成闭环的架构守护体系，存在以下 6 个盲区：

1. **未挂入本地 `check` 生命周期，反馈严重滞后**：
   - 双端共 5 个 `verify*Boundary` 任务均未配置 `tasks.named("check") { dependsOn(...) }`。本地执行 `./gradlew test` 或 `./gradlew check` 完全不会跑边界校验；CI 里 `verifyServerModuleBoundaries` 也只在 `omni` 矩阵跑（`classic` 矩阵不跑）。
2. **服务端 `projectDeps()` 只查“直接声明依赖”，漏掉了 `api()` 传递依赖**：
   - [AutoVoiceServer/build.gradle.kts](../../AutoVoiceServer/build.gradle.kts#L45-L52) 中的 `projectDeps` 读取的是 `conf.allDependencies.filterIsInstance<ProjectDependency>()`（仅第一跳），而非 `incoming.resolutionResult.allComponents`。一旦中间模块用 `api(project(":xxx"))` 传递暴露了禁止模块，`projectDeps` 根本查不出来。
3. **默认放行（Opt-in）而非默认拒绝（Default-Deny）**：
   - 服务端 22 个模块中有 **13 个模块**（如 `:gateway`、`:telemetry`、`:skill-manager`、`:business-dialogue`、`:climate-domain`、`:nlu-gateway` 等）不在 `verifyServerModuleBoundaries` 的断言列表里；客户端新建任何子模块默认也没有任何依赖约束。
4. **基于源码文本正则（`readText()`）的扫描脆弱，既误伤注释又防不住语义越界**：
   - **真实误伤案例**：刚合入 `dev` 的提交 `8efcb770`（`chore: remove capability name from McpSkillRegistry comment to satisfy module boundary check`），就是因为开发者在 Java **注释**里提到了 capability 名字，被 `build.gradle.kts` 里的正则当成违规代码拦截。`DmArchitectureTest` 同样使用全文 `.lowercase().contains(...)` 扫描，极易误伤注释而无法真正校验 AST/字节码级调用关系。
5. **前端构建产物与后端 `static/` 目录无同步校验**：
   - 改了 `telemetry-web` 忘了重新拷贝 bundle 到 `telemetry/src/main/resources/static/`，CI 依然全绿。
6. **分支流程存在 `[skip ci]` 穿透缺口**：
   - 近期 `dev` 上的合并提交（如 `#239`、`#241`、`#242`）多次附带 `[skip ci]`。如果架构门禁没有作为轻量必过检查（Required Status Check）强制保护，自动化约束很容易在快速合并时被绕过。

---

## 五、架构守护（Architecture Guardrails）体系设计方案

建议建立一套 **“四层防线 + 存量棘轮冻结（Ratchet）”** 的架构守护体系——**不要求一次性重构历史代码，但从上线的第一天起锁死劣化增量（只许变好、不许变坏）**。

```mermaid
flowchart LR
    L1["L1 构建图守护<br/>(Gradle 依赖分层矩阵<br/>全模块 Default-Deny)"] --> L2["L2 字节码/AST 守护<br/>(Server: ArchUnit<br/>Android: Konsist)"]
    L2 --> L3["L3 跨端契约与产物守护<br/>(Schema / Protocol /<br/>Web Static 同步校验)"]
    L3 --> L4["L4 流程与分支门禁<br/>(本地 check 绑定 +<br/>独立秒级必过 CI Job)"]
```

### 5.1 L1：构建图守护——声明式模块分层与 Default-Deny 白名单

将散落在 `build.gradle.kts` 中的手写 `if/check` 升级为**全模块依赖矩阵**（可维护在 `shared/architecture/module-graph.json` 或根构建脚本的分层表中）：

1. **明确定义模块层级（Layering）**：
   - **Android 端**：
     - `L0 Foundation`：`:voice-core`、`:navigation-domain`
     - `L1 Contracts/API`：`:common:api`、`:engine:api`、`:business:api`、`:tts:api`
     - `L2 Core/Domain`：`:dm`（仅允许依赖 L0 + L1）、`:engine`、`:business`、`:tts`
     - `L3 Infra/Platform Adapters`：`:common`、`:common:android`、`:engine:audio-frontend*`、`:engine:adapter-*`、`:engine:channels`、`:engine:android`、`:tts:android`
     - `L4 Composition Root`：`:app`
   - **Server 端**：
     - `L0 Pure Domain`：`:navigation-domain`（仅 JDK）
     - `L1 Core SPI`：`:contracts`
     - `L2 Generic Engines`：`:agent-loop`、`:session`、`:arbitration`、`:content-safety`
     - `L3 Domain & Capability`：`:climate-domain`、`:business-dialogue`、`:capability-navigation`、`:navigation-model`、`:skill-mcp`
     - `L4 Provider Gateways`：`:asr-gateway`、`:nlu-gateway`、`:tts-gateway`、`:llm`、`:speech-classic`、`:speech-qwen-omni`、`:gateway`
     - `L5 Executable Apps`：`:app`、`:skill-manager`、`:telemetry`、`:tts-server`（互不依赖！）
2. **统一用解析后完整依赖闭包校验**：
   - 废除服务端只看第一跳的 `allDependencies` 写法，统一使用 `incoming.resolutionResult.allComponents` 同时检查 `compileClasspath` 与 `runtimeClasspath`。
3. **新增模块强制纳管**：
   - `subprojects` 遍历时，若发现任何模块未在分层矩阵中登记，任务直接报错失败（彻底消灭无约束裸奔模块）。
4. **绑定到 `check`**：
   - 在双端根 `build.gradle.kts` 中将所有 `verify*Boundary` 挂入 `check` 任务，确保本地 `./gradlew check` 自动执行。

### 5.2 L2：代码语义与结构守护——用 ArchUnit / Konsist 替代脆弱的文本正则

把“扫源码字符串”升级为编译后字节码 / Kotlin AST 级别检查，速度快（2~5 秒）且零注释误伤：

1. **Java 服务端引入 `ArchUnit`（放在根架构测试套件或各核心模块测试中）**：
   - **精准替代源码正则**：检查 `com.autovoice.server.skillmcp..` 等通用包在字节码层面不依赖 `navigationcap` 或特定厂商类名，彻底避免 `8efcb770` 这种注释误伤。
   - **包无环检查**：`slices().matching("com.autovoice.server.(*)..").should().beFreeOfCycles()`。
   - **冻结 `:contracts` 膨胀（`FreezingArchRule`）**：利用 ArchUnit 内置的 `FreezingArchRule` 将 `:contracts` 现有的 69 个类记入冻结基线文件——允许修改存量接口，但**新增任何非接口/非纯 Record 的业务实现类直接报错**，倒逼新业务契约放到各自领域 API 模块。
   - **分层访问约束**：禁止非 App/Infra 模块直接使用 Spring `@RestController` 或 `java.sql.*`（SQLite 访问必须收敛在 Store 层）。
2. **Android 客户端引入 `Konsist`（纯 Kotlin AST 架构测试库）**：
   - **守护 UI 与业务边界**：断言 `com.autovoice.app.ui..` 包下不得导入 `com.google.gson.*` 或直接构造业务动作协议（把存量 `ClimateCommandEncoder` 列入显式白名单/待迁移基线，禁止新增第二处）。
   - **守护分裂包不扩散**：断言除现有已登记的 7 组历史分裂包外，任何两个 Gradle 模块不得声明相同的 `package`。
   - **守护 `:dm` 纯净性**：基于 import 与类型引用（而非全文 `lowercase().contains()`）校验 `:dm` 零业务域耦合。
3. **巨型类水位线棘轮（Complexity Ratchet）**：
   - 参考现有的 [GatewayArchitectureTest.java](../../AutoVoiceServer/gateway/src/test/java/com/autovoice/server/gateway/GatewayArchitectureTest.java)（限制 `VoiceGatewayHandler < 450` 行），将全仓默认单文件上限设为 **800 行**；对当前已超标的存量文件（如 `TelemetryV2QueryService` 1775 行、`SkillPlatformService` 1689 行等）生成一份 `arch-size-baseline.json` 记录当前行数（留 +20 行缓冲），**只允许重构缩小并自动下调基线，禁止继续往大类里堆代码**。

### 5.3 L3：跨端契约与前端静态产物同步守护

1. **统一跨端守护入口命令**：
   - 提供一个根目录一键脚本（如 `node tools/verify-architecture.mjs` 或 Gradle 聚合任务），一次性跑完：
     - `shared/verify-operations-consistency.mjs` & `generate-operations.mjs --check`
     - `tools/telemetry_schema/check_or_gen.py --check`
     - `shared/validate-fixtures.mjs`
     - 双端 Gradle `verify*Boundary`
2. **消除前端静态产物漂移（二选一，推荐方案 B）**：
   - **方案 A（最小改动门禁）**：在 CI 中当 `telemetry-web` / `skill-manager-web` 或对应后端 `resources/static/` 变更时，执行前端 `npm run build` 并校验产物与 Git 入库的 `static/` 目录完全一致（`git status --porcelain` 为空），否则阻断合并。
   - **方案 B（根治方案）**：不在 Git 中提交编译后的 `index-*.js` 产物，改为在 Gradle `:telemetry:processResources` / `:skill-manager:processResources`（或 CI 打包阶段）注入前端 `dist/` 构建产物，彻底消灭手工同步与二进制哈希冲突。
3. **规范 `shared/` 源码共享**：
   - 对 `shared/navigation-wire` 和 `shared/content-safety` 增加独立编译检查，确保其仅依赖 JDK 标准库，不反向耦合任一端的特定版本库。

### 5.4 L4：研发流程与 CI 必过门禁守护

1. **拆出独立、极速的 `architecture-guard` CI Job（< 90 秒）**：
   - 在 [ci.yml](../../.github/workflows/ci.yml) 中将“Schema/契约一致性 + 双端模块依赖图校验 + 静态产物同步校验”收拢为一个无需跑全量慢单测和 Android 模拟器/APK 打包的极速 Job。
2. **封堵 `[skip ci]` 穿透风险**：
   - 在 GitHub `dev` 与 `main` 分支保护规则（Branch Protection Rules）中，将 `architecture-guard` 设为 **Required Status Check**。重度集成回放可以在纯文档改动时按路径跳过，但任何触及源码/构建脚本的 PR 必须通过架构守护门禁才能合并。
3. **核心契约变更显式评审（`CODEOWNERS` + 轻量 ADR）**：
   - 对 `shared/contracts/**`、`shared/telemetry/**`、`AutoVoice/build.gradle.kts`、`AutoVoiceServer/build.gradle.kts`、`:contracts`、`:voice-core` 设置关注规则：凡放宽架构白名单或修改跨端契约，需在 PR 描述或 `docs/03-architecture/` 中留下一句话决策记录。

---

## 六、分阶段实施路线图（不阻塞现有开发）

| 阶段 | 周期建议 | 具体落地动作 | 预期收益 |
| --- | --- | --- | --- |
| **Phase 1：止血与门禁闭环** | 1 ~ 2 天 | 1. 修复 `AutoVoiceServer` `projectDeps` 传递依赖盲区，将全部 22 个服务端模块纳入依赖白名单；<br/>2. 双端 `verify*Boundary` 全部挂载到 Gradle `check`；<br/>3. 增加 Web 前端构建产物与后端 `static/` 同步检查；<br/>4. CI 抽出极速 `architecture-guard` 必过门禁。 | 零业务代码改动，立即堵住“新增违规依赖本地不报错、传递泄漏查不出、前端产物忘同步”三大漏洞。 |
| **Phase 2：语义级守护与存量冻结** | 3 ~ 5 天 | 1. 服务端引入 `ArchUnit`（含 `:contracts` `FreezingArchRule` 与包无环规则），替换脆弱的 `readText()` 源码正则；<br/>2. 客户端引入 `Konsist`（守护 UI/DM/分裂包边界）；<br/>3. 建立 >800 行巨型类的行数棘轮基线（Ratchet）。 | 彻底告别“注释触发边界报错”，同时锁住 `:contracts`、`:app` 与巨型类不再继续恶化。 |
| **Phase 3：渐进偿还核心架构债** | 随迭代分批推进 | 1. **瘦身 `:contracts`**：拆出纯 `:core-spi`，将 `VehicleAgentTools`、`SpeakTexts`、`invite`、`telemetry` 等迁回各自领域契约模块；<br/>2. **收敛 `:common` 依赖**：让客户端 `:business` 与 `:tts` 改为只依赖 `:common:api`；<br/>3. **瘦身客户端 `:app`**：将 `ClimateCommandEncoder`、`SavedNavigationCommandRouter` 等下沉至 `:business`；<br/>4. **清理分裂包**：如将 `:dm` 包名从 `com.autovoice.voicebusiness` 迁正为 `com.autovoice.dm`。 | 降低模块重编爆炸半径，消除假性解耦，让模块名、包名与实际职责完全对齐。 |

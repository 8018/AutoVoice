# D1 至 D6 目标与回归矩阵

本轮基于 dev 的 `13a6344e`，批次 `arch1226/matrix`。对照[原始方案第四、五节](architecture-guard-and-decoupling-plan.md)，按实际职责、依赖和行为验收。旧方案中的文件名是拆分建议，下面列出当前入口。范围为本地构建与自动化验证，部署和真实供应商调用不在本轮范围内。

## 逐项核对

| 目标 | 当前实现 | 可重复验证 |
|---|---|---|
| D1 通信端口 | `:common:api` 的 `GatewayPorts.kt` 定义内容流和 TTS 端口。`:common` 的 `GatewayPortAdapters` 处理连接、帧、epoch 与错误。business 和 tts 仅依赖 API。 | `verifyArchitecture` 查闭包，`ContentEpochTest` 验证跨租约隔离，`GatewayStreamDecoderTest` 和 `PcmReceptionTest` 验证帧与取消。 |
| D2 车控与装配 | `ClimateAction`、内部编码器和 `ClimateContextSummary` 均已进入 business。`AppVoiceAssembly` 分开创建网关、引擎、播放与对话绑定，`VoiceSessionWiring` 统一激活回调。 | `ClientArchitectureGuardTest` 检查 UI 协议、直接调用和 DM 边界，双变体运行会话测试。 |
| D2 导航 | business 持有常用地址路由、行程编辑、路线准备和切换决策。app 保留 Android Geocoder、地图回调、线程调度和生命周期。 | `NavigationEditCoordinatorTest`、`RoutePreparationTest`、`NavigationLaunchBoundaryTest` 和双变体协议回放。 |
| D3 契约拆分 | 遥测五类归 telemetry。技能、邀请和业务目录分别在 contracts-skill、contracts-invite、business-catalog。核心 contracts 保留 35 个顶层类型，具体类豁免为零。 | `ServerArchitectureGuardTest`、`ServerPublicApiTest`、`verifyServerModuleBoundaries` 和生成器一致性检查。 |
| D4 包归属 | dm、business 与各 API 分包，音频引用、legacy 前端、navigationmodel 与安全评测各自归属独立。 | 双端分裂包检查、源码所有权和编译输出检查，不设历史包豁免。 |
| D5 共享源码与 Web | 两端通过 `includeBuild("../shared")` 使用导航和内容安全库。telemetry-web 覆盖率只排除入口和测试目录。两个 Web 包均从生成目录打入 JAR。 | `tools/test-source-ownership.py` 注入越界、重复源码和错误 API 导出。两个 Web 工程执行 lint、test、coverage、build，再用 `tools/verify-packaged-web.py` 检查包内资源。 |
| D6 遥测 | `TelemetryV2QueryService` 426 行，保留读取事务与限流，查询分到 Overview、Turn、DomainCompare 和 RowMappers。 | `TelemetryV2QueryServiceTest` 覆盖空库、游标、分页、原文权限和详情。 |
| D6 技能管理 | Service 183 行，Store 574 行，Evaluation 522 行，ReleaseCoordinator 499 行。目录、评测、持久化、清单、状态策略和投影写入分别维护。 | `PlatformArchitectureTest` 检查反向依赖和循环，发布矩阵见下。 |
| D6 导航、注册表、网关 | `NavigationToolFacade` 454 行，搜索、解析、约束与站点选择分离。`McpSkillRegistry` 497 行，轮询、会话退役、请求投影独立。`GatewayTurnCoordinator` 572 行，准入、段处理与 `GatewayTurnRetention` 分离。 | 导航回放、`McpSkillRegistryTest`、`RegistryLifecycleTest`、网关协议及篡改测试。核心目标上限 600 行，普通文件 800 行，仅保留第三方 OfflineRecognizer 豁免。 |

### D3 与最初假设的差异

* `DialogueJson` 仍被 TurnContext、RequestMemory、DialogueProposal 用于严格校验，保留为包内实现。CostLedger 和 CostTicket 是 StageGate 等核心 SPI 的签名依赖。CapabilityDescriptor 是 FunctionTool 的嵌套值类型。这些类型没有按原设想删除或搬到下游模块，以免引入反向依赖。
* 调用方给 DeepSeekLlmProvider 注入 `ModelTransport`，由网关和 Studio 适配各自的 HTTP 客户端。计费入口接收 `ProviderPricing.Usage`。旧 Java 调用方需重新编译并迁移参数。流式请求按帧一次解析，缺失、歧义和不一致的用量均不能用于释放预留。
* Gradle 检查 api、compileOnlyApi 和 apiElements。ASM 从各生产模块的编译输出检查公开与受保护的构造参数、字段、继承、泛型、异常及注解，并用隔离类路径编译消费方。组件入口和已有协议适配器可使用各自的框架类型，契约及通用模型接口不得暴露 Jackson 树、HTTP 客户端或业务目录。序列化注解单独处理。

## D6 发布状态矩阵

单实例先比对目标、序号、发布 ID、内容摘要和构建。只有精确匹配的 active 或 observed 能写确认。过旧为 pending，未来序号、错误 ID 或摘要为 mismatch，缺失、不可达或错误构建为 unverified。

| 当前状态 | 全不可核验 | 仅过旧 | 身份冲突 | 部分确认 | 部分确认且有冲突 | 全确认但多实例 | 精确全确认 |
|---|---|---|---|---|---|---|---|
| confirmed / deploying / pending / partial / unverified | unverified | pending | partial | partial | partial | partial | active |
| recovering | recovering | recovering | recovering | recovering | recovering | recovering | active |
| active | active | active | active | active | active | active | active |

* `ReleaseTransitionsTest` 逐状态执行 49 组汇总转换、12 组单实例分类、8 组恢复资格及非法输入检查。历史版本和已生效版本不会被迟到回执降级。
* `SkillPlatformV1Test` 在 SQLite 中验证重试、刷新、详情、列表、配置下发不能绕过基线校验。模拟事务中断、部分投影和重复重试，检查回滚、通知顺序与幂等性。
* 自动恢复只接受前序或失败发布的完整身份和相同目标集合。对 12 种异常证据逐一断言 HTTP 409、发布记录不变、无新序号、无通知。实例不可达时须先恢复可核验状态。
* `SkillPlatformReleaseTest` 覆盖确认、构建升级、部分生效、恢复、延迟回执、正常回滚与撤销。发布写入在同一事务内复核，通知在提交后发送。

执行入口为 [完整守护](../../tools/arch-guard.mjs) 的 `--full --check-ratchet`、双后端与 Android 的 Gradle `check` 以及原始方案第五节的打包和覆盖率命令。PR 的 CI 记录对应提交及每项运行结果。

## 本批次本地实测

2026-12-26 在 Windows、JDK 21 上执行，原生工具测试使用 WSL。quick、full、棘轮检查均通过。19 组错误依赖或源码挂载均被拒绝。未提高基线、增加豁免或修改模块依赖白名单。

* Classic、Omni 分别通过 check 和三个 bootJar。两次聚合行覆盖率均为 22,019 / 25,291（87.06%）。发布策略 70 项通过，发布集成测试两个类合计 81 项通过。
* Android check、覆盖率门槛、Lint、双 Debug APK 和 Release 明文禁用检查通过。Iflytek 与 Open 的 Debug、Release 各自通过 82/82 个导航回放用例。原生工具 33 项通过。
* 两个 Web 工程共 111 个测试通过。网关 13 个协议场景通过，9 份篡改样本被拒绝。模型调用取消、队列、线程池及邀请制本地 TLS 联调通过。
* 遥测 V2 冒烟使用 1,000 条种子数据、4 个读者及 5 秒并发窗口，全部可见，丢失 0 条。未执行完整负载测试、外部安全语料、真机或真实付费服务测试。

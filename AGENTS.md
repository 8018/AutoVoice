# AutoVoice 跨 Agent 研发与架构守护指南

本文件是本仓库所有开发代理（Claude Code、Codex、DeepSeek Harness、Antigravity 等）与人类开发者的共同架构契约。所有代理在修改代码、测试或提交前必须遵守以下红线。

## 1. 工作流与分支红线

所有 Agent 开工、复核、交接和清理前，读取仓库内的 [工作区与交付技能](.agents/skills/autovoice-workspaces/SKILL.md)。没有技能加载器时直接读取该 Markdown。新任务按 `<agent>-<任务号>-<用途>` 放在主克隆同级的 `AutoVoice-worktrees/`，同任务复用原工作树。已分配的隔离环境保留原位。清理须确认空闲，保留分支和提交。重要报告按 [文档中心](docs/README.md) 分类提交，原始日志和构建产物留在本机。

- 日常开发必须从 `dev` 切出功能分支，以 PR 合并回 `dev`；**禁止直接向 `dev` 或 `main` 推送**（见 `docs/development-workflow.md`）。
- **严禁**使用 `git commit --no-verify` 跳过本地钩子。
- **严禁**在包含源码、构建脚本或契约改动的提交/PR 中附带 `[skip ci]`。
- **严禁**为了跑通测试而擅自放宽架构守护规则、扩大 `shared/architecture/module-graph.json` 白名单、或上调 `shared/architecture/size-ratchet.json` / `contracts-freeze.json` 中的基线阈值。

## 2. 模块分层与依赖红线
两个主构建的 51 个 Gradle 模块（Android 23 + Server 28）及 2 个 shared 子项目的合法依赖闭包统一声明在 `shared/architecture/module-graph.json`，采用 **Default-Deny（未登记即失败）** 策略：

### Android 客户端（`AutoVoice/`）
- `:dm` 是纯 JVM 对话内核，只能依赖 `:voice-core`、`:engine:api`、`:business:api`、`:tts:api`，严禁引入 Android SDK 或具体业务域分支。
- `:engine`、`:business`、`:tts` 严禁直接依赖 `:common`（含 OkHttp / Retrofit / Nimbus JWT 实现），必须只依赖 `:common:api` 端口契约，实现由 `:app` 组合根注入。
- `:app` 编译期不得直接访问 `:engine` 内部实现或具体厂商适配器（仅允许 `:engine:api` 与 `:engine:android`）。
- `com.autovoice.app.ui..` 严禁直接引入 `com.google.gson.*`、`okhttp3.*` 或直接拼接底层业务协议 JSON。
- 高德地图拉起调用必须严格收敛在已注册的 `NavigationEffects` / 地图适配器入口（由 `NavigationLaunchBoundaryTest` 守卫）。

### Java 服务端（`AutoVoiceServer/`）
- `:navigation-domain` 必须保持零外部依赖（纯 JDK）。
- `:contracts` 处于膨胀冻结期（`shared/architecture/contracts-freeze.json`），**禁止向 `:contracts` 新增业务策略类或状态实现类**；新接口仅限纯 `interface` / `record` / `enum` / 异常。对话、工具和流式识别分别归属 `:contracts-dialogue`、`:contracts-tools`、`:contracts-asr`，直接依赖由 S26 独立校验，禁止借传递依赖越界。
- 通用引擎模块（`:agent-loop`、`:session`、`:arbitration`、`:skill-mcp`、`:llm`、`:speech-qwen-omni`）严禁依赖或引用任何导航实现包（`navigationcap` / `navigation`）。
- 四个 Spring Boot 可执行入口（`:app`、`:skill-manager`、`:telemetry`、`:tts-server`）之间禁止互相依赖（`:app` 仅装配 `:telemetry` 嵌入模块，绝不依赖 `:skill-manager` 或 `:tts-server`）。

## 3. 跨端单一事实源（SSOT）与前端静态资源
- **动作目录与仲裁白名单**：修改 `shared/contracts/operations.json` 后必须运行 `node shared/generate-operations.mjs --write` 并通过 `node shared/verify-operations-consistency.mjs`。
- **遥测 2.0 Schema**：修改 `shared/telemetry/telemetry-schema.yaml` 后必须运行 `python3 -B tools/telemetry_schema/check_or_gen.py --write` 同步生成 Kotlin / Java / TypeScript 绑定。
- **前端构建产物不入库**：`telemetry-web` 与 `skill-manager-web` 的 Vite 编译产物输出到后端 `build/generated-web-resources/`，在 `bootJar` 打包期注入；禁止手工提交 `src/main/resources/static/{telemetry,skill-manager}/` 下的编译 bundle。

## 4. 提交前必跑命令
- 首次克隆或新建环境启用跨 worktree 钩子：
  ```sh
  node tools/install-git-hooks.mjs
  ```
- 快速架构与契约自检（秒级，日常改动必跑）：
  ```sh
  node tools/arch-guard.mjs --quick
  ```
- 全量架构守护（含双端 Gradle 全模块依赖闭包与字节码/AST 架构单测，提 PR 前必跑）：
  ```sh
  node tools/arch-guard.mjs --full
  ```
- 遇到 `[ARCH-GUARD-xxx]` 报错时，严格按照报错末尾的 `Remediation:` 指引修改生产代码架构，不要修改裁判规则。

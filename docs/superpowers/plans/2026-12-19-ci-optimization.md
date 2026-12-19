# AutoVoice GitHub CI 性能优化方案（2026-12-19）

> 与 [CI 工作流](../../../.github/workflows/ci.yml) 对照测试任务和缓存范围。性能比较应记录同类运行器、缓存命中和检查结果。 参见 [测试覆盖率基线](../../test-coverage.md)。

> 目标：在**零删测、零降覆盖率门槛、零放松边界/协议门禁、完全兼容 `dev` 分支保护**的前提下，将全量 CI 墙钟时间从 **~10 分钟** 压到 **~3.5~4 分钟**，单端/文档改动 PR 压到 **1~3 分钟**。

---

## 1. 基线实测与瓶颈定位

### 1.1 实测耗时（PR #231，Run `50443630312`）

| Job | 实测耗时 | 主要耗时步骤 |
| --- | --- | --- |
| `Schema fixtures` | **12s** | Node 校验 + 操作目录一致性 |
| `Telemetry Web lint, test, coverage and build` | **59s** | `npm ci` 35s |
| `Gateway protocol conformance (real handler harness)` | **70s** | Gradle 录制 50s |
| `Skill Manager Web lint, test, coverage and build` | **78s** | `npm ci` 49s |
| `Server (classic) tests and coverage` | **2m47s（167s）** | `./gradlew verifyServerModuleBoundaries test :app:bootJar` 151s |
| `Server (omni) tests and coverage` | **3m35s（215s）** | `./gradlew verifyServerModuleBoundaries test :app:bootJar` 192s |
| `Android navigation replay (82 variants)`（`needs: server-gradle`） | **2m10s（130s）** | Gradle 回放 95s（整条服务端→回放链合计 **5m45s**） |
| **`Android tests, lint and build`** | **9m42s（582s）** | **单条 `./gradlew` 命令独占 8m53s（533s）** |

**关键路径结论**：
1. 整条 CI 的瓶颈高度集中在 `Android tests, lint and build` 的单条 Gradle 命令（533s）；
2. 第二关键路径是 `Server (omni)`（3m35s）→ `Android navigation replay`（2m10s），串联总计 **5m45s**。

### 1.2 必须遵守的硬约束：`dev` 分支保护 Required Checks

通过 GitHub API 实测，`dev` 分支保护启用了 `strict: true` 与以下 **6 个精确名称的必填状态检查**：
1. `Schema fixtures`
2. `Server (classic) tests and coverage`
3. `Server (omni) tests and coverage`
4. `Android tests, lint and build`
5. `Telemetry Web lint, test, coverage and build`
6. `Skill Manager Web lint, test, coverage and build`

> 任何 Job 拆分或路径分流方案都**必须保持上述 6 个 Check 名称不变且最终结论为 `success`**，避免改动仓库分支保护或导致 PR 卡在 Pending 无法合并。

---

## 2. 六大实测浪费点

1. **Android 全仓重复跑了 `Release` 变体的单测与 Lint**（`.github/workflows/ci.yml`）：
   - `./gradlew test lint ...` 在 Android Gradle Plugin 中会展开全部 Android 模块的 `Debug` **和** `Release` 变体（× `iflytek`/`open` 两个 flavor），导致每个 Android 模块单测编两遍、跑两遍，Lint 也跑全变体（而覆盖率门槛只消费 `Debug`，Release 校验只需后面的 `process*ReleaseMainManifest`）。
2. **Gradle 未开启并行、未开启构建缓存、CI 堆内存偏小**（`AutoVoice/gradle.properties`、`AutoVoiceServer/gradle.properties`）：
   - 两端均缺少 `org.gradle.parallel=true` 与 `org.gradle.caching=true`（`setup-gradle@v4` 虽配了 cache，但 Gradle 本身没启用 build cache，未改动模块每次仍全量重编译、重跑测试与 Lint）；
   - `-Xmx2048m` 在 GitHub 4 核 16GB Runner 上跑 AGP + Kotlin + Compose + Lint + JaCoCo 容易触发频繁 GC。
3. **CMake 无意义编译了 4 套 ABI**（`AutoVoice/engine/audio-frontend-legacy/build.gradle.kts`）：
   - `AutoVoice/app/build.gradle.kts` 只打包 `arm64-v8a`，但 `audio-frontend-legacy` 未声明 `ndk { abiFilters += "arm64-v8a" }`，每次均以 `-O3` 全量编译 `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` 四套原生库。
4. **`android-gradle` 单 Job 串行承担所有重活**：单测、覆盖率、2 套 APK 打包、全量 Lint、Release Manifest 全部挤在同一个 Runner 里串行执行。
5. **服务端 `classic` / `omni` 重复全量编译测试 18 个模块**：除 `:app`、`:gateway` 及各自 speech 模块外，其余 14 个模块（`contracts`/`arbitration`/`telemetry`/`skill-mcp`/`nlu-gateway`/`navigation-domain` 等）与 `AUTOVOICE_SPEECH_BACKEND` 无关，却完整跑了两遍。
6. **缺少按变更路径分流**：只改文档或只改一端时，另一端仍被迫全量跑完。

---

## 3. 分阶段实施方案

### Phase 1（P0｜极低风险，全量 ~10m → **~4.5~5.5m**，同时加速本地开发）

#### 1.1 在 `AutoVoice/build.gradle.kts` 增加精确聚合任务，消除 Release 重复单测与全变体 Lint
在 `AutoVoice/build.gradle.kts` 注册两个聚合 task：
- **`jvmUnitTest`**：聚合所有纯 JVM 模块的 `test`（动态匹配挂了 `java` / `org.jetbrains.kotlin.jvm` 且非 Android 插件的子模块：`:voice-core`、`:common`、`:common:api`、`:business:api`、`:business`、`:dm`、`:navigation-domain`、`:tts`、`:tts:api`、`:engine:api`、`:engine`、`:engine:local-command-rules`、`:engine:iflytek-sdk-stub`）。
- **`androidDebugLint`**：仅聚合 Android 子模块的 Debug Lint（带 flavor 的模块跑 `lintIflytekDebug` + `lintOpenDebug`，无 flavor 的库跑 `lintDebug`），彻底消除所有 Release 变体 Lint。

将 `.github/workflows/ci.yml` 中的主命令改为：
```bash
./gradlew jvmUnitTest androidUnitTestCoverage androidDebugLint \
  :app:assembleIflytekDebug :app:assembleOpenDebug \
  verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary \
  -PuseIflytekStub=true
```
> 说明：`androidUnitTestCoverage` 已涵盖全部 Android 模块（含 `:app` 两个 flavor）的 `DebugUnitTest` + JaCoCo 报告；Release 明文流量门禁仍由独立的 `:app:processIflytekReleaseMainManifest :app:processOpenReleaseMainManifest` 守住。

#### 1.2 开启 Gradle 并行、构建缓存、CI 堆内存与 Stub 缓存隔离
- `AutoVoice/gradle.properties` 与 `AutoVoiceServer/gradle.properties` 新增：
  ```properties
  org.gradle.parallel=true
  org.gradle.caching=true
  ```
- **关键缓存隔离（防止 Stub 字节码污染真机 APK）**：在 `AutoVoice/engine/adapter-iflytek/build.gradle.kts` 为 Kotlin 编译任务显式声明 `useIflytekStub` 与厂商 AAR 存在性作为任务输入：
  ```kotlin
  tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
      inputs.property("useIflytekStub", forceStub)
      inputs.property("hasIflytekVendorAar", file("libs/AIKit.aar").isFile)
      inputs.property("hasOpenVendorAar", file("libs/AIKit-wake.aar").isFile)
  }
  ```
  > 2026-12-19 真机实测已踩过此坑：`-PuseIflytekStub=true` 编译出的字节码引用 Kotlin Stub 的 `AiHelper.Companion`，若随后无参构建真机 APK 时被增量编译/构建缓存复用，运行时会直接报 `NoSuchFieldError: No field Companion` 导致本地唤醒和离线识别全挂。开启 `org.gradle.caching=true` 前必须补齐此隔离。
- 在 `.github/workflows/ci.yml` 的 Gradle job `env` 中追加：
  ```yaml
  GRADLE_OPTS: "-Dorg.gradle.jvmargs=-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8"
  ```
  （不强改本地默认 `-Xmx2048m`，避免低配开发机内存吃紧，同时让 16GB CI Runner 跑满性能。）

#### 1.3 限制 `audio-frontend-legacy` 只编译 `arm64-v8a`
在 `AutoVoice/engine/audio-frontend-legacy/build.gradle.kts` 的 `defaultConfig` 中增加：
```kotlin
ndk {
    abiFilters += "arm64-v8a"
}
```
与 `:app` 对齐，CMake 编译量直接降为原来的 1/4。

#### 1.4 Android SDK 存在性预检（跳过无谓下载）
在 `android-gradle` 和 `android-navigation-replay` 中将直接 `sdkmanager` 改为：
```bash
if [ ! -d "$ANDROID_HOME/platforms/android-34" ] || [ ! -d "$ANDROID_HOME/build-tools/34.0.0" ]; then
  sdkmanager "platforms;android-34" "build-tools;34.0.0"
fi
```

---

### Phase 2（P1｜并行拆分关键路径，全量 ~5m → **~3~3.5m**）

#### 2.1 拆分 Android 为并行双 Job，并用同名汇总 Job 兼容分支保护
```text
android-test-and-apk (JVM单测 + Android Debug单测/覆盖率 + 2×APK + 边界门禁) ──┐
                                                                               ├──► Android tests, lint and build (1s 汇总门禁)
android-lint-and-manifest (androidDebugLint + Release Manifest明文校验)       ──┘
```
- **优势**：Lint（最耗时）与单测/APK 打包在两个免费 Runner 上并行跑，关键路径压到 ~3 分钟；
- **零配置改动**：`Android tests, lint and build` 名称不变，GitHub `dev` 分支保护无需任何修改。

#### 2.2 服务端 `classic` / `omni` 消除重复全量测试
- **`Server (omni) tests and coverage`**（默认线上后端）：保留全量 `./gradlew verifyServerModuleBoundaries test :app:bootJar` + 75% 聚合覆盖率 + `app.jar` 双后端断言 + 导出 `omni` 导航回放帧。
- **`Server (classic) tests and coverage`**：保留 `./gradlew :speech-classic:test :gateway:test :app:test`（仍完整导出 `classic` 导航回放帧供 `android-navigation-replay` 验证 82 变体，且校验 `classic` 后端全部端到端测试），不再重复跑 14 个与后端无关的公共模块单测。
- 预期 `Server (classic)` 从 2m47s 降至 ~1m15s，`Server (omni)` 叠加 `parallel + caching` 从 3m35s 降至 ~1m45s，整条 `server → navigation-replay` 链从 5m45s 压到 **~3m15s**。

---

### Phase 3（P2｜按变更路径分流，单端/文档 PR 压到 **1~3 分钟**）

#### 3.1 引入 `changes` 识别 Job（`dorny/paths-filter@v3`）
仅在 `pull_request` 事件启用分流；`push` 到 `dev` / `main` 或 `workflow_dispatch` 始终全量运行。

| 变更路径分组 | 匹配规则 | 触发范围 |
| --- | --- | --- |
| `shared_or_ci` | `shared/**`, `.github/workflows/ci.yml`, `tools/qa/**` | **全量触发所有 Job** |
| `android` | `AutoVoice/**` | `android-*` + `Schema fixtures` |
| `server` | `AutoVoiceServer/**`（排除 `telemetry-web/**`, `skill-manager-web/**`） | `server-gradle` + `gateway-protocol-conformance` + `android-navigation-replay` |
| `telemetry_web` | `AutoVoiceServer/telemetry-web/**` | `Telemetry Web` |
| `skill_manager_web` | `AutoVoiceServer/skill-manager-web/**` | `Skill Manager Web` |
| 仅 `docs/**` / `*.md` | 不命中上述任何组 | 全部重型步骤跳过，**~20 秒全绿** |

#### 3.2 严格兼容 `dev` Required Checks 的写法（Step 级条件）
- 6 个 Required Check Job **不在 Job 级跳过**，而是在 Job 内对重型步骤加 `if: needs.changes.outputs.<group> == 'true'`（未命中时只打印 `"Skipped: no relevant files changed"` 并以 `exit 0` 结束，耗时 <5s）。
- 非 Required Check Job（`android-navigation-replay`、`gateway-protocol-conformance`）可直接在 Job 级加 `if:` 跳过，零 Runner 占用。

---

## 4. 风险点与防呆检查

| 风险点 | 防护措施 |
| --- | --- |
| `-PuseIflytekStub=true` 与真机 `AIKit.aar` 混用缓存 | Phase 1.2 在 `adapter-iflytek` 的 `KotlinCompile` 任务注入 `useIflytekStub` 与厂商 AAR 存在性输入，确保 Stub 与真机永不互相命中缓存 |
| Gradle Build Cache 误缓存自定义边界任务 | `verifyEngineBoundary` / `verifyBusinessBoundary` / `verifyCommunicationBoundary` / `verifyTtsBoundary` / `verifyServerModuleBoundaries` 未声明 `@CacheableTask`，不会被 Build Cache 跳过，每次都会真实检查 classpath |
| JaCoCo 覆盖率因 `Test` 命中缓存丢失 `.exec` 文件 | `JacocoReport` 与 `Test` 需在 Phase 1 PR 中实测验证；若发现缓存命中导致 XML 缺失或覆盖率异常，仅缓存编译/Lint 任务并对参与覆盖率的 `Test` 标记 `outputs.doNotCacheIf("coverage required")` |
| `androidDebugLint` 漏掉某个模块 | 遍历 `subprojects` 挂载 `com.android.application` / `com.android.library` 动态收集，不手写模块白名单，新增模块自动纳入 |
| `paths-filter` 漏判跨端依赖 | `shared/**` 与 `.github/workflows/ci.yml` 强制归入 `shared_or_ci` 全量触发；服务端改动强制触发 `android-navigation-replay` 验证跨端回放 |
| 分支保护 Check 名称漂移 | PR 阶段核验 6 个 Required Check 名称逐字一致且全部显示绿勾 |

---

## 5. 预期收益汇总与验收标准

| 场景 | 优化前（实测） | Phase 1 后（预估） | Phase 1+2+3 后（预估） |
| --- | --- | --- | --- |
| 全量改动 PR（端 + 云 + shared） | **9m42s** | **4.5~5.5m** | **3.5~4m** |
| 仅改 Android PR | **9m42s** | **4.5~5.5m** | **~3m** |
| 仅改 Server PR | **9m42s** | **4.5~5.5m** | **~3m** |
| 仅改 Web / 文档 PR | **9m42s** | **4.5~5.5m** | **~20s ~ 1.5m** |

**验收标准**：
1. 6 个 `dev` 必填状态检查名称 100% 不变且全部绿灯，无需调整仓库分支保护；
2. Android / Server 覆盖率门槛数字、测试总数、APK 内容校验（`verify_apk.py`）、明文流量校验、82 变体导航回放、8 场景协议符合性与操作目录校验均无任何下降；
3. 至少连续 2 次 PR CI 运行（冷缓存 1 次 + 热缓存 1 次）记录实测耗时，确认达标；
4. 本地验证先跑 `-PuseIflytekStub=true` 单测再无参构建 `assembleIflytekDebug`，反编译/实机确认 `IflytekWakeWordObserver` 不引用 `AiHelper$Companion`。

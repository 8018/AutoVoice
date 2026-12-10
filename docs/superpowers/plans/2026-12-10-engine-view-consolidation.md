# 客户端 Engine 四视图收敛与 DM 边界清理方案

> **基线**：`dev@bccd92a1`（PR #178 / #179 合入后）
> **目标分支**：`refactor/engine-view-consolidation` → PR 到 `dev`

## 1. 当前存在的问题

在 PR #178 落地十项 `VoiceEngine` 门面后，客户端（`:engine:api`、`:engine:android`、`:dm`、`:app`）仍存在四处明显的接口与装配残留：

1. **DM 事件绑定仍依赖全量 `VoiceEngine`**：
   - `VoiceBusinessService` 构造参数已收窄为 `EngineDialogueControl` + `EngineTextControl`，不再持有 `VoiceEngine` 字段；
   - 但 `:dm` 模块中的 `VoiceEngineBinding.kt` 仍定义为 `fun VoiceBusinessService.bindTo(engine: VoiceEngine): Registration`。该方法实际只调用 `registerRecognitionListener` 和 `registerSemanticListener`，却将包含 `initialize` / `release` / `startRecording` / `stopRecording` 的全量 `VoiceEngine` 暴露给了 `:dm`。
2. **双工厂入口（`create` vs `createBindings`）名实倒挂**：
   - `VoiceEngineFactory` 同时提供 `create(context, ports): VoiceEngine` 与 `createBindings(context, ports): EngineBindings`；
   - 生产代码对 `create(...)` 的调用次数为 **0**（全仓仅 `VoiceEngineDeviceTest.kt` 一条设备测试使用），真实装配（`AppVoiceAssembly.kt`）与其余设备测试全部被迫走 `createBindings(...)`。
3. **四视图“形式分权、实质同体”，未封死跨视图强转**：
   - `EngineBindings(engine, dialogue, app, text)` 四个属性在运行时直接指向同一个 `DefaultVoiceEngine` 实例；
   - `DefaultVoiceEngine` 单类实现 4 个接口（26 个公开方法），未做独立委托包装，任何持有 `VoiceEngine` 的调用方均可直接 `as EngineAppControl` / `as EngineDialogueControl` 绕过边界。
4. **App 侧双句柄分裂与路由二传手**：
   - `AppVoiceSession` 同时暴露指向同一对象的 `val engine: VoiceEngine` 和 `val capture: EngineAppControl`，导致 `MainViewModel.onForeground()` / `onBackground()` 对同一实例一半调 `current.capture.*`、一半调 `current.engine.*`；
   - `setRoute(MicrophoneRoute)` 挂在 `CaptureControl` 下，迫使 `MainViewModel.handleDialogueState()` 充当二传手把 DM 的 `snapshot.microphoneRoute()` 转发给 `session.capture`。

---

## 2. 收敛实施方案

### 2.1 抽出 `EngineEventSource` 与 `EngineDialoguePort`，让 `:dm` 零引用 `VoiceEngine`
- 在 `:engine:api`（`VoiceEngine.kt`）中抽出窄接口：
  ```kotlin
  interface EngineEventSource {
      fun registerRecognitionListener(listener: RecognitionListener): Registration
      fun registerSemanticListener(listener: SemanticListener): Registration
  }
  ```
  让 `VoiceEngine : RecognitionControl, EngineEventSource`，对外十项公开方法签名保持 100% 不变。
- 在 `:engine:api`（`EngineBindings.kt`）定义 DM 唯一端口：
  ```kotlin
  interface EngineDialoguePort : EngineDialogueControl, EngineTextControl, EngineEventSource {
      fun setRoute(route: MicrophoneRoute)
  }
  ```
- 将 `:dm` 的 `VoiceEngineBinding.kt` 签名改为 `fun VoiceBusinessService.bindTo(events: EngineEventSource): Registration`；
- 将 `VoiceBusinessService` 构造器中分散的 `engine: EngineDialogueControl` 与 `textRequests: EngineTextControl` 合并为单一 `engine: EngineDialoguePort`，并在 `onConversationState(snapshot)` 中直接驱动 `engine.setRoute(snapshot.microphoneRoute())`，彻底消除 `MainViewModel` 的路由转发。

### 2.2 合并双工厂入口，四视图收口为 3 个独立委托隔离视图
- `VoiceEngineFactory` 合并为唯一入口：`VoiceEngineFactory.create(context: Context, ports: EnginePlatformPorts): EngineBindings`（移除 `createBindings`，纯 `VoiceEngine` 消费者通过 `.engine` 获取）。
- `EngineBindings` 从 4 视图收口为 3 视图：`engine: VoiceEngine`、`dialogue: EngineDialoguePort`、`app: EngineAppControl`，并通过 `EngineBindings.isolated(...)` 为每个视图创建独立 `by` 委托代理对象：
  - `engine !is EngineDialoguePort && engine !is EngineAppControl`
  - `dialogue !is VoiceEngine && dialogue !is EngineAppControl`
  - `app !is VoiceEngine && app !is EngineDialoguePort`
  在运行期彻底封死跨视图 `as` 强转，并用单元测试锁定。

### 2.3 收口 `AppVoiceSession` 会话控制，消除 `MainViewModel` 双句柄分裂
- `AppVoiceSession` 内部持有 `engine: VoiceEngine` 与 `app: EngineAppControl`，对外提供内聚的会话操作（`onForeground(permissionGranted)`、`onBackground()`、`onAudioPermissionGranted()`、`onPermissionDenied()`、`startManualInput()`、`finishManualInput()`、`cancelManualInput()`、`setWeakNetwork()`、`setRealtimeInput()`、`registerInitializationListener()`、`registerRecognitionListener()`、`captureState`），`MainViewModel` 不再分别操作 `session.engine` 与 `session.capture`。

---

## 3. 验收标准
1. `:dm` 模块生产代码中 0 处出现 `VoiceEngine` 类型引用。
2. `VoiceEngineFactory` 仅保留唯一入口 `create(...)`；`EngineBindings` 三视图在单测中断言彼此不能 `is`/`as` 强转且共用同一生命周期排空语义。
3. 运行 `./gradlew verifyEngineBoundary verifyBusinessBoundary verifyCommunicationBoundary verifyTtsBoundary :dm:test :engine:test :engine:android:testIflytekDebugUnitTest :engine:android:testOpenDebugUnitTest :app:testIflytekDebugUnitTest :app:testOpenDebugUnitTest :app:compileIflytekDebugAndroidTestKotlin :app:compileOpenDebugAndroidTestKotlin -PuseIflytekStub=true` 全绿。

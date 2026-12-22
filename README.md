# AutoVoice · 小麦

小麦是面向车载场景的 Android 语音助手。你可以用一句话调节模拟空调、发起导航，或生成一份能在对话弹窗里阅读的旅行攻略。

[文档中心](docs/README.md) · [快速开始](#快速开始) · [系统架构](docs/current-architecture.md) · [端云协议](shared/protocol.md) · [真机验收](docs/runbook.md)

## 可以试着这样说

| 试说一句 | 小麦会做什么 | 需要准备 |
| --- | --- | --- |
| “打开空调” | 更新模拟空调状态并反馈执行结果 | 可用的本地命令识别或云端服务 |
| “导航到深圳北站” | 解析目的地，调用高德导航 | 配置地图服务并按需授权定位 |
| “北京两日游攻略” | 在弹窗里显示生成进度，再按天展示行程 | 服务端配置检索和生成模型，见[行程攻略](docs/travel-itinerary-v1.md) |

当前车控使用模拟执行器，不会操作真实车辆。接入车辆硬件前，请先阅读 [业务接口](AutoVoice/business/api/)。

## 选择 Android 版本

<img src="AutoVoice/app/src/main/res/drawable-nodpi/xiaomai.png" width="160" alt="小麦语音助手">

两个版本均支持「小麦小麦」或「你好麦麦」。包名不同，可以在同一台设备上安装。

| 版本 | 最低系统 | 本地语音方案 | 包名 |
| --- | --- | --- | --- |
| 小麦 Open | Android 8.1（API 27） | WebRTC 音频处理、FireRed 本地识别 | `com.autovoice.app.open` |
| 小麦 讯飞 | Android 8.0（API 26） | 讯飞唤醒、离线命令识别 | `com.autovoice.app` |

**在其他应用中使用小麦**　打开要使用的版本，授权麦克风，点击「设为默认语音助手」，在系统选择页确认。先用「试说一句」检查录音和识别，再切到其他应用，通过系统助手入口唤起对话弹窗。

后台语音唤醒默认关闭。需要免手动唤起时，请在应用中单独开启并允许通知。设备适配和监听停止条件见[后台助手说明](docs/background-assistant-design.md)。

## 快速开始

准备 JDK 21。下面两组命令都从仓库根目录执行，使用项目自带的 Gradle Wrapper。Windows PowerShell 请将 `./gradlew` 换成 `.\gradlew.bat`。

### 验证服务端

只想了解端云消息和模型调用时，可以先运行网关和语言模型模块的测试，无需安装 Android SDK。

```sh
cd AutoVoiceServer
./gradlew :gateway:test :llm:test
```

测试通过后，按[部署说明](AutoVoiceServer/deploy/README.md)配置和启动服务。[环境变量示例](AutoVoiceServer/env.example)列出了配置项。请将云服务密钥保留在服务端，避免写入 APK 或提交到仓库。

### 构建 Android 调试包

安装 Android SDK Platform 34 和 Build Tools 34.0.0，设置 `ANDROID_HOME`，或在 `AutoVoice/local.properties` 中指定 `sdk.dir`。

```sh
cd AutoVoice
./gradlew :app:assembleIflytekDebug :app:assembleOpenDebug -PuseIflytekStub=true
```

构建成功后，在 `AutoVoice/app/build/outputs/apk/` 下的 `iflytek/debug/` 和 `open/debug/` 目录查看 APK。

> [!IMPORTANT]
> 上面的命令与 CI 一样使用讯飞 SDK 桩，仅用于验证构建。真机测试讯飞唤醒需要准备真实 SDK、授权和资源，并去掉 `-PuseIflytekStub=true`。Open 本地识别还需要原生库和模型，详见 [WebRTC 与 FireRed 集成指南](docs/webrtc-firered-android-build.md)。

默认调试包仅启用离线模式。使用邀请制云服务请先阅读[网关与管理端配置](docs/invite/operations.md)和 [Android 构建参数](docs/invite/android.md)。

## 一条语音指令如何执行

```mermaid
flowchart LR
    A[语音输入] --> B[端侧识别与规则解析]
    A --> C[云端语音网关]
    C --> D[语义解析与模型调用]
    B --> E[端侧仲裁]
    D --> E
    E --> F[对话管理与业务执行]
    F --> G[弹窗与语音播报]
```

以“打开空调”为例，手机可以同时获得本地规则和云端服务给出的候选结果。端侧仲裁决定本轮采用哪个结果，业务层只执行一次。对于行程攻略这类耗时请求，客户端确认采纳后，服务端才开始检索和生成正文。

## 从哪里读代码

| 目录 | 适合从这里开始的工作 |
| --- | --- |
| [AutoVoice](AutoVoice/) | 修改 Kotlin / Jetpack Compose 客户端、语音引擎、对话状态和播报 |
| [AutoVoiceServer](AutoVoiceServer/) | 调试 Java 21 / Spring Boot 网关、语义仲裁、模型调用和语音合成 |
| [skill-manager](AutoVoiceServer/skill-manager/) · [管理界面](AutoVoiceServer/skill-manager-web/) | 管理技能，按需[接入 MCP 工具](docs/skill-mcp-deploy.md) |
| [telemetry-web](AutoVoiceServer/telemetry-web/) | 查看语音链路的遥测数据 |
| [shared](shared/) | 对照端云消息协议、数据结构和测试样例 |

提交改动前请阅读[分支与发布流程](docs/development-workflow.md)。日常开发从 `dev` 创建功能分支，向 `dev` 提交 PR，验证完成后再由 `dev` 发布到 `main`。

## 许可证

AutoVoice 使用 [Apache License 2.0](LICENSE)。第三方 SDK、语音模型和服务按各自的许可与授权条件使用。

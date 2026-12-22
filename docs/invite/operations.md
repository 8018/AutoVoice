# 邀请制云服务接入和回退

这份说明适用于单实例网关。默认构建不连接项目方的云服务。管理员发码之后，用户首次选择在线模式并输入邀请码。在原安装中重启或升级会复用设备密钥，之后每次新连接都会获取新票据。

## 部署边界

- 一个网关进程管理本地 SQLite 授权库。短令牌、挑战和网关票据在内存中，服务重启后客户端凭设备密钥重新申请。多副本部署需要共享防重放状态、撤销通知及一致的额度存储，不能直接轮询多个独立进程。
- 推荐让网关监听回环，受信任的反向代理终止 TLS。语音使用 WSS 的 /ws，激活与续期使用 HTTPS 的 /api/invite/v1/。管理接口 /internal/invite/ 仅限本机，不得映射到公网。代理必须覆盖客户端传入的转发头并限制请求体、并发和频率。经反代时，服务端按回环地址统计来源，应在可信入口另做真实来源限流。
- 直接 TLS 部署保持 trust-loopback-proxy 为 false。配置服务端证书和证书链，同时保证技能管理进程信任该证书且证书匹配回环 IP。严禁关闭客户端证书校验。不可用明文公网入口转发请求。
- 遥测管理入口保留独立身份验证，设备只能在同意后写受限数据。服务端运维记录、供应商日志及数据保留策略需要独立核对。请勿采集 HTTP 凭据、WebSocket hello、邀请码、密钥或原始请求体。

## 配置示例

下面是反代拓扑的外部配置片段，按环境合并。示例域名不可达。秘密均从运行环境传入，不写入版本库。数值为联调示例，实际费用以供应商账单为准。上线前按预算设置配额和供应商侧硬限额。

网关启用 production profile 并设置下列项。

```yaml
server:
  address: 127.0.0.1
  forward-headers-strategy: none
autovoice:
  gateway:
    auth-enabled: true
    max-connections-per-device: 2
  telemetry:
    admin-token: ${AUTOVOICE_TELEMETRY_ADMIN_TOKEN}
    viewer-token: ${AUTOVOICE_TELEMETRY_VIEWER_TOKEN}
    transcript-capture-enabled: false
  invite:
    enabled: true
    public-origin: https://voice.example.invalid
    db-path: /var/lib/autovoice/invitations.sqlite
    service-token: ${INVITE_INTERNAL_SECRET}
    trust-loopback-proxy: true
    member-voice-millis: 1800000
    member-model-units: 300
    site-voice-millis: 18000000
    site-model-units: 3000
```

独立 `tts-server` 不读取网关的进程配置。邀请制试部署时必须在 **TTS 进程** 同步设置以下环境变量，并清除外部配置中 `autovoice.telemetry.url` 和旧式 `autovoice.telemetry-url` 的非空覆盖。

```dotenv
AUTOVOICE_INVITE_ENABLED=true
AUTOVOICE_TELEMETRY_URL=
```

TTS 启动时在本地检查配置。邀请开关开启且转发地址非空时拒绝启动，地址为空时使用 Noop，合成不依赖遥测。只启用网关开关无法触发独立进程的检查。旧转发器向 `/api/telemetry/events` 发送匿名事件，邀请网关会拒绝并返回 401。不可放开匿名写入或给服务共享设备密钥。服务间认证尚未提供，非邀请模式沿用原有转发行为。

技能管理服务使用独立管理员口令和会话，邀请服务密钥必须与网关相同，至少 32 个字符，并与其他口令相互独立。以下示例假设网关监听本机 8080。admin-origin 是浏览器所使用的完整 HTTPS 源，不含路径或尾斜杠。

```yaml
autovoice:
  invite:
    service-origin: http://127.0.0.1:8080
    service-token: ${INVITE_INTERNAL_SECRET}
    admin-origin: https://admin.example.invalid
  skill-manager:
    cookie-secure: true
```

Android 构建向 Gradle 传入 `-PinviteOrigin=https://voice.example.invalid`，替换成与 public-origin 完全一致的地址。详见 [Android 接入说明](android.md)。自建静态鉴权与邀请制互斥。未启用邀请制的旧服务继续使用原配置。请在开放入口之前验证实际开关和负向用例。

## 管理员操作

1. 在技能管理平台登录并进入邀请管理页面（#invite）。输入备注创建成员，复制当次显示的邀请码，通过可信渠道给受邀者。邀请码可用 24 小时。丢失时换发，列表不提供原码查询。
2. 让受邀者选择在线模式并激活。管理页核对设备和状态。用户可以在本次在线期间选择是否分享诊断和录音，二者默认关闭。
3. 换手机时为原成员申请换机码。新设备成功兑换时旧设备失效，日用量不重置。怀疑设备遗失时直接吊销，废止旧设备和待用换机码。仅取消待用码不会影响当前手机。
4. 额度按 北京时间自然日统计。模型单位用于限制请求和长流预算，不等价于 token 数或货币。接入限额针对成员，不能靠重装规避。

## 本地复验与回退

在 JDK 21 环境从仓库根目录复验 TTS 配置。测试加载实际应用配置并注入合成环境变量，通过本机模拟合成与转发，检查误配启动失败、正常合成零转发、匿名上传拒绝和旧模式转发失败隔离。

```powershell
.\AutoVoiceServer\gradlew.bat -p AutoVoiceServer --offline --max-workers=2 :tts-server:test :telemetry:test --tests '*TelemetryAuthInterceptorTest'
```

在 JDK 21 环境构建服务端后运行以下 PowerShell 命令。测试只启动本地子进程，使用临时证书、独立目录和合成设备密钥。在 CI 未设置环境变量时，该跨构建测试跳过。请保留同一版本的 app/build/libs/app.jar 与 app/build/classes/java/test 目录。首次启动直接运行应用包，重启后额外加载测试类 InviteLoopbackApp，把 Classic 文字请求中的模型调用限定到本机 HTTP 模拟端。Android JVM 测试经 HTTPS 上传、WSS 交互，核对 SQLite 归属和错误脱敏。TTS 关闭转发由同一命令中的 TtsInviteConfigTest 独立验证。

```powershell
Push-Location AutoVoiceServer
.\gradlew.bat --offline --max-workers=2 :app:bootJar :app:testClasses :tts-server:test --tests '*TtsInviteConfigTest' --rerun
$env:AUTOVOICE_LOCAL_INVITE_JAR = (Resolve-Path app/build/libs/app.jar).Path
Pop-Location
Push-Location AutoVoice
.\gradlew.bat --offline --max-workers=2 :common:test --tests '*InviteLoopbackTest' --rerun -x :common:jacocoTestReport -PuseIflytekStub=true
Pop-Location
Remove-Item Env:AUTOVOICE_LOCAL_INVITE_JAR
```

上线前备份服务配置、程序和授权库，保留已经验证的安全入口。回退业务版本时维持访问限制和已撤销状态。不要恢复历史共享口令，不要用旧库覆盖新的吊销与换机记录。如果旧版本无法验证邀请身份，先收窄入口并停用云连接，保留离线能力。现网换密、演示包重签和真机验证属于独立步骤。

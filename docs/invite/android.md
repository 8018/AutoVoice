# Android 邀请客户端

在 AutoVoice 目录构建。以下配置适用于 Open 和 Iflytek 两个渠道、Debug 和 Release 两类构建。示例域名不可用，联调时替换为实际受信任的 HTTPS 入口。

- 默认不指定端点时只启用离线模式。在线设置会提示此包尚未配置云服务。
- 邀请制构建使用 `-PinviteOrigin=https://voice.example.invalid`。仅接受 HTTPS 根地址，语音使用同源 WSS 的 /ws，遥测使用同源 HTTPS。网关和遥测静态凭据始终留空。
- 自建旧网关使用 `-PselfHostedGateway=wss://gateway.example.invalid/ws`，与邀请模式互斥。该选项会把本机或 CI 设置的 gateway.authToken 和 telemetry.accessToken 打入 APK，仅用于私有分发。明文 ws 只应用于隔离测试。
- 讯飞和高德凭据需要显式 `-PprivateSdkCredentials=true` 才会注入。开启此选项的包仅供私有环境使用。公开构建应保持关闭，真实 SDK 使用和分发许可需另行验证。未注入 SDK 凭据时依赖厂商授权的能力可能不可用。
- `-PuseIflytekStub=true` 仅用于本地 Debug 验证，不代表真机语音可用。

首次进入在线模式时输入邀请码，可选择继续离线。在同一安装中保留授权和上次成功选择的模式。切回在线时自动读取本机密钥，每次建连前取新票。管理员撤销或本机密钥失效后需要重新邀请。网络错误和限额不清除授权。

设置中的诊断数据和语音录音默认关闭，只在本次在线期间生效。录音依赖诊断同意。撤回同意、离线或授权失效时清理待上传内容。客户端不再持久化诊断队列。已经上传的内容不在本机撤回范围内。

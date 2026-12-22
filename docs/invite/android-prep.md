# B07 Android 邀请内测本地预检

在不含 `local.properties` 的干净工作树设置 JDK 21 的 `JAVA_HOME`、Android SDK 的 `ANDROID_HOME`，提前备好 Gradle 8.9 bin 缓存和项目离线依赖。使用 Python 3.11 以上版本，从仓库根目录运行以下命令。

```powershell
python AutoVoice/tools/invite-preflight.py
```

脚本使用本机 Gradle 缓存，固定 `--offline --max-workers=2 -PuseIflytekStub=true -PprivateSdkCredentials=false`，清空自建入口。未提供邀请入口时核对 Open 和 Iflytek 的默认离线配置，并检查通信边界。随后指定 `-PinviteOrigin=https://voice.example.invalid`，运行 GatewayInviteTest、InviteClientTest、双渠道 CloudAccessTest，生成两个 Debug APK。两轮都检查生成的 BuildConfig，包括网关、遥测、高德及讯飞静态凭据为空。最终检查两个 APK 的 DEX 包含示例入口，打印文件名和 SHA256。任何一步失败均以非零状态退出。

收到 QUOTA_EXCEEDED（包括预算拒绝）、ACCESS_UNAVAILABLE、服务暂停、限流或连接数超限时，当前在线会话结束，界面提示原因并切回离线。设备授权保留，本次诊断及录音同意结束。用户稍后重新选择在线时使用原绑定取新票。设备被撤销仍需重邀。

示例域名不可联通。脚本只验证上述字段和本机构建，未覆盖任意第三方二进制内的秘密扫描、发布签名、真实 SDK 授权、真机语音、闲聊首帧延迟或线上联调。样例包仅用于本机检查，不安装、不分发。

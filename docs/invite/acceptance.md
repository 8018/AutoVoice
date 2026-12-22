# 邀请制本地验收记录

核验基线为 origin/dev 的 `07cbcc0e`。所有改动只在本地分支。以下结果来自临时数据库、本机回环网络、合成身份及测试 SDK。没有访问现网、更换凭据或安装到手机。

## 闲聊首帧结论

1. 旧版 `RealtimeChatBridge.appendIfActive` 在 ready 为 false 时直接吞掉 PCM。写线程先调用传输，再在 WRITTEN 回执将 ready 设为 true。客户端可能先看到 chat_ready 并立即发音频。单元测试中两帧实收零帧，本机双向 WebSocket 控制写返回时机后，一帧实收零帧。已确认生产处理器存在丢帧窗口。无法仅凭旧 CI 日志认定每次超时都由它触发。
2. `bcc9588a` 在实际开始写 ready 后、收到成功回执前缓冲当前代音频，上限 64 帧且不超过 64 KiB。超限结束该代并报告失败。成功依接收顺序交付，写失败、断开、旧代和提前结束不转发。后续邀请计量在接收时执行一次，回执线程不重复扣量。回环测试 `9b5cc086` 验证收到的音频内容和次数，测试上游为替身。
3. 关闭计数断言需要等待首个 session.close 完成。另一个 CaptureLifecycleTest 的重放矩阵要先确认协商过的终态已送达，再断言已完成轮次的重复输入。后一处补充了 segmentId 和撤销原因断言。未修改生产超时或降低 CI 门槛。

## 分项结果

| 项目 | 本地证据 |
| --- | --- |
| arch | [接口契约](contract.md) 与 [依赖计划](implementation-plan.md)。使用单实例授权服务、持久成员与临时票据，跨模块通过 contracts 接口连接。 |
| core | SqliteInviteStoreTest 5 项。并发兑换、同安装重试、换机版本、审计失败回滚、重新打开数据库与 UTC 双层额度。 |
| proof | InviteProofServiceTest 7 项。签名、重放、过期、权限范围、撤销、容量和错误处理。InviteStartupTest 和 InviteBoundaryTest 覆盖缺配置、代理信任及拒绝明文。 |
| phone | InviteClientTest 验证激活、受众、并发续期和请求证明。InviteLoopbackTest 采用实际客户端实现与 JDK 临时密钥。设备私钥及系统备份隔离尚待真机验证。 |
| gate | InviteGatewayTest 6 项。票据和会话恢复绑定、额度、撤销、授权服务阻塞、遥测归属。真实本机 WSS 验证换机和撤销后 5 秒内关闭原连接。 |
| admin | 管理端 Web 的 lint、31 项测试、覆盖率和构建通过。使用两个本机 Java 服务和临时管理员账号复核未登录 401、缺防伪造头 403、登录发码、列表不回显、换码及取消。 |
| data | InviteTelemetryTest 4 项。匿名拒绝、设备隔离、v1/v2 与音频关联。网关记录和设备上报按相同授权版本映射。临时 TLS 实测合法上报通过、重放和换机后旧设备上报被拒绝。 |
| ui | CloudAccessTest、GatewayInviteTest、两个 Android 渠道构建与边界检查通过。8 组覆盖率门槛通过。Android Debug lint 通过，两个 Release 合并清单均为 usesCleartextTraffic=false。 |
| integration | [本地复验步骤](operations.md)中的跨构建测试通过。管理员创建、激活、第二台设备抢码失败、重建客户端、单次票据重放失败、换机和吊销均有断言。 |

## 回归和发布边界

- 两个服务端矩阵按仓库工作流在 JDK 21 上执行并通过。最后一次 Omni 全量任务统计 1,820 项，1,817 项通过，3 项跳过（CorpusGateTest、QualityLoadTest、TelemetryV2LoadTest），覆盖率 86.60%，门槛 75%。Classic 运行 :speech-classic:test、:gateway:test、:app:test。Omni 运行 verifyServerModuleBoundaries、test 和 :app:bootJar。
- 导航从服务端采集的帧经 Android 回放，使用 shared/verify-navigation-replay.mjs 核对 82/82。采集标识为 `1a152cf4`，后续提交仅涉及测试同步与文档。
- 两个默认 Debug APK 共扫描 343 个归档条目，未匹配旧团队服务 IP 或五项已知构建值。该检查不能排除所有未知凭据，不能代表正式签名或真实 SDK 产物。默认包仅启用离线模式，邀请入口通过 [Android 构建参数](android.md) 显式配置。
- 本地完成不等于上线许可。必须另行轮换历史泄露的网关凭据并清理旧连接，确认供应商授权与费用阈值，实测目标安卓版本、硬件密钥、备份恢复、普通语音及闲聊、两机切网、反向代理、真实 TLS 证书、故障恢复和负载。生产部署应核对可信入口、端口、权限、数据保留和实际计费。受邀者额度按模型操作单位计量，不承诺精确金额。

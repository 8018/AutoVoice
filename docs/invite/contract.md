# 邀请制云服务 v1 接口契约

本地集成基线为 dev 的 `07cbcc0e`。本文件定义实现目标和验收条件。部署、切流、轮换线上凭据和真机验收均独立进行。

## 所有权与装配

单实例网关 app 独占邀请数据库。持久化成员、设备、版本、日用量、邀请摘要和脱敏审计。挑战、重放记录、访问令牌、票据和连接保存在同一进程，重启后失效，已登记设备可用新证明再次取票。扩为多实例前须提供共享原子消费、并发及撤销机制。

| 任务 | 独占改动与依赖 | 最少验收 |
| --- | --- | --- |
| core | 服务端 `:contracts` 的 `com.autovoice.server.contracts.invite` 及 `:app` 的 `com.autovoice.server.app.invite.core` | 两安装并发仅一台成功，同安装重试同一设备，重启撤销与计量仍生效 |
| proof | `:app` 的 `com.autovoice.server.app.invite.proof`，仅依赖接口 | 并发重放只成功一次，错密钥、受众、路径、过期、撤销均失败 |
| gate | `:gateway`、`:session`、`shared/protocol.md` | 真实连接先验票再恢复，跨身份拒绝，撤销至关闭不超过 5 秒，额度先扣后用 |
| admin | `:skill-manager`、对应 Web 和 `:app` 的 `com.autovoice.server.app.invite.admin` | 会话与 CSRF 保护，发码只展示一次，换机、取消、撤销独立生效 |
| phone | Android `:common` 内 `com.autovoice.common.invite` 及 `:app` 内 `com.autovoice.app.invite` | Java 签名互通，重启免输、同作用域并发续期合并、不同连接不同票据 |
| data | 服务端 `:telemetry` 及 Android `:common` 内 `common/telemetry` | 拒绝匿名与越权读写，关闭诊断无音频，撤回同意后停止排队上传 |
| ui | Android AppVoiceAssembly、MainViewModel、同意与授权界面、GatewayConnectionOwner、GatewayClient、构建配置 | 离线不要求激活，换网取新票，公开 APK 扫描无共享凭据 |
| integration | 服务端 app 构建、属性、Spring Bean、AppConfig、ProductionConfigGuard、TLS 边界、联调 | 缺配置启动失败，真实 TLS/WSS、重启、换机及撤销闭环，标明设备与网络实测范围 |

保持现有模块图。`:contracts` 只新增 JDK 类型，`:session` 仅依赖 `:contracts`，应用层不反向进入网关或遥测。总控给服务端 app 增加 `implementation(libs.sqlite.jdbc)`。客户端 common 维持纯 JVM，Android API 留在 app。执行 `verifyServerModuleBoundaries`、`verifyCommunicationBoundary` 和受影响模块测试。保持 GatewayArchitectureTest 对 VoiceGatewayHandler 行数及构造器的约束。

## Java 边界

以下为 public 顶级类型签名，各自独立文件。时间为 Unix 毫秒，版本为递增整数，所有 ID 都是字符串。

```java
record DeviceIdentity(String memberId, String deviceId, long version, String jkt) {}
record IssuedInvite(String memberId, String inviteId, String code, long expiresAtMs) {}
record MemberView(String memberId, String note, String deviceId, String alias,
                  long activatedAtMs, String status, String inviteId, long expiresAtMs,
                  long voiceMillis, long modelUnits) {}

interface InviteStore extends CostLedger {
    DeviceIdentity activate(String code, String installationId, String jkt, String alias);
    DeviceIdentity renew(String deviceId, String jkt);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
    IssuedInvite create(String note);
    IssuedInvite replace(String memberId);
    boolean cancel(String inviteId);
    boolean revoke(String deviceId);
    List<MemberView> members();
}
interface VoiceAccess {
    DeviceIdentity consume(String ticket, String deviceId);
    boolean reserve(DeviceIdentity id, String attemptId, CostLedger.Quote quote);
    void settle(String attemptId, CostLedger.Amount amount);
    boolean active(DeviceIdentity id);
    boolean charge(DeviceIdentity id, long voiceMillis, long modelUnits);
}
interface UploadAccess {
    DeviceIdentity authorize(String method, String path, String authorization, String dpop);
}
```

- core 另提供 `InviteDenied extends RuntimeException`，公开构造器 `InviteDenied(String code)` 和访问器 `String code()`。异常仅含固定错误码。IssuedInvite 的 toString 必须隐藏邀请码。
- core 实现 `SqliteInviteStore(Path path, Clock clock, long memberVoiceMillis, long memberModelUnits, long siteVoiceMillis, long siteModelUnits)`。
- proof 实现 `InviteProofService(InviteStore store, Clock clock, String publicOrigin)`，同时实现 VoiceAccess 和 UploadAccess。active、charge、reserve、settle 委托 store。authorize 接收原始完整请求头和以斜杠开头的固定路径。consume 与 authorize 失败抛 InviteDenied。
- integration 注册一个 store 和一个 proof 实例。proof、admin 自有控制器按 `autovoice.invite.enabled=true` 注册。gate 经 `GatewayOptions.builder().voiceAccess(VoiceAccess)` 注入，data 可经 `ObjectProvider<UploadAccess>` 获取同一服务。启用后依赖缺失必须拒绝服务。

## HTTPS 设备接口

同一 HTTPS origin 下 JSON POST，UTF-8，成功 200，响应 `Cache-Control: no-store`。表内列出 JSON 字段，expiresIn 单位秒。每次重试均重新挑战和签名。

| 路径 | 请求 | 成功 | 必要凭据 |
| --- | --- | --- | --- |
| /api/invite/v1/challenge | `{}` | nonce、serverTimeMs、expiresIn=60 | 无 |
| /api/invite/v1/activate | code、installationId、alias | deviceId | DPoP |
| /api/invite/v1/token | deviceId、scope | accessToken、tokenType=DPoP、expiresIn=600、scope | DPoP |
| /api/invite/v1/ticket | `{}` | ticket、deviceId、expiresIn=30 | DPoP、Authorization |

scope 每次只允许 `voice:connect` 或 `telemetry:write`。前者仅能向票据端点换票，后者仅能写遥测。令牌和票据各自使用独立的随机不透明值，记录用途、到期时间与完整 DeviceIdentity。每次授权都重新检查 active，过期边界为 now >= expiresAt。票据在消费时原子移除并核对 deviceId。票据失窃仍有首次兑换风险，严格限制在 TLS 和短有效期内。

证明采用 [RFC 9449 的 DPoP](https://www.rfc-editor.org/rfc/rfc9449.html#section-4.3)，挑战和激活是项目自定义接口。每次请求带一个 `DPoP` 头，其值为紧凑 JWS。只允许 typ=dpop+jwt 和 alg=ES256，jwk 仅含 kty=EC、crv=P-256、x、y。坐标用 32 字节无符号大端，所有 base64url 无填充。验签使用 JCA，拒绝重复字段、私钥、远程密钥引用、非法公钥和非预期算法。按 [RFC 7638](https://www.rfc-editor.org/rfc/rfc7638.html#section-3.2) 对 crv、kty、x、y 顺序的紧凑 UTF-8 JSON 取 SHA-256 后 base64url 得到 jkt。续期时比对登记指纹。

- htm 为大写方法，htu 为配置的公网 HTTPS origin 与准确路径拼接，排除查询及片段。origin 无路径、用户信息和尾斜杠，主机小写，省略默认 443。拒绝根据请求 Host 猜测目标。
- iat 为 Unix 秒，允许与服务端相差 60 秒。客户端可根据 challenge.serverTimeMs 校正。nonce 为服务端随机挑战，jti 每次唯一。验签后在同一临界区核验并消费 nonce，登记 (jkt,jti) 至时间窗结束。限制请求体、签名、缓存容量，容量用尽拒绝新请求，避免提前驱逐有效防重放记录。
- 票据申请和遥测写入另带 `Authorization: DPoP <accessToken>`，证明的 ath 为 accessToken 原始 ASCII 字节的 SHA-256 经 base64url 编码。校验 token 绑定的 jkt、受众、scope、版本。DPoP 不覆盖请求体，传输始终依赖 TLS。
- 失败只返回 `{"error":"固定错误码"}`。激活错误统一 400 invite_invalid。401 invalid_proof、invalid_token、invalid_ticket 表示凭据无效，403 device_revoked 表示设备需重邀，429 rate_limited 或 quota_exceeded 应退避。数据库异常拒绝请求并返回脱敏的 503。按实际来源 IP、安装或公钥以及全局速率限制挑战与兑换。禁止记录原始请求、凭据、证明、语音或带敏感参数的错误。

## 成员、邀请和管理

1. create 新成员并签发 16 位随机 Crockford Base32 码，四组显示，有效 24 小时。去空格及连字符后按 ASCII 大写比对，持久化唯一摘要。安装 UUID 与 jkt 在首次兑换前建立，deviceId 由服务端生成。
2. 一个成员最多一个活动设备和一个待用邀请。replace 保留当前设备并作废既有待用码。取消待用码不影响当前设备。只有新机成功兑换时才在同一写事务中消费、废旧、增加版本、登记新设备并写审计。数据库约束及条件写防止并发双兑。失败全部回滚。
3. 网络丢包时，原码未过期、设备仍有效且安装 UUID 和 jkt 均与原兑换一致才可幂等返回原 deviceId。其余情况统一失败。revoke 指定当前设备时同时废止当时待用换机码。重复撤销旧设备不能影响后来登记的设备或新码。
4. MemberView 只展示当前或最近设备和待用邀请元数据，不回显码。缺失字符串为空、时间为 0。状态优先级 active、pending、revoked、inactive。审计保存时间、动作、关联 ID、结果，不保存邀请码或令牌。

技能管理平台前缀 `/api/admin/invite`，app 内部前缀 `/internal/invite/v1`。两者共用下表后缀。浏览器要求有效管理员会话，写操作校验同源并要求 CSRF 防护。现有 AdminAuthInterceptor 也接受通用服务令牌，邀请管理必须额外限定管理员会话。代理仅转发固定路径并添加独立的 `X-Invite-Service-Token`。内部入口只允许本机回环与有效专用令牌，空值拒绝。禁止把该令牌交给浏览器，禁止重定向。

| 方法及后缀 | 请求 | 成功响应 |
| --- | --- | --- |
| GET /members | 无 | MemberView 数组 |
| POST /members | note | IssuedInvite |
| POST /members/{memberId}/replace | `{}` | IssuedInvite |
| POST /invites/{inviteId}/cancel | `{}` | `{"ok":true}` |
| POST /devices/{deviceId}/revoke | `{}` | `{"ok":true}` |

## 网关租约与用量

每个新 WSS 的首个 hello 通过原有 deviceId 和 authToken 字段提交服务端设备 ID 及新票据。握手前禁止业务帧。先原子验票，再按 memberId 取得并发名额，再按 memberId、deviceId、version 绑定 SessionRegistry.owner 并验证 resumeToken。禁止空 owner 恢复，重复 hello 不得换身份，拒绝或断开仅释放一次名额。使用既有全站连接限制和握手超时。

票据过期不切断已接通会话。每次新付费操作前重新检查，存量连接至少每 2 秒更新一次短租约，校验失败或超时即停止新任务、丢弃迟到输出、取消普通及闲聊流、删除恢复状态并关闭连接。断线缓存也必须经过新票及相同授权版本才能恢复。验收从撤销提交起 5 秒内完成，含无上行的空闲连接。

charge 在同一数据库事务内核对版本并增加 北京时间自然日的成员和全站两级计数。拒绝负数、溢出、越界及无效身份。失败不部分扣量，换机不重置。语音按实际接纳的 16 kHz 单声道 PCM16 输入累计，每毫秒 32 字节，按累计长度向上取整，覆盖普通与闲聊。模型用量按上游付费操作预扣预算单位，覆盖语音、文字、闲聊、新闻、旅行、导航和 TTS，长流限制时长或分段追加预算。未获准不得转发。成员额度耗尽只影响该成员，站点额度耗尽阻止全站相应操作。modelUnits 是预算计数，真实金额上限还需按供应商单价、最大输出量和重试上界校准并设置供应商侧硬限额。

## Android 与遥测

```kotlin
package com.autovoice.common.invite

interface InviteClient {
    val deviceId: String?
    suspend fun activate(code: String, alias: String = ""): String
    suspend fun ticket(): VoiceTicket
    suspend fun uploadHeaders(method: String, url: String): UploadHeaders
    fun clear()
}
class UploadHeaders(
    val values: Map<String, String>,
    val current: () -> Boolean = { true },
    val invalidate: () -> Unit = {},
    val refresh: (suspend (() -> Boolean) -> UploadHeaders)? = null,
)
class VoiceTicket(val deviceId: String, val ticket: String)
class InviteException(val code: String) : java.io.IOException(code)
```

`com.autovoice.app.invite.AndroidInviteClient.create(context: Context, origin: String): InviteClient` 按 origin 复用。仅接受 HTTPS 及对应 WSS，禁用跳转，校验上传 URL 同源并属于允许路径。设备 ID、安装 UUID 和密钥别名隔离 origin，存放于排除备份的应用私有目录。凭据只在内存中短暂保存。clear 清除本地绑定及密钥，防止旧请求写回。网络异常保留有效绑定，密钥丢失或撤销后才提示重邀。每次建连重新取票，勿复用失败连接的票据。

[Android Keystore](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec) 生成不可导出的 secp256r1 签名密钥，SHA256withECDSA 的 DER 输出转换为 [ES256 的 64 字节 R 与 S](https://www.rfc-editor.org/rfc/rfc7518.html#section-3.4)。服务端可直接使用 [JDK 21 的 SHA256withECDSAinP1363Format](https://docs.oracle.com/en/java/javase/21/docs/specs/security/standard-names.html)。Android 默认最低 API 26，open 为 27，需真机验证。公开构建禁止打包团队网关、遥测或供应商长期密钥。

data 在 TelemetryClient 末尾接受 `uploadHeaders: (suspend (String, String) -> UploadHeaders)? = null`，ui 传入 `client::uploadHeaders`。每次 POST 都取新证明。仅结构明确的 401 invalid_token 可使对应令牌对象失效，按绑定代次和 scope 合并并发换证。重发前及出队时复查身份、会话和同意状态。仅重发一次，重新挑战并签名，保留原事件 ID，二次拒绝不得转入普通网络重试。仅允许 /api/telemetry/round、/api/telemetry/events、/api/telemetry/audio、/api/v2/telemetry/ingest 等明确注册的写入处理器。认证上下文确定设备和成员，拒绝伪造主体或跨成员覆盖相同记录。查看和管理使用独立凭据，不得回退到写入令牌。诊断开关默认关闭，用户分别同意遥测和音频，撤回后停止发送、清除待上传内容，旧队列不得切换身份后补发。

## 启动与传输边界

配置统一前缀 `autovoice.invite.`。app 使用 enabled、public-origin、db-path、member-voice-millis、member-model-units、site-voice-millis、site-model-units、service-token、trust-loopback-proxy。技能管理使用 service-origin 和 service-token。公开部署缺邀请鉴权、合法 HTTPS origin、可写库、正额度或必要管理秘密时拒绝启动，启用后对旧静态口令和匿名入口一律拒绝。离线或本地自建模式不能触发官方云请求。

总控在入口统一保护公开邀请、WSS 升级及遥测。默认仅允许原生 TLS。关闭框架自动信任转发头。仅在显式开启 trust-loopback-proxy 且直接连接的物理对端为回环时接受受控代理覆盖的单值 `X-Forwarded-Proto: https`。代理须丢弃客户端自带的转发头并隔离内部管理路径，禁止直接公网访问后端端口。禁用抓取请求体、凭据头和 hello 帧的日志。测试只用临时生成的凭据，留存结果码、用量增量及脱敏时间线。

## Gate A 付费尝试和请求归属（F01–F04）

以出站尝试为预算单位。StageGate.tryStart 只检查本地阶段、截止时间和撤销，排队、解析、缓存命中、本地审核、NLU、纯本地对话与结果发布不增加 modelUnits。StageGate.reserve 是带服务报价的付费边界，tryPaidStart 用于旧接入，非邀请路径保留原有阶段门。不同分支按实际尝试分别计量，候选胜负不改变已发生的用量。

| 路径 | 唯一预扣点 |
| --- | --- |
| 普通语音 | 识别流开启或批量识别尝试一次，采集最长 60 秒。PCM 另按连接累计。语音和文字进入推理前不另收入口单位 |
| Classic、Omni、工具与重试 | DeepSeek 和 Qwen 每次模型请求各一，包括工具后的下一轮及重试。实际对外 MCP 工具调用每次一，工具调度本身零。一次执行内的自动重发也须重新准入或阻止 |
| 闲聊与新闻 | 闲聊开启及每续 60 秒各一，PCM 同上。已准备的新闻流在唯一消费者启动时扣一，限 60 秒 |
| 旅行 | 先取得本轮唯一启动权，预扣一次用于首次上游尝试，最多一个 60 秒定时器。若另启搜索及生成，第二次出站另扣，禁止重复消息再扣 |
| 导航和独立 TTS | 本地验证、过期快照、重复请求零。实际地图、检索、推理请求按次扣，预览和细化传递同一授权。独立合成每次一，分块不重扣 |

每个操作先按连接和授权代次登记取消句柄，再核对本地许可，在锁外由 VoiceLease 调用 reserve，PCM 单独调用 charge。SQLite 在同一写事务核对身份版本、北京时间自然日、成员和站点余额。提交前拒绝不得有部分扣量。余额不足、失效、库不可用分别按 QUOTA_EXCEEDED、DEVICE_REVOKED、ACCESS_UNAVAILABLE 失败关闭，不能自动切换成匿名路径。重复或已撤销的启动请求直接丢弃。提交后再次核对许可，已取消则停止出站。预扣成功后发生取消、超时、上游失败均保留该笔，下一次尝试重新申请。预算单位不能换算成实际费用。

F03 维护 StageGate、Operations 的公共准入和模型调用点。F02 管理连接注销、独立 TTS 和导航，通过 onCancel 注册具体调用，完成后解除注册。F04 管理旅行启动权、额外调用及定时器，文档授权可越过模型截止时间，不能延长模型许可。取消和完成幂等，网络、数据库及外部回调均不得占用准入锁。无法证明对方停止计费时只报告本机释放。

F01 通过 OperationSink 和 StageGate.scopeRecorder 传递不可变的请求级记录上下文。捕获成员、设备、授权版本，业务 ID 不变，仅在写出时按 DeviceIdentity.telemetryId 与 UploadOwner 一致地映射一次。邀请请求缺失身份或原 ID 时丢弃记录。工具、错误与迟到回调使用原请求上下文，不能从线程、全局可变字段或当前连接重新推断用户。默认不记问答正文，供应商异常按 F07 在源头脱敏。

## 内测费用契约

计量范围为邀请网关授权的操作。单位为纳元，一元等于 1,000,000,000 纳元。按 Asia/Shanghai 每日零点重置 20 元日预算与原语音、操作额度。新累计周期仅由管理员明确开启，初始 100 元。所有成员和服务共享金额上限。迁移前使用 UTC 日汇总的版本无法还原逐笔时刻，迁移当天将相交的两日历史用量合并一次，并保留原表。单实例部署，数据库迁移后不得用早期版本就地写新库。

- 以每次出站的随机 attemptId 为主键。先检查授权代次、两级用量和共享预算，扣模型单位并持久化预留。所有操作在同一 SQLite 写事务中完成。新尝试不得挤占在途请求预留。超时、断线、撤销、损坏回执均不得作为退款证据。只有预留的原始凭据能结算该尝试，迟到回执不依赖当前登录设备。禁止将明文问题、音频、供应商正文及鉴权头写入费用账本。
- 日或累计的已结算、补差和预留之和决定等级。50% 提示，80% 暂停新闲聊，90% 只放行核心识别、DeepSeek 与 Sambert。任何尝试都必须先容纳其完整报价。任一上限耗尽或结算超过预留则阻断新增付费请求。已签发且可撤销的任务仍受原有撤销约束。额度拒绝沿用 QUOTA_EXCEEDED，存储故障沿用 ACCESS_UNAVAILABLE。客户端保留设备授权并允许离线。
- 实时闲聊首段和每次 60 秒续段各一模型单位，语音转写按独立服务记账，随段一起原子准入。额外应答只申请金额，不重复消耗模型单位。实时服务可能在本地收到事件之前开始生成，本地熔断无法保证供应商立即停费。
- 管理员按北京时间日期、服务录入账单，重复录入替换同一项。计入预算的补差为账单超过已结算估算的部分，未决预留仍保留。补差仅归服务，不能反推成员应付。累计重置必须核对周期，旧未决按预留估结，超额迟到回执仍能阻断新周期。保留当日额度、历史账单和审计。
- 本地预估按标价与暂定单价计算，不自动读取供应商余额。后台评测、管理员单独调用、独立客户端 SDK 及同账号其他系统不经邀请网关，需使用分离凭据或单独限制。开通真实调用前需确认地域、价格、资源包、出站上界及供应商侧预算。

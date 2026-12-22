# B05 单实例邀请内测的离线安全检查

适用于独立 dev 内测环境。三进程均使用 production profile。此目录不接入现有部署脚本，不加载运行环境，不读取真实凭据、历史库或证书，不发起网络请求。检查结果仅证明脱敏配置与本版基线一致。实际开放前仍需另行授权并完成环境验收。

## 本地检查

仓库根目录使用 Python 3.11 及以上版本，无第三方依赖。

~~~powershell
$d = "AutoVoiceServer/deploy/invite-prep"
python -B "$d/check.py" --templates
python -B "$d/test_check.py" -v
~~~

将 [templates](../../AutoVoiceServer/deploy/invite-prep/templates) 中四个文件复制到一个独立的本地候选目录。只在副本中替换客户、管理两个域名，填入真实旧数据所在目录的脱敏等价绝对路径 storage.legacy。新数据根目录固定为 /var/lib/av-invite。若旧库与旧音频不在同一目录，填写能覆盖二者的独占旧根目录。无法确认隔离时禁止启动。候选目录不放任何秘密、证书或其他文件。

~~~powershell
python -B "$d/check.py" --candidate "C:/path/to/sanitized-copy"
~~~

候选检查拒绝 .invalid 示例地址。测试使用 .test 合成域名。仅接受小写 DNS 名、默认 443，禁止路径、尾斜杠和用户信息。配置文件使用 ASCII，每行一个 key=value，允许 CRLF 或 LF，禁止重复、遗漏、额外项、转义、注释、空白和行续接。退出码 0 表示离线通过，其他均拒绝。检查器核对仓库模板的 LF 摘要，随后逐项检查候选，拒绝未知覆盖及字面凭据。变更固定策略须评审模板差异、更新 check.py 对应 PINS、重跑正负测试。校验器不写文件，测试仅写临时合成副本。

## 进程与最小权限

每进程独立工作目录、系统账户、配置和环境。在后续获准的环境中，各自以 SPRING_CONFIG_ADDITIONAL_LOCATION 指向本进程唯一外部文件，例如 file:/etc/av-invite/gateway.properties。保留 jar 内置配置。禁止加载旧部署环境、其他外部配置、额外 profile、JVM 或命令行覆盖和静态设备表。boundary.properties 是代理与主机准入清单，仅供审查，不能作为 Spring 配置或代理脚本加载。

| 外部文件 | 监听与运行账户 | 允许的凭据引用 |
| --- | --- | --- |
| gateway.properties | 127.0.0.1:8090，av-gateway，单实例 | INVITE_INTERNAL_SECRET、SKILL_SERVICE_TOKEN、AUTOVOICE_TELEMETRY_ADMIN_TOKEN、AUTOVOICE_TELEMETRY_VIEWER_TOKEN、XFYUN_APPID、XFYUN_API_KEY、XFYUN_API_SECRET、DEEPSEEK_API_KEY、DASHSCOPE_API_KEY |
| skill-manager.properties | 127.0.0.1:8093，av-skills | INVITE_INTERNAL_SECRET、SKILL_SERVICE_TOKEN、SKILL_MANAGER_ADMIN_TOKEN |
| tts-server.properties | 127.0.0.1:8092，av-tts | DASHSCOPE_API_KEY、SKILL_SERVICE_TOKEN |

- 由受控秘密系统按进程注入。邀请服务密钥至少 32 个随机字符，仅网关与技能服务一致。技能及内容安全同步共用专用 SKILL_SERVICE_TOKEN。两者及管理、只读凭据均独立，禁空值、复用、示例值和历史口令。两个进程的 DashScope 同名变量分别注入限定用途的密钥。凭据不可交给浏览器、客户端、日志或校验器。实际非空、随机性、一致性和权限须在环境中另验。
- 网关固定 Classic、讯飞 ASR、DeepSeek 和实时闲聊 qwen3.5-omni-plus-realtime。启用业务对话与导航提案，搜索选择 amap，实际地图能力仍依赖受控技能配置。NLU 指向回环 8094/infer，TTS 基址为回环 8092/tts，流式调用由 RemoteTtsProvider 追加 /stream。独立 TTS 同步开启邀请保护，autovoice.telemetry.url 与 autovoice.telemetry-url 都留空，不允许 AUTOVOICE_TELEMETRY_URL 或其他覆盖恢复转发。TTS 仅接收网关本机请求，限制本机进程间访问和出站目标，禁止非可信本机用户访问回环服务。
- 网关只写 auth、telemetry 和所需临时目录，技能进程仅写 skills 和自身临时目录。音频目录 audio 独立隔离，禁录音上传和落盘。新目录 0700，数据文件 0600，umask 0077，SQLite 附属文件同等保护。配置只读。旧库与旧音频离线备份并卸载或拒绝新账户访问，禁止复制、软硬链接、绑定挂载或复用旧卷。production 会清理过期遥测，即使旧环境保留历史也不能指向旧库。新遥测保留 7 天，关闭正文、质量转写、音频持久化，另验供应商日志与备份保留期。
- 北京时间自然日成员 900000 毫秒和 100 单位，全站 3600000 毫秒和 400 单位。成员并发 2，全站 8。费用策略为每日 20 元、累计 100 元，独立由计费实现及其验收约束。不得用单位数代替金额限制。费用保护与供应商硬限额未确认前不开通。

## 代理准入清单

1. 客户独立域名只开放 HTTPS/WSS 443，核验证书、SNI、Host 与 Android inviteOrigin、public-origin 一致。拒绝未知主机、明文、跳转和直接访问后端端口。仅代理进程终止 TLS。网关不自动信任转发头，仅允许来自可信回环代理的单值 X-Forwarded-Proto 为 https。
2. 只允许 GET /ws 且必须为 WebSocket 升级。POST 精确匹配 boundary.properties 的七条路径，包括四条邀请接口、round、events 和 v2 ingest。默认拒绝其余方法、查询串、编码歧义、路径变体、音频、管理、内部接口、看板、静态资源、TTS 和探针。仅转发必要业务头及升级头，移除客户端 Forwarded、所有 X-Forwarded-*、X-Real-IP、内部令牌及 Cookie，再设置单值 X-Forwarded-Proto。保留 DPoP 和 Authorization。
3. 在可信入口按真实来源每分钟 120 请求、8 并发，全局每分钟 480 请求、24 并发，含握手，超限返回 429。HTTP 请求体上限 1 MiB，超限返回 413。以上为本版保守初值，实测后再评审。禁访问日志、请求体缓存落盘、调试抓包和敏感错误输出。
4. 管理使用独立私网 HTTPS 源和访问控制，只到技能服务，保留真实 Origin、管理会话与 CSRF 校验。禁止公开映射 /internal/invite/ 或直通网关管理路由。遥测管理另走私有授权路径，区分管理和只读权限。
5. 获准后另验真实代理规则、监听、账户权限、存储挂载、证书、有效配置及限流，执行匿名、伪造转发头、管理越权、TTS 零转发和关闭音频的负向检查。任何未验证项均保留为开放阻塞。回退时先关闭入口，保留最新吊销与计费记录，见 [运维说明](operations.md)。

# AutoVoice 云端服务部署（生产: 47.94.4.204；dev: 8.153.153.77）

> 本机直发 dev 前，先核实仓库变量 AUTO_DEPLOY_DEV 为 false 且没有在途发布，再核对待发提交、备份和健康检查。GitHub 的 Deploy dev 更新现用邀请制服务。 参见 [分支与发布流程(dev 工作流)](../../docs/development-workflow.md)。

业务对话与旅行攻略使用 `deepseek-flash`，显式关闭 thinking，保持语音工具调用链的非思考模式。
模型名称在服务端代码中固定，修改 `.env` 不会切换该模型；需构建并发布新的服务端程序。

## 语音质量总览（旧栈维护说明）

邀请制主机已使用独立代理和进程配置。Deploy dev 会拒绝在该主机执行旧版质量维护操作。

先构建 telemetry-web，再构建 app 的 bootJar。确认管理入口仅向已认证管理员开放，同源代理仅为授权的遥测 GET 请求注入 X-Telemetry-Token，剥离客户端自带凭据。设备上传继续走独立的写入凭据。禁止把管理令牌放入网页或 URL。部署前检查实际生效的数据库路径、磁盘空间及备份可恢复性。

dev 只保留新版页面。先部署包含 QualityClientGuard 的版本，再从受保护的 dev 分支手动运行 Deploy dev。quality_action 选 deploy 走原部署，enable、verify、disable 仅做遥测维护。enable 检查本地盘、SQLite 一致性备份和运行版本，通过独立 systemd drop-in 同时启用总览与仅本机管理访问，重启 dev 网关。verify 不写入数据，核对近七天汇总、分页、异常并集、首条详情（有样本时）和导航，同时由外部 runner 验证公网 8090 不可直读。disable 关闭总览并保留管理访问限制。脚本不更改上传、TTS 和技能服务。

### dev 公网 IP 的 HTTPS 入口

使用受保护的 dev 环境密钥 DEV_QUALITY_CLIENT_IPV4（单个 IPv4）和 DEV_QUALITY_NEO_HASH（Caddy hash-password --algorithm argon2id 通过标准输入生成）。不要在命令行参数、仓库、日志或发布包中包含明文密码。先用 quality_action=preflight 核对空闲的 80/443 与外部连通性。此预检只适合首次安装，已运行代理时不应停服再测。

从 dev 运行 quality_action=https，安装独立服务 autovoice-dev-quality-https，校验固定版本制品并配置 ACME shortlived 自动管理公网 IP 证书。仅对指定 IP 和本机开放 HTTPS 下的遥测管理 GET/HEAD，使用个人登录，代理不转发登录凭据。首次部署成功后运行 enable，再运行 verify，检查未登录挑战、授权页面和公网 8090 拒绝管理访问。HTTP 80 保留给 ACME 验证。更换出口 IP 或轮换口令时先更新对应环境密钥，再运行 https。该操作仅重启管理代理。

证书和续期状态由 Caddy 存放在 /var/lib/autovoice-dev-https。检查 systemctl status autovoice-dev-quality-https 和证书有效期，保持 80 入站及 ACME 出站通畅。停止公开入口可单独停用代理，保留网关管理访问限制。不要删除 ACME 状态目录来强制重复申请证书。

受限模式下，管理页面、原始 API、录音、诊断控制和实时流只接受回环连接。服务器上的反向代理必须先验证个人身份并终止 TLS，不能配置匿名透传。端侧只需保持原有的 POST round、events、audio 上报。禁用框架对转发地址的信任。开关未开启时页面提示服务未启用，不再回退到旧版。

在隔离实例设置 `AUTOVOICE_TELEMETRY_ENABLED=true` 和 `AUTOVOICE_TELEMETRY_QUALITY_ENABLED=true` 后重启服务。也可用 Spring 参数 `--autovoice.telemetry.quality-enabled=true`。打开 `/telemetry/`，核对设备、时间、异常详情和导航统计。没有合法管理凭据时 API 应返回 401。开关控制整个实例，设备筛选只改变查询范围。禁止通过开放上传令牌读权限来绕开登录。

该开关会让 SQLite 切换到持久的 WAL 模式，只能在支持共享内存和文件锁的本地存储上启用。备份用 SQLite backup API，禁止只复制主库或删除 -wal、-shm 文件。观察写入延迟、忙错误、日志文件增长和剩余空间。

出现对账差异、权限异常或读写退化时，将质量开关改为 false 并重启。验证已授权的 quality/summary 返回 404，刷新页面显示尚未启用。回退到不支持受限模式的制品前，必须先通过入口访问控制保护全部管理路径。索引和 WAL 会保留。确需恢复原日志模式时，先停止所有读写并完成可恢复备份，再在独占维护连接中执行 `PRAGMA wal_checkpoint(TRUNCATE)`，确认没有忙连接后执行 `PRAGMA journal_mode=DELETE` 并检查返回值。不要在服务运行时切换。

[验收记录](../../docs/99-archive/qa/voice-quality-acceptance.md) · [合成压测及对账](../../tools/voice_quality/README.md)

## Dev 邀请制服务

Deploy dev 仅升级已安装的邀请制主机。不要在该主机运行旧的 `init-dev.sh` 或启用旧网关。三个 Java 服务只监听回环地址，手机使用已配置的 HTTPS/WSS 代理。保留 `/etc/av-invite` 中的应用配置、密钥、代理和现有 systemd 单元。

| 服务 | 产物 | 本机端口 |
|---|---|---|
| av-invite-skills | skill-manager.jar | 8093 |
| av-invite-gateway | app.jar | 8090 |
| av-invite-tts | tts-server.jar | 8092 |

1. 从已通过 CI 的 dev 提交构建两个 Web 和三个 JAR。核对内嵌 Web、Classic 与 Omni 模块和 SHA-256。语音路由由网关运行时配置决定。当前 Classic 业务链与实时 Omni 闲聊可以共存，常规 Java 发布保留独立的 RexUniNLU 服务。
2. 手动从 dev 触发 Deploy dev 时选择 `deploy`。自动触发要求仓库变量 `AUTO_DEPLOY_DEV=true` 且 dev 推送的 CI 成功。启用前停用本机直发，确认没有在途发布。关闭开关不会取消已启动的发布。
3. GitHub 自动触发时使用默认分支的工作流和目标提交中的脚本。兼容旧工作流的 `/opt/autovoice-dev/incoming/<SHA>` 暂存目录。新版使用 `/opt/av-invite/incoming/<SHA>`。两者均通过 `deploy-release.sh dev` 进入同一邀请制更新程序。旧摘要的 `VOICE_BACKEND` 不代表运行时配置。
4. 服务器需有 Python 3.6+ 和 sqlite3。更新程序加独占锁，检查邀请制标记、回环地址、端口、磁盘、内存、运行进程和三包清单。从三个活动 JVM 的启动参数确认同一安装目录。校验失败时停止。
5. 在 `/opt/av-invite/backups/pre-<SHA>-*` 保存原三包、网关检查点和邀请、技能、遥测 SQLite 在线备份。逐库执行 quick_check。依次更新技能管理、网关、TTS，检查服务状态、端口、网关本机 `/health/ready` 的 200 响应和检查点水位。仅成功后清理该提交的暂存目录。定期核对备份占用与保留计划。
6. 激活失败时只回退已替换的 JAR 并重启对应服务。保留新增数据和撤销记录。若 SSH 超时或回退失败，先核对进程、包摘要和检查点，再决定是否人工干预。不要直接覆盖数据库或恢复旧检查点。

在本目录执行 `python3 -B -m unittest test_deploy_invite`，使用临时目录及 SQLite 验证升级与回退。测试不连接服务器。

### GitHub 侧配置（deploy-dev.yml）

在 GitHub 仓库的 `dev` Environment 中配置（与 production 同款）：

- Secret `DEV_SSH_PRIVATE_KEY`：dev 部署专用 SSH 私钥（公钥在服务器 `~/.ssh/authorized_keys`；
  生成与安装步骤见下文"部署密钥"）
- Secret `DEV_SSH_KNOWN_HOSTS`：服务器 known_hosts 记录
- 必填 Variable `DEV_SSH_HOST`（dev 专用主机）、可选 `DEV_SSH_USER`（默认 `root`）、
  `DEV_SSH_PORT`（默认 `22`）

### 部署密钥（为本机生成 + 安装到服务器）

```bash
ssh-keygen -t ed25519 -C "autovoice-dev-deploy" -f ~/.ssh/autovoice_dev_deploy -N ""
cat ~/.ssh/autovoice_dev_deploy.pub | ssh root@8.153.153.77 \
  "mkdir -p ~/.ssh && chmod 700 ~/.ssh && cat >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
ssh -i ~/.ssh/autovoice_dev_deploy -o IdentitiesOnly=yes root@8.153.153.77 "echo dev-key-ok"
ssh-keygen -F 8.153.153.77    # 取指纹行 → DEV_SSH_KNOWN_HOSTS
gh secret set DEV_SSH_PRIVATE_KEY --env dev < ~/.ssh/autovoice_dev_deploy
gh secret set DEV_SSH_KNOWN_HOSTS --env dev   # 交互粘贴指纹行
```

## 服务器侧布局（生产）

- `/opt/autovoice/app.jar` — 可执行 jar（`./gradlew :app:bootJar` 产出）
- `/opt/autovoice/tts-server.jar` — TTS 服务 jar（端口 8082）
- `/opt/autovoice/skill-manager/skill-manager.jar` — 技能管理服务 jar（端口 8083）
- `/etc/autovoice/.env` — 密钥环境变量（**不入库**；按 `AutoVoiceServer/env.example`
  建模板，真实值由服务器管理员填写；改后 `systemctl restart autovoice-gateway`）
- `/etc/systemd/system/autovoice-gateway.service` — systemd 服务（本目录同名文件），
  开机自启 + 崩溃自动重启（Restart=on-failure）

## 云端 RexUniNLU 空调服务

dev 的推理服务绑定 127.0.0.1:8094。网关通过 AUTOVOICE_NLU_ENDPOINT 调用，
默认超时 450 ms。服务不可用时不生成空调动作，导航和车窗仍走原有业务链。
模型仅在构建机导出。发布包自带 Python 3.13 和推理依赖，ECS 需要 x86_64 Linux、glibc 2.28 或更新版本。

首次安装在 dev 上手动启动 Deploy dev，勾选 deploy_nlu。网关已是新版时可单选 nlu_only，保留现有 Java 服务。
后续 Java 发布复用已安装服务。
如需每次 dev 发布都重建模型，将 dev 环境变量 DEPLOY_REX_NLU 设为 true。
发布脚本用真实开机指令检查服务，失败时恢复旧版模型链接。生产环境不会自动安装。
参见 [模型与资源验证](../../docs/rexuninlu.md)。

## 更新流程

### GitHub Actions（推荐）

仓库的 `.github/workflows/deploy.yml` 会构建两个 Web 前端和三个 Spring Boot
jar，然后通过 SSH 发布。发布顺序为技能管理服务、TTS、网关；每个服务都要通过
systemd 状态和本机端口检查。任一服务在 90 秒内未就绪，会自动恢复本次发布前的
三个 jar 并重启服务。服务器上的 `.env`、SQLite 数据和遥测数据不会被
覆盖。

在 GitHub 仓库的 `production` Environment 中配置：

- Secret `PROD_SSH_PRIVATE_KEY`：有权登录部署用户的 SSH 私钥；
- Secret `PROD_SSH_KNOWN_HOSTS`：服务器的 known_hosts 记录，用于严格校验主机身份；
- 可选 Variable `PROD_SSH_HOST`（默认 `47.94.4.204`）、`PROD_SSH_USER`
  （默认 `root`）、`PROD_SSH_PORT`（默认 `22`）。

首次建议在 Actions 页面手动运行 **Deploy production**。确认稳定后，将仓库
Variable `AUTO_DEPLOY_PRODUCTION` 设为 `true`，之后
`main` 分支的 **CI** 成功时会自动发布对应 commit。未设置该变量时，CI 后的自动
发布 job 会跳过，不会产生失败记录。

部署连接设置 15 秒 SSH 建连超时和 keepalive，并在命令外层使用 GNU `timeout`，
避免 TCP 已接收但 SSH banner 迟迟不到时单次握手卡数分钟。创建暂存目录最多尝试 5 次
（每次最多 30 秒），上传最多尝试 3 次（每次最多 180 秒）；整个部署任务最多运行
20 分钟。上传阶段可安全重试，激活阶段只做一次且最多 300 秒，不盲目重放，避免连接
中断后无法判断远端脚本是否已经执行。由于 dev 与生产当前位于同一主机，
两个部署工作流全局串行，防止并发 SSH/SCP 和服务切换互相干扰。

发布前会拒绝在可用内存低于 256 MiB 或磁盘剩余低于 1 GiB 时替换 jar。发布过程会安装
`autovoice.slice` 与当前主机角色对应的三个 systemd drop-in：整组服务最多使用主机
85% 内存，从而为 sshd 和系统恢复保留资源；兼容的 `shared` 模式才会同时限制六个服务。
成功发布后只保留
最近 5 套 release 和 5 套 backup，并清理超过一天的中断上传目录，避免频繁部署填满系统盘。

`PROD_SSH_KNOWN_HOSTS` 应从已经验证过的管理机取得，不要在 workflow 中临时执行
`ssh-keyscan`，否则无法防止中间人攻击。例如先确认当前连接使用的指纹，再读取：

```bash
ssh-keygen -F 47.94.4.204
```

若 GitHub Actions 和已授权管理机都报 `Connection timed out during banner exchange` 或
`kex_exchange_identification`，说明 TCP 22 可能已被接收，但服务器/安全设备没有完成 SSH
握手。工作流的有界重试只能处理短暂拒绝，不能修复持续的服务器侧故障。此时需通过
阿里云 ECS 控制台/云助手/串口连接检查安全组、`sshd` 状态、`MaxStartups`、连接数、
内存/磁盘压力或防火墙封禁。若 ICMP 正常、22/8080 的 TCP 能建连但都不返回应用数据，
优先按生产主机资源耗尽处理：通过云助手检查 `free -h`、`df -h` 与三个
`autovoice-*` 生产服务；不要操作独立 dev 主机。恢复 sshd 后再运行 main 上的部署工作流。
不要在无法确认远端状态时反复触发部署，这只会增加 SSH backlog。

每次发布的构建产物和发布前备份分别保存在 `/opt/autovoice/releases/<commit>` 与
`/opt/autovoice/backups/<commit>-<UTC时间>`，便于审计和手工回退。

### 手工更新

```bash
# 本机
cd AutoVoiceServer && ./gradlew :app:bootJar
scp app/build/libs/app.jar root@47.94.4.204:/opt/autovoice/app.jar
# 服务器
systemctl restart autovoice-gateway && journalctl -u autovoice-gateway -f
```


## 运维命令

```bash
systemctl status autovoice-gateway   # 状态
journalctl -u autovoice-gateway -f   # 实时日志
```

## 前置要求

- 服务器: JDK 21（`dnf install java-21-openjdk-headless`），`demo-full` profile 下
  启动（unit 已带 `--spring.profiles.active=demo-full`）
- 阿里云安全组放行入方向 TCP 8080（手机 `ws://<公网IP>:8080/ws`）

## HTTPS/WSS 接入（D03c，生产上线前置）

生产接入必须 TLS。两种方式二选一，域名/证书由运维确认后配置：

1. **反向代理终结 TLS（推荐）**：nginx 等终结 TLS，`wss://域名/ws` 转发到
   `ws://127.0.0.1:8080/ws`（网关注入默认端口，安全组不再需要对外放行明文端口）。
2. **网关注直连 TLS**：`.env` 置 `AUTOVOICE_SSL_ENABLED=true` +
   `AUTOVOICE_SSL_KEYSTORE` / `AUTOVOICE_SSL_KEYSTORE_PASSWORD`（PKCS12），
   客户端连 `wss://域名:端口/ws`。

客户端配合：Android release 构建禁用明文流量（debug 构建保留局域网明文例外），
生产地址必须 `wss://`（见 docs/development-workflow.md）。域名、证书与设备凭据
发放方式确认前不切换线上接入方式。

## 低权限运行模板（D12b，可选）

`deploy/autovoice-gateway-hardened.service` 提供以专用低权限用户运行、收敛文件系统/能力、
带资源上限的 systemd 模板（默认**不启用**，启用步骤见文件头部注释）。要点：

- 进程不再以 root 运行；`/opt/autovoice` 属主改为 `autovoice`；
- `/etc/autovoice/.env` 保持 `root:autovoice 0640`（systemd 以 root 读取环境文件）；
- 可写路径仅限：TTS 缓存、遥测库、动作账本库；
- 内存/文件描述符/任务数上限，避免单实例耗尽主机。

## 部署判据与产物追溯（D13）

`deploy-release.sh` 已升级：

- **就绪判据**：gateway 用 `GET /health/ready`（200 才算就绪，区分"端口在监听"与
  "业务可用"）；该端点不存在时自动回退 TCP 端口判据（兼容旧 jar）。其他服务沿用端口判据。
- **产物追溯**：每次发布在 `/opt/autovoice/releases/<sha>/` 写入 `metadata.txt`
  （SHA、环境、后端变体、时间）与 `checksums.sha256`（部署产物摘要）。
- **回滚边界**：jar 回退不改变数据库 schema；若发布包含不向后兼容的 schema 变更，
  按 D13 恢复流程处理（不要盲目回退代码）。

> 以上判据与模板的**实际效果需在服务器上验收**（本地无法验证 systemd/权限行为）。

## MCP 凭据用秘密引用（D14a）

平台侧 `authValue` 现在应填**引用**而非明文：

| 形式 | 含义 | 示例 |
| --- | --- | --- |
| `env:NAME` | 由部署方注入的环境变量（推荐） | `env:AMAP_MCP_KEY` |
| `file:/path` | 受控文件内容（建议 0600，属主为服务账号） | `file:/etc/autovoice/secrets/amap.key` |
| 空 | 该 Skill 无需认证头 | —— |

- 解析失败会让该 Skill 连接失败，网关记录连接 ID。
- 需要查询参数时，在认证头栏填 `query:key`（用实际参数名替换 key），凭据值栏填 `env:AMAP_MCP_KEY`
  或文件引用，MCP 地址只填协议、主机、端口和路径。工具发现与网关各自在发送时解析并编码参数。
  先在两端部署引用。新地址拒绝用户信息、查询串和片段。旧地址在管理端显示为 `?****`，
  轮换时清除内嵌参数，明确指定新的秘密引用，评测并确认发布。先在供应商处吊销旧密钥，
  不要给同一密钥另取引用名。历史修订仍含原数据，需限制数据库及备份访问。
- 管理会话读取 `GET /api/skills?enabled=true` 只返回脱敏已启用列表。网关携带服务令牌
  才能获取原始发布连接、平台配置与撤销记录。禁止缓存这些响应。
- 历史明文值仍可读，但网关会记录 `uses inline credential; migrate to env:/file: reference`
  提示；生产建议尽快迁移。
- 环境变量在 `/etc/autovoice/.env` 中配置（该文件不入库）。

## 动作执行语义（2026-09-13）

- 网络断开即结束当前语音轮：不重传音频、不重放业务回复、不补执行动作。
- 客户端仅允许当前 `turnId` 抢占一次动作执行；迟到、重复和空轮回调均不执行。
- 执行失败使用失败话术，不能继续播报“已完成”类成功文案。
- `actionId` 仅作旧协议兼容关联字段，不落持久化动作账本；遥测与安全审计仍按各自策略保留。

### 网关撤销与备份恢复

先升级 skill-manager，再升级网关。使用服务令牌请求管理端 `GET /api/skills/runtime/revocations`，
核对每个网关 `GET /api/internal/skills/revocations` 返回的各连接已持久化修订不低于管理端。
旧网关没有独立撤销通道。新网关在首次验证前以及连续 60 秒未能验证撤销记录后暂停使用带认证值、
查询参数、用户信息、片段或无法识别地址的连接，包括此前保留的会话。
独立轮询间隔 15 秒，发布刷新也会立即拉取。网关的首次启动需要可信的管理端历史。

每个实例独占持久化的 `SKILL_GATEWAY_CHECKPOINT` 文件，默认在工作目录的
`gateway-state/skill-checkpoint.json`，加固版 systemd 模板使用
`/var/lib/autovoice-gateway/skill-checkpoint.json`。目录需允许原子替换，容器须挂载独立的持久卷。
文件记录已安装的发布序号、标识、内容摘要、连接修订、指纹和各连接的撤销水位。迁移时保留最新文件，不能跟随管理端回滚。
首次从 #259 升级前对照可信备份核实历史地址、认证引用、工具和撤销记录。管理端会交叉核对旧修订与连接头或已发布投影，
在独立副本不一致时拒绝冻结。网关保留原检查点，核实撤销记录并收到已冻结连接的响应头
`X-Skill-Connection-Pins: v2` 后才完成升级。反向代理须透传该头。升级后旧网关无法读取新文件，
回退时请使用兼容版本，勿删除检查点。进程运行时如文件消失或回退，回执暂不确认，下一次成功同步会恢复可核实的旧文件。
损坏、冲突或更高代际的文件不会被覆盖。
管理端备份过旧时先恢复完整的发布和撤销历史，再轮换凭据并发布新修订。
文件损坏时恢复最新可信副本。文件丢失、整体回退或首次升级没有本地历史时，
先在管理端核实撤销记录，无法核实时向上游吊销并轮换所有受影响凭据，再接入流量。

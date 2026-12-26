# Skill 平台 V1 DEV 试点与失败恢复运行手册（P6 / A20）

> 本手册用于 V1 试点。执行前核对服务版本、现有试部署和恢复制品。V2 设计稿不作为本次放行依据。 参见 [Skill 平台 V1 实现状态与验收追踪](implementation-status.md)。

> 目标：在隔离数据库与单一受控网关 `default` 上，由**一位未参与实现的作者**完成五步走查、正常发布、加载失败恢复与历史回滚，并归档脱敏证据。
> 六页管理端已接入平台接口。以下为单网关试点步骤，待独立执行签收。真实模型和真实只读 MCP 需分别授权。

## 0. 环境、冻结与边界

1. 使用可恢复的隔离 SQLite 库（如 `SKILL_MANAGER_DB=/tmp/.../pilot.db` 备份副本）、构建产物摘要、受控 `gw-east`/`default` 实例；管理端配置 `SKILL_RUNTIME_INSTANCES=default=http://127.0.0.1:8090`（实际主机名按环境），隔离评测进程配置独立 Bearer `AUTOVOICE_EVALUATION_TOKEN` 与 `AUTOVOICE_EVALUATION_MANAGER_URL`。
2. 冻结并记录：两份可执行 JAR 的 SHA-256/构建提交、模型与参数、冻结用例集摘要（如 `studio-regression.json` 对应的套件）、时钟、历史、定位、天气/新闻/日期工具固定返回、评测并发与预算。区分真实模型、真实 MCP、固定回放、模拟、缓存与跳过。
3. 演示基线说明：`studio-regression.json` 当前最低集为 G01、G02、G03、G04、G09、G10、C03、C04、X03、X04；原型中的 12/15 条统计和演示版本号不得填作实测值。正式 W02 与原型“晴天带伞”例不同，后者另编号。
4. 单人工作区：由同一管理员主动勾选确认候选摘要、证据、影响与目标实例；记录操作者标识与非敏感会话摘要（服务端已用 cookie 哈希前缀记录，不保存会话令牌原文）。
5. 所有命令中的 `BASE` 为管理端地址（例如 `http://127.0.0.1:8083`），`COOKIE` 为管理员登录 cookie 文件；**不要把 cookie、服务令牌、授权头、密钥、精确位置、手机号或原始用户文本写入归档**。日志、截图、导出先脱敏。

登录并准备管理会话（示例，使用占位口令；实际操作由管理员在受控终端输入）：

```bash
BASE=http://127.0.0.1:8083
curl -sS -c "$COOKIE" -H 'Content-Type: application/json' \
  -d '{"password":"<SKILL_MANAGER_ADMIN_TOKEN>"}' "$BASE/api/admin/login"
```

说明：平台管理员接口 `/api/admin/platform/**` **只接受管理员会话 cookie**，service token 不能写；这是 A27 的边界。`/api/skills/platform-config` 使用 `X-Skill-Service-Token` 供网关/评测拉取，不由人工操作。

## 1. 五步走查路径（API 对应；P5 完成后在六页 UI 操作）

### 第 1 步：查看工作区与迁移状态，准备连接和代码只读能力

1. 读取 `GET /api/admin/platform/workspace`，检查 `migration.switchAllowed`、`issues`、`activeReleaseSeq`/`activeContentHash`、`skills`、`connections`、`tools`、`prompts`、`candidates`、`releases`、`tasks`。若 `switchAllowed=false`，先按问题类型处理（同名冲突、失效引用、活动技能无法映射等），不得绕过。
2. 代码内置能力（`core-navigation`、`core-car-control`、`core-safety`）应显示只读，页面/接口均拒绝写入（HTTP 403）。
3. 工具维护（「工具」页）：
   - `POST /api/admin/platform/connections` 创建/更新连接草稿（仅产生新修订，不生效）；字段示例：`id`、`baseRevision`、`name`、`scope`（`llm`/`chat`）、`mcpUrl`、`authHeader`、`authValue`（秘密引用/受控值，不要放归档）、`toolsJson`（勾选工具及 `readOnly`/`parallelSafe` 特性）、`enabled`、`capabilities`。
   - 获取 MCP 工具清单（通过受控发现流程取得 `ToolInfo` JSON 数组，或对已迁移连接使用现有发现能力），随后 `POST /api/admin/platform/connections/{id}/import-tools`（body 为数组或 `{"tools":[...]}`）。接口仅追加工具修订并返回受影响技能（`affectedSkills`）；不触发线上切换。
   - 用 `GET /api/admin/platform/connections/{id}/impact`、`GET /api/admin/platform/tools`、`GET /api/admin/platform/tools/{connectionId}/{name}/revisions` 核对工具来源、修订、只读特性与被引用技能。
   - 记录所有变更影响：共享工具升级必须在候选显式列出受影响技能，否则发布编译阻塞。

### 第 2 步：编辑技能草稿、单句试跑与预览

1. `POST /api/admin/platform/skills` 保存技能草稿（`id`、`baseRevision`、`range`、`name`、`description`、`instructions`、`bindings:[{sourceId,toolName,toolRevision}]`、`examples:[{input,expected,requiredTool,forbiddenTool,fixtures}]`）。
   - 范围首期仅 `weather`、`datetime`、`news`（及 `chat`）；草稿可先保存，发布时要求受支持范围与正反例示例。
   - 示例必须包含真实触发该范围的正例与不触发的反例；`expected`、工具调用断言与固定返回按业务用例核对（如 W01 查杭州明天一次并建议带伞、不规划路线）。
   - 保存仅追加新修订，不修改线上清单、不通知网关；重复 `baseRevision` 或过期版本返回 409，需重读工作区；未保存编辑保留在编辑器中，不自动覆盖。
2. `POST /api/admin/platform/preview` 查看脱敏最终请求：
   ```bash
   curl -sS -b "$COOKIE" -H 'Content-Type: application/json' \
     -d '{"input":"我明天去杭州，出门得带伞吗？","explicitSkillId":"umbrella","context":{}}' \
     "$BASE/api/admin/platform/preview"
   ```
   核对返回的 `route`、`range`、`skillId`、`prompt`（脱敏）、`tools`（仅授权工具）、`allowedTools`、`requestHash`、`requestPreview`。预览与隔离评测、网关共用同一装配器；仅展示，不代表已执行。
3. 若修改业务/聊天提示词：`POST /api/admin/platform/prompts/{business|chat}`（body `{"value":"...","baseRevision":N}`）只保存候选修订并返回 `PromptState`；线上 `activeValue/activeEffectiveValue` 不变，必须走候选发布链。空值表示恢复构建默认词，摘要按实际有效内容绑定。
4. 单技能试跑与候选证据：
   - 先用 `POST /api/admin/platform/candidates`（body `{"baseReleaseSeq":<当前活动序号>,"changes":{"skills":[...],"connections":[...],"prompts":[...]}}`）生成候选；返回 `candidateHash`、`manifest` 摘要、`readiness` 与阻塞原因。
   - 冻结用例集：可沿用现有 `POST /api/admin/studio/suites`（管理员 cookie）提交包含最低集与目标用例的 JSON，得到 `suiteHash`；或在 P5 UI 使用用例库生成。
   - 创建任务：
     ```bash
     # 全量 A/B：默认 replay 1 次/侧 + model 3 次/侧；N 条用例产生 2N+6N 项
     curl -sS -b "$COOKIE" -H 'Content-Type: application/json' \
       -d '{"candidateHash":"<hash>","suiteHash":"<suiteHash>","purpose":"regression","modes":["replay","model"]}' \
       "$BASE/api/admin/platform/tasks"
     # 单技能：purpose="single"，可带 explicitSkillId；真实只读需显式授权，否则 403
     ```
     `autoRun=true` 默认由服务端异步调度；任务与条目持久化，可用 `GET /api/admin/platform/tasks/{id}` 查询，刷新不改变任务；取消用 `POST /tasks/{id}/cancel`；失败项诊断重跑用 `POST /tasks/{id}/derive`（派生任务 `diagnostic=true`，不能作为发布证据）。服务重启后，未派发项可恢复，外呼状态不明项标 `pending_verification` 等待核实。
   - 固定回放与模型复测不得真实外呼；真实只读联调需单独授权并单独记账，不可顶替必需轮次或静默改走真实服务。
   - 查看 `GET /api/admin/platform/tasks/{id}/summary` 与报告详情（`GET /api/admin/studio/reports/{seq}`）：区分模型选择、平台拦截、固定回填与真实来源调用；确认关键回归（如 G09 回复相同但候选多调用 `maps_weather`）判退化并阻塞，不能以最终回复一致放行。
   - 若候选包含聊天提示词或 chat 范围连接变化：先 `POST /api/admin/platform/candidates/{hash}/validate-chat`，缺少或过期聊天验证时确认接口拒绝；当前聊天验证为离线结构装配检查，真实聊天回答/退出验证仍是阻塞项。

### 第 3 步：确认发布与核对候选/阻塞

1. 在「发布」页/接口 `GET /api/admin/platform/candidates/{hash}` 核对候选清单摘要、候选用例与证据、目标范围和阻塞原因。关键回归退化、证据缺失/篡改/跨批/过期、最低用例缺失、无对应验证器、聊天变更缺验证等均必须使确认按钮禁用/接口拒绝。
2. 主动勾选确认项（默认关闭）并提交：
   ```bash
   curl -sS -b "$COOKIE" -H 'Content-Type: application/json' \
     -d '{"confirmed":true,"reason":"DEV 发布演练：天气 v1","idempotencyKey":"pilot-weather-001","actor":"admin"}' \
     "$BASE/api/admin/platform/candidates/<hash>/confirm"
   ```
   - 未勾选（`confirmed` 非 true）返回 400；相同 `idempotencyKey` 重试返回原发布记录，不重复创建；基线/候选依赖变化返回 409；证据不满足返回 412。
   - 服务端记录非敏感事件：操作者、会话摘要、时间、原因、报告编号集合摘要、目标清单、前后摘要。确认后仅设置期望清单；回执齐之前页面/接口显示期望版本与实际版本，不得提前宣布成功。
3. 用 `GET /api/admin/platform/releases/{seq}` 或 `POST /releases/{seq}/refresh` 核对逐实例状态与最后观测；在受控网关（`default`）拉取 `/api/skills/platform-config` 与刷新后，只有目标身份无冲突、唯一目标 `active`、发布序号与内容摘要及构建一致时，`status` 才变为 `active`，管理端最后一致基线才推进。实例缺失、重复实例、额外实例、旧序号、摘要或构建不一致均不得计成功。

### 第 4 步：加载失败恢复 / 正常回滚演练

> 在隔离库和受控实例上执行，演练前备份数据库；每一步记录实例观测、发布序号、事件与脱敏结果。

**4.1 加载失败与重试（A26）**

1. 当前一致基线为 A，确认发布 B（更高序号）。在隔离环境模拟加载失败，使唯一网关保持 A 或离线；刷新回执应显示 `partial`（或 `unverified`）并逐实例展示实际/期望版本，最后一致基线仍为 A。
2. 确认普通新候选确认与正常回滚均被冻结（部分生效/未知期间接口返回 409），不得继续叠加发布。
3. 先调用 `POST /api/admin/platform/releases/{B_seq}/retry` 重试同一 B，核对不会创建第二条发布记录；若 `default` 重连并达到 B，回执全齐后转 `active`。
4. 若 B 仍无法完成，执行失败恢复：管理员明确确认原因，仅允许针对**当前失败发布**恢复其**直接前序 A**；恢复接口校验 A 清单完整性/摘要、前序关系、固定目标成员、实例处于 A 或 B（第三版本拒绝）、端点与凭据可用且未撤销：
   ```bash
   curl -sS -b "$COOKIE" -H 'Content-Type: application/json' \
     -d '{"confirmed":true,"reason":"default 回执不齐，恢复前序 A","actor":"admin"}' \
     "$BASE/api/admin/platform/releases/<B_seq>/recover"
   ```
   恢复产生**更高序号**的新恢复发布（内容摘要回到 A，状态 `recovering`），不得伪造一致基线。网关确认恢复序号与 A 摘要后才变为 `active`；离线/未知实例保持待核实，不得在未知版本上强制执行。迟到 B 指令与旧回执不得改变恢复结果（网关注册表拒绝旧序号/前置摘要不匹配配置）。恢复期间重启管理端后，状态与确认记录应仍可查。
5. 越界防护：尝试指定任意旧清单、篡改直接前序、切换目标成员、注入第三版本或已撤销凭据，恢复/兼容检查必须拒绝并保留实际状态、错误原因与人工恢复所需脱敏信息。

**4.2 正常回滚（A16）**

1. 仅在当前版本由唯一网关确认 `active` 时，从历史不可变发布清单发起回滚候选：
   ```bash
   curl -sS -b "$COOKIE" -X POST "$BASE/api/admin/platform/releases/<目标历史seq>/rollback-candidate"
   ```
   返回新候选（历史清单内容摘要 + 当前基线）；依赖已不可用（旧端点不可达/凭据已撤销/工具修订缺失/构建不兼容）时阻塞。
2. 回滚候选必须重新走冻结评测（A/B 证据）→ 主动确认 → 新发布序号 → 单网关回执，保留旧历史；不得直接改回活动清单。若网关未确认目标版本，走 4.1 的恢复流程并保持冻结。
3. 凭据撤销：`POST /api/admin/platform/connections/{id}/revoke` 后，旧凭据不可通过编辑或回滚恢复为可用；在途请求也会被拒绝。

**4.3 构建升级与凭据撤销同时发生**

1. 升级前核对所有原目标已确认当前序号，保存当前清单、构建号、各实例回执和撤销水位。如仍有待确认发布，先按 4.1 处理。新旧网关混部、实例缺失、内容偏差或发布证据不完整期间暂停确认。统一所有原目标的二进制版本，重新拉取并核对回执。可回退到支持当前撤销机制的原构建，保留撤销历史和网关检查点。
2. 首发前的空初始版本由管理端保存。跨构建对齐要求初始内容一致，首发允许已核验的同内容旧构建摘要。若旧版管理端已对齐但未保存前驱，先等待各网关重新拉取初始投影。若首发已发生且旧热实例拒收，先核对管理端发布链和撤销水位，再逐台重启受影响的网关并重试发布，核对全部回执。
3. 对已有生效版本，纯构建变化时核对发布详情的 `liveHealth.availableBuild`，通过 `POST /api/admin/platform/releases/{seq}/confirm-build/{build}` 确认。该操作生成新序号，等待每个实例回执。任何实例未安装同一内容、同一新构建时禁止确认。
4. 若同时撤销凭据，核对 `liveHealth.recoveryBuild` 和实际部署构建。该字段要求所有原实例证明相同原版本及剔除已撤销来源后的摘要。用 `POST /api/admin/platform/connections/{id}/rotate` 创建替换草稿，候选的 `changes` 指定 `recoveryBuild`、`connections` 和受影响的 `skills`。将隔离评测器切换至目标构建，在该构建上比较去撤销基线和新候选。重新运行单技能及全量评测，按第 3 步主动确认。确认记录中核对 `credential_recovery` 的前后构建、原始及降级摘要、批次、目标与撤销水位。
5. 若普通变更或纯构建变更已产生 #2，且全员确认前 #1 和 #2 共用的连接均被撤销，保留 #1 为生效基线。等待全部原实例拉取 #2，并核对每条回执的序号、发布 ID、构建和降级摘要一致，原因为 `credential_revoked`。只有 #2 的 `liveHealth.recoveryBuild` 非空时才按第 4 项操作。以 #1 为 `baseReleaseSeq` 创建新候选，核对 `dependency` 中 `recoveryParentSeq`、`recoveryParentId`、`recoveryParentHash` 均指向 #2 后重新评测并确认。核对 #2 变为 `superseded` 且无激活时间，#3 的直接父版本为 #2，`credential_recovery` 记录的评测基线为 #1。全部实例确认 #3 前，生效记录仍应为 #1。不要强制激活 #2 或回退到已撤销的 #1。
6. 评测取消、冻结用例修订、证据缺失、候选依赖或撤销水位变化会使确认失败。核对现状后重新创建候选并评测。确认已成功但响应丢失时使用同一候选和幂等键重试，核对原序号。恢复后逐实例验证新序号、摘要和构建，并复测撤销前取得的租约仍不可用。

**4.4 连接历史与证据核验**

- 部署前按[检查点升级和备份恢复](../../../AutoVoiceServer/deploy/README.md#网关撤销与备份恢复)核实旧连接记录和独立撤销文件。先升级管理端，核对代理透传连接冻结响应头，再升级各网关。管理会话查看已启用列表时只返回掩码。网关使用服务令牌拉取运行视图。
- 新建和轮换查询串凭据时，在无查询参数的地址上使用 `query:key` 及独立 `env:` 或 `file:` 引用。不要将 URL 凭据、原值、引用内容或带认证信息的日志放入验收材料。
- 若替换命令产生的 #3 也在激活前被撤销，等待所有原实例上报 #3 的撤销状态，以 #1 为评测基线、#3 为直接父版本重做评测并确认 #4。缺一条回执、确认记录、冻结依赖或评测证据时停止推进。禁止把成员快照当作命令凭证，也不要改写已撤销修订。
- 仅提示词缓存或兼容设置与已激活清单不一致时，用显式发布重试恢复，核对草稿不变。缺损的发布历史需要从可信备份核验恢复，查询和重试不会生成缺失的历史批准。

### 第 5 步：设置页与归档

1. 在「设置」页分别查看/编辑业务提示词与聊天提示词：保存只产生候选（版本号、草案值、生效修订与有效值分别显示），不生效；候选需进入发布链并满足对应范围证据（聊天变更需聊天验证）。页面明确写出单人确认工作区说明。
2. 保留内容安全设置、设备证据读取（Android 联测）与运行状态/诊断入口可达；设备未采集时明确标记“未采集”，不得用文本模型结果证明端侧成功。
3. 归档本轮六页截图（P5 完成后）、任务 ID、候选/发布摘要、报告编号、失败点、恢复与回滚记录，并填写下方验收表。

## 2. 验收证据归档表格式

每个编号与子场景一行；一个编号内正反例均通过才可签收。实际结果只使用“通过 / 失败 / 阻塞 / 未执行”；每项必须能定位到请求、报告、数据库对照或实例记录。

| 编号与子场景 | 环境、构建和摘要 | 输入与预期 | 实测与次数 | 判定和缺陷 | 脱敏证据位置 |
|---|---|---|---|---|---|
| 待填写 | 待填写 | 待填写 | 待填写 | 未执行 | 待填写 |

归档标签必须区分：

| 标签 | 含义 |
|---|---|
| 真实模型 | 实际调用已授权业务模型，记录模型/参数、请求轮次、Token/费用（不可得写原因） |
| 真实只读 MCP | 实际访问已授权只读工具且通过受控 grant，记录来源/工具/参数摘要与外呼计数 |
| 固定回放 | 模型输出与工具返回来自冻结套件，零真实外呼；只证明组装/断言/协议，不证明真实模型增益 |
| 模拟 | 测试中模拟评测/回执/故障，不能作为 DEV 证据 |
| 缓存 | 命中既有缓存，标注缓存来源与命中时间 |
| 跳过 / 阻塞 | 未授权、预算不足、执行器不可用、设备未采集等；必须写明原因，不得填成通过 |

## 3. 敏感数据与权限边界（A27）

1. 使用合成可识别标记模拟密钥、授权头、会话令牌、手机号和精确位置，覆盖正常试跑、异常/超时、请求预览、历史报告、日志和导出；展示/持久化报告不得含原始敏感值。
2. 确认事件只保留非敏感标识（操作者、会话哈希前缀、时间、原因、报告集合摘要、前后摘要、目标实例）；不要粘贴 cookie、`X-Skill-Service-Token`、`Authorization` 原文或 `mcpUrl` 查询密钥。
3. 验证未登录请求、service token 访问 `/api/admin/platform/**`、跨范围真实读取、只读模式写入均被拒绝且供应商实际调用为 0；旧凭据撤销后回滚不得恢复权限。
4. 存档前再次检查截图/日志/导出：遮蔽定位坐标、门牌、手机号、密钥/令牌、原文中的个人标识；原始材料只保留在受控环境，交付脱敏副本。

## 4. A20 签收前检查清单

- [ ] 作者未参与实现，按本手册独立完成五步与发布/失败恢复/回滚，无需改库、手调隐藏接口或开发者提示。
- [ ] 能解释 W01 归属（目标技能）、G09 阻塞原因（关键退化/禁调用）、日期候选放行条件与全局提示词未生效原因。
- [ ] 六页截图、失败点、任务 ID、发布/恢复记录已归档；真实/固定回放/模拟/跳过分别标注。
- [ ] 设备未采集明确标记，不以文本结果证明端侧成功。
- [ ] 所有敏感性检查与权限拒绝项有脱敏证据；正式切换前所有适用检查通过，否则保持旧路径/关闭新写入口，不恢复旧直写旁路。

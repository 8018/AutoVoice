# 架构评估 · 保留运行主链，统一配置与证据

[返回产品需求与计划](README.md)

## 现状核对与取舍

| 代码证据（相对 AutoVoiceServer） | 风险 | 决策 |
|---|---|---|
| skill-manager-web/src/App.tsx 与 Studio.tsx 共用 React 应用，按 #studio 分支渲染 | 跨入口卸载导致报告消失，两个新建入口含义冲突 | 一个 App 外壳和登录态，路由承载技能、连接和批次 ID，分拆页面组件 |
| SqliteSkillStore.skills 保存服务地址、鉴权、scope、tools_json；StudioStore 另存 studio_drafts 和 studio_catalog | 同一名称对应不同职责，已启用与已发布混淆 | 旧 skills 映射为服务配置，草稿映射成技能修订。保留原始 ID 和映射，禁止按名称合并 |
| StudioStore.importTools 以整个服务清单为版本，resolve 按暴露名去重 | 服务新增无关工具也可能令绑定失效，同名不同源冲突 | 工具独立版本化，绑定锁定工具修订。共享引用只声明一次，同名冲突显示双方来源 |
| StudioController.evaluate 的 before 排除当前草稿，after 取全部草稿 | 没有线上版本基线，修改技能被当成新增，未保存的线上能力缺席 | 由指定环境实际生效的清单生成 A，B 只含本次差异。无法取得基线则明确阻止发布级评测 |
| StudioRunner 使用 DeepSeekLlmProvider、固定 ToolExecutor；BusinessBackendConfig 使用内置工具与 McpSkillRegistry | 模型循环可复用，但测试缺导航门面、生产工具策略、历史和定位 | 提取共享的请求组装与执行入口，按模式替换最后一层工具传输。避免为每种业务各写一套调度 |
| Studio.tsx 在浏览器顺序发请求，StudioRunner 有服务端计时和 llm_phase | 刷新丢失报告，浏览器时间含管理请求，无法直接衡量车端 | 服务端持久化、任务租约、分段事件与工作台/网关/车机三类时钟 |

## 目标结构

```mermaid
flowchart TB
 UI[技能管理平台] --> SM[现有 skill-manager]
 SM --> V[技能与工具版本库]
 SM --> E[评测任务与报告库]
 V --> C[共享配置编译器]
 C --> G[生产网关有效快照]
 C --> W[隔离评测实例快照]
 G --> R[共享请求组装与 AgentLoop]
 W --> R
 R --> P[按环境和执行模式校验]
 P --> F[固定返回]
 P --> M[获准只读 MCP]
 P --> I[仅捕获动作意图]
 W --> E
 G --> T[原有遥测]
 T -.只读关联.-> E
```

图中共用代码由各进程单独实例化。生产运行仍走原业务动作准入和设备链路，图中三个执行出口仅描述评测分支。保留现有管理服务、SQLite、网关与鉴权。独立评测实例复用 app 构建，不另做一套 LLM 客户端。首期单机使用独立评测库，观察锁等待、数据量及并发后再决定是否换存储。

### 单一事实来源

- Skill → SkillRevision → Binding → ToolRevision → Tool → McpService。技能可不绑定工具。服务连接保存受控地址及凭据引用，ToolRevision 保存 schema、描述和执行策略。权限由服务端判定，不从规则文本取得。注册表对共享工具保留引用集合，实际调用不能直接归因于某个技能。
- Manifest 冻结系统词、技能与工具修订、内置策略版本、模型配置和构建版本。记录 expectedRelease、activeRelease 与实例回执，不能以数据库最新记录代替运行态。全域回归先列出内置与已配置能力，chat 独立标未纳入。旧版未拆出的内置规则显示「代码管理」。
- SuiteRevision 关联需求、用例、前置上下文、断言和数据版本。Run → Attempt → Event。固定保存 runId、caseId、修订、重复序号、A/B、轮次、spanId、parentSpanId、toolCallId。断言与样本不提前进入模型输入。测试明细先脱敏再落盘，权限、保留期与导出留痕独立于线上统计。
- 旧 /api/skills 服务契约继续供旧连接和网关使用。新 /api/admin/skills、/api/admin/tools、/api/admin/evaluations、/api/admin/releases 以管理员会话访问，运行清单只读接口使用独立服务身份。写入带基础修订与幂等键，过期返回 409。评测端以事件序号增量恢复，重试创建新尝试。

### 计时与质量语义

客户端用单调时钟测本端起终点，跨设备只通过关联 ID 对齐，禁止相减两台机器的时间。保留每段开始偏移、耗时、是否并发、状态和结束原因。总耗时按真实起止直接测量，不把重叠阶段相加。llm_phase 的 deadline 是超时标记。服务端任务排队、模型排队、模型请求、检索/工具、回填、结果生成、管理响应分别标记，不能把浏览器与服务端的差值直接标成网络耗时。

导航分「文本请求→首个信号」「文本请求→最终候选回复」「用户说完→候选可见或首播」「用户确认→地图确认启动」。多轮另外显示任务经过时间与用户等待时间，不能用第一轮返回代表已起导航。应用仅发出启动请求时显示已发起，缺少可信外部回执则终点未采集。对比按同一链路、同一终点、同一版本条件和同一批输入配对。质量失败与性能超预算分别统计，超时不能当作快速成功。样本少于 20 时标注 P95 局限。

### 迁移与故障处理

1. 备份并只读盘点。按旧主键和修订幂等导入，鉴权边界不同的服务不按 URL 合并。旧的管理描述不能自动提升为模型指令。验收清单核对 dev 现有 3 连接、4 草稿、17 用例并动态检查切换前增量。
2. 双读比对，不做双写。迁移时从旧格式生成清单，在影子路径对比 Prompt、工具、权限和路由，不重复外呼。差异必须能追溯到具体字段。旧接口仍为主写。
3. dev 切换写入后，旧编辑路径转新对象，旧 API 保留兼容读。版本不兼容时拒绝降级写入。审核后事务切换目标清单，实例装载完整后原子替换，旧请求持有原快照。
4. 评测实例离线、快照不一致、依赖失效、证据缺页各自上报。回滚按历史清单重新发布并逐实例核对；历史工具端点已失效时标明不可回滚原因，不盲目恢复整库覆盖新草稿。

### 2026-12-15 已实现的运行方式

本次覆盖业务域 `llm` 的工具装配、运行快照、隔离评测、审核和回执。chat、车端执行和全量 V2 存储迁移不在此范围。管理端使用现有 SQLite 中的独立评测表，冻结用例集和报告与审核记录通过编号关联。部署前备份管理库。下表中的地址均为服务根地址，密钥由部署环境注入。

| 进程 | 配置 | 生效条件 |
|---|---|---|
| 网关 `app.jar` | 默认 `AUTOVOICE_RUN_MODE=gateway`，设置 `SKILL_MANAGER_URL`、`SKILL_SERVICE_TOKEN`、`AUTOVOICE_INSTANCE_ID` | 多实例须分配稳定且唯一的 ID。仅有一台时可沿用 `default` |
| 管理端 `skill-manager.jar` | 保留 `SKILL_MANAGER_ADMIN_TOKEN`、`SKILL_SERVICE_TOKEN`、`SKILL_MANAGER_DB`、`SKILL_MANAGER_GATEWAY_WEBHOOK_URL`。多实例另设 `SKILL_RUNTIME_INSTANCES=east=http://gw-east:8080,west=http://gw-west:8080` | 未列出实例时按现有 webhook 根地址核对单台。配置目标实例清单不会扩展原 webhook 的推送范围，其余网关须通过已有刷新或轮询装载变更 |
| 管理端评测客户端 | `AUTOVOICE_EVALUATION_URL` 指向隔离进程，`AUTOVOICE_EVALUATION_TOKEN` 为单独生成的服务凭据。单技能实验沿用 `SKILL_EVAL_DEEPSEEK_API_KEY` | 管理员会话访问 `/api/admin/runtime`、`/api/admin/capabilities`、`/api/admin/studio/**`。网关令牌无此权限 |
| 隔离评测进程 | 另起同一份 `app.jar`，设置 `AUTOVOICE_RUN_MODE=evaluation`、独立 `AUTOVOICE_PORT`、与管理端相同的 `AUTOVOICE_EVALUATION_TOKEN` | 固定回放无需模型密钥。获准模型实测另设 `AUTOVOICE_EVALUATION_MODEL_KEY`，可选 `AUTOVOICE_EVALUATION_MODEL_URL`。获准只读联调还需 `AUTOVOICE_EVALUATION_MANAGER_URL` 回指管理端 |

1. 先启动管理端和网关，再启动评测进程。限制内部接口到受信网络，跨主机使用受保护的传输通道。网关 `GET /api/internal/skills/runtime` 只接受服务令牌。评测进程的 `GET /api/internal/evaluations/health` 和 `POST /api/internal/evaluations/run` 只接受独立的 Bearer 凭据。相同构建以同一份 JAR 的 SHA-256 校验。类目录开发启动时可提供 `AUTOVOICE_BUILD_SHA`，未知版本禁止放行。
2. 在“发布”页核对所有实例。若网关版本、连接、提示词或绑定不一致，先恢复一致。规则评测只读 A 从全部目标网关核实，B 复用 A 的实际工具目录并按发布顺序替换目标规则。旧草稿比较、只读联调和网关观测均不计入放行报告。
3. 管理端从 `studio-regression.json` 加载十条最低回归要求。导入用例可以补充断言。提交和批准分别核对用例、工作区、报告内容摘要、评测器构建和目标实例。回滚也要重新评测。旧规则允许缺少新增正向文案，意图、调用次数、参数和禁调约束继续生效。审批写入后重新核对回执，数据库写入成功不能证明已全量生效。
4. 停用时先停止新评测，等在途请求结束，关闭隔离进程，再清除管理端评测地址和专用令牌并重启管理端。已发布规则保留，评测和审批停止放行。需要撤回规则时先恢复相同版本的评测进程并提交回滚审核。保留历史报告及原库，禁止通过整库覆盖回滚。

[带伞用例、回放结果与真实环境待验项](umbrella-acceptance.md)

# AUTOVOICE / 遥测 2.0 设计与实施文档

> 对账时依次核对 G2 黄金样本、机器契约和本地验收记录。原设计门槛、合成数据验证和实际环境验收分别记录。 参见 [G2 黄金样本与导出对账格式（工具实现备忘）](05-g2-fixtures.md)、[telemetry-schema.yaml](../../shared/telemetry/telemetry-schema.yaml)、[Telemetry 2.0 本地验收记录](../qa/telemetry-v2-acceptance.md)。

本目录存放 `AUTOVOICE / 遥测 2.0` 的产品重设计、数据架构、交互原型、分阶段实施方案与验收方案，供后续研发 Agent 与工程师直接承接实施。

## 文档索引（建议阅读顺序）

1. **[01-product-and-data-redesign.md](./01-product-and-data-redesign.md)**  
   数据工程师 × 产品经理双视角重设计：基于当前代码库的 6 项数据工程根因与 5 项产品盲区诊断、分层指标体系 v2、Bronze/Silver/Gold 架构思路与四大工作台设计。
2. **[02-architecture-implementation-acceptance.md](./02-architecture-implementation-acceptance.md)**  
   完整工程落地方案：统一契约（`shared/telemetry/telemetry-schema.yaml`）、双时钟与 Span 模型、SQLite WAL 分层 DDL、微批与增量物化引擎、API v2 与路径级 RBAC 鉴权、**M0–M4 分阶段实施方案**、以及 **G1–G5 验收门禁**（含 G2 黄金样本独立对账、安全红线、10 万轮并发压测 SLO 与双真机 E2E 清单）。
3. **[03-interactive-prototype.html](./03-interactive-prototype.html)**  
   可交互高保真前端原型（可直接在任意浏览器打开预览），完整演示总览驾驶舱、轮次检索与 6 泳道端云并行瀑布流、Live Tail 实时联调台、高德导航回源下钻及 Open/讯飞/版本对比视图。
4. **[04-implementation-contract.md](./04-implementation-contract.md)**
   实施期间落定的 v2 JSON API、RBAC 角色、SQLite 元数据列与 `TurnFactReducer` 精确规则，供服务端、前端与独立对账工具共同使用。

## 给后续开发 Agent 的实施约定

- 请遵循仓库 [分支与发布流程](../development-workflow.md)，当前分支为基于 `dev` 创建的 `codex/telemetry-v2`。
- 严格按 `02-architecture-implementation-acceptance.md` 中的 **M0 → M1 → M2 → M3 → M4** 顺序渐进推进，保持 `autovoice.telemetry.v2-enabled` 功能开关可灰度、可回退，且兼容旧客户端 `/api/telemetry/round` 与 `/api/telemetry/events` 上报。
- 每个阶段完成后必须运行对应自动化验证命令；全量合并前必须通过第三部分的 **G1–G5** 验收门禁。

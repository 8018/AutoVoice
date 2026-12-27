# AutoVoice 文档中心

[项目首页](../README.md) · [业务目录](04-features/README.md) · [历史归档](99-archive/README.md) · [路径对照](00-standards/document-map.md)

## 按工作阶段查找

[跨 Agent 工作区与换机](../.agents/skills/autovoice-workspaces/SKILL.md) · [独立评审](reviews/README.md) · [架构验收](architecture/README.md) · [交付记录](deliveries/README.md)

| 阶段 | 常用入口 |
|---|---|
| [开发规范](00-standards/README.md) | [分支与发布流程(dev 工作流)](development-workflow.md) · [测试覆盖率基线](test-coverage.md) · [AutoVoice GitHub CI 性能优化方案（2026-12-19）](superpowers/plans/2026-12-19-ci-optimization.md) |
| [产品需求](01-product/README.md) | [AUTOVOICE / 遥测 2.0 重设计方案](telemetry-v2/01-product-and-data-redesign.md) · [语音统计平台产品需求文档](specs/2026-12-13-voice-quality-prd.md) · [Skill 管理平台 · 01 产品需求](qa/skill-eval-01-prd.md) |
| [交互与原型](02-design/README.md) | [小麦 · 后台助手交互原型](assistant-preview.html) · [小麦后台助手与对话弹窗](background-assistant-design.md) · [Skill 管理平台 · 04 界面与交互设计](qa/skill-eval-04-ui-ux.md) |
| [架构与协议](03-architecture/README.md) | [当前架构入口](current-architecture.md) · [客户端通信、TTS 与业务边界](client-architecture-boundaries.md) · [对话事件顺序与采集资源归属](conversation-event-order.md) |
| [验收与交付](05-releases/README.md) | [生产回归场景清单](production-regression-scenarios.md) · [飞飞长文本上屏 · 节点验证与放行表](qa/long-text-typewriter-2026-12-15.md) · [导航统一验收手册](qa/navigation-unification-acceptance.md) |
| [部署与运维](06-operations/README.md) | [AutoVoice 周末 Demo 验收手册（Runbook）](runbook.md) · [AutoVoice 云端服务部署（生产: 47.94.4.204；dev: 8.153.153.77）](../AutoVoiceServer/deploy/README.md) · [恢复目标与故障场景(2026-09-12)](recovery-objectives.md) |

## 按业务查找

- [项目与交付](04-features/delivery/README.md)
- [客户端与音频](04-features/android/README.md)
- [对话与端云](04-features/dialogue/README.md)
- [网关与协议](04-features/gateway/README.md)
- [导航](04-features/navigation/README.md)
- [技能与工具](04-features/skills/README.md)
- [长文本与内容](04-features/long-text/README.md)
- [内容安全](04-features/safety/README.md)
- [遥测与质量](04-features/telemetry/README.md)
- [语义理解](04-features/nlu/README.md)

## 维护约定

- 新增需求、交互、原型、架构、实施或验收资料时同步更新对应业务入口。已有正文原位维护，避免同一规则出现多个版本。
- 正式资料随代码纳入 Git。实时任务进度留在本机看板。用例长期维护，实测报告注明提交、设备、环境与未执行项。
- 归档保留当时的结论和未完成项，不能据此推断当前已交付。工具引用的导航样本、机读契约与原型资源保持原路径。

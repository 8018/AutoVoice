# 开发规范

[返回文档中心](../README.md)

按阅读顺序排列。评审方案、代码实现和实测结果各自保留版本依据。

| 类别 | 阅读入口 | 仓库路径 |
|---|---|---|
| 配置与运维 | [分支与发布流程(dev 工作流)](../development-workflow.md) | `docs/development-workflow.md` |
| 验收与验证 | [测试覆盖率基线](../test-coverage.md) | `docs/test-coverage.md` |
| 实施计划 | [AutoVoice GitHub CI 性能优化方案（2026-12-19）](../superpowers/plans/2026-12-19-ci-optimization.md) | `docs/superpowers/plans/2026-12-19-ci-optimization.md` |
| 实施计划 | [AutoVoice 架构审查与整改计划](../architecture-hardening-plan.md) | `docs/architecture-hardening-plan.md` |

## 历史引用核对结果

在文档归类提交 a16471df 上，15 份文档中有 124 处未定位的相对引用，按来源文档与目标链接去重。以下记录按该基准统计。

| 处理方式 | 引用数 | 复核依据 |
|---|---:|---|
| 历史源码 | 15 | 按原文提交固定到 GitHub 源码。对同一提交中已经迁移的类，按唯一文件名核实模块。 |
| 归档快照 | 4 | 恢复两份导航文档、两份 Java 验收源码的只读副本，保留原提交及路径。 |
| [本地留存](../99-archive/references/local-evidence.md) | 105 | 102 个目标，覆盖 694 个不同文件。原件保留在受控备份，索引记录定位方式及检验信息。 |
| 历史资料缺失 | 0 | 本批全部找到对应来源。若原件和历史版本均无法定位，保留原路径并标记“历史资料缺失”。 |

本次检查不代表设备或线上复验。GitHub 链接需要仓库访问权限，本机备份不会随克隆分发。

| 来源 | 历史源码 | 归档快照 | 本地留存 |
|---|---:|---:|---:|
| [2026-11-21 打断时序与导航启动修复](../99-archive/navigation-interruption-execution-2026-11-21.md) | 0 | 0 | 9 |
| [Open 系统 AEC／RNNoise／WebRTC VAD 开发验证（2026-11-20）](../99-archive/navigation-open-system-aec-2026-11-20.md) | 0 | 0 | 7 |
| [到访目的与明确广场身份修复](../99-archive/navigation-visit-purpose-2026-11-22.md) | 0 | 0 | 5 |
| [讯飞授权与高德 Android Key 验证（2026-11-21）](../99-archive/navigation-wake-amap-2026-11-21.md) | 0 | 0 | 11 |
| [Windows SenseVoice 真机验收（2026-11-14）](../99-archive/navigation-windows-sensevoice-acceptance-2026-11-14.md) | 0 | 0 | 21 |
| [第三阶段审核回归与真实模型切换](../99-archive/qa/content-safety-phase3-2026-12-16.md) | 0 | 1 | 0 |
| [普通业务内容审核上线前验收](../99-archive/qa/content-safety-preflight-2026-12-16.md) | 0 | 1 | 0 |
| [DM 设计审查的隔离诊断](../99-archive/qa/navigation-dm-review-runs/20261202/README.md) | 0 | 0 | 4 |
| [导航剩余能力测试规格与绑定计划](../99-archive/superpowers/plans/2026-11-25-navigation-remaining-test-spec.md) | 0 | 1 | 0 |
| [DialogueState 评估与演进方案](../dialogue-state-review-2026-09-29.md) | 1 | 0 | 0 |
| [AutoVoice 端云对话管理设计与落地规划](../edge-cloud-dialogue-implementation-plan.md) | 11 | 0 | 0 |
| [导航先测试后开发：需求与架构验收用例](../navigation-test-first-plan.md) | 0 | 0 | 1 |
| [AutoVoice 语音架构执行计划](../superpowers/plans/2026-12-03-voice-engine-dm-business.md) | 0 | 1 | 44 |
| [DM 状态机审查、上下文管理与模块边界设计](../superpowers/specs/2026-12-02-dm-context-boundaries-design.md) | 0 | 0 | 3 |
| [TTS、语音引擎与语音业务三模块详细设计](../voice-engine-business-split-design.md) | 3 | 0 | 0 |

# 历史归档

[文档中心](../README.md) · [原路径与主文对照](../00-standards/document-map.md)

本区记录历史设计、计划与测试基线。日期、状态和命令按当时环境理解。归档不表示任务已完成，缺少复测证据的项目仍需独立验收。导航搜索证据因基准引用原位保存。

## 项目与交付

- [AutoVoice 集成验收记录（headless）— 2026-08-08](ACCEPTANCE.md) · 99-archive
- [架构评估与修改步骤（2026-09-10 修订版）](architecture-review-2026-09-10.md) · 99-archive
- [当前架构复评：导航任务 DM 与端云上下文](architecture-review-2026-09-22.md) · 99-archive
- [项目架构复评：模块边界、运行时一致性与生产准备](architecture-review-2026-09-27.md) · 99-archive
- [D07 动作执行边界设计提案(2026-09-12)](d07-action-execution-design.md) · 99-archive
- [D16 验收记录(实测登记)](d16-verification-log.md) · 99-archive
- [AutoVoice 生产系统架构评估](production-architecture-review-2026-09-11.md) · 99-archive
- [AutoVoice 语音引擎框架设计 —— 周末 Demo 里程碑](specs/2026-08-08-autovoice-demo-design.md) · specs
- [AutoVoice 周末 Demo 实现计划](superpowers/plans/2026-08-08-autovoice-demo.md) · plans
- [dev 架构复评：短时语音交互与动作执行精简方案](voice-interaction-simplification-review-2026-09-13.md) · 99-archive

## 客户端与音频

- [Engine 门面真机验收](qa/engine-facade-device-20261207.md) · qa
- [2026-11-22 Open 包原生依赖补装](qa/navigation-asr-runs/20261122-native-packaging/README.md) · 20261122-native-packaging
- [组件初始化上报 Implementation Plan](superpowers/plans/2026-11-08-component-initialization-reporting.md) · plans
- [端侧开放语音渠道 Implementation Plan](superpowers/plans/2026-11-08-open-speech-channel.md) · plans
- [Capture/render timing and echo interruption repair](superpowers/plans/2026-11-14-capture-render-echo-fix.md) · plans
- [Open system AEC with WebRTC VAD](superpowers/plans/2026-11-20-open-system-aec.md) · plans

## 对话与端云

- [对话状态、语义仲裁与延时聆听设计](dialog-state-and-follow-up-listening.md) · 99-archive
- [统一上下文与导航行程编辑 V2 本地验收](qa/2026-12-16-v2-local-acceptance.md) · qa
- [DM 设计审查的隔离诊断](qa/navigation-dm-review-runs/20261202/README.md) · 20261202

## 导航

- [定位与机场搜索质量改进](location-search-quality.md) · 99-archive
- [导航按用例补齐：2026-11-22](navigation-completion-2026-11-22.md) · 99-archive
- [导航模型到地图调用的诊断记录](navigation-diagnostics-2026-11-22.md) · 99-archive
- [2026-11-21 打断时序与导航启动修复](navigation-interruption-execution-2026-11-21.md) · 99-archive
- [请求位置缓存与云端规划上下文（2026-11-21）](navigation-location-context-2026-11-21.md) · 99-archive
- [模型循环与导航提示词审查](navigation-model-loop-review-2026-11-21.md) · 99-archive
- [已失败请求停留在“理解中”的修复](navigation-online-failure-2026-11-22.md) · 99-archive
- [Open 系统 AEC／RNNoise／WebRTC VAD 开发验证（2026-11-20）](navigation-open-system-aec-2026-11-20.md) · 99-archive
- [导航云端规划优化与验收（2026-11-21）](navigation-planning-latency-2026-11-21.md) · 99-archive
- [到访目的与明确广场身份修复](navigation-visit-purpose-2026-11-22.md) · 99-archive
- [讯飞授权与高德 Android Key 验证（2026-11-21）](navigation-wake-amap-2026-11-21.md) · 99-archive
- [Windows SenseVoice 真机验收（2026-11-14）](navigation-windows-sensevoice-acceptance-2026-11-14.md) · 99-archive
- [行中修改草稿 v1 证据范围](qa/navigation-completion-runs/20261122-active-edit/evidence-scope.md) · 20261122-active-edit
- [行中修改独立预览 v1](qa/navigation-completion-runs/20261122-independent-edit/README.md) · 20261122-independent-edit
- [F04 证据判定](qa/navigation-completion-runs/20261122-stop-confirmation/evidence-scope.md) · 20261122-stop-confirmation
- [2026-11-23 模拟器自测与导航恢复](qa/navigation-completion-runs/20261123-emulator-recovery/README.md) · 20261123-emulator-recovery
- [云端任务采用存储基础 v1](qa/navigation-completion-runs/20261124-business-adoption/README.md) · 20261124-business-adoption
- [模拟器外部GPS进度诊断](qa/navigation-completion-runs/20261124-progress-diagnosis/README.md) · 20261124-progress-diagnosis
- [DeepSeek 搜索接入：实现与未通过项](../qa/navigation-completion-runs/20261125-deepseek-search/README.md) · 20261125-deepseek-search
- [搜索替换审查与修复](../qa/navigation-completion-runs/20261125-deepseek-search/review-summary.md) · 20261125-deepseek-search
- [通用业务对话运行时：实现及当前验收](qa/navigation-completion-runs/20261125-dialogue-runtime/README.md) · 20261125-dialogue-runtime
- [独立审查记录](qa/navigation-completion-runs/20261125-dialogue-runtime/review-summary.md) · 20261125-dialogue-runtime
- [类型化业务对话传输 v1](qa/navigation-completion-runs/20261125-dialogue-wire/README.md) · 20261125-dialogue-wire
- [A07/A08 属性证据与日常高德恢复（2026-12-01）](qa/navigation-completion-runs/20261201-attribute-evidence/README.md) · 20261201-attribute-evidence
- [E01 成对估算证据采用（2026-12-01）](qa/navigation-completion-runs/20261201-detour-evidence/README.md) · 20261201-detour-evidence
- [H02–H04 补能计算软件层（2026-12-01）](qa/navigation-completion-runs/20261201-energy-kernel/README.md) · 20261201-energy-kernel
- [十二月额度恢复补测](qa/navigation-completion-runs/20261201-quota-recovery/README.md) · 20261201-quota-recovery
- [语音增删重排草稿：实现与验证](qa/navigation-completion-runs/20261201-voice-edit/README.md) · 20261201-voice-edit
- [显式确认行中修改（2026-12-02）](qa/navigation-completion-runs/20261202-active-commit/README.md) · 20261202-active-commit
- [动态属性选择时重新核验（2026-12-02）](qa/navigation-completion-runs/20261202-attribute-execution/README.md) · 20261202-attribute-execution
- [经过途经点后的剩余行程（2026-12-02）](qa/navigation-completion-runs/20261202-remaining-waypoints/README.md) · 20261202-remaining-waypoints
- [回云重新核验执行协议（2026-12-02）](qa/navigation-completion-runs/20261202-revalidated-execution/README.md) · 20261202-revalidated-execution
- [异步导航启动授权（2026-12-02 开始，12-03 收口）](qa/navigation-completion-runs/20261202-start-authorization/README.md) · 20261202-start-authorization
- [动态地点条件省略式修订（2026-12-03）](qa/navigation-completion-runs/20261203-attribute-revision/README.md) · 20261203-attribute-revision
- [补能来源重核与实际业务装配（2026-12-03）](qa/navigation-completion-runs/20261203-charging-execution/README.md) · 20261203-charging-execution
- [有序行程协议与设备执行（2026-12-03）](qa/navigation-completion-runs/20261203-ordered-command/README.md) · 20261203-ordered-command
- [Location context and navigation model review](superpowers/plans/2026-11-21-location-context.md) · plans
- [Navigation execution and interruption repair](superpowers/plans/2026-11-21-navigation-interruption-repair.md) · plans
- [Navigation planning latency implementation plan](superpowers/plans/2026-11-21-navigation-planning-latency.md) · plans
- [导航缺口逐批实现](superpowers/plans/2026-11-22-navigation-completion.md) · plans
- [Navigation diagnostics implementation plan](superpowers/plans/2026-11-22-navigation-diagnostics.md) · plans
- [Named destinations and visit purposes](superpowers/plans/2026-11-22-navigation-visit-purpose.md) · plans
- [Online failure convergence implementation plan](superpowers/plans/2026-11-22-online-failure-convergence.md) · plans
- [DeepSeek 地点搜索替换与验证计划](superpowers/plans/2026-11-25-deepseek-place-search.md) · plans
- [导航剩余能力测试规格与绑定计划](superpowers/plans/2026-11-25-navigation-remaining-test-spec.md) · plans
- [A07/A08 属性证据与只读候选](superpowers/plans/2026-12-01-navigation-attribute-evidence.md) · plans
- [E01：绕行估算证据与实际状态采用](superpowers/plans/2026-12-01-navigation-detour-evidence.md) · plans
- [H02–H04：可信补能输入与规划内核](superpowers/plans/2026-12-01-navigation-energy-kernel.md) · plans
- [语音增删重排修改草稿实施计划](superpowers/plans/2026-12-01-navigation-voice-edit.md) · plans

## 技能与工具

- [Dev 日期查询 · 真实模型验证记录](qa/skill-eval-dev-results-2026-12-13.md) · qa
- [Skill 平台 V1 收尾验收记录](qa/skill-platform-v1/closeout-2026-12-17.md) · skill-platform-v1
- [技能工作台首版验证](qa/skill-studio-dev.md) · qa
- [Skill 管理平台 + MCP Host 实现计划](superpowers/plans/2026-08-13-skill-mcp-platform.md) · plans

## 内容安全

- [端云内容审核首版本地验收记录](qa/content-safety-2026-12-16.md) · qa
- [content-safety-cohost-2026-12-16.json](qa/content-safety-cohost-2026-12-16.json) · qa
- [经典链路审核与 2 核 2 GiB 同机验收](qa/content-safety-cohost-2026-12-16.md) · qa
- [12 月 16 日晚 dev 内容审核验收](qa/content-safety-dev-evening-2026-12-16.md) · qa
- [第二阶段内容审核实施与验收](qa/content-safety-phase2-2026-12-16.md) · qa
- [第三阶段审核回归与真实模型切换](qa/content-safety-phase3-2026-12-16.md) · qa
- [普通业务内容审核上线前验收](qa/content-safety-preflight-2026-12-16.md) · qa
- [content-safety-routing-2026-12-16.json](qa/content-safety-routing-2026-12-16.json) · qa
- [固定命令免审与长文复测](qa/content-safety-routing-2026-12-16.md) · qa
- [content-safety-stream-exit-2026-12-16.json](qa/content-safety-stream-exit-2026-12-16.json) · qa
- [网关延迟拆解与攻略流式退出](qa/content-safety-stream-exit-2026-12-16.md) · qa
- [content-safety-tiny-2026-12-16.json](qa/content-safety-tiny-2026-12-16.json) · qa
- [轻量审核模型训练和 2 核 2 GiB 压测](qa/content-safety-tiny-2026-12-16.md) · qa

## 遥测与质量

- [语音统计平台首版本地验收](qa/voice-quality-acceptance.md) · qa
- [链路数据平台（Telemetry Platform）实现计划](superpowers/plans/2026-08-12-telemetry-platform.md) · plans

## 合并来源

- [D16 执行清单(可操作版,2026-09-12)](../d16-execution-runbook.md) ← [D16 验收执行清单(2026-09-12)](sources/d16-acceptance-plan.md)
- [分支与发布流程(dev 工作流)](../development-workflow.md) ← [Dev 分支工作流与 dev 云环境设计(2026-09-11)](sources/superpowers/specs/2026-09-11-dev-branch-workflow-design.md)
- [客户端通信、TTS 与业务边界](../client-architecture-boundaries.md) ← [播放生命周期提取（第二阶段）](sources/playback-coordinator.md)、[录音生命周期提取（第三阶段）](sources/recording-coordinator.md)、[生产装配提取（第五阶段）](sources/voice-engine-factory.md)、[对话控制器提取（第四阶段）](sources/conversation-controller.md)
- [当前架构入口](../current-architecture.md) ← [AutoVoice](sources/实现方式.md)
- [对话事件顺序与采集资源归属](../conversation-event-order.md) ← [端云仲裁消息流水线](sources/arbitration-message-pipeline.md)、[端云轮次准入与输出分层](sources/cross-tier-turn-admission.md)
- [网关关闭资源清理](../gateway-shutdown.md) ← [网关适配提取：第一阶段](sources/gateway-adapter-extraction.md)
- [剩余导航能力审计（更新至2026-12-03）](../navigation-remaining-blockers-2026-12-01.md) ← [导航续作交接（2026-12-03）](sources/handoff/2026-12-03-navigation-software-progress.md)
- [导航统一验收手册](../qa/navigation-unification-acceptance.md) ← [导航验收测试用例 v2](../navigation-test-cases.md)、[导航先测试后开发：需求与架构验收用例](../navigation-test-first-plan.md)
- [导航合并设计 · 一份行程，一个执行决定](../superpowers/specs/2026-12-15-navigation-unification-design.md) ← [高德 MCP 模糊导航方案（探索结论 + 落地设计）](sources/superpowers/specs/2026-08-15-amap-mcp-fuzzy-navigation-design.md)、[AutoVoice 导航二轮候选选择设计](sources/superpowers/specs/2026-08-27-navigation-second-turn-design.md)
- [Skill 管理平台 · 01 产品需求](../qa/skill-eval-01-prd.md) ← [Skill 草稿与文本评测提案](sources/qa/skill-text-evaluation.md)
- [行程攻略第一版](../travel-itinerary-v1.md) ← [城市旅游攻略调研与项目实施方案](sources/travel-itinerary-research-plan.md)
- [AUTOVOICE / 遥测 2.0 重设计方案](../telemetry-v2/01-product-and-data-redesign.md) ← [AutoVoice](sources/需求.md)

## 历史引用与证据

[核对记录](../00-standards/README.md) · [本地测试证据索引](references/local-evidence.md)

- [导航产品逐项清单](references/navigation-product-checklist.md) · [开源离线识别对比基准](references/navigation-open-asr-comparison.md)
- [模型切换验收源码](references/LocalModelSwitchTest.md) · [官方接口验收源码](references/DeepSeekAcceptanceTest.md)

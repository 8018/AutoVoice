# 统一上下文与行程编辑 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task.

**Goal** 按用户批准的 V2 方案，先让语音与文字共享输入时的上下文，再开放行中编辑。

**Architecture** 端侧拥有任务，服务端只消费冻结摘要。路线草稿与地图分离，确认前仅查询，执行后核对路径。

**Tech Stack** Kotlin、Java 21、WebSocket、高德 Android SDK。

**Spec** 会话中批准的《AutoVoice 多轮上下文与导航行程编辑架构设计 V2》。

## 一、上下文
- [x] 在 business/api 和 dm 定义只读 Provider、焦点、限长记忆和按 turnId 冻结的协调器。测试重复捕获、替换、超时和隔离。
- [x] 在 common 和 gateway 协商 turn_context_v1，用语音和文本传递相同摘要。测试旧端、非法数据与请求隔离。
- [x] 通过 SessionContext 将摘要传给模型。由 app 装配并记录采用后的反馈，验证输入和点击不会绑定新列表。

## 二、导航
- [x] 在 navigation-domain 测试并实现稳定站点身份、连续编辑、纠正、撤销、保留终点与四站限制。
- [x] 在 app 适配输入和搜索，草稿只读投影给 UI，明确确认才能提交。
- [x] 在 business 和地图适配器跟踪剩余行程，独立算路并验证改路结果。测试偏航、迟到、重复确认及不支持的地图。
- [x] 运行端云和协议回归，单列 SDK 与实车未测范围。

## 三、V2 分阶段核对与验收范围

以上勾选表示已接入对应模块。按阶段验收还需区分端侧测试、合成回放和真实地图回执。

| 阶段 | 本轮核对项 | 回归入口 |
| --- | --- | --- |
| P1 采纳与隔离 | 仲裁后锁定用户原话。迟到的流结束事件不覆盖新字幕，失败、拒绝和重复执行不写入成功历史 | VoiceBusinessServiceTest |
| P2 模型注入 | 在途但没有导航追问时，音频和明确的导航文本可获取 ACTIVE 及合法剩余站数。候选、地点和确认状态不随该摘要传入 | TurnContextTest |
| P3 领域编辑 | 移动站点和参照站都可能同名。按同一份操作前顺序追问并保留原操作 | TripEditorTest |
| P4 连续交互 | 按 V2 第 3.6 节原话依次删除、纠正、添加、移动、再删除和恢复。最终仅提交一次，终点仍是家 | InTripEditingTest |
| P4 任务切换 | 新目的地与常用地址均需询问是否放弃旧编辑。保留时恢复草稿，放弃时仍需独立确认替换路线 | NavigationDraftSwitchTest |
| P5 地图回执 | 延迟回调不能延长预览和确认时限。明确失败仅恢复仍属于同一行程的草稿，要求重新预览。结果未知不重试 | NavigationRuntimeTest |
| P6 回归 | 双变体单测、模块边界、Classic 和 Omni 合成网关回放分别执行。回放集覆盖已有协议场景，新增对话由上列测试覆盖 | NavigationWireReplayTest、shared/verify-navigation-replay.mjs |
| P7 实机 | 待连接具备高德 SDK 和定位能力的设备验证 | 见下方清单 |

[V2 逐项核对与本地性能样本](../../99-archive/qa/2026-12-16-v2-local-acceptance.md)

### 待实机核验

- [ ] 在导航回家途中添加、删除和重新排序，确认前原导航持续，确认后核对实际路径、剩余站点和终点。
- [ ] 预览后经过一个途经点或偏航，确认旧预览不能执行，重新查询后只显示剩余站点。
- [ ] 断网、切换音区、退出再唤醒，检查旧选择和确认失效、真实导航不受影响。
- [ ] 记录地图明确拒绝与结果未知两类回执，核对草稿恢复、重新预览和禁止自动重试。
- [ ] 测量设备上快照耗时 P95、上下文 UTF-8 字节数和模型增量 token 数，对照 V2 第八节目标。单元测试耗时不作为实车指标。

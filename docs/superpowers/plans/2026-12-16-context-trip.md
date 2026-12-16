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

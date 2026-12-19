# DM 设计审查的隔离诊断

> 本页的测试附件链接指向[本地证据索引](../../../references/local-evidence.md)，可查原始路径和校验信息。附件未随 Git 分发。

日期：2026-12-02。只审查与复现，没有生产修复或部署。

执行 `run-probe.ps1`，使用已缓存 Kotlin 2.0.20 编译器、JDK 21、coroutines 1.9.0 和 JUnit API 5.10.3；只读取外部工具链，编译产物写入仓库 `SDK/dm-audit-<timestamp>/`。不下载依赖，不使用旧 build/classes，不接设备或云端。

编译输入为当前 DialogueStateMachine、ConversationController、TurnAdmissionGate、TaskDialogueCoordinator 四个真实生产源文件、对应四个测试类及 DmAuditProbe.kt。

- 30 个现有普通 @Test 方法：直接反射调用通过。每个方法使用独立测试类实例；这四个类未使用扩展/生命周期 fixture。不是完整 Gradle/JUnit 引擎测试运行，也不是整个 voice-business 模块通过。
- DM-A01：活跃输入调用无 expected 的 onFollowUpExpired 后，输入准入已清空、turn 仍存在、onInputFinalized 返回 false。契约断言失败。
- DM-A02：onPendingVisible 观察者抛错后，状态已进入 LISTENING，后续 onState 未发布。契约断言失败。
- 本次退出码 **1**，表示两个补充契约失败，不能报告为验证通过或问题已修复。

证据：[原始输出](../../../references/local-evidence.md#ev-054)、[编译源码 SHA256](../../../references/local-evidence.md#ev-055)、[诊断代码](../../../references/local-evidence.md#ev-056)、[运行入口](../../../references/local-evidence.md#ev-057)。再次运行会生成新时间戳文件，保留本次记录。

这些是模块级诊断证据，不是新增功能的正式 acceptance catalogue。未来修复仍需按 AGENTS.md 将用例映射真实产品/架构条目，完成相应离线与 dev 全量门禁。本次未执行真机、云端完整基准或驾驶验收。

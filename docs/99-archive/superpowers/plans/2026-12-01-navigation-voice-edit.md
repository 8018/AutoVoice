# 语音增删重排修改草稿实施计划

执行：`superpowers:executing-plans`；沿用11月候选明确选择和草稿预览/确认策略。前置恢复批完整门禁已通过，证据`20261201-quota-recovery/full-gate.json`。

范围绑定既有 REM1-E02/E03/E04 十二项规格，实际入口为`NavigationRuntime.resolveVoiceCommand`，外部地图仅在仪器测试替换。已有按钮方法不代表语音入口完成。正常路径只能准备草稿，不能提交活动路线；SDK能力限制保留。

1. [x] 向实际 Runtime 仪器测试增加12项（各功能 normal/failure/boundary/multi-turn），构建同签名测试包安装模拟器，观察入口缺失的真实失败。
2. [x] 在 Runtime 增加严格表达解析：选择编号沿途点添加；名称唯一或编号删除途经点；完整明确顺序或编号移动。未知/重名/否定/越界/容量/终点保护明确回复。未识别一般导航句交回原入口。
3. [x] 捕获 active identity、edit revision、search operation；主线程执行前再核验。改变草稿只生成新版本，取消/重排/路线改变使旧闭包失效。语音与按钮不得重复添加。无变化操作不增加版本。
4. [x] 用既有真实 Session 保留原途经点顺序、目的地和坐标系，不自行创建另一套参考状态机。测试 fake SDK 的 start/stop/plan 计数，旧实际导航不动。
5. [x] 完整 Android JVM、模拟器 Runtime 与公开业务协议验证；扩展版本化目录与质量清单。APK身份和红绿日志保存新目录。
6. [x] 同一实际dev部署完整text/route/voice/dialogue/statistics门禁，短暂高德窗口并检查调用量，结束恢复DeepSeek。它证明回归，无真人语音、实时驾驶或SDK行中提交完成声明。

后续E01及其他能力须等待该批完整门禁通过。预算紧张时保留测试与未完成状态，不以删用例或改成安全拒绝凑通过。

最终新增15项Runtime和7项联网所有权用例；执行细节、独立失败记录、额外绿态回归及能力边界见本批README。没有开启SDK活动修改。

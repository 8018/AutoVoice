# 云端任务采用存储基础 v1

本批完成真实 `business-dialogue/BusinessTaskStore`，不再只有架构定义；它已打包进 dev，但尚未接入网关、语音后端或客户端，也没有发布 `business_dialogue_v1` 能力。不能将本批计作完整云端业务DM、补槽或导航执行交付。

## 实现及先测后改

- prepare只建立不可变待采用快照，ADOPT精确提交base→next；同base并发仅一胜，重复采用不推进版本。
- owner/session/连接代次隔离；重连清除旧代任务，迟到断线和关闭不影响新任务；CLOSE精确关闭，即使去重容量满也可完成。
- 任务绝对TTL、pending TTL、连接/任务/pending/event容量有界。已接纳回执保留至期限，BUSY代表事件未接纳，不静默淘汰去重记录。
- adopted快照不可变，关闭后清除槽位内容；诊断toString不包含槽位或连接身份。

17项初始测试在空实现上失败（`red.txt`、`red-assertions.txt`）；实现后通过。独立审查发现关闭任务的拒绝回执没有保留eventId，补充关闭/未知任务两项真实回归，19项中2项失败（`review-red.txt`），修复后全部通过。满容量时新ADOPT返回BUSY而非未记录的TASK_CLOSED；关闭操作本身仍不受容量阻挡，测试同时断言已关闭状态。审查复核无剩余发现。

用例对应DM01–04/07–08的**存储层子集**；`tools/qa/navigation-business-adoption-cases.mjs`的19个绑定与JUnit实际方法逐一核对，结果、分组和测试耗时见`module-cases.json`。它不是完整DM架构用例的全部证据；原future-business-dm定义保持未完成。业务清单v16保留v15及所有旧文本、语音和手工语料。

## 验证

| 层次 | 结果 | 证据 |
| --- | --- | --- |
| 全服务端omni构建/测试 | 732项通过，含新模块19项 | final-server-tests.txt、offline-summary.json；未改模块沿用Gradle有效缓存 |
| QA judge | 57项通过 | final-qa.txt |
| 模拟器实际NavigationRuntime + 受控地图端口 | 19+1项通过，52.768秒+1.835秒 | emulator-runtime.txt、emulator-same-process.txt |
| dev完整文本 | 53项，47功能+6边界，0失败；平均1299ms/P95 2354ms/最大3316ms | full-gate.json，保留各版本/场景拆分 |
| dev官方路线 | 3项通过 | full-gate.json |
| dev合成语音及关联 | 8项通过，按上传识别、TTS、故障后文本分别计时 | full-gate.json |
| dev只读统计 | 3项通过 | cloud-statistics.json |

本批未改Android生产代码、采集/端点/ASR/打断，不将上述模拟器Runtime测试算作真人或驾驶验收。两阶段进程强退测试已有上一批证据，本批没有重复运行。`emulator-apk-identity.json`核对安装包与本地包：目标`2b0acf3844bc65ec535a4cf267076fc0ef0c132679cd0e6dba97df635364c856`，测试`8fcad333b3d0f9b6db4fb7a606208e091ad440588a8e83293ea41fa8dc33f99b`。

实际dev release：`6a8cfcc477ccc75b59f6a2ab793ba2cf56081796`；gateway SHA256：`7619cab3ca129cdc35115d3af712534dedee34358827ed7a6401c3606f87b844`。工作树源指纹及逐文件身份见`dev-deployment-identity.json`。部署前后SHA均核对，保留旧release、TTS和skill-manager；未部署生产。

## 尚未交付

通用DM协议/能力交集、网关连接接线、固定输入上下文、两语音后端共享策略、端侧期待及采用入口、缺目的地补槽和执行回执仍需后续批次。当前导航仍使用原候选链路，遵守明确选择后执行。

外部GPS模式的模拟器进度、行中替换及供应方停止确认问题见相邻`20261124-progress-diagnosis`；没有把内置模拟导航成功当作生产GPS连续引导通过。真人语音及驾驶测试按用户要求未做。

# 通用业务对话运行时：实现及当前验收

截至 2026-11-25，本批实现已接通并部署 dev，但**最终完整云端门禁被高德当日检索配额阻断，不能标为整批完成**。用户要求完整门禁通过后才进入下一功能批，因此尚未开始余下导航功能的生产实现。

## 实际版本

- dev release：`4a4359b336ec0f5b1e7df1a0c96e26e6dffeddcb`。
- gateway SHA256：`cc0718ea5dd08904907acd1b4db743f3045f2db90a659ca9ce52a44e9f2ca792`。工作区包含既有未提交改动，源文件指纹见 `dev-deployment-identity.json`；未提交、重置或覆盖用户改动。
- 默认配置仍关闭；仅 dev 设置 `AUTOVOICE_BUSINESS_DIALOGUE_ENABLED=true`。网关服务、Android 消费者均具备能力且双方协商后才启用。生产环境未部署。
- 已安装模拟器 target SHA256：`694c717ffc6a03082969df014a8b72bcbaea9129bb0ec0f71d4d57b60168371d`；test SHA256：`96fdcdc8dcaa48e5b1fb0181e652e8a4d6ace0037e31698ab42802b11164948b`。已核对安装后的文件与本地包一致，见 `emulator-apk-identity.json`。

## 实现范围

服务端以真实 BusinessTaskStore 分离 draft、输出许可后的 stage 和客户端 adopt。固定输入上下文，提供独立有界事件通道、取消、断线代次、TTL、回执去重及冲突拒绝。Classic/Omni 使用同一业务服务。

简单导航支持“帮我导航→补充地点→展示候选→明确选择”。复杂活动、条件、多站和路线偏好保留既有规划路径。LOCAL_EXECUTE 不再要求多余的云端 EXECUTE；本地执行事实支持原 SELECT/CONFIRM 提议、已采用版本、乱序 ADOPT/SELECT/结果以及 UNKNOWN 到可信终态的单调更新。

Android 复用 TaskDialogueCoordinator 和原对话/播放状态机。已连接采用、冻结上下文、界面按钮、文本/语音入口、续听、事件提示、取消和断线。命令只由当前明确选择触发；执行编号包含业务任务、提议和命令身份。SDK 算路保持 UNKNOWN，实际 Started/明确失败才通过精确关联回填。播报中点击先安全结束旧输出；晚到的旧播放结束不能关闭新提示。

测试机票策略只位于测试源目录，验证另一领域的补槽、选择、确认和更正，不提供实际出票。

## 通过的证据

| 层级 | 结果 | 材料 |
| --- | --- | --- |
| 服务端全模块 | 878 项通过，无失败/跳过 | `server-full.txt`、`offline-summary.json` |
| Android JVM | 594 项通过，无失败/跳过 | `android-final.txt`、`runtime-verification.json` |
| QA 合约 | 58 项通过 | `qa-final.txt` |
| 双端解析/选择 | 55 条 wire 样例、27 条明确选择表达绑定真实 Java/Kotlin 模块 | shared fixtures 与模块日志；哈希见 `runtime-verification.json` |
| 模拟器业务网关 | 1 项通过：真实 dev 补槽、候选采用、第二项精确命令、重复拒绝及 UNKNOWN 回执 | `emulator-business-dialogue.txt` / `.json` |
| 模拟器导航运行时 | 原 20 项通过 | `emulator-runtime.txt` |
| 真实高德 SDK | 推荐路线、第二路线静音启动共 2 项通过 | `emulator-sdk-start.txt` |

本批存在真实 RED→GREEN：服务 draft/stage、provider 接入、网关协商/输入/控制事件/输出许可、Android 采用/锁反转/引擎接线/续听、SDK 回填、同交互多次执行编号，以及乱序执行回执。相关 `*-red.txt` 与后续日志保留。`ui-speaking-before-test-green.txt` 是新增断言落地前的旧测试运行，**不是 RED**；随后 `ui-speaking-engine-red.txt` 才记录实际失败。

模拟器新增仪器方法曾因返回类型不是 void 而无法初始化，保留 `emulator-business-initialization-failed.txt`；修复后实际运行通过。该测试的地图执行是记录端口，不能用它代替另列的真实 SDK 启动。

## 云端门禁及当前阻塞

同一实际部署版本的首轮原完整文本 **53/53**（47 功能、6 边界）、路线 **3/3**、公共合成语音及关联 **8/8**、只读统计 **3/3** 通过，材料保留在 `gate-first-attempt/` 及对应时间戳报告。新增业务协议随后 **9/9** 通过，见 `cloud-dialogue-fixture-recheck.txt`。

新增第二候选用例原写“北京博物馆”，按既有具体馆名规则正确返回无结果。已保留失败材料，将正例明确为“北京的博物馆”，并新增原具体馆名无结果的独立用例；候选数量、明确选择、精确第二项命令等标准不变。原 208 条表达和冻结基线未修改。

**最终五类门禁整体重跑失败**：高德检索返回 `USER_DAILY_QUERY_OVER_LIMIT`；文本 35 项因此失败，业务协议的地点查询也失败。路线、统计等独立通道状态分开保留。`provider-quota-diagnostic.json` 只含错误码计数，没有密钥、私有位置或原始日志。`full-gate.json` 明确 `latestGatePassed=false` / `blocked_external_provider`，早先通过材料不覆盖最新失败。

恢复检索服务额度后，需要对上述实际 revision 重跑完整门禁，确认所有通道通过，才能开始下一批生产实现。已请求用户处理外部额度；未增加付费额度、替换密钥或部署生产。

## 尚未完成

E02–E04 草稿增删重排语音入口、E01 可比绕行成本、H02–H04 可信能源输入及规划核心、A07/A08 属性证据契约、I04/I05 可信身份边界仍在连续任务清单中。当前仅可继续其测试规格整理，不能越过未通过的门禁直接开发。

真实车辆能源/兼容站点/实时状态、账户或说话人来源仍缺。行中修改实际提交、可靠 SDK 正常停止确认及外部 GPS 持续进度保持原阻塞结论。真人、扬声器/麦克风双讲和驾驶测试继续暂停。本批没有改本地 ASR 模型、解码器、音频前端或端点算法，不把业务续听测试冒充 ASR/打断验收。

# 行中修改独立预览 v1

有效最终证据在 `final/`：完整依赖检查、构建与源码身份、Runtime12方法、真实SDK1方法覆盖2场景、语音3方法，以及完整dev四门禁。`feature-summary.json`区分新增6领域/10运行时/2SDK场景与原15运行时、6草稿场景、29识别文件；设备整组耗时包含初始化与故意等待的12秒超时，不冒充云端或真人端到端延迟。

本批只开放草稿的独立路线预览。不会启动、停止或替换活动导航；当前仍不能应用修改。业务基准清单v13保留此前所有版本；文本v6/53、语音v4/8保持完整。真人/驾驶未运行。

## 保留失败及中间证据

- `runtime-red.txt`：真实Runtime原入口不能生成修改预览。
- `gps-red.txt`：初始GPS行程的标记未保存、GPS修改预览不能匹配草稿，两条均失败后修复。
- `provider-probe.*`：独立算路数字成功请求ID为0，不匹配调用ID，严格ID探针失败保留。
- `scoped-provider-probe.*`：使用每次调用独有监听器与目标路线核验，独立算路成功/失败均保留原路线进度；但实际`startNaviWithPath`在活动导航中返回false，替换探针失败，未计完成。此文件没有`passed=true`。
- `device-green.txt`名称来自初始尝试，内容并未通过；该组合运行被停止，不能按名称当作成功。`runtime-final.txt`、`runtime-progress-run.txt`、`runtime-watchdog.txt`、`runtime-steps-full.txt`也是失败/中断诊断，不能当最终验收。
- `uid-freeze.txt`为1，`process-freeze-events.txt`为frozen1：手机系统冻结了后台测试UID。不是通过放宽超时解决，采用每用例空白调试Activity保持前台并重跑。测试页面可覆盖锁屏但不解锁；不运行语音/定位/导航业务。临时保持唤醒设置已恢复0。
- `timeout-isolated.txt`和`runtime-pair.txt`单独/相邻测试通过只供定位，不能替代整组门槛。
- `final-host/`是较早的类级测试宿主尝试，设备整组仍未通过；该目录的云端结果仅为中间记录。仅`final/`的全部证据同时通过。

实际SDK预览使用公开注入位置并静音。身份匹配进度证明测试条件下原路线仍更新，不等于真实驾驶、锁屏后台或双讲验收。测试包带有单独保留的失败供应方探针；最终实际执行的是`adapterEditPreviewKeepsGuidanceOnBothFailureAndSuccess`，没有声称整套诊断探针全部成功。

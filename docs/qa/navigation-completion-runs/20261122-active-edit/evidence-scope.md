# 行中修改草稿 v1 证据范围

本批仅完成本地草稿，vendorSubmissionEnabled=false。E02–E05实际提交、失败后持续驾驶引导均未验收。真人和麦克风测试暂停。

## 有效最终证据

- `build-identity.json`：实际目标/测试APK哈希、脏工作树基线及本批6个源码哈希、业务112/app287离线结果；QA57见 `qa-final.txt`。
- `device-final.txt`：Android 7方法通过；`active-edit-final.json`为6个草稿组合场景，`runtime-final.json`为15个既有受控场景，均匹配最终APK。受控地图回调不等于实际道路验证。
- `draft-red.txt`：旧Runtime无法准备行中终点草稿；`stale-editor-red.txt`：旧入口覆盖草稿。均先失败再修复，没有删减原期望。
- `full-gate.json`：安装后完整dev文本53、路线3、合成语音及关联8、只读统计3通过；每版本/功能和各渠道延迟分别记录。实际部署f806d67fb3f9f10ec5a85273e134117a1bb508f0，客户端批次没有改变云端源码。

## SDK前置探针失败与排除项

- `provider-probe`：初次错误假设启动后的started标志必为true，未记录初始标志，不能据此归因于重算。
- `provider-baseline-probe`：补记初始started=false、readNaviInfo受理；失败重算保留path且read仍受理。有效重算回调ID0，不等于调用ID102。
- `provider-scoped-probe.txt`：系统终止后台进程，不记为通过，也不能仅凭此认定native崩溃。同名JSON实际为前一APK残留，**排除验收**。
- `provider-awake-probe.txt/json`：保持设备清醒后等待30秒，收到1个不匹配回调，无匹配终态，passed=false。失败重算errorCode6、失败请求可关联、旧path保留；这些静态检查不证明原行程继续驾驶引导。该探针使用第三批目标APK和当次探针测试APK，其哈希在JSON中，与最终草稿包分开记录。临时USB保持唤醒设置已恢复为0。

因此实际提交保持关闭。后续必须解决成功/失败终态的可信关联，并证明失败保留原引导，才能开放应用修改；不得把能力拒绝或本地状态标志当作E02–E05正常执行完成。官方接口参考：[AMapNavi](https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/com/amap/api/navi/AMapNavi.html)、[GPS导航回调](https://lbs.amap.com/api/android-navi-sdk/guide/navigation-map/gps-navi)。这次失败不证明SDK所有实现方式均不可行。

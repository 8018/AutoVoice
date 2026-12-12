# 2026-11-23 模拟器自测与导航恢复

本批完成的开发范围是 F05 的“上次目的地重新规划”、G08 的本地记录清除，以及完整云端门禁暴露的博物馆内部展馆误筛选修复。不是全部导航功能完成，也不是实机/真人/驾驶验收。

## 实现

- 只有精确匹配的 Started 才将终点及坐标系写入应用私有 no-backup 目录。只保留一个终点，不保存途经点、选择任务、命令、活动状态或语音。新启动替换旧终点。
- 重建 Runtime 或进程退出重启后，只显示上次终点。用户明确要求重新规划后取得当前定位，返回路线；明确选路后才请求启动。旧途经点不重放。
- 清除历史不停止活动导航，会使旧恢复闭包失效；正常删除及原子写被中断时遗留的临时副本都处理。损坏记录、未知版本、非法坐标、读写/删除失败明确收口，异常不携带私有内容。
- 云端指定上海博物馆时，内部“东馆青铜馆”不再作为一个独立分馆；候选耗尽也不能用它补位。旧文本、语音用例及两份冻结基线保持不变。

## 测试先行与结果

- 存储真实模块最初 7 项中 5 失败，修复后 7 通过。
- Runtime 新增 6 项全部功能性 RED，修复后扩展为 8 项通过。另两项分两次 instrumentation 运行，host 中间 force-stop，并断言进程 PID 不同：未正常 close 的启动记录仍可读取，新进程无自动定位/算路/启动动作。
- 审查发现初始化未发布 UI、临时副本未清理：分别补真实 Android RED 和真实文件 RED 后修复；真实文件 3 项通过。初次模拟器缺定位权限、编译失败、所有功能失败记录均保留，不计通过。
- 当前业务 125、app 290、服务端 713、QA 57 项全部通过。原 Runtime 12 方法通过 42.353 秒；本批 Runtime 8 方法通过 10.864 秒；进程种子/恢复分别 1.855 / 1.723 秒。它们是测试运行时间，不是语音响应或驾驶延迟。
- 真实高德 SDK 推荐/第二路线启动 2 项通过，35.821 秒。附加持续进度/独立预览探针在最初身份进度断言失败：8 秒内未见预期进度；没有执行到预览断言，不能计作预览成功。保留 `sdk-preview.txt` 及原始 JSON，不改门限、不以 started 标志代替进度。
- 首轮完整云端：文本 53 中 1 项失败（exact_museum-1），路线3/语音8/统计3通过。新增真实工具模块两项测试先2失败再2通过，已修复并部署 dev；最终四门禁全部通过：文本53（47功能/6边界）、路线3、合成语音及关联8、只读统计3；文本平均1476ms/P95 2803ms，分引入版本、场景及语音通道见 `full-gate.json`。

## 环境与可复查文件

Google 官方 Android 30 Google APIs x86_64 r16，WHPX，`libndk_translation.so` 转译 ARM64。镜像官方 SHA1 `6ae21030eaadc041078444d3798e4b399f3e787d`；完整环境见 `emulator-identity.json`。模拟器仅使用公开天安门/北京南站等坐标，测试静音，不调用麦克风。标准 SDK 通过本地 junction 只读引用，新镜像与 AVD 存在被 Git 忽略的 `SDK/emulator-setup/`。

- `build-identity.json`：源文件哈希、构建与云端实际部署身份、离线计数。
- `apk-identity.json`：Runtime/SDK 回归执行时目标及测试包身份与原生依赖校验。
- `process-death/apk-identity.json`、`installed-apk-identity.json`：只补进程测试后的测试包及模拟器实际安装身份；目标 APK 未变，测试 APK 版本单独记录。
- `feature-summary.json`：新旧组别各自结果、计时和未通过层次。
- `initial-cloud-gate/`：完整初轮失败门禁；新报告写入原有 timestamped benchmark-runs 系列目录。
- `dev-deployment-identity.json`：dev `94628d0e4ac8004ccc4cf792b91028464fdd35bf`，网关 SHA256 `615f67de10d405add399492ebd51a962a050e75bfc2d81b37968215f50a7bf2f`。大包上传断线时未激活；差异包在 incoming 重建后全包哈希匹配才激活。生产未部署。

运行现有模拟器：`powershell -File SDK/emulator-setup/start-emulator.ps1`（已有同名实例时无需重复启动）。测试命令记录在 `SDK/emulator-setup/run-tests.py`；固定 `emulator-5554`，不会选择实体手机。进程验证使用 `run-process-test.py` 的显式 `historyProcessDeathProbe=true` 参数，依次运行 seed 与 restore，中间 `adb -s emulator-5554 shell am force-stop com.autovoice.app.open`。这些本地工具与 SDK 不入库；正式测试代码在 Android 工程。

## 未完成项

E02–E05 实际行中替换仍未开放：现有高德独立路线在活动导航中载入被拒绝，当前模拟器也尚不能提供所需持续身份进度证据。F04 正常结束缺可信 SDK 完成回执；本地标志不能替代。H02–H04 缺真实车辆/站点数据，I04/I05 缺账户/驾驶员来源，完整通用云端业务 DM 迁移仍未完成。真实麦克风、打断、车辆行驶都未运行；这些限制不由模拟器控制器/启动测试覆盖。

# 异步导航启动授权（2026-12-02 开始，12-03 收口）

真实 App 的 Controller→Binding→CommandAdapter→Executor→Runtime 现传递当前任务/命令的实时授权。等待定位、异步算路结果、显式选路启动和行中修改提交均复查原期限、精确终点及撤销状态；未知检查按拒绝处理。回云来源证据的期限不能在手机等待期间失效后仍启动。授权仅为进程内回调，不接受模型 slots 赋权。

先有 Session/Executor、Binding/Adapter、真实 Android Runtime 的行为 RED，再实现。审查发现 LOCAL_EXECUTE 的中间 WAITING_CLOUD 阶段被误拒绝，已有五项真实 Binding 回归复现后修复；仍须精确 pendingExecution 身份，不放开普通等待。口头取消在等待执行结果时被忽略的问题也由真实 Binding 先 RED 后修复；取消撤权后继续流向物理导航命令路由，不把撤权当作可信停止回执。取消后的迟到回执不能复活旧业务。

Android 离线633、判定器59、API35模拟器完整Runtime60与两个独立进程恢复用例通过。实际安装target/test APK摘要在 emulator-installed-identity.json，与本批构建身份一致。本批没有改采集、识别、VAD或DSP，没有进行真人/驾驶测试；Runtime使用受控地图端口，不能替代真实SDK新增能力验收。

服务器未修改，核对实际dev版本7a5d49a8add88f2021c2e43515d3f2677571ea80后运行全门禁：text53、route3、public synthetic voice8、typed dialogue9、statistics3全部通过。text平均884/p95 1888/最大2351毫秒，各渠道分开保存在full-gate.json。窗口观察80次地图facade调用，十二月累计972次，均非计费数。日常高德配置保留，冻结基线不变。

当前受限授权命令仅单终点。检测到未实现的受限多站旧草稿路径会拒绝，不允许丢失授权后执行；补能有序多站仍是下一批开发，真实车辆/站点/属性来源仍不可用。本批不声称完整补能或动态属性导航已交付。

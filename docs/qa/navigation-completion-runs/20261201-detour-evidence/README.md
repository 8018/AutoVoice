# E01 成对估算证据采用（2026-12-01）

完成范围：实际 NavigationRouteSession / NavigationRuntime 拒绝无证据裸成本，检查配对上下文、当前搜索/路线、剩余行程、有效期及算术边界；自动撤下过期估算，保留候选，不改变导航。高德适配器明确返回比较依据缺失，不把 RoutePOIItem 总值当绕行增量。

- 原始入口 RED：`red.txt` 1/1 失败；完整绑定 `red-bound.txt` 7 项中5失败。修复后7项通过。
- 实际 Runtime 过期 RED：`expiry-red.txt` 1/1 失败，已显示1200米到期不撤下。
- Android JVM 608 通过，QA judge 59 通过。
- Runtime 完整38项通过（含新增3项），最终时间边界修复另跑受影响3项；分别记录 APK 身份。测试只用模拟器和合成供应方输入，没有打开麦克风。
- dev release `9066bb8c73c978fecba20576109fee8518886ba5` 未改变，完整 text53（47功能+6边界）、route3、voice8、dialogue9、statistics3通过。文本平均1065ms/P95 2369ms/max2751ms。
- 本窗口观察到77次 facade地图调用。恢复为DeepSeek。累计已观察351次（含此前274），不等于高德计费数，不据此声称精确剩余额度。

**E01 真实高德功能仍未完成**：未核验到供应方提供的共享交通/规划比较契约，未执行真实可比成对查询。正常非零结果来自明确标为 synthetic 的端口夹具，证明状态采用和计算，不证明 SDK 绕行估算或驾驶。保留 REM1-E01 的实际供应方/驾驶证据缺口，不能把 UNKNOWN 当成功。

官方语义核对：[RoutePOIItem](https://a.amap.com/lbs/static/unzip/Android_Map_Doc/Search/com/amap/api/services/routepoisearch/RoutePOIItem.html)、[AMapNaviPath](https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/com/amap/api/navi/model/AMapNaviPath.html)。未找到比较承诺不代表供应方绝无其他可用接口；接入前必须验证。

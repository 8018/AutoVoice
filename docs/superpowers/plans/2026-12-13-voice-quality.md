# 语音统计平台首版实施计划

> 2026-12-13 已完成本地开发和合成验收，详见[实测记录](../../99-archive/qa/voice-quality-acceptance.md)。以下保留原始任务清单供复核。T9 的实际部署、发布回滚和真实设备验证尚未执行。

**目标**　交付可独立复算的质量总览，使工程师能在两次点击内从异常计数定位到原始事件。

**架构**　在现有 Telemetry 模块新增窗口读取、按轮归并及分页接口。React 使用统一时间范围，保留原始轮次入口。独立脚本验证库、接口与页面。

**技术栈**　Java、Spring MVC、SQLite JDBC、JUnit、React、TypeScript、Vitest、Python sqlite3。

**设计依据**　[产品需求及 G1](../../specs/2026-12-13-voice-quality-prd.md) · [架构及接口](../specs/2026-12-13-voice-quality-design.md)

## 执行约束

基线 c895eec5。首版仅覆盖 Q1–Q6。Android、事件上传格式、现有导航统计语义、录音开关及保留策略保持原样。代码和测试同批评审。每项完成后检查差异，按任务独立提交，仅纳入所属文件。

以下路径缩写均相对仓库根。新类默认位于现有 telemetry 包。测试命令 S、W、P 分别从 AutoVoiceServer、AutoVoiceServer/telemetry-web、仓库根运行。S 命令中 Name 替换为各任务指定测试类名。

| 缩写 | 路径 |
|---|---|
| J | AutoVoiceServer/telemetry/src/main/java/com/autovoice/server/telemetry |
| T | AutoVoiceServer/telemetry/src/test/java/com/autovoice/server/telemetry |
| W | AutoVoiceServer/telemetry-web/src |
| P | tools/voice_quality |

```powershell
# S
.\gradlew.bat :telemetry:test --tests "*Name"
# W
npm.cmd test
# P
python -m unittest discover -s tools/voice_quality -p "test_*.py"
```

开始前记录 git rev-parse HEAD、java -version、node -v、python --version。用仓库构建要求的 JDK，先跑完整 :telemetry:test 和 npm.cmd test。缺依赖时在 telemetry-web 执行 npm.cmd ci。基线失败单列，避免混入新功能结论。

## 顺序与交付

| 里程碑 | 任务 | 可交付结果 | 准入条件 |
|---|---|---|---|
| M1 统计口径 | T1 → T2 → T3 | 可在合成 SQLite 库独立重算 | G1、乱序、重复和边界测试通过 |
| M2 查询接口 | T4 → T5 | 可鉴权访问、分页、定位证据 | 快照与权限测试通过 |
| M3 页面 | T6 → T7 | 受控环境可试用 | 点击、断线及回归测试通过 |
| M4 发布评估 | T8 → T9 | 对账与负载报告、回退记录 | 零未解释差异，满足性能预算 |

### T1　冻结可独立验算的样本 · Q2/Q3/Q4/Q6

新增 P/g1.json、P/expected.json、P/test_fixtures.py。输入为 rounds 和 events 两个数组，输出为人工写定的计数与 ID 集合。

- [ ] 先写 test_g1_contract，运行 P，确认缺少样本失败。
- [ ] 逐行录入 PRD G1。设备 A，窗口 [1000,10000)，A–F 的开始依次为 1000、2000、3000、4000、5000、6000，结束按跨度相加，E 为 null。B 保留播放请求，迟到终态用 event=failed。F 仅有播放请求。使用合成载荷，不含用户文本。
- [ ] 另存变体定义，加入另一设备、起点前 1 ms、终点恰好命中、navigation、空来源、缺开始、相同时间戳、坏 JSON、双缓存标记和多路由。每个变体独立应用，避免改变原始 G1。
- [ ] 重跑 P，检查固定答案未由被测实现生成。提交样本和测试。

```python
def test_g1_contract(self):
    self.assertEqual(self.expected["abnormalIds"], ["A", "B", "C"])
    self.assertEqual(self.expected["percentilesMs"], [300, 500, 500])
    self.assertEqual(self.expected["beforeLateIds"], ["A", "C"])
```

### T2　按轮判定结果 · Q2/Q3

新增 J/QualityEvent.java、J/QualityFact.java、J/QualityReducer.java、T/QualityReducerTest.java。输入 QualityEvent 包含 id、stage、tsMs、reason、route、result、event、badPayload。输出 QualityFact 字段依架构第 4 节，内部另存命中 ID 集合与坏载荷标记。

- [ ] 写下列测试，运行 S QualityReducerTest 确认新类型尚缺。测试夹具从当前 Gradle 模块目录解析 ../../tools/voice_quality/g1.json。
- [ ] 实现 QualityReducer.reduce(String id, String device, long start, Long end, List<QualityEvent> events) 返回 QualityFact。使用集合优先级，包含无事件轮。为同一事件 result=completed、event=failed 断言 conflict=true。
- [ ] 增补 rejected、duplicate、unknown、pending、mixed、multiple、fallback 和无效 end。运行 S QualityReducerTest 全绿后提交。

```java
@Test void replayIsStable() {
    assertEquals("playback", fact("B").primary());
    assertEquals("none", fact("D").primary());
    assertEquals("execution", withPlaybackFailure("C").primary());
    assertEquals(fact("B").primary(), reversedAndRepeated("B").primary());
}
```

### T3　SQLite 窗口与统计 · Q1/Q2/Q4

修改 J/SqliteTelemetryStore.java，新增 J/QualityWindow.java、J/QualitySummary.java、J/QualityAccumulator.java、T/QualityWindowTest.java。使用 T2 的 reducer。QualityWindow(String device,long from,long to) 统一验证窗口。

- [ ] 写 windowExcludesUpperBound，断言 G1 total=6、无效来源不混入、缺开始单列、无事件 E 存在。用 S QualityWindowTest 确认失败。
- [ ] 增加索引和独立只读事务入口 withQualityRead。事务内提供 scan(QualityWindow window, Consumer<QualityFact> sink) 返回 String snapshot。按架构第 2 节编码摘要，逐轮释放已处理记录。提供同连接设备列表、缺开始计数和详情读取方法。
- [ ] 实现 QualityAccumulator.accept(QualityFact fact) 和 finish(String snapshot,long asOfMs) 返回 QualitySummary。窗口、设备选项和缺开始数由构造参数传入。计数用 long，跨度数组仅保留有效值。
- [ ] 测试 0、1、20、100 个耗时样本、24 小时上限、坏 JSON、设备为空、跨窗迟到事件。用 S QualityWindowTest 和完整 :telemetry:test 验证旧库反复 init 及导航查询仍通过。提交存储与聚合。

```java
@Test void nearestRank() {
    assertEquals(19L, summaryOfRange(1, 20).span().p95Ms());
    assertEquals(99L, summaryOfRange(1, 100).span().p99Ms());
    assertNull(emptySummary().span().p50Ms());
}
```

### T4　查询一致性与分页 · Q3/Q5

新增 J/QualityQueryService.java、J/QualityFilter.java、J/QualityPage.java、J/QualityDetail.java、T/QualityQueryServiceTest.java。修改 J/TelemetryService.java，向新服务提供复用现有 store 的包内只读入口，不暴露写线程执行器。

- [ ] 写 staleSnapshotIsRejected，运行 S QualityQueryServiceTest，确认服务缺失。
- [ ] 实现 summary(QualityWindow w)、rounds(QualityWindow w,String snapshot,QualityFilter filter,int page)、detail(QualityWindow w,String snapshot,String id)，分别返回 QualitySummary、QualityPage、QualityDetail。每次在 T3 同一事务完成扫描和所需明细读取。只保存当前页 50 项，计算过滤后总数，偏移用 long。
- [ ] 两个并发许可，finally 释放，SQL 超时 5 秒。注入阻塞读、超时和异常，验证第三个请求繁忙、恢复后可读。断言 51 轮同时间戳翻页无重无漏，组合筛选、越界页、已清理记录符合合约。
- [ ] 运行 S QualityQueryServiceTest，全部通过后提交。

```java
@Test void staleSnapshotIsRejected() {
    var old = summaryBeforeLateB();
    appendLateB();
    assertThrows(SnapshotChanged.class, () -> firstPage(old.snapshot()));
    assertEquals(3, currentSummary().abnormal());
}
```

### T5　管理接口和开关 · Q1/Q5/Q6

新增 J/QualityController.java、T/QualityControllerTest.java，修改 T/TelemetryConfigTest.java。沿用现有管理拦截器。

- [ ] 写 MockMvc 用例，启用功能时断言匿名及设备令牌返回 401，管理令牌返回 200。运行 S QualityControllerTest 确认接口未注册。
- [ ] 在 telemetry 启用且 autovoice.telemetry.quality-enabled=true 时装配控制器及服务。默认关闭。按架构第 4 节映射三个 GET、参数验证、错误及 no-store。开关关闭时 summary 返回 404，旧接口继续工作。telemetry 整体关闭时不创建查询服务。
- [ ] 覆盖负时间、反向时间、超过 7 天、非法枚举、缺 snapshot、跨设备详情、过期快照、超时。断言汇总与列表序列化无 payload、audioPath 或内部证据 ID。验证 JSON 字段和 G1。
- [ ] 运行 S QualityControllerTest、S TelemetryConfigTest 及完整 :telemetry:test。提交接口与开关。

### T6　统一窗口和刷新状态 · Q1/Q5

新增 W/qualityApi.ts、W/useQuality.ts、W/useQuality.test.tsx。修改 W/App.tsx、W/components/NavigationStats.tsx、W/App.test.tsx。旧原始轮次视图拆至 W/components/RawRounds.tsx。

- [ ] 使用 Vitest 假时钟写测试，运行 W 确认缺少 hook。覆盖 summary 返回 404 回到原始视图、401 清空、503 旧值提示、慢请求切设备、恢复前台和离线重连。
- [ ] 按架构第 4 节建立 TS 类型。实现 fetchSummary(window: QualityWindow, signal: AbortSignal): Promise<QualitySummary>，以及带 snapshot 的 fetchPage 和 fetchDetail。useQuality 管理 loading、live、frozen、stale、unauthorized、disabled，清理定时器及监听器。
- [ ] 统一设备、时区和窗口。导航接受父组件传入的绝对边界，旧视图仍可独立使用。质量页不挂载旧 useRounds。固定范围和下钻不发自动刷新。导航 401 同样清空敏感内容。
- [ ] 运行 W 和 npm.cmd run lint，通过后提交。检查下列断言及未重复注册 EventSource。

```typescript
it("shares a half-open window", () => {
  expect(qualityParams.to).toBe(10000)
  expect(navigationParams.to).toBe(9999)
  expect(qualityParams.from).toBe(navigationParams.from)
})
```

### T7　总览与两次点击诊断 · Q2/Q3/Q4/Q5

新增 W/components/QualityOverview.tsx、W/components/QualityDrilldown.tsx、W/components/QualityOverview.test.tsx。修改 W/App.tsx、W/index.css、W/components/Stats.tsx、W/components/RoundList.tsx。复用已有时间线，按需扩展 W/components/Timeline.tsx。

- [ ] 先写 G1 页面测试并运行 W。断言下钻 activation 后第一步看见 B，第二步定位 failed 事件，返回保留页码。
- [ ] 实现 PRD 草图、可访问按钮、样本量、比例、耗时区间、状态提示和主因排序。旧页面失败文案明确为仲裁失败。详情显示命中证据，授权录音仅由用户主动进入原有回放流程。
- [ ] 测试小样本、空数据、零分母、409 重载、404 已清理、无录音、401、键盘操作。验证旧页面的详情及 SSE 测试继续通过。
- [ ] 运行 W、npm.cmd run lint、npm.cmd run coverage、npx.cmd tsc --noEmit。检查 1280 和 1920 宽页面无内容遮挡后提交。

```typescript
it("renders G1", async () => {
  renderG1()
  expect(await screen.findByRole("button", {name: /明确异常.*3\/6/})).toBeVisible()
  expect(screen.getByText("小样本")).toBeVisible()
})
```

### T8　独立对账和受控压测 · Q1–Q6

新增 P/audit.py、P/load.py、P/test_audit.py、P/README.md，报告模板 docs/99-archive/qa/voice-quality-acceptance.md。脚本仅用标准库，输入脱敏备份或隔离的合成库。

- [ ] 先写 test_detects_missing_b，故意把导出结果的播放失败数改成 0，断言审计退出码为 1 且报告 playback.failed。运行 P 确认失败。
- [ ] 实现 audit.py --db <backup> --export <directory>。用 Python 原始 JSON 与集合重算，禁止调用 Java reducer 或读取聚合结果列。导出目录包括 summary.json、筛选条件和各页 ID 文件。比较计数、分位数、均值、全部筛选集合。退出码 0 一致、1 有差异、2 输入不完整。
- [ ] 实现 load.py --base-url <loopback> --rounds 10000 --events 20 --readers 2 --writes-per-second 5。只允许隔离的本机测试实例，用独立合成 ID，记录发送清单、HTTP 结果、入库和可见时间。令牌从环境读取，禁止输出请求头。
- [ ] 运行 P 后实测 G1 及变体。停止写入后使用 sqlite3 backup API 固化库并导出同窗 API。再按架构第 6 节压测，预热后取 100 次，核对 1 秒和 2 秒预算。记录硬件、版本、输入哈希、SQL 查询计划、内存、写队列丢弃及实测值。仅提交脚本与脱敏报告。

### T9　构建、试用和回滚演练 · Q5/Q6

修改 AutoVoiceServer/deploy/README.md，核验 AutoVoiceServer/telemetry/src/main/resources/static/telemetry 和 docs/99-archive/qa/voice-quality-acceptance.md。

- [ ] 在隔离部署先验证旧页面可用，记录当前制品版本。核对同源管理代理认证与路径范围，禁止浏览器打包令牌。
- [ ] 执行 npm.cmd run build。Vite 会清空目标静态目录，先确认没有待保留的手工文件。检查入口引用的 JS/CSS 存在，重新执行 .\gradlew.bat :telemetry:test。确认打包后的 /telemetry/ 使用新资源。
- [ ] 开关关闭部署兼容服务，开启后限受控设备试用。执行 G1 两次点击、重连、迟到、无权限、导航和原始页回归。核对页面与 T8 报告。任一数据差异、越权或性能未达标均暂停放量。
- [ ] 关闭开关并重启，确认新入口消失、旧页可查、原始数据不变。演练恢复上一版服务与静态制品。记录前后版本及验证人，通过后提交部署说明和仓库要求的构建产物。

## 重点复核

| 风险 | 所属测试 | 必须保留的证据 |
|---|---|---|
| 执行失败被成功播报遮盖 | T2、T7 | C 的两条阶段结果与唯一主因 |
| 迟到、乱序及重复 | T2、T4、T8 | B 前后快照、2→3 的并集及重放差异 |
| 跨窗、跨设备、无事件 | T3、T6 | 两端边界、设备过滤及 E 的记录 |
| 权限失效后页面残留 | T5、T6、T9 | 401 后清空及无令牌制品检查 |
| 长读拖慢写入导致采集缺口 | T4、T8 | 并发与可见延迟、清单对账、超时恢复 |

发布评审只接受有实测记录的结论。合成回放通过只能证明统计规则与实现一致，不能证明真实用户任务成功。

# 导航能力包与请求快照

## 配置

在技能管理平台打开连接的基本信息，选择业务 LLM 域，在工具模式中选择导航解析。连接需兼容高德地图工具协议。启用 maps_geo，以及 maps_text_search 或 maps_around_search 中至少一个。可选 maps_search_detail 和 maps_regeocode 分别用于详情补全和逆地理编码。对同一业务域只启用一份导航绑定，重复绑定会拒绝候选快照，保留上一个版本。

| 网关收到的 capabilities | 行为 |
| --- | --- |
| 字段缺失或 null | 兼容历史配置，仅业务域 amap-maps 自动绑定 |
| ["navigation"] | 业务域显式绑定，支持自定义连接 ID |
| [] | 普通工具模式，关闭导航组合，已选地图原语恢复普通工具路由 |

管理服务初始化时为 SQLite skills 表添加可空 capabilities 字段。旧客户端更新时省略此字段会保留已存声明。升级顺序为网关、管理服务和控制台。回滚到旧网关前需确认旧版能解析管理端响应，并恢复旧版依赖的 amap-maps 连接 ID。

导航模式下五个地图原语从公开列表、直接执行、选择器检索和选择器执行路径移除。工具缺失时不注册 resolve_navigation。地图 REST 路线预览和位置补全沿用独立的 HTTPS 高德端点校验。只有来源可信且协议兼容的地图连接才应启用导航。

## 搜索策略

网关启动时读取以下 Spring 配置。变更策略需重启网关。平台对连接和能力声明的更改继续通过 webhook 和轮询刷新。

```yaml
autovoice:
  navigation:
    search-provider: amap
    policy:
      recall-limit: 20
      detail-limit: 5
      rail-limit: 25
      reference-radius-meters: 5000
      vehicle-radius-meters: 50000
      minimum-interval-ms: 400
      backoff-ms: 1000
```

search-provider 也支持 deepseek，需配置既有 DeepSeek 密钥。召回、详情和铁路召回上限分别为 100、25、100。两个半径最大 50000 米，最小间隔和退避最大 10000、60000 毫秒。所有参数均须为正整数。中文地点消歧、候选证据和多轮授权仍由业务代码负责。

## 版本边界

DeepSeek 与 Qwen 工具循环在工作线程上各自打开 ToolProvider.Request，固定工具、提示词和执行器。每个正在执行的工具另持有子租约，取消模型循环不会提前关闭其会话。直接调用按调用持有短租约。位置补全、路线预览和后续对话轮次各自读取当时的能力绑定。管理服务的多次 HTTP 拉取仍独立进行，网关快照版本只代表本实例发布顺序。

## 复核

在 AutoVoiceServer 下运行以下命令。

```powershell
.\gradlew.bat verifyServerModuleBoundaries test :app:bootJar
node ../shared/verify-jacoco-coverage.mjs 75 .
```

- NavigationGoldenTest 使用拆分前 NavigationToolFacadeTest 的模拟响应录制了 79 组独立调用，共 185 次源工具交互。用例 ID 保留原方法名及当时行号。比较工具、参数、顺序、结果和失败回退。retrievedAt 校验为合法时间后规范化。多轮缓存行为由原有测试单独覆盖。
- 负向对照使用同一批成都机场数据，把召回限制降到 5，验证默认返回的两个机场减少为一个。
- NavigationModelRequestTest 对比固定上下文下旧工具定义装配与快照装配发往 MockWebServer 的完整请求字节。两条路径使用当前 DeepSeek 序列化器。
- RequestSnapshotTest 覆盖刷新期间的版本固定、选择器执行中取消、重复释放、跨域拒绝以及显式停用。
- 测试不访问真实地图、模型或车辆。人工验收语料的执行状态单独记录。

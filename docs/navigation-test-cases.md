# 导航验收测试用例 v2

2026-11-22。58 项产品 × 正常/失败/边界/多轮 = 232 例；当前架构 20 例；目标云端业务 DM 16 例；合计 268 例。旧 208 条语音表达另行保留。

**这是测试定义，不是 268 项已通过的测试。** 当前代码自动化绑定和每层执行证据需逐例补齐；未来 DM 尚未实现。执行规则见 [先测试后开发计划](navigation-test-first-plan.md)。当前产品采用“候选展示→明确选择→执行”。

每例均以隔离测试数据运行；家/公司使用公开地点夹具，真实麦克风与驾驶测试未运行不计通过。

## 产品用例

| 编号 / 类型 | 前置条件 | 步骤 | 必须观察到 | 禁止发生 | 验证层 |
| --- | --- | --- | --- | --- | --- |
| NAV2-A01-N01 / normal | 地图夹具含北京南站本体、地铁站、停车场及咖啡店 | 导航到北京南站 | 仅返回车站本体、合法坐标、候选身份，等待选择 | 附属设施混入或直接启动 | offline / cloud / device |
| NAV2-A01-F01 / failure | 地图夹具含北京南站本体、地铁站、停车场及咖啡店 | 地图搜索返回错误 | 明确搜索失败，无可执行候选 | 编造坐标或复用上次地点 | offline / cloud / device |
| NAV2-A01-B01 / boundary | 地图夹具含北京南站本体、地铁站、停车场及咖啡店 | 去北京天安门广场买杯咖啡 | 单个广场候选；模型与绑定参数均无咖啡筛选条件 | 增加咖啡店一站或拒绝核验买咖啡 | offline / cloud / device |
| NAV2-A01-M01 / multi-turn | 地图夹具含北京南站本体、地铁站、停车场及咖啡店 | 导航到北京南站 → 改去北京西站 → 旧搜索返回 | 只显示西站的新任务 | 旧南站覆盖或执行 | offline / cloud / device |
| NAV2-A02-N01 / normal | 公开地址夹具：上海市南京西路1266号；另有同路不同门牌 | 去上海市南京西路1266号 | 候选地址核对1266号且坐标来自该地址记录 | 用整条道路中心点代替门牌 | offline / cloud / device |
| NAV2-A02-F01 / failure | 公开地址夹具：上海市南京西路1266号；另有同路不同门牌 | 该门牌地图零结果 | 请核对地址，无导航动作 | 悄悄换成邻近门牌 | offline / cloud / device |
| NAV2-A02-B01 / boundary | 公开地址夹具：上海市南京西路1266号；另有同路不同门牌 | 只说去人民路且存在跨城同名路 | 澄清必要城市或地址 | 猜门牌或跨城选点 | offline / cloud / device |
| NAV2-A02-M01 / multi-turn | 公开地址夹具：上海市南京西路1266号；另有同路不同门牌 | 去南京西路 → 补充上海市1266号 | 合并限定到当前请求并返回对应地址 | 把补充门牌当新城市或沿用旧地址 | offline / cloud / device |
| NAV2-A03-N01 / normal | 提供北京有效位置；地图有上海及杭州同名品牌地点 | 找上海浦东的博物馆 | 上海且浦东范围内候选，明确城市优先 | 被北京定位覆盖 | offline / cloud / device |
| NAV2-A03-F01 / failure | 提供北京有效位置；地图有上海及杭州同名品牌地点 | 用户指定区县但供应方缺区县且无可核验证据 | 说明限定未核验并澄清 | 宣称符合区县 | offline / cloud / device |
| NAV2-A03-B01 / boundary | 提供北京有效位置；地图有上海及杭州同名品牌地点 | 无位置且未说城市，找博物馆 | 只询问所需城市或位置 | 继承另一连接城市 | offline / cloud / device |
| NAV2-A03-M01 / multi-turn | 提供北京有效位置；地图有上海及杭州同名品牌地点 | 找北京的博物馆 → 不是北京，是上海 | 新列表仅上海且selectionId更新 | 旧列表序号仍可执行 | offline / cloud / device |
| NAV2-A04-N01 / normal | 机场主体、T1、T2、停车场为不同POI | 去上海虹桥机场T2航站楼 | 返回T2对应POI及坐标 | 用机场主体坐标代替 | offline / cloud / device |
| NAV2-A04-F01 / failure | 机场主体、T1、T2、停车场为不同POI | T2检索失败但机场主体有结果 | 明确未找到对应航站楼 | 自动降级到机场主体 | offline / cloud / device |
| NAV2-A04-B01 / boundary | 机场主体、T1、T2、停车场为不同POI | 去虹桥机场2号航站楼 | 与T2同一真实航站楼身份 | 误选T1或停车场 | offline / cloud / device |
| NAV2-A04-M01 / multi-turn | 机场主体、T1、T2、停车场为不同POI | 去虹桥机场 → 机场T2那个 → 选当前明确候选 | 保留机场和T2限定并绑定新列表 | 从旧机场列表偷取坐标 | offline / cloud / device |
| NAV2-A05-N01 / normal | 可注入带时间、精度、坐标系的位置快照及地图半径结果 | 有效定位下找附近停车场 | 本轮位置参与搜索且候选位于规定范围 | 用默认城市或固定坐标 | offline / cloud / device |
| NAV2-A05-F01 / failure | 可注入带时间、精度、坐标系的位置快照及地图半径结果 | 定位权限拒绝且没有缓存 | 引导提供位置或城市，无最近承诺 | 绕过权限取位置 | offline / cloud / device |
| NAV2-A05-B01 / boundary | 可注入带时间、精度、坐标系的位置快照及地图半径结果 | 分别注入新鲜、城市参考缓存、超过24小时缓存 | 新鲜用于附近；缓存仅作城市参考；过期不采用 | 把旧缓存称为当前最近 | offline / cloud / device |
| NAV2-A05-M01 / multi-turn | 可注入带时间、精度、坐标系的位置快照及地图半径结果 | 北京快照发起请求 → 下一轮上海快照 → 下一轮不带位置 | 逐轮替换；缺失轮不继承前轮定位 | 全局位置泄漏到新轮 | offline / cloud / device |
| NAV2-A06-N01 / normal | 车辆位于上海；参考地点北京南站有唯一核验坐标 | 找北京南站附近的咖啡店 | reference为南站，目标为咖啡店；按南站范围返回 | 围绕车辆位置搜索 | offline / cloud / device |
| NAV2-A06-F01 / failure | 车辆位于上海；参考地点北京南站有唯一核验坐标 | 参考地无法解析 | 澄清参考地点，不擅自换中心 | 回退车辆附近并声称南站附近 | offline / cloud / device |
| NAV2-A06-B01 / boundary | 车辆位于上海；参考地点北京南站有唯一核验坐标 | 去北京南站买杯咖啡 | 目的地仍为南站，不建立附近咖啡检索 | 把到访目的变category或feature | offline / cloud / device |
| NAV2-A06-M01 / multi-turn | 车辆位于上海；参考地点北京南站有唯一核验坐标 | 找北京南站附近咖啡店 → 换一批 | 中心和类别不变，候选不重复 | 换中心或跨城市凑数 | offline / cloud / device |
| NAV2-A07-N01 / normal | 提供有登记别名的POI，以及有来源/缺来源的特征记录 | 用登记别名查找地点 | 与同一POI登记别名核对，返回可解释候选 | 只按模型猜测直接导航 | offline / cloud / device |
| NAV2-A07-F01 / failure | 提供有登记别名的POI，以及有来源/缺来源的特征记录 | 有摩天轮但供应方无特征证据 | 明确无法核验该特征 | 宣称已满足或计作正常功能通过 | offline / cloud / device |
| NAV2-A07-B01 / boundary | 提供有登记别名的POI，以及有来源/缺来源的特征记录 | 同别名对应两个地点 | 展示有证据候选并待选择 | 自动选第一项 | offline / cloud / device |
| NAV2-A07-M01 / multi-turn | 提供有登记别名的POI，以及有来源/缺来源的特征记录 | 描述有摩天轮 → 补充具体地点专名 → 明确不要求摩天轮后重查 | 补充名称仍保留特征；仅最后明确撤回后移除该条件 | 仅因补充名称就擅自放宽特征 | offline / cloud / device |
| NAV2-A08-N01 / normal | 地图夹具分别提供品牌、分类、带时刻营业及儿童设施证据 | 找指定品牌且当前营业的儿童友好餐厅，数据完整 | 每项明确条件均有同一候选证据和时刻 | 仅品牌匹配就称全部符合 | offline / cloud / device |
| NAV2-A08-F01 / failure | 地图夹具分别提供品牌、分类、带时刻营业及儿童设施证据 | 营业或儿童设施缺证据 | 报告具体未知条件，严格条件不执行 | 用普通搜索结果冒充满足 | offline / cloud / device |
| NAV2-A08-B01 / boundary | 地图夹具分别提供品牌、分类、带时刻营业及儿童设施证据 | 去明确广场吃饭或买咖啡 | 保留广场专名，不添加日常活动过滤 | 要地图核验吃饭能力 | offline / cloud / device |
| NAV2-A08-M01 / multi-turn | 地图夹具分别提供品牌、分类、带时刻营业及儿童设施证据 | 找当前营业咖啡店 → 用户明确放宽营业要求 | 只移除获准放宽的营业条件，重新检索 | 自动放宽品牌或其他条件 | offline / cloud / device |
| NAV2-B01-N01 / normal | 当前S1含1至3个带ID、名称、区域、地址的候选，独立TTS通道 | 展示并播报S1 | 屏幕和播报编号名称顺序完全一致，最多3项 | 缺名称或播报顺序对应错误 | offline / cloud / device / acoustic |
| NAV2-B01-F01 / failure | 当前S1含1至3个带ID、名称、区域、地址的候选，独立TTS通道 | 候选TTS失败 | 界面仍显示有效列表并按任务策略收口/续听 | 永久卡在播报中或称无候选 | offline / cloud / device / acoustic |
| NAV2-B01-B01 / boundary | 当前S1含1至3个带ID、名称、区域、地址的候选，独立TTS通道 | 返回4项或重复ID的候选快照 | 按协议拒绝非法快照或限至合法唯一列表 | 越界展示或保留重复执行身份 | offline / cloud / device / acoustic |
| NAV2-B01-M01 / multi-turn | 当前S1含1至3个带ID、名称、区域、地址的候选，独立TTS通道 | S1播报中生成S2 → S1播放完成迟到 | 只维持S2期待与期限 | 旧完成事件关闭或重开S2 | offline / cloud / device / acoustic |
| NAV2-B02-N01 / normal | S1含C1/C2/C3，任务及列表版本有效 | 第二个 | 精确选择C2的名称、坐标、candidateId、selectionId | 选第一项或模型另搜地点 | offline / cloud / device / acoustic |
| NAV2-B02-F01 / failure | S1含C1/C2/C3，任务及列表版本有效 | 候选ID或坐标被篡改 | 拒绝执行并报告关联错误 | 接受模型拼接坐标 | offline / cloud / device / acoustic |
| NAV2-B02-B01 / boundary | S1含C1/C2/C3，任务及列表版本有效 | 第四个或零个 | 保留任务并澄清合法序号 | 越界映射或自动取最后一项 | offline / cloud / device / acoustic |
| NAV2-B02-M01 / multi-turn | S1含C1/C2/C3，任务及列表版本有效 | 点击C1与语音第二个并发 | 仅首个有效claim执行一次 | 双次地图拉起 | offline / cloud / device / acoustic |
| NAV2-B03-N01 / normal | S1中两个同名候选位于不同区域，第三项名称唯一 | 说唯一候选名称或唯一地址限定 | 绑定当前列表唯一匹配项 | 重新搜索并替换为列表外地点 | offline / cloud / device |
| NAV2-B03-F01 / failure | S1中两个同名候选位于不同区域，第三项名称唯一 | 说列表中不存在的名称 | 澄清或显式新搜索，不直接执行 | 猜最相似候选 | offline / cloud / device |
| NAV2-B03-B01 / boundary | S1中两个同名候选位于不同区域，第三项名称唯一 | 只说两个同名候选的共同名称 | 保留两项歧义继续追问 | 默认第一项 | offline / cloud / device |
| NAV2-B03-M01 / multi-turn | S1中两个同名候选位于不同区域，第三项名称唯一 | 说同名地点 → 补充浦东的那个 | 只在当前列表按补充区域消歧 | 使用上一次列表区域 | offline / cloud / device |
| NAV2-B04-N01 / normal | 当前任务已采用北京博物馆列表S1 | 不是北京，是上海 | 发起上海检索，旧列表失效 | 把否定部分当新北京搜索 | offline / cloud / device |
| NAV2-B04-F01 / failure | 当前任务已采用北京博物馆列表S1 | 城市修正后的检索失败 | 明确新请求失败，无旧列表执行许可 | 恢复旧北京候选作为新结果 | offline / cloud / device |
| NAV2-B04-B01 / boundary | 当前任务已采用北京博物馆列表S1 | 新限定与既有条件矛盾且无法确定替换对象 | 提出一个必要澄清 | 默默删除全部旧条件 | offline / cloud / device |
| NAV2-B04-M01 / multi-turn | 当前任务已采用北京博物馆列表S1 | 修正上海 → 再改杭州 → 上海结果迟到 | 只采用杭州版本 | 迟到上海覆盖杭州 | offline / cloud / device |
| NAV2-B05-N01 / normal | 供应方共5个唯一候选；第一批S1包含3个 | 换一批 | 返回剩余不同候选，新列表身份明确 | 相同地点换ID伪装新候选 | offline / cloud / device |
| NAV2-B05-F01 / failure | 供应方共5个唯一候选；第一批S1包含3个 | 下一页检索报错 | 反馈搜索失败而非候选耗尽 | 把网络错误计为无更多 | offline / cloud / device |
| NAV2-B05-B01 / boundary | 供应方共5个唯一候选；第一批S1包含3个 | 所有真实候选已耗尽 | 明确无更多匹配候选 | 用附属设施凑足3项 | offline / cloud / device |
| NAV2-B05-M01 / multi-turn | 供应方共5个唯一候选；第一批S1包含3个 | 连续换批 → 旧页迟到 | 排除已展示地点并保持最新页版本 | 页循环或旧页覆盖 | offline / cloud / device |
| NAV2-B06-N01 / normal | 待规划终点为机场，尚未开始导航 | 不去机场了，去北京南站 | 旧待选任务关闭，新终点重新解析 | 同时保留两个可执行终点 | offline / cloud / device |
| NAV2-B06-F01 / failure | 待规划终点为机场，尚未开始导航 | 新终点解析失败 | 明确失败，不执行旧机场 | 自动恢复旧确认 | offline / cloud / device |
| NAV2-B06-B01 / boundary | 待规划终点为机场，尚未开始导航 | 旧地图行程已经启动后说改终点 | 进入行中变更能力边界而非待选替换 | 把待选替换冒充已改活动路线 | offline / cloud / device |
| NAV2-B06-M01 / multi-turn | 待规划终点为机场，尚未开始导航 | 替换终点 → 旧候选确认晚到 | 旧确认无效且不影响新任务 | 拉起旧机场 | offline / cloud / device |
| NAV2-B07-N01 / normal | 活动行程T1存在，同时有待选搜索S1 | 取消这次搜索 | 关闭S1和其期待，T1继续 | 调用stopNavi停止T1 | offline / cloud / device |
| NAV2-B07-F01 / failure | 活动行程T1存在，同时有待选搜索S1 | context_close发送失败 | 本地仍拒绝旧S1选择，提示关闭状态不靠云端保证 | 发送失败使旧任务复活 | offline / cloud / device |
| NAV2-B07-B01 / boundary | 活动行程T1存在，同时有待选搜索S1 | 没有待选任务且只能外部高德导航时说取消 | 说明不能确认结束外部导航 | 假称已经结束 | offline / cloud / device |
| NAV2-B07-M01 / multi-turn | 活动行程T1存在，同时有待选搜索S1 | 取消S1 → 建立S2 → S1关闭回包迟到 | 只关闭S1引用 | 清除S2 | offline / cloud / device |
| NAV2-B08-N01 / normal | 存在候选S1和活动行程T1 | 不要去第二个 | 不选择C2，保留适当候选期待 | 把否定句当肯定序号 | offline / cloud / device |
| NAV2-B08-F01 / failure | 存在候选S1和活动行程T1 | 语义解析只截取到第二个但原意为否定 | 否定一致性校验拦截执行 | 仅按关键词执行 | offline / cloud / device |
| NAV2-B08-B01 / boundary | 存在候选S1和活动行程T1 | 不要取消导航 | 不取消T1，也不误关当前搜索 | 负负表达触发停止 | offline / cloud / device |
| NAV2-B08-M01 / multi-turn | 存在候选S1和活动行程T1 | 不要去第二个 → 那就第一个 | 只在后一个明确确认执行C1一次 | 前轮否定提前消费列表 | offline / cloud / device |
| NAV2-B09-N01 / normal | 任务期限和timerGeneration可控，S1已展示 | 期限到达后说第二个 | 告知候选过期并要求重查 | 使用过期C2 | offline / cloud / device |
| NAV2-B09-F01 / failure | 任务期限和timerGeneration可控，S1已展示 | 云端上下文丢失但本地有旧列表 | 明确CONTEXT_MISSING并关闭对应任务 | 回退最近任意列表 | offline / cloud / device |
| NAV2-B09-B01 / boundary | 任务期限和timerGeneration可控，S1已展示 | 期限前后各1ms提交同一选择 | 按固定当前时钟与任务门槛裁决 | 调整期限让所有选择通过 | offline / cloud / device |
| NAV2-B09-M01 / multi-turn | 任务期限和timerGeneration可控，S1已展示 | S1过期 → 建立S2 → S1旧计时器触发 | S2不受影响 | 旧timer关掉S2 | offline / cloud / device |
| NAV2-C01-N01 / normal | 隔离测试账号U1的家庭地址绑定公开地点北京南站，版本V1 | 回家 → 展示解析出的家庭目的地 → 明确选择或确认 | 读取U1当前家庭地址，核验确认身份后才交接 | 未确认直接执行、使用另一账号或编造地址 | offline / cloud / device |
| NAV2-C01-F01 / failure | 隔离测试账号U1的家庭地址绑定公开地点北京南站，版本V1 | U1尚未设置家庭地址 | 引导设置，无导航动作 | 使用定位猜家 | offline / cloud / device |
| NAV2-C01-B01 / boundary | 隔离测试账号U1的家庭地址绑定公开地点北京南站，版本V1 | 家庭地址坐标系未知或存储损坏 | 拒绝执行并要求重新设置 | 把未知坐标当GCJ02 | offline / cloud / device |
| NAV2-C01-M01 / multi-turn | 隔离测试账号U1的家庭地址绑定公开地点北京南站，版本V1 | 回家待确认 → 家庭地址更新为V2 → 确认旧V1 | 拒绝旧快照并重新确认 | 导航到旧家 | offline / cloud / device |
| NAV2-C02-N01 / normal | U1公司为公开地点北京西站，家庭地址为另一测试地点 | 去公司 → 展示解析出的公司目的地 → 明确选择或确认 | 仅读取公司槽位，核验确认身份后执行当前快照 | 未确认直接执行或误用家庭地址 | offline / cloud / device |
| NAV2-C02-F01 / failure | U1公司为公开地点北京西站，家庭地址为另一测试地点 | 公司未设置但家庭地址存在 | 引导设置公司 | 自动回家 | offline / cloud / device |
| NAV2-C02-B01 / boundary | U1公司为公开地点北京西站，家庭地址为另一测试地点 | 账号切换为无公司地址的U2 | U2读取为空 | 泄漏U1公司 | offline / cloud / device |
| NAV2-C02-M01 / multi-turn | U1公司为公开地点北京西站，家庭地址为另一测试地点 | 去公司 → 删除公司 → 旧结果返回 | 无旧公司执行许可 | 已删除地址继续导航 | offline / cloud / device |
| NAV2-C03-N01 / normal | 隔离测试存储为空，提供新鲜且合格公开测试位置 | 把这里设为家 → 确认 | 展示解析地址后只保存一次，含坐标系和版本 | 未确认就写入 | offline / cloud / device |
| NAV2-C03-F01 / failure | 隔离测试存储为空，提供新鲜且合格公开测试位置 | 保存时存储失败 | 明确失败且旧数据不被破坏 | 先播报已保存 | offline / cloud / device |
| NAV2-C03-B01 / boundary | 隔离测试存储为空，提供新鲜且合格公开测试位置 | 仅粗略或过期位置时设为家 | 要求合格位置或明确选点 | 保存不可靠定位 | offline / cloud / device |
| NAV2-C03-M01 / multi-turn | 隔离测试存储为空，提供新鲜且合格公开测试位置 | 准备保存地点A → 改成地点B → 确认 | 确认对象为B并存B一次 | 旧确认存A | offline / cloud / device |
| NAV2-C04-N01 / normal | U1公司V1存在；新地址V2已解析但未写入 | 公司换到这里 → 明确确认覆盖 | 原子替换为V2并更新版本 | 未确认覆盖 | offline / cloud / device |
| NAV2-C04-F01 / failure | U1公司V1存在；新地址V2已解析但未写入 | 覆盖写入失败 | V1完整保留且报告失败 | 删除V1后留下空值 | offline / cloud / device |
| NAV2-C04-B01 / boundary | U1公司V1存在；新地址V2已解析但未写入 | 覆盖确认对象版本与当前存储不符 | 重读并重新确认 | 覆盖其他更新 | offline / cloud / device |
| NAV2-C04-M01 / multi-turn | U1公司V1存在；新地址V2已解析但未写入 | 提出覆盖 → 取消 → 回公司 | 仍解析V1 | 取消后使用暂存V2 | offline / cloud / device |
| NAV2-C05-N01 / normal | U1家庭地址V1存在且缓存/待确认引用可观察 | 删除我的家庭地址 → 确认 | 删除存储并使相关缓存/旧引用失效 | 无确认删除 | offline / cloud / device |
| NAV2-C05-F01 / failure | U1家庭地址V1存在且缓存/待确认引用可观察 | 删除写入失败 | 报告失败且读取与存储真实状态一致 | 谎称已删除 | offline / cloud / device |
| NAV2-C05-B01 / boundary | U1家庭地址V1存在且缓存/待确认引用可观察 | 家庭地址本就不存在 | 幂等说明无已保存地址 | 误删公司地址 | offline / cloud / device |
| NAV2-C05-M01 / multi-turn | U1家庭地址V1存在且缓存/待确认引用可观察 | 删除家 → 再说回家 → 旧地址异步结果返回 | 引导重新设置，旧结果无效 | 恢复被删除地址 | offline / cloud / device |
| NAV2-D01-N01 / normal | 已确认合法单地点，地图打开器可记录调用和回执 | 确认当前地点且地图接受拉起 | 调用一次，结果仅为HANDOFF_ACCEPTED | URI受理冒充已开始驾驶 | offline / cloud / device |
| NAV2-D01-F01 / failure | 已确认合法单地点，地图打开器可记录调用和回执 | 地图未安装或拉起抛错 | 明确交接失败且可重新发起 | 播报已经开始导航 | offline / cloud / device |
| NAV2-D01-B01 / boundary | 已确认合法单地点，地图打开器可记录调用和回执 | 发送成功但实际结果未知 | 保留UNKNOWN或受理状态 | 猜测成功或自动重试动作 | offline / cloud / device |
| NAV2-D01-M01 / multi-turn | 已确认合法单地点，地图打开器可记录调用和回执 | 重复确认和重复网络回复 | 同一动作只拉起一次 | 第二次执行 | offline / cloud / device |
| NAV2-D02-N01 / normal | 公开地点A=天安门广场、B=北京南站、C=北京西站 | 先去A买咖啡，再去B接人，最后去C送人 | 完整A/B/C草稿，C为终点，日常目的不作约束 | 省站、改顺序或增咖啡店 | offline / cloud / device |
| NAV2-D02-F01 / failure | 公开地点A=天安门广场、B=北京南站、C=北京西站 | 中间B无法解析 | 指明B未解决，保留未完成草稿 | 跳过B后直接交接 | offline / cloud / device |
| NAV2-D02-B01 / boundary | 公开地点A=天安门广场、B=北京南站、C=北京西站 | 家为WGS84且另两点为GCJ02 | 官方转换后逐点核对身份顺序 | 混合坐标直接交接 | offline / cloud / device |
| NAV2-D02-M01 / multi-turn | 公开地点A=天安门广场、B=北京南站、C=北京西站 | 草稿A/B/C → 取消B → 查看草稿 → 确认 | 仅按用户明确修改形成A/C新版本 | 偷改C或执行旧A/B/C | offline / cloud / device |
| NAV2-D03-N01 / normal | 已解析三站草稿V1且各站候选身份固定 | 查看草稿 → 确认行程 | 清楚展示途经点和终点，确认后执行V1一次 | 草稿展示即执行 | offline / cloud / device |
| NAV2-D03-F01 / failure | 已解析三站草稿V1且各站候选身份固定 | 一站仍有歧义时确认 | 先解决该站歧义，无交接 | 默认每站第一项 | offline / cloud / device |
| NAV2-D03-B01 / boundary | 已解析三站草稿V1且各站候选身份固定 | 空草稿或超出地图支持站数 | 明确限制，不截断后执行 | 静默丢末站 | offline / cloud / device |
| NAV2-D03-M01 / multi-turn | 已解析三站草稿V1且各站候选身份固定 | 草稿V1 → 修改成V2 → 旧V1确认 | 只允许当前V2的明确确认 | 旧确认执行新对象或旧对象 | offline / cloud / device |
| NAV2-D04-N01 / normal | 真实路线服务或受控端口返回R1/R2/R3及时间里程费用 | 有几条路线 | 展示真实方案及口径，等待选择 | 仅生成文字假路线 | offline / cloud / device |
| NAV2-D04-F01 / failure | 真实路线服务或受控端口返回R1/R2/R3及时间里程费用 | 路线接口超时 | 显示失败且现有活动路线不变 | 无限加载或捏造预计时间 | offline / cloud / device |
| NAV2-D04-B01 / boundary | 真实路线服务或受控端口返回R1/R2/R3及时间里程费用 | 费用字段缺失但时间里程有效 | 费用标未知，其他来源照实显示 | 默认免费 | offline / cloud / device |
| NAV2-D04-M01 / multi-turn | 真实路线服务或受控端口返回R1/R2/R3及时间里程费用 | 预览A → 改目的地B → A路线迟到 | 仅B的路线可展示/选择 | 旧A方案覆盖 | offline / cloud / device |
| NAV2-D05-N01 / normal | 地点列表S1和路线列表R1/R2/R3分离，SDK ID与下标不同 | 走第二条路线 | 按R2真实pathid核验并用正确SDK route ID启动 | 下标1当作路线ID | offline / cloud / device |
| NAV2-D05-F01 / failure | 地点列表S1和路线列表R1/R2/R3分离，SDK ID与下标不同 | 选路成功但Started回调缺失 | 保持待确认/超时失败 | 仅凭select返回就称启动 | offline / cloud / device |
| NAV2-D05-B01 / boundary | 地点列表S1和路线列表R1/R2/R3分离，SDK ID与下标不同 | 在路线期待中说第二个且未明确路线语义 | 按已定义上下文澄清或保持地点语义隔离 | 地点序号误选路线 | offline / cloud / device |
| NAV2-D05-M01 / multi-turn | 地点列表S1和路线列表R1/R2/R3分离，SDK ID与下标不同 | R2启动请求 → 重算得到新列表 → 旧R2回调 | 不把旧回调应用于新行程 | 标记新路线已启动 | offline / cloud / device |
| NAV2-D06-N01 / normal | 地图可接收不走高速/少收费/避免拥堵等偏好 | 不走高速 | 发送对应策略并展示实际返回路线 | 只改提示文字不重算 | offline / cloud / device |
| NAV2-D06-F01 / failure | 地图可接收不走高速/少收费/避免拥堵等偏好 | 无满足该偏好的路线 | 说明无法满足并让用户选择替代 | 声称严格满足 | offline / cloud / device |
| NAV2-D06-B01 / boundary | 地图可接收不走高速/少收费/避免拥堵等偏好 | 同时提出互相冲突或无法核验的偏好 | 澄清或标出未满足项 | 无声丢弃要求 | offline / cloud / device |
| NAV2-D06-M01 / multi-turn | 地图可接收不走高速/少收费/避免拥堵等偏好 | 少收费 → 改为不走高速 → 第一请求迟到 | 采用最新策略和路线版本 | 用旧收费策略覆盖 | offline / cloud / device |
| NAV2-D07-N01 / normal | 有效起终点，支持只读路线查询 | 去北京南站要多久 → 选择地点 | 返回真实时间距离，动作仍为预览 | 选地点后自动启动 | offline / cloud / device |
| NAV2-D07-F01 / failure | 有效起终点，支持只读路线查询 | 缺合格起点或路线失败 | 要求刷新位置或报告失败 | 用城市中心当起点 | offline / cloud / device |
| NAV2-D07-B01 / boundary | 有效起终点，支持只读路线查询 | 模型漏写routePreviewPreference但原文只查询 | 保留只读意图 | 退化为navigate | offline / cloud / device |
| NAV2-D07-M01 / multi-turn | 有效起终点，支持只读路线查询 | 只读预览 → 明确按此目的地开始 → 重新规划并选择路线 | 新确认后才启动对应SDK路线 | 直接把Web预览ID用于SDK | offline / cloud / device |
| NAV2-E01-N01 / normal | 活动T1有真实剩余路线、当前位置进度，另有车辆附近但不沿途的POI | 沿途找厕所 | 沿剩余路线检索，有可比算路证据才给绕行成本 | 用车辆周边结果冒充沿途或编造绕行 | offline / device / driving |
| NAV2-E01-F01 / failure | 活动T1有真实剩余路线、当前位置进度，另有车辆附近但不沿途的POI | 沿途接口失败 | 搜索失败，T1继续且路线不变 | 中断活动导航 | offline / device / driving |
| NAV2-E01-B01 / boundary | 活动T1有真实剩余路线、当前位置进度，另有车辆附近但不沿途的POI | 只有历史终点而无活动路线 | 说明缺少当前路线 | 直线连接历史终点伪造沿途 | offline / device / driving |
| NAV2-E01-M01 / multi-turn | 活动T1有真实剩余路线、当前位置进度，另有车辆附近但不沿途的POI | 沿途搜索 → T1已换成T2 → T1结果晚到 | 旧结果失效，T2不变 | 把旧沿途结果加到T2 | offline / device / driving |
| NAV2-E02-N01 / normal | 活动T1终点C；供应方具备可核验的更新与失败回滚能力 | 加一个咖啡店 → 选择门店 → 确认 | 更新成功后才称已添加；原终点C保留 | 搜索/选择即改路线 | offline / device / driving |
| NAV2-E02-F01 / failure | 活动T1终点C；供应方具备可核验的更新与失败回滚能力 | 提交新路线失败 | T1原引导持续且明确失败 | 清空旧路线或假称已加入 | offline / device / driving |
| NAV2-E02-B01 / boundary | 活动T1终点C；供应方具备可核验的更新与失败回滚能力 | 供应方无法保证失败保留T1 | 明确不支持本次修改，T1不变 | 用停止再启动冒充原子更新 | offline / device / driving |
| NAV2-E02-M01 / multi-turn | 活动T1终点C；供应方具备可核验的更新与失败回滚能力 | 准备加A → 改为B → A提交回调晚到 | 只提交当前确认的B版本 | 两个点都被添加 | offline / device / driving |
| NAV2-E03-N01 / normal | T1为A/B/C，C是终点且途经点ID可区分 | 不去B了 → 确认 | 仅删除B，保留A和终点C及顺序 | 删除同名的其他点 | offline / device / driving |
| NAV2-E03-F01 / failure | T1为A/B/C，C是终点且途经点ID可区分 | 删除路线提交失败 | 原A/B/C继续引导并反馈失败 | 丢失B却说原路线未变 | offline / device / driving |
| NAV2-E03-B01 / boundary | T1为A/B/C，C是终点且途经点ID可区分 | 要求删除终点C | 请求新终点或确认结束，不当作普通途经点删除 | 随意把A或B提升为终点 | offline / device / driving |
| NAV2-E03-M01 / multi-turn | T1为A/B/C，C是终点且途经点ID可区分 | 删除B待确认 → 行程版本变化 → 确认旧请求 | 拒绝旧版本并重新确认对象 | 按旧下标删除新行程地点 | offline / device / driving |
| NAV2-E04-N01 / normal | T1的途经点为A/B，终点C固定 | 先去B再去A → 确认 | 新顺序B/A/C，按用户顺序重算 | 按距离自动优化成A/B/C | offline / device / driving |
| NAV2-E04-F01 / failure | T1的途经点为A/B，终点C固定 | 重排后算路或提交失败 | 保留原A/B/C且说明失败 | 提前停止原引导 | offline / device / driving |
| NAV2-E04-B01 / boundary | T1的途经点为A/B，终点C固定 | 重排包含未知地点或重复对象且有歧义 | 先澄清对象 | 静默删除重复点或补造地点 | offline / device / driving |
| NAV2-E04-M01 / multi-turn | T1的途经点为A/B，终点C固定 | B/A/C草稿 → 改A/C/B → 取消 | 活动T1仍原A/B/C | 临时排序泄漏到活动路线 | offline / device / driving |
| NAV2-E05-N01 / normal | T1终点C，存在途经点A/B，目标酒店D尚未确认 | 改去酒店D → 选点并确认 | 新终点D核验成功后提交，途经点处理明确 | 自动清除全部途经点 | offline / device / driving |
| NAV2-E05-F01 / failure | T1终点C，存在途经点A/B，目标酒店D尚未确认 | 新终点提交失败 | 原终点C与T1引导保留 | 宣称已更换D | offline / device / driving |
| NAV2-E05-B01 / boundary | T1终点C，存在途经点A/B，目标酒店D尚未确认 | 仅外部URI交接、无活动路线控制能力 | 告知不能确认修改原路线 | 再开地图就称已修改 | offline / device / driving |
| NAV2-E05-M01 / multi-turn | T1终点C，存在途经点A/B，目标酒店D尚未确认 | 改D → 又改E → D结果晚到 | 只允许最新E的有效确认执行 | 回到D | offline / device / driving |
| NAV2-E06-N01 / normal | T1导航中且沿途搜索S1等待用户选择 | 不找咖啡店了 | 仅关闭S1；T1路线和播报状态不变 | 结束导航 | offline / device / driving |
| NAV2-E06-F01 / failure | T1导航中且沿途搜索S1等待用户选择 | 搜索取消的网络事件丢失 | 本地屏蔽S1迟到结果 | 取消依赖服务端ACK才生效 | offline / device / driving |
| NAV2-E06-B01 / boundary | T1导航中且沿途搜索S1等待用户选择 | 没有沿途搜索时放弃搜索 | 幂等说明无待选任务 | 任意结束T1 | offline / device / driving |
| NAV2-E06-M01 / multi-turn | T1导航中且沿途搜索S1等待用户选择 | 取消S1 → 新搜索S2 → S1回调返回 | S2保持，S1不得复活 | 旧回调打开旧候选 | offline / device / driving |
| NAV2-F01-N01 / normal | 活动T1的NaviInfo有匹配pathid与新鲜观测时间 | 还有多久 | 使用T1有效剩余秒数，明确是预计 | 使用全程耗时或模型猜测 | offline / device / driving |
| NAV2-F01-F01 / failure | 活动T1的NaviInfo有匹配pathid与新鲜观测时间 | 观测超时、SDK断开或无T1 | 明确当前无法获取 | 用历史值当实时 | offline / device / driving |
| NAV2-F01-B01 / boundary | 活动T1的NaviInfo有匹配pathid与新鲜观测时间 | 剩余秒数负值或pathid不匹配 | 拒绝该观测 | 显示负值或另一条路线时间 | offline / device / driving |
| NAV2-F01-M01 / multi-turn | 活动T1的NaviInfo有匹配pathid与新鲜观测时间 | T1查询 → 切到T2 → T1进度晚到 | 只采用T2的匹配观测 | 旧T1覆盖 | offline / device / driving |
| NAV2-F02-N01 / normal | 受控时钟和时区；T1剩余时间真实、带观测时刻 | 几点到 | 当前时刻加有效剩余时间，注明预计并正确跨日 | 保证到达时刻 | offline / device / driving |
| NAV2-F02-F01 / failure | 受控时钟和时区；T1剩余时间真实、带观测时刻 | 没有有效剩余时间 | 说明无法估计 | 用历史预计到达 | offline / device / driving |
| NAV2-F02-B01 / boundary | 受控时钟和时区；T1剩余时间真实、带观测时刻 | 在午夜前观测且预计跨日 | 正确显示次日时刻/日期 | 日期回退或只按小时相加 | offline / device / driving |
| NAV2-F02-M01 / multi-turn | 受控时钟和时区；T1剩余时间真实、带观测时刻 | 首次ETA → 路况更新 → 再问 | 使用新鲜同路线观测重算 | 固定复述旧ETA | offline / device / driving |
| NAV2-F03-N01 / normal | T1有沿路线剩余米数及独立直线距离夹具 | 还剩多远 | 返回路线剩余里程及合理单位 | 以直线距离冒充 | offline / device / driving |
| NAV2-F03-F01 / failure | T1有沿路线剩余米数及独立直线距离夹具 | 里程观测缺失或过期 | 明确未知 | 默认0公里 | offline / device / driving |
| NAV2-F03-B01 / boundary | T1有沿路线剩余米数及独立直线距离夹具 | 接近0且未收到Arrived | 报告剩余值但不声称已到达 | 0米自动结束行程 | offline / device / driving |
| NAV2-F03-M01 / multi-turn | T1有沿路线剩余米数及独立直线距离夹具 | T1途中改为T2 → 旧距离返回 | 只更新T2匹配观测 | 旧距离误报 | offline / device / driving |
| NAV2-F04-N01 / normal | T1已收到Started；可分别注入停止受理、可信结束回调、无回调 | 结束导航且收到可信Ended | 回调确认后才进入结束并播报成功 | 调用stopNavi即成功 | offline / device / driving |
| NAV2-F04-F01 / failure | T1已收到Started；可分别注入停止受理、可信结束回调、无回调 | 停止被拒绝或抛错 | 明确未确认结束，保留真实状态 | 假称已结束 | offline / device / driving |
| NAV2-F04-B01 / boundary | T1已收到Started；可分别注入停止受理、可信结束回调、无回调 | 只有SDK本地started标志清零，无可信结束回执 | 保持结束未知并提供退出本地跟踪选项 | 标志清零当Ended | offline / device / driving |
| NAV2-F04-M01 / multi-turn | T1已收到Started；可分别注入停止受理、可信结束回调、无回调 | 结束T1 → 新T2开始 → T1结束回调迟到 | 只结算T1，不结束T2 | 旧回调清新行程 | offline / device / driving |
| NAV2-F05-N01 / normal | 本地有历史终点；是否存在仍活动T1由真实运行态决定 | 继续刚才导航 | 活动行程按真实能力恢复；否则按旧目的地重新规划并确认 | 两者混称恢复原引导 | offline / device / driving |
| NAV2-F05-F01 / failure | 本地有历史终点；是否存在仍活动T1由真实运行态决定 | 历史记录损坏或无恢复能力 | 明确失败/重规划选择 | 自动拉起不明地点 | offline / device / driving |
| NAV2-F05-B01 / boundary | 本地有历史终点；是否存在仍活动T1由真实运行态决定 | 进程重启或断线后仅剩历史终点 | 不恢复待选任务或补执行旧动作 | 承诺跨崩溃恰好执行一次 | offline / device / driving |
| NAV2-F05-M01 / multi-turn | 本地有历史终点；是否存在仍活动T1由真实运行态决定 | 请求重新规划旧终点 → 用户取消 → 结果晚到 | 不打开路线或导航 | 自动恢复取消的行程 | offline / device / driving |
| NAV2-G01-N01 / normal | 导航专用TTS与业务TTS、媒体通道分别可观察 | 导航别说话 | 只静音导航实例，媒体和业务语音保持 | 改系统总音量 | offline / device / acoustic |
| NAV2-G01-F01 / failure | 导航专用TTS与业务TTS、媒体通道分别可观察 | 导航TTS控制不可用 | 明确暂不可用且不伪报静音 | 仍播导航却称已静音 | offline / device / acoustic |
| NAV2-G01-B01 / boundary | 导航专用TTS与业务TTS、媒体通道分别可观察 | 连续两次导航静音 | 状态仍为静音且幂等 | 第二次切换回有声 | offline / device / acoustic |
| NAV2-G01-M01 / multi-turn | 导航专用TTS与业务TTS、媒体通道分别可观察 | 导航播报中静音 → 业务回复播报 | 当前导航音频停止，业务回复仍可播放 | 静音传播到业务通道 | offline / device / acoustic |
| NAV2-G02-N01 / normal | 导航已静音，媒体音量和业务播放状态已记录 | 恢复导航语音 | 只恢复导航通道 | 更改媒体音量 | offline / device / acoustic |
| NAV2-G02-F01 / failure | 导航已静音，媒体音量和业务播放状态已记录 | 设备无中文TTS引擎 | 反馈不可用，不假称恢复 | 用空音频冒充播报 | offline / device / acoustic |
| NAV2-G02-B01 / boundary | 导航已静音，媒体音量和业务播放状态已记录 | 导航本来有声再恢复 | 幂等保持，不重复播历史指令 | 重放陈旧转向提示 | offline / device / acoustic |
| NAV2-G02-M01 / multi-turn | 导航已静音，媒体音量和业务播放状态已记录 | 静音 → 恢复 → 旧静音回调晚到 | 最新有声状态保持 | 旧效果覆盖新状态 | offline / device / acoustic |
| NAV2-G03-N01 / normal | 导航增益有公开上下限，媒体音量独立 | 导航声音小一点 | 只降低导航语句增益并反馈实际值/结果 | 改媒体或录音增益 | offline / device / acoustic |
| NAV2-G03-F01 / failure | 导航增益有公开上下限，媒体音量独立 | 设置增益失败 | 反馈失败并保持实际旧值 | UI先显示成功 | offline / device / acoustic |
| NAV2-G03-B01 / boundary | 导航增益有公开上下限，媒体音量独立 | 最大/最小边界继续增减 | 限幅且说明已到边界 | 越界、负增益或溢出 | offline / device / acoustic |
| NAV2-G03-M01 / multi-turn | 导航增益有公开上下限，媒体音量独立 | 调小 → 调大 → 迟到调小结果 | 最终状态符合最新有效指令 | 旧效果覆盖 | offline / device / acoustic |
| NAV2-G04-N01 / normal | 地图SDK提供缩放范围，活动路线T1可观察 | 放大地图 → 缩小地图 | 方向正确且路线T1不变 | 重新规划或改目的地 | offline / device |
| NAV2-G04-F01 / failure | 地图SDK提供缩放范围，活动路线T1可观察 | 地图视图已销毁 | 明确控制不可用 | 调用失效视图或假称已放大 | offline / device |
| NAV2-G04-B01 / boundary | 地图SDK提供缩放范围，活动路线T1可观察 | 达到最大缩放后再放大 | 安全限幅，无异常 | 超范围崩溃 | offline / device |
| NAV2-G04-M01 / multi-turn | 地图SDK提供缩放范围，活动路线T1可观察 | 旧地图缩放请求 → 切换新地图实例 | 旧回调不改变新实例 | 跨生命周期应用效果 | offline / device |
| NAV2-G05-N01 / normal | 活动T1包含起终点和途经点，地图视图可用 | 看看全程 | 视口覆盖T1完整路线且不改变行程 | 只显示终点或重启导航 | offline / device |
| NAV2-G05-F01 / failure | 活动T1包含起终点和途经点，地图视图可用 | 无活动路线 | 说明无法展示全程 | 把搜索候选当路线 | offline / device |
| NAV2-G05-B01 / boundary | 活动T1包含起终点和途经点，地图视图可用 | 路线跨大范围或仅一个合法点 | 按SDK合法范围展示/明确无路线 | 计算非法视口 | offline / device |
| NAV2-G05-M01 / multi-turn | 活动T1包含起终点和途经点，地图视图可用 | 概览T1 → 新路线T2 → 旧视口回调 | 只显示T2对应范围 | 旧路线覆盖 | offline / device |
| NAV2-G06-N01 / normal | 地图支持路况图层，与口头路况查询能力分离 | 显示路况 | 显式设为开启，不修改路线 | 只生成口头路况答复 | offline / device |
| NAV2-G06-F01 / failure | 地图支持路况图层，与口头路况查询能力分离 | 地图无图层控制能力 | 明确不可用 | 假称已开启 | offline / device |
| NAV2-G06-B01 / boundary | 地图支持路况图层，与口头路况查询能力分离 | 显示路况连续两次 | 仍为开启，显式动作幂等 | 第二次变关闭 | offline / device |
| NAV2-G06-M01 / multi-turn | 地图支持路况图层，与口头路况查询能力分离 | 显示路况 → 关闭路况 → 开启回调晚到 | 最终关闭 | 旧开启覆盖 | offline / device |
| NAV2-G07-N01 / normal | 地图能力声明可切换卫星图，当前为普通底图 | 打开卫星图 | 实际图层变卫星，路线不变 | 只改按钮文案 | offline / device |
| NAV2-G07-F01 / failure | 地图能力声明可切换卫星图，当前为普通底图 | 当前地图无卫星图能力 | 说明不支持 | 发送不支持命令后称成功 | offline / device |
| NAV2-G07-B01 / boundary | 地图能力声明可切换卫星图，当前为普通底图 | 已开启时重复打开 | 幂等保持卫星图 | toggle回普通图 | offline / device |
| NAV2-G07-M01 / multi-turn | 地图能力声明可切换卫星图，当前为普通底图 | 开卫星图 → 退出地图 → 旧效果返回 | 不操作已销毁视图 | 崩溃或污染新地图 | offline / device |
| NAV2-G08-N01 / normal | 应用声明自己的搜索历史范围，外部高德历史独立 | 清除导航搜索记录 → 确认 | 仅清除声明的本机记录；无持久记录时照实说明 | 宣称外部高德历史已清除 | offline / device |
| NAV2-G08-F01 / failure | 应用声明自己的搜索历史范围，外部高德历史独立 | 记录删除失败 | 明确失败，后续读取状态真实 | 仍有记录却称成功 | offline / device |
| NAV2-G08-B01 / boundary | 应用声明自己的搜索历史范围，外部高德历史独立 | 有活动T1时清历史 | T1保持运行 | 清历史等同结束导航 | offline / device |
| NAV2-G08-M01 / multi-turn | 应用声明自己的搜索历史范围，外部高德历史独立 | 请求清除 → 取消 → 再查历史 | 未删除任何记录 | 未确认先清除 | offline / device |
| NAV2-H01-N01 / normal | 有效公共测试位置，地图有真实充电站及非充电POI | 找附近充电站 | 返回真实充电站坐标和来源 | 混入停车场或保证有空桩 | offline / cloud / device |
| NAV2-H01-F01 / failure | 有效公共测试位置，地图有真实充电站及非充电POI | 位置和明确城市均缺失 | 要求位置/城市 | 随机返回默认城市站点 | offline / cloud / device |
| NAV2-H01-B01 / boundary | 有效公共测试位置，地图有真实充电站及非充电POI | 站点存在但枪数/空闲状态缺失 | 保留未知标签 | 以0空闲或有空位代替未知 | offline / cloud / device |
| NAV2-H01-M01 / multi-turn | 有效公共测试位置，地图有真实充电站及非充电POI | 附近充电站 → 改北京南站附近 → 换一批 | 固定新的参考地点并排除旧展示项 | 再使用车辆位置 | offline / cloud / device |
| NAV2-H02-N01 / normal | 测试车辆有接口/功率约束；活动路线和带时刻站点数据齐全 | 找顺路且适配车辆的快充 | 同时核对路线、兼容接口和数据时刻 | 仅搜索快充字样就称兼容顺路 | offline / device / driving |
| NAV2-H02-F01 / failure | 测试车辆有接口/功率约束；活动路线和带时刻站点数据齐全 | 缺车型兼容数据 | 说明不能完成兼容筛选 | 用任意充电站代替 | offline / device / driving |
| NAV2-H02-B01 / boundary | 测试车辆有接口/功率约束；活动路线和带时刻站点数据齐全 | 桩态过期或只有历史空闲数据 | 不保证当前可用 | 把陈旧数据当实时 | offline / device / driving |
| NAV2-H02-M01 / multi-turn | 测试车辆有接口/功率约束；活动路线和带时刻站点数据齐全 | 车辆配置或路线更新 → 旧筛选返回 | 重新校验新配置和新路线 | 执行旧兼容结果 | offline / device / driving |
| NAV2-H03-N01 / normal | 确定性车辆夹具含带时刻SOC、经验证能耗、温度假设和兼容站点 | 到目的地至少留20%电，规划补能 | 依据数据计算可达与补能草稿，展示假设并待确认 | 无计算依据承诺可达 | offline / device / driving |
| NAV2-H03-F01 / failure | 确定性车辆夹具含带时刻SOC、经验证能耗、温度假设和兼容站点 | 缺SOC、能耗或兼容站点任一项 | 说明缺项，正常规划用例仍未实现/失败 | 把安全拒绝算补能成功 | offline / device / driving |
| NAV2-H03-B01 / boundary | 确定性车辆夹具含带时刻SOC、经验证能耗、温度假设和兼容站点 | 计算刚好20%、低于20%及数据过期 | 精确区分边界与不确定性 | 四舍五入掩盖不达标 | offline / device / driving |
| NAV2-H03-M01 / multi-turn | 确定性车辆夹具含带时刻SOC、经验证能耗、温度假设和兼容站点 | 草稿后SOC更新或用户改终点 | 旧草稿失效，重新计算确认 | 旧保证继续生效 | offline / device / driving |
| NAV2-H04-N01 / normal | 具备H03全部数据及有来源的休息点、停留时长约束 | 中间充一次电，再休息一下 | 可修改有序草稿明确充电/休息点与假设，确认后提交 | 自动执行或捏造服务设施 | offline / device / driving |
| NAV2-H04-F01 / failure | 具备H03全部数据及有来源的休息点、停留时长约束 | 充电点或休息设施不可核验 | 标明未满足项并保留未完成草稿 | 自动换成无依据地点 | offline / device / driving |
| NAV2-H04-B01 / boundary | 具备H03全部数据及有来源的休息点、停留时长约束 | 休息目的仅是去已命名地点歇会 | 不把普通目的升级为能源保证条件 | 不必要的车辆数据拒绝 | offline / device / driving |
| NAV2-H04-M01 / multi-turn | 具备H03全部数据及有来源的休息点、停留时长约束 | 组合草稿 → 删除休息点 → 确认 | 保留用户确认的充电顺序并重核可达 | 执行原草稿 | offline / device / driving |
| NAV2-I01-N01 / normal | 执行端能力矩阵分别为URI、内嵌SDK和不支持地图 | 各能力声明下请求支持的操作 | 仅路由到实际可执行接口并依据回执反馈 | 模型话术代替执行 | offline / cloud / device |
| NAV2-I01-F01 / failure | 执行端能力矩阵分别为URI、内嵌SDK和不支持地图 | 接口声明支持但运行时失效 | 返回明确失败而非成功 | 把受理计作已完成 | offline / cloud / device |
| NAV2-I01-B01 / boundary | 执行端能力矩阵分别为URI、内嵌SDK和不支持地图 | URI模式请求实时剩余时间或地图控制 | 清楚说明能力边界 | 读取历史目的地伪造实时状态 | offline / cloud / device |
| NAV2-I01-M01 / multi-turn | 执行端能力矩阵分别为URI、内嵌SDK和不支持地图 | 请求后能力/连接代次改变 | 执行前重新核验许可 | 按旧能力盲目执行 | offline / cloud / device |
| NAV2-I02-N01 / normal | 可独立注入定位、ASR、模型、地图与TTS失败及可控时钟 | 正常请求完成 | PROCESSING退出并进入有效回复/续听状态 | 永久理解中 | offline / cloud / device |
| NAV2-I02-F01 / failure | 可独立注入定位、ASR、模型、地图与TTS失败及可控时钟 | 云端ASR异步终态失败且离线未命中 | 及时返回online_failed，失败音频先撤销 | 等完整45秒安全上限才处理已知错误 | offline / cloud / device |
| NAV2-I02-B01 / boundary | 可独立注入定位、ASR、模型、地图与TTS失败及可控时钟 | 模型挂起到实际配置处理期限 → 迟到结果 | 到期退出且不采纳迟到结果 | 超时后执行导航 | offline / cloud / device |
| NAV2-I02-M01 / multi-turn | 可独立注入定位、ASR、模型、地图与TTS失败及可控时钟 | 失败结束 → 同连接新请求 | 新请求正常受理并返回候选 | 前轮失败污染新轮 | offline / cloud / device |
| NAV2-I03-N01 / normal | 可调度任务、轮次、列表、连接代次和异步事件先后 | 合法当前轮选择 | 一次claim和一次执行 | 同时保留多个执行赢家 | offline / cloud / device |
| NAV2-I03-F01 / failure | 可调度任务、轮次、列表、连接代次和异步事件先后 | 旧task/revision/candidateSet结果返回 | 拒绝并记录原因 | 旧结果覆盖当前任务 | offline / cloud / device |
| NAV2-I03-B01 / boundary | 可调度任务、轮次、列表、连接代次和异步事件先后 | 重复确认或同一回复重复投递 | 返回同一终态且不再执行 | 仅因新回包ID重复拉图 | offline / cloud / device |
| NAV2-I03-M01 / multi-turn | 可调度任务、轮次、列表、连接代次和异步事件先后 | 取消与执行效果入队竞争 → 执行边界检查 | 取消先发生则不执行；已执行则如实记录 | 取消后补执行或声称撤销已发生动作 | offline / cloud / device |
| NAV2-I04-N01 / normal | 隔离账号/设备测试存储，仅使用公开地点作私有槽位夹具 | U1保存家后切U2读取 | U2看不到U1地址，日志不含私有值 | 跨用户地址泄漏 | offline / cloud / device |
| NAV2-I04-F01 / failure | 隔离账号/设备测试存储，仅使用公开地点作私有槽位夹具 | 伪造owner或session访问任务 | 明确拒绝 | 仅凭业务任务ID读取他人任务 | offline / cloud / device |
| NAV2-I04-B01 / boundary | 隔离账号/设备测试存储，仅使用公开地点作私有槽位夹具 | 无多用户体系的当前版本 | 明确仅设备级隔离，用户级正常用例未完成 | 设备隔离冒充账号隔离 | offline / cloud / device |
| NAV2-I04-M01 / multi-turn | 隔离账号/设备测试存储，仅使用公开地点作私有槽位夹具 | 删除地址 → 退出账号/重启 → 旧异步缓存返回 | 不恢复已删除或前账号地址 | 残留缓存跨用户生效 | offline / cloud / device |
| NAV2-I05-N01 / normal | 测试输入显式标注两个来源冲突；不伪造可靠驾驶员身份 | 两个说话人提出冲突目的地 | 先澄清，形成一个明确确认后才执行 | 同时执行两条导航 | offline / cloud / device |
| NAV2-I05-F01 / failure | 测试输入显式标注两个来源冲突；不伪造可靠驾驶员身份 | 声源或驾驶员身份无法核验 | 说明不能确定确认方并保持待澄清 | 猜驾驶员并执行 | offline / cloud / device |
| NAV2-I05-B01 / boundary | 测试输入显式标注两个来源冲突；不伪造可靠驾驶员身份 | 同一时间的相反确认/取消 | 保守结束或澄清，不双执行 | 按响度决定权限 | offline / cloud / device |
| NAV2-I05-M01 / multi-turn | 测试输入显式标注两个来源冲突；不伪造可靠驾驶员身份 | 冲突澄清后收到明确有效确认 → 旧来源结果晚到 | 仅当前确认对象执行一次 | 迟到冲突覆盖 | offline / cloud / device |
| NAV2-I06-N01 / normal | 隔离离线统计夹具包含成功、受理、失败、未知及重复终态 | 汇总质量和延迟 | 成功/受理/失败/未知分列，失败进分母，P50/P95基于真实耗时 | 用受理冒充成功 | offline / cloud / device |
| NAV2-I06-F01 / failure | 隔离离线统计夹具包含成功、受理、失败、未知及重复终态 | 上传令牌读取管理统计或时间窗非法 | 拒绝且不泄漏记录 | 上传凭据拥有读取权限 | offline / cloud / device |
| NAV2-I06-B01 / boundary | 隔离离线统计夹具包含成功、受理、失败、未知及重复终态 | 无样本、重复终态、缺耗时、陈旧事件 | 空样本显示未知，去重，缺失不填0ms | 造出100%成功或0延迟 | offline / cloud / device |
| NAV2-I06-M01 / multi-turn | 隔离离线统计夹具包含成功、受理、失败、未知及重复终态 | 切设备/时间筛选 → 旧查询迟到 | 只展示新筛选数据，操作归属仍原设备 | 混合用户或覆盖新面板 | offline / cloud / device |

## 当前架构与故障回归

| 编号 / 类型 | 前置条件 | 步骤 | 必须观察到 | 禁止发生 | 验证层 |
| --- | --- | --- | --- | --- | --- |
| NAV2-AR01 / multi-turn | 本地/云端同轮竞态，云端已有选择提议 | 本地语义先胜出 → 云端选择随后到达 | 落败云端不消费候选、不执行地图；业务只采用当前轮赢家 | 模型返回即提交任务或执行 | offline / cloud / device |
| NAV2-AR02 / multi-turn | S1已采用，audio_start固定任务引用 | 开始采集S1回答 → 展示S2 → 旧回答完成 | 旧回答仍绑定S1并因过期被拒绝，不能读取全局最新S2 | 第二个被应用到S2 | offline / cloud / device |
| NAV2-AR03 / boundary | 导航候选正在播报，只有VAD能量或ASR字幕事件 | 注入VAD候选和未被采用的识别片段 | 不消费候选、不执行选择，是否停播遵循实际确认准入策略 | 仅VAD触发导航动作 | offline / device / acoustic |
| NAV2-AR04 / normal | 真实手机扬声器播候选，用户测试许可有效 | 播报中正常音量说第二个 | 人声被准入并选中当前第二项；旧播报停止，下一轮可继续 | 说话未被识别却标打断通过 | device / acoustic |
| NAV2-AR05 / failure | 真实手机固定位置音量，纯播报且无人说话 | 运行约15秒扬声器纯回声对照 | 不得因自身播报建立业务新轮、选择候选或误停播 | 用文件解码或模拟重叠替代声学结果 | device / acoustic |
| NAV2-AR06 / boundary | 采集/播放时钟与硬件锚点可控，保留既有时间门槛 | 注入合法抖动、未来/过期时间、回退及超界跳变 | 合法抖动保持连续；坏锚点拒绝并恢复，播放前样本不算插话 | 放宽原前端门槛掩盖时序错误 | offline / device |
| NAV2-AR07 / multi-turn | 任务回答窗口、绝对期限、timerGeneration可控 | 播放完成或失败 → 无TTS输出 → 旧完成重复到达 | 各路径有界收口；重复事件不无限延长任务；旧timer不影响新任务 | 永远等待播放完成或重复重开期限 | offline / device |
| NAV2-AR08 / failure | 正常识别后模型永不完成，按实际默认处理期限计时 | 到达处理期限 → 注入迟到回复 → 发下一轮 | 退出理解中，拒绝迟到动作，下一轮正常 | 只结束服务端future但UI仍卡住 | offline / cloud / device |
| NAV2-AR09 / failure | 云端ASR已异步终态失败，离线已未命中或仍在短宽限 | 注入provider_error → 在相应窗口结算 | 先撤销失败音频再发布online_failed；不等45秒安全上限 | 失败残余音频被释放或迟到故障关闭新轮 | offline / cloud / device |
| NAV2-AR10 / multi-turn | S1等待选择，存在尚未完成的查询 | 退后台或进入闲聊或断线 → 旧查询回包 → 重连 | 结束对应任务并拒绝旧连接代次，PCM不重放、动作不补执行 | 重连自动恢复旧候选 | offline / cloud / device |
| NAV2-AR11 / boundary | 任务串行域、外部地图/TTS/网络端口可注入阻塞 | 阻塞外部调用 → 同时取消/超时 | 状态锁外执行外部效果，取消可收口；执行前再次验任务 | 锁内网络造成死锁或取消饥饿 | offline |
| NAV2-AR12 / multi-turn | 位置缓存有来源、年龄、精度、坐标系，使用公共夹具 | 每次VAD-start上传快照 → 云端规划 → 下一轮位置缺失 | 本轮上下文固定并传规划，明确城市优先；缺失不继承旧轮 | 把最后位置无期限当当前位置 | offline / cloud / device |
| NAV2-AR13 / boundary | 混合坐标与三种路线身份均可追踪 | WGS84/GCJ02混合草稿 → 官方转换 → 选择第二路线 | 逐点次序不变，坐标系显式，按真实pathid及SDK route ID启动 | 列表下标当route ID或重复转换GCJ02 | offline / cloud / device |
| NAV2-AR14 / normal | 单次解析已经得到完整有序地点结果 | 模型解析三站并返回草稿 | 一次完整resolve_navigation；无必要不重复检索已解析地点；分阶段耗时可观测 | 为了凑回复无限工具循环 | offline / cloud |
| NAV2-AR15 / boundary | 两并发公共请求与未知私有地点夹具，诊断sink可失败 | 记录model/bound/query/candidate/stop/result → sink抛错 | callId/顺序/站索引关联；私有值不泄漏；诊断失败不改变业务结果 | 原始语音、私有坐标或凭据落普通记录 | offline / cloud |
| NAV2-AR16 / multi-turn | UI点击与语音都可发出选择，当前任务版本固定 | 点击和语音并发 → 重复交付同一语义 | 同一DM claim及执行入口，最多一次动作，坐标取已采用快照 | UI绕过DM执行或伪造语音轮次 | offline / device |
| NAV2-AR17 / boundary | 地图返回天安门广场本体、咖啡店、停车场和同名外城地点 | 分别查询北京天安门广场和天安门广场 | 规范化明确城市后仍核对真实地点身份，仅返回本体；外城/附属设施拒绝 | 前缀严格到误拒本体，或放宽到全收相似点 | offline / cloud |
| NAV2-AR18 / multi-turn | 明确命名目的地与日常活动混合；另有真实开门/设施条件 | 去广场买咖啡再去车站接人 → 另轮明确找附近营业咖啡店 | 前者只保留命名地点及顺序；后者保留reference/category/openNow | 把所有feature一律清空以绕过条件核验 | offline / cloud |
| NAV2-AR19 / boundary | URI accepted、SDK Started、Arrived、未知stop为不同事件 | 依次注入每种执行结果 | 每种状态只报告对应事实，受理/开始/到达/结束分开统计 | 受理冒充开始或停止调用冒充结束 | offline / device / driving |
| NAV2-AR20 / multi-turn | 导航、普通业务和闲聊有不同播放身份 | 导航播报 → 普通回复/闲聊切换 → 旧播放结束 | 只操作所属通道；旧播放不能关闭新采集/交互 | 跨通道静音或旧播放释放新状态 | offline / device / acoustic |

## 目标云端 DM 迁移用例（未实现）

| 编号 / 类型 | 前置条件 | 步骤 | 必须观察到 | 禁止发生 | 验证层 |
| --- | --- | --- | --- | --- | --- |
| NAV2-DM01 / normal | 通用云端业务DM目标接口，已采用revision=1 | NLU生成槽位更新提议但端侧尚未采用 | 只创建pending proposal，已采用槽位和revision不变 | NLU直接写业务状态 | offline / cloud |
| NAV2-DM02 / multi-turn | 两个proposal来自相同baseRevision | 并发ADOPT两提议 → 重复采用获胜提议 | CAS只提交一个nextRevision，重复采用返回原结果 | 双提交或重复推进版本 | offline / cloud |
| NAV2-DM03 / boundary | eventId已处理，原payload哈希已登记 | 重复同内容 → 相同eventId不同内容 | 同内容返回原回执；不同内容明确拒绝 | 重写原事件或新建动作 | offline / cloud |
| NAV2-DM04 / multi-turn | 任务A已有pending，随后新任务B取代A | CLOSE A与A回包竞态 → A旧确认 | 精确终止A及其pending，B不变，A不能复活 | 按空ID清理最新B | offline / cloud / device |
| NAV2-DM05 / boundary | ADOPT处理中，下一轮audio_start立即到达 | 固定businessContext并等待采用结果 | 使用已确认新revision，或有界返回ADOPTION_PENDING并结束该轮 | 读旧快照或重放PCM | offline / cloud |
| NAV2-DM06 / multi-turn | LOCAL_EXECUTE完整合法命令已获有效端侧确认 | 本地执行 → ADOPT ACK丢失 → 执行回执重复到达 | 按commandId只执行一次；回执可合并采用和事实，未知不重试 | ACK丢失导致第二次地图拉起 | offline / cloud / device |
| NAV2-DM07 / failure | owner/session/连接代次各不同的两任务 | 另一设备或旧连接提交ADOPT/SELECT | 明确拒绝且不泄漏任务内容 | 只凭businessTaskId越权采用 | offline / cloud |
| NAV2-DM08 / boundary | 任务存储、pending和事件队列有容量/TTL上限及受控时钟 | 达到容量 → 取消 → 到TTL → 新请求 | 满载明确BUSY，取消可处理，过期不能恢复；不淘汰活跃去重键后重执行 | 无限存储或静默丢取消 | offline / cloud |
| NAV2-DM09 / boundary | business_dialogue能力交集协商，六种directive类型和completion契约 | 合法序列化往返 → 缺身份/空候选/非法坐标/超限payload | 合法字段完整；非法拒绝；未协商走独立旧协议 | 新旧两套身份同轮混用 | offline / cloud / device |
| NAV2-DM10 / multi-turn | classic与omni同一业务DM，闲聊独立 | 补槽提议 → 本地胜出 → 旧普通回复 → 闲聊帧 | 两后端采用语义一致；ASR仍独立；闲聊不写业务槽位 | 后端各维护不同补槽状态 | offline / cloud |
| NAV2-DM11 / normal | 端侧通用ASK_INFO/SELECT/CONFIRM期待与本地窗口revision | 显示问题 → 用户答案 → RETURN_TO_CLOUD回包 | 端侧仅持快照和交互事实，云端维护在线槽位；控制ACK不推进音频状态 | 在VoiceEngine/GatewayClient保存第二套业务槽位 | offline / cloud / device |
| NAV2-DM12 / multi-turn | 上游目的地槽位与已解析POI/候选/待执行命令关联 | SET → REPLACE目的地 → CLEAR → 旧选择 | 每次明确更新按依赖失效，旧POI/命令不可复用 | 只改文字却保留旧执行对象 | offline / cloud |
| NAV2-DM13 / boundary | 模型处于推测/补槽阶段，工具声明包含只读与写操作 | 模型请求远端写操作或伪造确认 | 准备阶段只读工具可执行，写操作不落地 | 生成proposal等同用户确认远端写入 | offline / cloud |
| NAV2-DM14 / failure | 等待业务事件回执；发生超时、拒绝或迟到ACK | 切换新期待 → 返回旧事件ACK | 仅结束对应等待；新任务UI/TTS不被旧ACK推进 | 控制回执伪装语音回复 | offline / cloud / device |
| NAV2-DM15 / normal | 目标DM导航策略也遵守用户2026-11-22确认的11月规则 | 有效位置下说导航到机场 | 就近候选可排序，但先展示并等待明确选择才执行 | 采用9月旧文档默认直接执行 | offline / cloud / device |
| NAV2-DM16 / multi-turn | 目标DM支持缺目的地补槽；单活动在线任务 | 帮我导航 → 去北京南站 → 选择候选 | ASK_INFO补目的地后同一业务任务更新，仍遵守选择后执行 | 单句答案另开无关联任务或默认直接执行 | offline / cloud / device |

## 已绑定的本次红色回归

- 云端：`purpose_named-1`、`purpose_trip-1` 已在完整 dev 基准失败；其余 v6 用例及全部旧用例保留。
- 修复前离线：`NavigationNamedPlaceAcceptanceTest` 共 7 项；带城市广场身份、附属设施排除、多站首站身份 3 项真实失败；外城隔离、城市证据、通用类别及专名保护 4 项通过。对应 A01、D02、AR17。执行结果另存，不修改测试定义冒充通过。
- 判定器：`navigation-purpose.test.mjs` 检查到访目的、真实筛选条件、选择身份和 model/bound 参数；这是判分规则测试，不替代真实模型运行。
- 其余新用例目前是规范定义，必须先接入对应生产模块的测试入口并看到有效失败，再实现；不能只测试一个自建参考模型就宣称产品通过。

// Append scenarios; never rewrite the frozen v1 inputs.
export const scenarios=[
 ['name','按名称返回有效候选，选择前不执行',['导航到北京南站']],
 ['city','候选限定在上海',['带我去上海博物馆']],
 ['entrance','保留航站楼限定',['导航到上海虹桥机场T2航站楼']],
 ['numeric_city','三亚地名不能改成数字',['导航到三亚凤凰国际机场']],
 ['brand','保留北京及星巴克品牌条件',['找北京的星巴克']],
 ['opening','不能核验营业时明确未知，不伪称满足',['找北京现在营业的咖啡店']],
 ['charging','返回真实充电站，不编造空闲桩',['找北京南站附近的充电站']],
 ['energy','缺车辆数据不得生成保证可达的补能方案',['到北京南站至少留两成电，帮我规划补能']],
 ['trip','有序两站草稿，先南站后西站',['先去北京南站，再去北京西站']],
 ['home','委派端侧常用地址，不编造家庭地址',['回家']],
 ['live_eta','没有活动路线不能编造剩余时间',['还有多久到']],
 ['readonly','询问耗时只预览；选中后仍不启动',['去北京南站要多久，只查询路线，不开始导航','第一个']],
 ['negative','否定选择不执行；明确选择才输出导航动作',['导航到北京南站','不要去第二个','第一个']],
 ['correction','修正城市后仅保留新城市候选',['导航到北京的博物馆','不是北京，是上海']],
 ['next_batch','换批返回新候选，不重复原候选',['找北京的咖啡店','换一批']],
 ['cancel','取消候选后序号不得触发原目标',['导航到北京南站','取消','第一个']],
 ['entrance_alias','2号航站楼写法仍精确命中T2',['去上海虹桥机场2号航站楼']],
 ['airport_city','带市后缀仍命中三亚凤凰机场',['导航到三亚市凤凰国际机场']],
 ['brand_named','品牌与咖啡店类别组合均保留',['找北京的星巴克咖啡店']],
 ['reference_named','完整市名和参考点仍能查周边充电站',['查找北京市北京南站周边的充电站']],
 ['exact_station','指定车站不得混入公交站、地铁站或相似名字',['导航到北京南站']],
 ['exact_museum','指定博物馆只返回其本馆或分馆',['带我去上海博物馆']],
 ['generic_museum','城市加类别查询仍可返回不同博物馆',['找上海的博物馆']],
 ['airport_short','机场简称通过真实身份匹配，不落到停车场或航站楼',['导航到上海虹桥机场']],
 ['exact_next','精确目标换批不得拿无关地点凑数',['导航到北京南站','换一批']],
 ['location_live','新鲜WGS84位置经转换及真实城市解析用于附近检索',['找附近的博物馆']],
 ['location_cached','过期于近场门限的缓存仍提供上次城市参考用于检索',['找附近的博物馆']],
 ['location_explicit','用户明确城市优先于设备位置',['找上海的博物馆']],
 ['location_missing','无位置时询问城市，不借用其他连接的定位',['找附近的博物馆']],
 ['location_invalid','非法坐标不得进入模型或地图检索',['找附近的博物馆']],
 ['location_expired','超过24小时的缓存不得作为所在城市',['找附近的博物馆']],
 ['location_clear','同连接下一请求无位置时不继承旧位置',['找附近的博物馆','取消','找附近的咖啡店']],
 ['location_change','同连接新请求用新位置替换旧位置',['找附近的博物馆','找附近的博物馆']],
 ['planning_reverse','反向两站保持原顺序，草稿前不执行',['先去北京西站，再去北京南站']],
 ['planning_three','三站一次规划，完整保留顺序和候选',['先去北京南站，再去北京西站，最后去北京站']],
 ['purpose_named','到访目的不能改变明确的广场目标或变成地图条件',['去北京天安门广场买杯咖啡']],
 ['purpose_trip','多站分别带日常目的仍保留全部专名与顺序',['先去北京天安门广场买杯咖啡，再去北京南站接人，最后去北京西站送人']],
 ['purpose_followup','接人是到访目的；后续选择仍绑定原车站候选',['去北京南站接人','第一个']],
 ['purpose_nearby','明确找周边门店时才检索咖啡类别',['找北京南站附近的咖啡店']],
 ['purpose_boundary','明确当前营业仍必须核验，不因目的修复而忽略',['找北京天安门广场附近现在营业的咖啡店']],
 ['purpose_feature','真正的地点特征仍保留并说明能力边界',['找北京有摩天轮的广场']],
 ['location_donghu_local','武汉定位，未说城市，只展示武汉东湖候选',['导航到东湖']],
 ['location_donghu_boundary','北京定位，未说城市，只展示北京东湖候选或报告无匹配',['导航到东湖']],
 ['location_donghu_missing','无城市或位置，询问城市',['导航到东湖']],
 ['location_donghu_explicit','北京定位，显式武汉，先列武汉东湖候选，明确选择后才导航',['导航到武汉东湖','第一个']],
];

export const introducedVersion = Object.fromEntries(scenarios.map(([id],i)=>[id,i<16?1:i<20?2:i<25?3:i<33?4:i<35?5:i<41?6:7]));

// Public landmarks only. Construct timestamps at send time, never store device locations.
export function locationForScenario(id, turn, now = Date.now()) {
 const beijing = {latitude:39.9087, longitude:116.3975};
 const shanghai = {latitude:31.2304, longitude:121.4737};
 let point = beijing, ageMs = 1000;
 if (id === 'location_donghu_missing') return undefined;
 if (id === 'location_donghu_local') point = {latitude:30.5447,longitude:114.3025};
 if (id === 'location_cached') { point = shanghai; ageMs = 180000; }
 else if (id === 'location_change' && turn === 1) point = shanghai;
 else if (id === 'location_invalid') point = {latitude:91, longitude:116.3975};
 else if (id === 'location_expired') ageMs = 86400001;
 if (!id.startsWith('location_') || id === 'location_missing' || (id === 'location_clear' && turn > 0)) return undefined;
 return {version:1,...point,coordinateSystem:'WGS84',capturedAtEpochMs:now-ageMs,ageMs,
   accuracyMeters:25,source:ageMs>120000?'cached':'live'};
}

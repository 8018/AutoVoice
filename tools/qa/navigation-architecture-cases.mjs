// Current invariants and future migration targets are deliberately separate profiles.
const current=[
 ['AR01',['I03','B02'],'multi-turn','本地/云端同轮竞态，云端已有选择提议','本地语义先胜出 → 云端选择随后到达','落败云端不消费候选、不执行地图；业务只采用当前轮赢家','模型返回即提交任务或执行','offline,cloud,device'],
 ['AR02',['I03','B02'],'multi-turn','S1已采用，audio_start固定任务引用','开始采集S1回答 → 展示S2 → 旧回答完成','旧回答仍绑定S1并因过期被拒绝，不能读取全局最新S2','第二个被应用到S2','offline,cloud,device'],
 ['AR03',['B01','B02','I03'],'boundary','导航候选正在播报，只有VAD能量或ASR字幕事件','注入VAD候选和未被采用的识别片段','不消费候选、不执行选择，是否停播遵循实际确认准入策略','仅VAD触发导航动作','offline,device,acoustic'],
 ['AR04',['B01','B02'],'normal','真实手机扬声器播候选，用户测试许可有效','播报中正常音量说第二个','人声被准入并选中当前第二项；旧播报停止，下一轮可继续','说话未被识别却标打断通过','device,acoustic'],
 ['AR05',['B01','I03'],'failure','真实手机固定位置音量，纯播报且无人说话','运行约15秒扬声器纯回声对照','不得因自身播报建立业务新轮、选择候选或误停播','用文件解码或模拟重叠替代声学结果','device,acoustic'],
 ['AR06',['B01','B02','I02'],'boundary','采集/播放时钟与硬件锚点可控，保留既有时间门槛','注入合法抖动、未来/过期时间、回退及超界跳变','合法抖动保持连续；坏锚点拒绝并恢复，播放前样本不算插话','放宽原前端门槛掩盖时序错误','offline,device'],
 ['AR07',['B01','B09'],'multi-turn','任务回答窗口、绝对期限、timerGeneration可控','播放完成或失败 → 无TTS输出 → 旧完成重复到达','各路径有界收口；重复事件不无限延长任务；旧timer不影响新任务','永远等待播放完成或重复重开期限','offline,device'],
 ['AR08',['I02','I03'],'failure','正常识别后模型永不完成，按实际默认处理期限计时','到达处理期限 → 注入迟到回复 → 发下一轮','退出理解中，拒绝迟到动作，下一轮正常','只结束服务端future但UI仍卡住','offline,cloud,device'],
 ['AR09',['I02','I03'],'failure','云端ASR已异步终态失败，离线已未命中或仍在短宽限','注入provider_error → 在相应窗口结算','先撤销失败音频再发布online_failed；不等45秒安全上限','失败残余音频被释放或迟到故障关闭新轮','offline,cloud,device'],
 ['AR10',['B07','I03'],'multi-turn','S1等待选择，存在尚未完成的查询','退后台或进入闲聊或断线 → 旧查询回包 → 重连','结束对应任务并拒绝旧连接代次，PCM不重放、动作不补执行','重连自动恢复旧候选','offline,cloud,device'],
 ['AR11',['I03'],'boundary','任务串行域、外部地图/TTS/网络端口可注入阻塞','阻塞外部调用 → 同时取消/超时','状态锁外执行外部效果，取消可收口；执行前再次验任务','锁内网络造成死锁或取消饥饿','offline'],
 ['AR12',['A05','A03'],'multi-turn','位置缓存有来源、年龄、精度、坐标系，使用公共夹具','每次VAD-start上传快照 → 云端规划 → 下一轮位置缺失','本轮上下文固定并传规划，明确城市优先；缺失不继承旧轮','把最后位置无期限当当前位置','offline,cloud,device'],
 ['AR13',['D02','D05'],'boundary','混合坐标与三种路线身份均可追踪','WGS84/GCJ02混合草稿 → 官方转换 → 选择第二路线','逐点次序不变，坐标系显式，按真实pathid及SDK route ID启动','列表下标当route ID或重复转换GCJ02','offline,cloud,device'],
 ['AR14',['A01','D02','I02'],'normal','单次解析已经得到完整有序地点结果','模型解析三站并返回草稿','一次完整resolve_navigation；无必要不重复检索已解析地点；分阶段耗时可观测','为了凑回复无限工具循环','offline,cloud'],
 ['AR15',['I06','I04'],'boundary','两并发公共请求与未知私有地点夹具，诊断sink可失败','记录model/bound/query/candidate/stop/result → sink抛错','callId/顺序/站索引关联；私有值不泄漏；诊断失败不改变业务结果','原始语音、私有坐标或凭据落普通记录','offline,cloud'],
 ['AR16',['B02','D05','I03'],'multi-turn','UI点击与语音都可发出选择，当前任务版本固定','点击和语音并发 → 重复交付同一语义','同一DM claim及执行入口，最多一次动作，坐标取已采用快照','UI绕过DM执行或伪造语音轮次','offline,device'],
 ['AR17',['A01','D02'],'boundary','地图返回天安门广场本体、咖啡店、停车场和同名外城地点','分别查询北京天安门广场和天安门广场','规范化明确城市后仍核对真实地点身份，仅返回本体；外城/附属设施拒绝','前缀严格到误拒本体，或放宽到全收相似点','offline,cloud'],
 ['AR18',['A01','A08','D02'],'multi-turn','明确命名目的地与日常活动混合；另有真实开门/设施条件','去广场买咖啡再去车站接人 → 另轮明确找附近营业咖啡店','前者只保留命名地点及顺序；后者保留reference/category/openNow','把所有feature一律清空以绕过条件核验','offline,cloud'],
 ['AR19',['I01','I06'],'boundary','URI accepted、SDK Started、Arrived、未知stop为不同事件','依次注入每种执行结果','每种状态只报告对应事实，受理/开始/到达/结束分开统计','受理冒充开始或停止调用冒充结束','offline,device,driving'],
 ['AR20',['B01','I03'],'multi-turn','导航、普通业务和闲聊有不同播放身份','导航播报 → 普通回复/闲聊切换 → 旧播放结束','只操作所属通道；旧播放不能关闭新采集/交互','跨通道静音或旧播放释放新状态','offline,device,acoustic'],
];
const future=[
 ['DM01',['I03'],'normal','通用云端业务DM目标接口，已采用revision=1','NLU生成槽位更新提议但端侧尚未采用','只创建pending proposal，已采用槽位和revision不变','NLU直接写业务状态','offline,cloud'],
 ['DM02',['I03'],'multi-turn','两个proposal来自相同baseRevision','并发ADOPT两提议 → 重复采用获胜提议','CAS只提交一个nextRevision，重复采用返回原结果','双提交或重复推进版本','offline,cloud'],
 ['DM03',['I03'],'boundary','eventId已处理，原payload哈希已登记','重复同内容 → 相同eventId不同内容','同内容返回原回执；不同内容明确拒绝','重写原事件或新建动作','offline,cloud'],
 ['DM04',['I03','B07'],'multi-turn','任务A已有pending，随后新任务B取代A','CLOSE A与A回包竞态 → A旧确认','精确终止A及其pending，B不变，A不能复活','按空ID清理最新B','offline,cloud,device'],
 ['DM05',['I03'],'boundary','ADOPT处理中，下一轮audio_start立即到达','固定businessContext并等待采用结果','使用已确认新revision，或有界返回ADOPTION_PENDING并结束该轮','读旧快照或重放PCM','offline,cloud'],
 ['DM06',['I03','D01'],'multi-turn','LOCAL_EXECUTE完整合法命令已获有效端侧确认','本地执行 → ADOPT ACK丢失 → 执行回执重复到达','按commandId只执行一次；回执可合并采用和事实，未知不重试','ACK丢失导致第二次地图拉起','offline,cloud,device'],
 ['DM07',['I04','I03'],'failure','owner/session/连接代次各不同的两任务','另一设备或旧连接提交ADOPT/SELECT','明确拒绝且不泄漏任务内容','只凭businessTaskId越权采用','offline,cloud'],
 ['DM08',['I02','I03'],'boundary','任务存储、pending和事件队列有容量/TTL上限及受控时钟','达到容量 → 取消 → 到TTL → 新请求','满载明确BUSY，取消可处理，过期不能恢复；不淘汰活跃去重键后重执行','无限存储或静默丢取消','offline,cloud'],
 ['DM09',['I01','I03'],'boundary','business_dialogue能力交集协商，六种directive类型和completion契约','合法序列化往返 → 缺身份/空候选/非法坐标/超限payload','合法字段完整；非法拒绝；未协商走独立旧协议','新旧两套身份同轮混用','offline,cloud,device'],
 ['DM10',['I02','I03'],'multi-turn','classic与omni同一业务DM，闲聊独立','补槽提议 → 本地胜出 → 旧普通回复 → 闲聊帧','两后端采用语义一致；ASR仍独立；闲聊不写业务槽位','后端各维护不同补槽状态','offline,cloud'],
 ['DM11',['I03','B02'],'normal','端侧通用ASK_INFO/SELECT/CONFIRM期待与本地窗口revision','显示问题 → 用户答案 → RETURN_TO_CLOUD回包','端侧仅持快照和交互事实，云端维护在线槽位；控制ACK不推进音频状态','在VoiceEngine/GatewayClient保存第二套业务槽位','offline,cloud,device'],
 ['DM12',['I03','B04'],'multi-turn','上游目的地槽位与已解析POI/候选/待执行命令关联','SET → REPLACE目的地 → CLEAR → 旧选择','每次明确更新按依赖失效，旧POI/命令不可复用','只改文字却保留旧执行对象','offline,cloud'],
 ['DM13',['I01'],'boundary','模型处于推测/补槽阶段，工具声明包含只读与写操作','模型请求远端写操作或伪造确认','准备阶段只读工具可执行，写操作不落地','生成proposal等同用户确认远端写入','offline,cloud'],
 ['DM14',['I02','I03'],'failure','等待业务事件回执；发生超时、拒绝或迟到ACK','切换新期待 → 返回旧事件ACK','仅结束对应等待；新任务UI/TTS不被旧ACK推进','控制回执伪装语音回复','offline,cloud,device'],
 ['DM15',['A01','A05','B02'],'normal','目标DM导航策略也遵守用户2026-11-22确认的11月规则','有效位置下说导航到机场','就近候选可排序，但先展示并等待明确选择才执行','采用9月旧文档默认直接执行','offline,cloud,device'],
 ['DM16',['A01','I03'],'multi-turn','目标DM支持缺目的地补槽；单活动在线任务','帮我导航 → 去北京南站 → 选择候选','ASK_INFO补目的地后同一业务任务更新，仍遵守选择后执行','单句答案另开无关联任务或默认直接执行','offline,cloud,device'],
];
function convert(items,profile) {
 return items.map(([id,productIds,category,given,steps,expected,forbidden,layers])=>({
  id:`NAV2-${id}`,productIds,category,profile,given,steps:steps.split(' → '),expected:[expected],forbidden:[forbidden],requiredLayers:layers.split(','),
  execution:{status:profile==='future-business-dm'?'not_implemented':'not_run',evidence:[]}
 }));
}
export const architectureCases=[...convert(current,'current-architecture'),...convert(future,'future-business-dm')];

export const cityScopeV1 = convert([
 ['CITY-01',['A01','A03','B01'],'normal','设备位于武汉','导航到东湖','仅展示武汉东湖候选，等待选择','全国检索或直接执行','offline,cloud'],
 ['CITY-02',['A01','A03'],'boundary','设备位于北京，本地可能有同名地点','导航到东湖','仅展示北京同名地点或说明本地无匹配','返回武汉东湖或以服务异常冒充无匹配','offline,cloud'],
 ['CITY-03',['A03','I03'],'failure','本轮缺少有效城市和定位','导航到东湖','询问所在城市或位置','根据知名度猜测武汉或展示全国结果','offline,cloud'],
 ['CITY-04',['A01','A03','B01','B02'],'multi-turn','设备位于北京，用户明确要求武汉','导航到武汉东湖 → 第一个','先列武汉候选，后绑定当前第一项身份及坐标执行','自动执行或选到北京同名地点','offline,cloud'],
], 'current-architecture');

// Supplemental controller regressions; the published v2 catalogue stays reproducible.
export const dmLifecycleV1 = convert([
 ['DM-A01',['I03','B02'],'multi-turn','已唤醒并准入输入','旧续听窗口结束 → 当前输入收尾','当前轮进入 PROCESSING','清除活跃轮的准入','offline'],
 ['DM-A02',['I03'],'failure','唤醒事件产生多个有序通知','第一个观察者抛异常 → 通知状态','发布 LISTENING，队列可继续工作','遗留未发布状态','offline'],
 ['DM-A03',['I03'],'boundary','连续交互且各阶段未超时','累计超过60秒 → 播放结束 → 空闲窗口到期','正常播完，续听阶段到期后关闭','按交互总时长中断播报','offline'],
], 'current-architecture');

export const simulatedDoaV1 = convert([
 ['DOA-01',['I03'],'normal','手机首次启动','在音区1唤醒 → 继续对话','默认音区1，唤醒后允许跟进','唤醒前执行业务','offline,device'],
 ['DOA-02',['I03'],'normal','音区1对话中','切换2 → 普通指令 → 重新唤醒','切换后等待唤醒，唤醒后开启音区2识别','普通指令继承旧授权','offline,cloud,device'],
 ['DOA-03',['I03'],'boundary','音区2已唤醒','重复选择2 → 旋转 → 重启进程','重复选择保持对话，旋转保持选择，重启恢复1并等待唤醒','重启恢复授权','offline,device'],
 ['DOA-04',['I03'],'multi-turn','音区1观察器已经排队唤醒事件','切换2 → 切回1 → 投递旧事件','旧观察器事件失效，当代唤醒才开启录音','相同编号恢复旧授权','offline,cloud,device'],
 ['DOA-05',['I03'],'boundary','录音、上传、等待回复或播报中','在各阶段切换声源 → 重新唤醒','旧音频和回复失效，新声源可用','跨轮提交或播报','offline,device'],
 ['DOA-06',['I03','B02'],'multi-turn','音区1正在选择候选','切换2 → 唤醒 → 说第二个','要求新的目的地信息','启动旧目的地','offline,cloud,device'],
 ['DOA-07',['I03','I01'],'normal','已启动导航','切换声源 → 唤醒 → 查询当前导航','既有导航继续，可查询其运行状态','取消既有导航或恢复旧对话','offline,device,driving'],
 ['DOA-08',['I03'],'failure','旧请求尚未完成','切换时注入重置错误或断网 → 投递旧回复','保持未授权并允许恢复','执行旧候选或播报旧回复','offline,cloud,device'],
 ['DOA-09',['I03'],'multi-turn','音区1有可指代的话题','切换2 → 唤醒 → 使用旧话题的省略指令','要求补充信息，独立服务端会话','沿用旧记忆','offline,cloud,device'],
], 'current-architecture');

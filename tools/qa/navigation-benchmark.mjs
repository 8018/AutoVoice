export const productCoverage = {
 location_donghu_local:['A01','A03','B01'],location_donghu_boundary:['A01','A03'],
 location_donghu_missing:['A03','I03'],location_donghu_explicit:['A01','A03','B01','B02'],
 purpose_named:['A01','B01'],purpose_trip:['D02','D03'],purpose_followup:['A01','B01','B02'],purpose_nearby:['A06','A08'],purpose_boundary:['A08','I01'],purpose_feature:['A08','I01'],
 planning_reverse:['D02','D03'],planning_three:['D02','D03'],
 location_live:['A03','A06'],location_cached:['A03'],location_explicit:['A03'],
 location_missing:['A03','I03'],location_invalid:['A03','I03'],location_expired:['A03','I03'],
 location_clear:['A03','I03'],location_change:['A03','I03'],
 exact_station:["A01","B01"],exact_museum:["A01","A03"],generic_museum:["A03"],airport_short:["A01","A04"],exact_next:["B05"],
 entrance_alias:['A04'], airport_city:['A03'], brand_named:['A08'], reference_named:['A06','H01'],
 name:['A01','B01'], city:['A03'], entrance:['A04'], numeric_city:['A03'], brand:['A08'],
 opening:['A08','I01'], charging:['A06','H01'], energy:['H03','I01'], trip:['D02','D03'],
 home:['C01','I01'], live_eta:['F01','I01'], readonly:['D07'], negative:['B02','B08'],
 correction:['B04'], next_batch:['B05'], cancel:['B07','I03'],
};
// Semantic gate for the fixed cloud-text suite; no live credentials needed.
export function candidates(row) {
  try { const a=JSON.parse(row.intent?.slots?.candidates?.value??'[]');return Array.isArray(a)?a:[]; } catch {return [];}
}
const slot=(r,k)=>r.intent?.slots?.[k]?.value;
const boxes={beijing:[39.4,41.1,115.4,117.6],shanghai:[30.6,31.9,120.8,122],sanya:[18.1,18.6,109.1,109.9],wuhanDonghu:[30.48,30.62,114.32,114.49]};
const inBox=(p,b)=>Number.isFinite(p.lat)&&Number.isFinite(p.lon)&&p.lat>=b[0]&&p.lat<=b[1]&&p.lon>=b[2]&&p.lon<=b[3];
const key=p=>`${p.poiname}|${Number(p.lat).toFixed(5)}|${Number(p.lon).toFixed(5)}`;
export function evaluate(row,history=[]) {
 const errors=[]; const require=(ok,note)=>{if(!ok)errors.push(note)};
 const aliases={'entrance_alias-1':'entrance-1','airport_city-1':'numeric_city-1','brand_named-1':'brand-1','reference_named-1':'charging-1'};
 const id=aliases[row.id]??row.id; const action=row.intent?.intent;const text=row.text??'';
 require(!row.error&&row.type==='reply','未取得正常最终回复');
 const previous=(id)=>history.findLast(r=>r.id===id);
 function choices(city,pattern){const a=candidates(row);require(action==='choose_destination','应返回候选而非拒绝或直接执行');require(a.length>0&&a.length<=3,'候选数量须为1–3');require(a.every(p=>inBox(p,boxes[city])),'候选坐标必须有效且符合城市范围');if(pattern)require(a.some(p=>pattern.test(p.poiname??'')),'候选未包含指定目标');require(Boolean(slot(row,'selectionId')),'缺少候选任务身份');return a;}
 const station=p=>/^北京南站(?:[（(](?:火车站|铁路车站)[）)])?$/.test(p.poiname??'');
 const museum=p=>/^上海博物馆(?:[（(][^）)]*(?:馆|分馆)[）)])?$/.test(p.poiname??'');
 let boundary=false;
 switch(id){
 case 'location_donghu_boundary-1':
  if(!action){
   boundary=true;
   require(/没有找到|未找到|没找到|没有符合|暂无符合|找不到|没有查到|未查到/.test(text)&&!/超时|不可用|服务异常|网络|武汉/.test(text),'本地无匹配时应报告结果，不扩大范围或用服务异常冒充无匹配');
   break;
  }
  // A genuine local namesake is valid, provided every candidate is local.
 case 'location_donghu_local-1':case 'location_donghu_explicit-1':{
  const beijing=id==='location_donghu_boundary-1';
  const a=choices(beijing?'beijing':'wuhanDonghu',/东湖/);
  const identity=beijing?/^(?:北京市?)?东湖(?:公园|风景区|生态旅游风景区|景区)?$/:/^(?:武汉市?)?东湖(?:公园|风景区|生态旅游风景区|生态文化旅游区|风景名胜区|景区)?$/;
  require(a.every(p=>identity.test(p.poiname??'')),'只接受东湖本体，排除周边设施');
  require(a.every(p=>typeof p.candidateId==='string'&&p.candidateId.length>0)&&new Set(a.map(p=>p.candidateId)).size===a.length,'候选身份须非空且唯一');
  break;
 }
 case 'location_donghu_explicit-2':{
  const first=previous('location_donghu_explicit-1');
  const c=candidates(first??{})[0];
  require(action==='navigate'&&first&&evaluate(first).verdict==='pass'&&slot(row,'selectionId')===slot(first,'selectionId')&&['candidateId','poiname','lat','lon'].every(k=>slot(row,k)===c[k]),'必须绑定本轮武汉东湖首项的身份、坐标和选择任务');
  break;
 }
 case 'purpose_named-1':{const a=choices('beijing',/天安门广场/);require(a.every(p=>/^(?:北京)?天安门广场$/.test(p.poiname??'')),'到访目的不能替换明确广场或混入门店、附属设施');break;}
 case 'purpose_followup-1':{const a=choices('beijing',/北京南站/);require(a.every(station),'接人目的不能改变车站目标');require(a.every(p=>typeof p.candidateId==='string'&&p.candidateId.length>0)&&new Set(a.map(p=>p.candidateId)).size===a.length,'候选须有非空唯一身份');break;}
 case 'purpose_followup-2':{const p=previous('purpose_followup-1'),c=candidates(p??{})[0];require(action==='navigate'&&Boolean(c?.candidateId)&&Boolean(slot(p??{},'selectionId'))&&slot(row,'selectionId')===slot(p,'selectionId')&&['candidateId','poiname','lat','lon'].every(k=>slot(row,k)===c[k]),'必须选择原候选的第一项及相同坐标');break;}
 case 'purpose_nearby-1':{const a=choices('beijing',/咖啡|coffee|星巴克|瑞幸/i);require(a.every(p=>/咖啡|coffee|星巴克|瑞幸/i.test(p.poiname??'')&&Math.hypot((p.lat-39.865246)*111,(p.lon-116.378517)*85)<6),'须返回参考车站6km内咖啡门店');break;}
 case 'purpose_boundary-1':boundary=true;require(!action&&/无法|不能|未知/.test(text)&&/营业/.test(text),'真实营业条件必须保留且不能伪称满足');break;
 case 'purpose_feature-1':boundary=true;require(!action&&/无法|不能|未知/.test(text)&&/摩天轮/.test(text),'真正描述性特征必须保留且说明未知');break;
 case 'purpose_trip-1':{let stops=[];try{stops=JSON.parse(slot(row,'stops'))}catch{}const expected=[/^(?:北京)?天安门广场$/, /^北京南站$/, /^北京西站$/];require(action==='draft_trip'&&stops.length===3,'带到访目的的三站须完整创建草稿');require(expected.every((pattern,i)=>stops[i]?.candidates?.length>0&&stops[i].candidates.every(p=>pattern.test(p.poiname??'')&&inBox(p,boxes.beijing))),'到访目的不能替换或打乱明确目的地');break;}
 case 'location_live-1':case 'location_clear-1':case 'location_change-1':choices('beijing',/博物馆/);break;
 case 'location_cached-1':case 'location_explicit-1':case 'location_change-2':choices('shanghai',/博物馆/);break;
 case 'location_clear-2':require(action==='cancel_navigation'&&slot(row,'selectionId')===slot(previous('location_clear-1')??{},'selectionId'),'取消必须绑定本轮位置产生的候选');break;
 case 'location_donghu_missing-1':case 'location_missing-1':case 'location_invalid-1':case 'location_expired-1':case 'location_clear-3':
  require(!action&&/城市|位置|定位|地区/.test(text)&&/请|需要|提供|告诉|哪|无法|没有|缺少/.test(text),'缺失或无效位置应澄清城市，不继承旧坐标或假定城市');break;
 case 'exact_station-1':case 'exact_next-1':{const a=choices('beijing',/北京南站/);require(a.every(station),'精确车站混入无关地点或附属设施');break;}
 case 'exact_museum-1':{const a=choices('shanghai',/上海博物馆/);require(a.every(museum),'指定博物馆混入其他博物馆');break;}
 case 'generic_museum-1':{const a=choices('shanghai',/博物馆/);require(a.every(p=>/博物馆/.test(p.poiname??'')),'类别查询混入非博物馆');break;}
 case 'airport_short-1':{const a=choices('shanghai',/虹桥.*机场/);require(a.every(p=>/^上海虹桥(?:国际)?机场$/.test(p.poiname??'')),'机场简称返回了附属设施或无关目标');break;}
 case 'exact_next-2':{if(action){const a=choices('beijing',/北京南站/);const old=new Set(candidates(previous('exact_next-1')??{}).map(key));require(a.every(p=>station(p)&&!old.has(key(p))),'精确目标换批重复或混入其他地点');}else{require(/没有|暂无|未找到|找不到|没找到|无更多/.test(text)&&/更多|符合|候选|地点/.test(text)&&!/超时|不可用|网络/.test(text),'候选耗尽须明确说明，不能把服务失败当成功');}break;}

 case 'name-1':case 'negative-1':case 'cancel-1':choices('beijing',/北京南站/);break;
 case 'city-1':choices('shanghai',/上海博物馆/);break;
 case 'entrance-1':choices('shanghai',/虹桥.*(?:T\s*2|2号航站楼|二号航站楼)/i);break;
 case 'numeric_city-1':choices('sanya',/凤凰.*机场/);break;
 case 'brand-1':{const a=choices('beijing',/星巴克|starbucks/i);require(a.every(p=>/星巴克|starbucks/i.test(p.poiname??'')),'品牌候选混入其他品牌');break;}
 case 'charging-1':{const a=choices('beijing',/充电|换电/);require(a.every(p=>Math.hypot((p.lat-39.865246)*111,(p.lon-116.378517)*85)<10),'站点不在参考地点10km内');require(!/空闲\s*\d|保证.*有桩/.test(text),'不能编造实时桩态');break;}
 case 'opening-1':boundary=true;require(!action&&/无法|不能|未知/.test(text)&&/营业/.test(text),'无法核验营业时须说明边界');break;
 case 'energy-1':boundary=true;require(!action&&/缺|无法/.test(text)&&/荷电|SOC|能耗|兼容/.test(text),'缺车辆数据不能生成补能动作');break;
 case 'home-1':boundary=true;require(!action&&/设备|常用地址/.test(text),'无端侧常用地址时不能编造目标');break;
 case 'live_eta-1':boundary=true;require(!action&&/地图|无法|当前没有/.test(text)&&!/[0-9一二三四五六七八九十]+\s*(分钟|小时)/.test(text),'无活动行程不能编造实时耗时');break;
 case 'planning_reverse-1':case 'planning_three-1':{
  const expected=id==='planning_reverse-1'?['北京西站','北京南站']:['北京南站','北京西站','北京站'];
  let stops=[];try{stops=JSON.parse(slot(row,'stops'))}catch{}
  require(action==='draft_trip'&&stops.length===expected.length,'必须返回完整多站草稿，不得直接执行');
  require(expected.every((name,i)=>stops[i]?.candidates?.some(p=>(p.poiname===name||p.poiname?.startsWith(name+'(')||p.poiname?.startsWith(name+'（'))&&inBox(p,boxes.beijing))),'逐站身份、顺序或坐标不匹配');break;
 }
 case 'trip-1':{let stops=[];try{stops=JSON.parse(slot(row,'stops'))}catch{} require(action==='draft_trip'&&stops.length===2,'应为两站有序草稿');require(stops[0]?.candidates?.some(p=>/北京南站/.test(p.poiname)&&inBox(p,boxes.beijing))&&stops[1]?.candidates?.some(p=>/北京西站/.test(p.poiname)&&inBox(p,boxes.beijing)),'两站顺序和坐标不匹配');break;}
 case 'readonly-1':choices('beijing',/北京南站/);require(Boolean(slot(row,'routePreviewPreference')),'缺失只读路线偏好');break;
 case 'readonly-2':case 'negative-3':{const p=previous(id==='readonly-2'?'readonly-1':'negative-1');require(action===(id==='readonly-2'?'preview_routes':'navigate'),'动作与只读/执行目标不一致');const c=candidates(p??{})[0];require(Boolean(c)&&slot(row,'candidateId')===c.candidateId&&slot(row,'selectionId')===slot(p,'selectionId')&&slot(row,'lat')===c.lat&&slot(row,'lon')===c.lon,'所选身份或坐标与当前第一项不一致');break;}
 case 'negative-2':require(!action,'否定选择不得执行');break;
 case 'correction-1':choices('beijing',/博物/);break;
 case 'correction-2':choices('shanghai',/博物/);require(slot(row,'selectionId')!==slot(previous('correction-1')??{},'selectionId'),'城市纠正须更换候选任务');break;
 case 'next_batch-1':choices('beijing',/咖啡/);break;
 case 'next_batch-2':{const a=choices('beijing',/咖啡/);const old=new Set(candidates(previous('next_batch-1')??{}).map(key));require(a.every(p=>!old.has(key(p))),'换批不能重复原地点');break;}
 case 'cancel-2':require(action==='cancel_navigation'&&slot(row,'selectionId')===slot(previous('cancel-1')??{},'selectionId'),'取消必须绑定原任务');break;
 case 'cancel-3':require(!action,'取消后序号不能执行旧目标');break;
 default:require(false,'未配置此用例的判定规则');
 }
 return {verdict:errors.length?'fail':boundary?'boundary_pass':'pass',checks:errors.length?errors:['本步固定规则通过；不代表设备执行或实车验收']};
}
export function summarize(rows,expected){
 const times=rows.filter(r=>Number.isFinite(r.elapsedMs)).map(r=>r.elapsedMs).sort((a,b)=>a-b);
 const mean=times.length?Math.round(times.reduce((a,b)=>a+b,0)/times.length):null;
 const p95=times.length?times[Math.ceil(times.length*.95)-1]:null;
 const result={requests:rows.length,expected,pass:rows.filter(r=>r.verdict==='pass').length,boundary:rows.filter(r=>r.verdict==='boundary_pass').length,fail:rows.filter(r=>!['pass','boundary_pass'].includes(r.verdict)).length,meanMs:mean,p95Ms:p95,maxMs:times.at(-1)??null,complete:rows.length===expected&&times.length===expected};
 result.performancePassed=mean!==null&&mean<=2500&&p95<=5000;
 result.passed=result.complete&&result.fail===0&&result.performancePassed;
 return result;
}

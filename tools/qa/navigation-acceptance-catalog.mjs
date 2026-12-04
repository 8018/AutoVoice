import fs from 'node:fs';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';
import {productCases,categories} from './navigation-acceptance-cases.mjs';
import {architectureCases} from './navigation-architecture-cases.mjs';

export const baselineHashes={
 'docs/qa/navigation-acceptance-corpus.json':'6d290457c061519b32a0e804bae761d0099b20f126f972877f2500ad00707357',
 'docs/qa/navigation-cloud-text-results.json':'77b5a9d4e5d3f3cc4116c819aaa6c6d9dbefef8a1db230c0243098228a35aeab',
 'docs/qa/navigation-cloud-text-recheck.json':'5d523236b3553386d028883f5062ec15340c1c66a1d5094698aae60835117a6d',
};
export const expectedProductIds=Object.entries({A:8,B:9,C:5,D:7,E:6,F:5,G:8,H:4,I:6})
 .flatMap(([prefix,count])=>Array.from({length:count},(_,i)=>prefix+String(i+1).padStart(2,'0')));
export function catalog() {
 return {suite:'navigation-acceptance-v2',suiteVersion:2,policyDecision:'2026-11-22: November candidate selection before execution; September nearest-auto-execute is superseded.',
  sources:['docs/navigation-product-checklist.md','docs/superpowers/plans/2026-11-12-navigation.md','docs/current-architecture.md','docs/dialogue-manager-task-architecture.md','docs/edge-cloud-dialogue-implementation-plan.md','docs/navigation-test-first-plan.md'],
  baselineHashes,retainedManualExpressions:208,
  disclaimer:'Test definitions only. Catalogue validation is not application acceptance. Run evidence separately for each required layer; no capability refusal counts as normal functionality.',
  cases:[...productCases(),...structuredClone(architectureCases)]};
}
export function validateCatalog(data) {
 const errors=[];const fail=s=>errors.push(s);
 if(data.suiteVersion!==2)fail('wrong suite version');
 if(!Array.isArray(data.cases))return ['missing cases'];
 if(new Set(data.cases.map(c=>c.id)).size!==data.cases.length)fail('duplicate case ID');
 const product=data.cases.filter(c=>c.profile==='navigation-2026-11');
 for(const id of expectedProductIds) {
  const rows=product.filter(c=>c.productIds?.length===1&&c.productIds[0]===id);
  if(rows.length!==4||categories.some(kind=>rows.filter(c=>c.category===kind).length!==1))fail(`${id}: needs one normal/failure/boundary/multi-turn case`);
 }
 for(const c of data.cases) {
  if(!/^NAV2-(?:[A-I]\d{2}-[NFBM]01|AR\d{2}|DM\d{2})$/.test(c.id))fail(`${c.id}: malformed ID`);
  if(!c.productIds?.length||c.productIds.some(id=>!expectedProductIds.includes(id)))fail(`${c.id}: unknown product`);
  if(!categories.includes(c.category))fail(`${c.id}: unknown category`);
  if(!['navigation-2026-11','current-architecture','future-business-dm'].includes(c.profile))fail(`${c.id}: profile`);
  if(c.profile==='navigation-2026-11'&&c.id!==`NAV2-${c.productIds?.[0]}-${['N','F','B','M'][categories.indexOf(c.category)]}01`)fail(`${c.id}: product/category identity mismatch`);
  if(c.profile==='current-architecture'&&!/^NAV2-AR(?:0[1-9]|1\d|20)$/.test(c.id))fail(`${c.id}: current architecture identity mismatch`);
  if(c.profile==='future-business-dm'&&!/^NAV2-DM(?:0[1-9]|1[0-6])$/.test(c.id))fail(`${c.id}: future DM identity mismatch`);
  if(!c.given?.trim())fail(`${c.id}: missing precondition`);
  for(const key of ['steps','expected','forbidden'])if(!Array.isArray(c[key])||!c[key].length||c[key].some(s=>typeof s!=='string'||!s.trim()))fail(`${c.id}: missing ${key}`);
  if(!c.requiredLayers?.length||c.requiredLayers.some(x=>!['offline','cloud','device','acoustic','driving'].includes(x)))fail(`${c.id}: invalid layers`);
  if(!['not_run','not_implemented'].includes(c.execution?.status)||c.execution?.evidence?.length!==0)fail(`${c.id}: execution evidence must not be fabricated in specification`);
  if(c.profile==='future-business-dm'&&c.execution?.status!=='not_implemented')fail(`${c.id}: future architecture cannot be marked implemented`);
 }
 if(data.cases.filter(c=>c.profile==='current-architecture').length!==20)fail('current architecture coverage changed without versioning');
 if(data.cases.filter(c=>c.profile==='future-business-dm').length!==16)fail('future DM coverage changed without versioning');
 return errors;
}
const root=new URL('../../',import.meta.url);
const escape=s=>String(s).replaceAll('|','\\|').replaceAll('\n',' ');
export function renderCatalog(data) {
 const lines=['# 导航验收测试用例 v2','','2026-11-22。58 项产品 × 正常/失败/边界/多轮 = 232 例；当前架构 20 例；目标云端业务 DM 16 例；合计 268 例。旧 208 条语音表达另行保留。',
  '', '**这是测试定义，不是 268 项已通过的测试。** 当前代码自动化绑定和每层执行证据需逐例补齐；未来 DM 尚未实现。执行规则见 [先测试后开发计划](navigation-test-first-plan.md)。当前产品采用“候选展示→明确选择→执行”。',
  '', '每例均以隔离测试数据运行；家/公司使用公开地点夹具，真实麦克风与驾驶测试未运行不计通过。', ''];
 for(const profile of ['navigation-2026-11','current-architecture','future-business-dm']) {
  lines.push(`## ${profile==='navigation-2026-11'?'产品用例':profile==='current-architecture'?'当前架构与故障回归':'目标云端 DM 迁移用例（未实现）'}`,'',
   '| 编号 / 类型 | 前置条件 | 步骤 | 必须观察到 | 禁止发生 | 验证层 |', '| --- | --- | --- | --- | --- | --- |');
  for(const c of data.cases.filter(c=>c.profile===profile))lines.push(`| ${c.id} / ${c.category} | ${escape(c.given)} | ${escape(c.steps.join(' → '))} | ${escape(c.expected.join('；'))} | ${escape(c.forbidden.join('；'))} | ${c.requiredLayers.join(' / ')} |`);
  lines.push('');
 }
 lines.push('## 已绑定的本次红色回归','','- 云端：`purpose_named-1`、`purpose_trip-1` 已在完整 dev 基准失败；其余 v6 用例及全部旧用例保留。',
 '- 修复前离线：`NavigationNamedPlaceAcceptanceTest` 共 7 项；带城市广场身份、附属设施排除、多站首站身份 3 项真实失败；外城隔离、城市证据、通用类别及专名保护 4 项通过。对应 A01、D02、AR17。执行结果另存，不修改测试定义冒充通过。',
 '- 判定器：`navigation-purpose.test.mjs` 检查到访目的、真实筛选条件、选择身份和 model/bound 参数；这是判分规则测试，不替代真实模型运行。',
 '- 其余新用例目前是规范定义，必须先接入对应生产模块的测试入口并看到有效失败，再实现；不能只测试一个自建参考模型就宣称产品通过。','');
 return lines.join('\n');
}
if(process.argv[1]&&fileURLToPath(import.meta.url)===resolve(process.argv[1])) {
 const data=catalog(),errors=validateCatalog(data);
 for(const [file,hash]of Object.entries(baselineHashes))if(createHash('sha256').update(fs.readFileSync(new URL(file,root))).digest('hex')!==hash)errors.push(`baseline changed: ${file}`);
 if(errors.length){console.error(JSON.stringify({errors}));process.exitCode=1;}
 else {
  if(process.argv.includes('--write')) {
   fs.writeFileSync(new URL('docs/qa/navigation-acceptance-cases-v2.json',root),JSON.stringify(data,null,2)+'\n');
   fs.writeFileSync(new URL('docs/navigation-test-cases.md',root),renderCatalog(data));
  }
  console.log(JSON.stringify({catalogueValid:true,productItems:58,productCases:232,currentArchitectureCases:20,futureDmCases:16,totalCases:data.cases.length,retainedExpressions:208,acceptancePassed:false,reason:'Definitions are not execution evidence'}));
 }
}

import {render,screen} from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import {afterEach,expect,it,vi} from 'vitest'
import Studio from './Studio'

const example={input:'翻译这一句',expected:'ok',requiredTool:'',forbiddenTool:'lookup',fixtures:[]}
const draft={id:'translate',name:'翻译',revision:1,instructions:'仅翻译',bindings:[],examples:[example]}
const workspace={snapshot:'abc',state:{ready:true,tools:[],drafts:[draft,{...draft,id:'second',name:'检索'}]}}
const response=(data:unknown)=>Promise.resolve(new Response(JSON.stringify(data)))

afterEach(()=>vi.unstubAllGlobals())

it('freezes a suite and sends the same revision to both isolated replay arms',async()=>{
  const user=userEvent.setup()
  const requests:Record<string,unknown>[]=[]
  vi.stubGlobal('confirm',()=>true)
  vi.stubGlobal('fetch',vi.fn((url:string,init?:RequestInit)=>{
    if (url.endsWith('/suites')) return response({suiteHash:'d'.repeat(64),caseIds:['W01']})
    if (url.endsWith('/evaluate')){
      requests.push(JSON.parse(String(init?.body)))
      return response({status:'通过',elapsedMs:20,events:[{kind:'发布评测',round:0,data:{caseId:'W01',trial:0,suiteHash:'d'.repeat(64),baselineHash:'a'.repeat(64),candidateHash:(requests.length===1?'b':'c').repeat(64),expected:{group:'target',replyContains:['带伞']}}}],reasons:[],reply:'ok',timings:[{phase:'candidateMs',round:0,tool:'',durationMs:18,outcome:'通过'}]})
    }
    if (url.endsWith('/reports')||url.endsWith('/reviews')) return response([])
    return response(workspace)
  }))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await screen.findByDisplayValue('翻译')
  await user.click(screen.getByText('测试'))
  await user.click(screen.getByText('发布规则对照'))
  await user.upload(screen.getByLabelText('导入验收用例集'),new File(['{"cases":[{"caseId":"W01"}]}'],'suite.json',{type:'application/json'}))
  await user.click(await screen.findByText('回放对照 · 1 组'))
  await screen.findByText(/执行结束/)
  expect(screen.getByText('不可比 ›')).toBeVisible()
  expect(screen.getAllByText(/最终候选/)).toHaveLength(2)
  expect(requests.map(r=>r.mode)).toEqual(['baseline','candidate'])
  expect(requests.every(r=>r.suiteHash==='d'.repeat(64)&&r.executionMode==='replay'&&r.caseId==='W01'&&r.candidate==='translate'&&r.trial===0)).toBe(true)
})

it('binds rollback and the frozen revision to all three model trials and review',async()=>{
  const user=userEvent.setup()
  const calls:Record<string,unknown>[]=[]
  const hash='b'.repeat(64)
  vi.stubGlobal('confirm',()=>true)
  vi.stubGlobal('fetch',vi.fn((url:string,init?:RequestInit)=>{
    if(url.endsWith('/runtime'))return response({state:'active',instances:[{instanceId:'east',state:'active'}]})
    if(url.endsWith('/suites/'+hash))return response({suiteHash:hash,caseIds:['W01']})
    if(init?.body)calls.push(JSON.parse(String(init.body)))
    if(url.endsWith('/evaluate'))return response({status:'通过',elapsedMs:20,events:[],reasons:[],reply:'ok'})
    if(url.endsWith('/reviews')&&!init?.body)return response([{seq:9,applied:1,label:'旧版',status:'partial'}])
    return response(workspace)
  }))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await user.click(await screen.findByText('发布'))
  await user.click(await screen.findByText(/旧版.*部分生效/))
  await user.click(screen.getByText('评测回滚到此版本'))
  await user.type(screen.getByLabelText('用例集摘要'),hash)
  await user.click(screen.getByText('载入已冻结版本'))
  await user.click(await screen.findByText('模型对照 · 3 组'))
  await screen.findByText(/执行结束/)
  expect(calls.map(c=>c.trial)).toEqual([0,0,1,1,2,2])
  await user.click(screen.getByText('发布'))
  await screen.findByText('已生效')
  await user.click(screen.getByText('提交回滚审核'))
  expect(calls).toHaveLength(7)
  expect(calls.every(c=>c.suiteHash===hash&&c.candidate===''&&c.rollback===9)).toBe(true)
})

it('displays partial application and the lagging instance without claiming release success',async()=>{
  const user=userEvent.setup()
  vi.stubGlobal('fetch',vi.fn((url:string)=>response(url.endsWith('/runtime')?{state:'partial',instances:[
    {instanceId:'east',state:'active',snapshotVersion:9,contentHash:'ff',buildSha:'bb',reason:''},
    {instanceId:'west',state:'pending',snapshotVersion:8,contentHash:'aa',buildSha:'bb',reason:'source_revision_changed'}
  ]}:url.endsWith('/reviews')?[]:workspace)))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await user.click(await screen.findByText('发布'))
  expect(await screen.findByText('部分生效')).toBeVisible()
  expect(screen.getByText(/west/)).toBeVisible()
  expect(screen.getByText('提交当前技能审核')).toBeDisabled()
})

it('compares both arms, separates new cases and lets the user inspect a regression',async()=>{
  const user=userEvent.setup()
  const requests:{mode:string;owner:string;snapshot:string}[]=[]
  vi.stubGlobal('confirm',()=>true)
  vi.stubGlobal('fetch',vi.fn((_url:string,init?:RequestInit)=>{
    if(!init?.body)return response(workspace)
    const req=JSON.parse(String(init.body))
    requests.push(req)
    return response({reply:'ok',elapsedMs:32,status:req.mode==='before'?'通过':'失败',
      timings:[{phase:'model',round:1,durationMs:25,tool:'',outcome:'ok'}],
      reasons:[],events:[{kind:'调度参数',round:1,data:{name:'lookup'}}]})
  }))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await screen.findByDisplayValue('翻译')
  await user.click(screen.getByText('测试'))
  await user.click(screen.getByText('全部草稿对照'))
  await user.click(screen.getByText('运行 2 条用例'))
  await screen.findByText('退化 ›')
  expect(screen.getAllByText(/^P95 \d+ ms/)).toHaveLength(2)
  expect(screen.getAllByText(/^B − A/)).toHaveLength(2)
  await user.click(screen.getByText('B 组慢优先'))
  expect(requests.map(r=>r.mode)).toEqual(['before','after','before','after'])
  expect(requests.every(r=>r.snapshot==='abc')).toBe(true)
  expect(screen.getByText('新增 · 失败 ›')).toBeInTheDocument()
  await user.click(screen.getByText('仅看退化 · 1'))
  expect(screen.queryByText('新增 · 失败 ›')).not.toBeInTheDocument()
  await user.click(screen.getByText('退化 ›'))
  expect(screen.getAllByText(/调度参数/)).toHaveLength(2)
  expect(screen.getAllByText('服务端评测 32 ms')).toHaveLength(2)
  expect(screen.getAllByText('25 ms')).toHaveLength(2)
})

it('preserves invalid fixture edits and prevents running or saving incomplete data',async()=>{
  const user=userEvent.setup()
  vi.stubGlobal('fetch',vi.fn(()=>response(workspace)))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await screen.findByDisplayValue('翻译')
  await user.click(screen.getByText('测试'))
  await user.clear(screen.getByLabelText(/固定返回/))
  expect(screen.getByText('保存草稿')).toBeDisabled()
  expect(screen.getByText('仅运行此条')).toBeDisabled()
  expect(screen.getByText('＋ 添加用例')).toBeDisabled()
})

it('distinguishes model reports and protocol observations from device execution',async()=>{
  const user=userEvent.setup()
  const report={seq:9,mode:'candidate',status:'通过',caseId:'G01',input:'虹桥候选',snapshot:'abc',created:1000,elapsedMs:7}
  vi.stubGlobal('fetch',vi.fn((url:string)=>response(url.endsWith('/reports')?[report]:url.endsWith('/reports/9')?{
    reply:'模型原文',status:'通过',reasons:[],elapsedMs:7,events:[
      {kind:'发布评测',round:0,data:{model:'已采集',protocol:'未采集',device:'已启动'}}
    ]
  }:workspace)))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await user.click(await screen.findByText('报告'))
  await user.click(await screen.findByText('读取历史报告'))
  await user.click(await screen.findByText(/虹桥候选/))
  expect(await screen.findByText('模型 · 已采集')).toBeVisible()
  expect(screen.getByText('协议 · 未采集')).toBeVisible()
  expect(screen.getByText('设备 · 未采集')).toBeVisible()
  expect(screen.getByText('缺少设备回执，无法确认地图启动。')).toBeVisible()
})

it('keeps missing device spans separate from measured zero and shows user wait',async()=>{
  const user=userEvent.setup()
  vi.stubGlobal('fetch',vi.fn((url:string)=>response(url.includes('/devices')?[{
    id:'measurement',model:'PHB110',start:123,input:'explicit_text',intent:'navigate',result:'ok',
    offsets:{utterance_start:0},spans:{user_wait:680,candidates_drawn:0}
  }]:workspace)))
  render(<Studio dirty={{current:false}} skills={[]}/>)
  await user.click(await screen.findByText('报告'))
  await user.click(await screen.findByText('读取设备回执'))
  await user.click(await screen.findByText(/PHB110/))
  expect(screen.getByText('候选绘制 0 ms')).toBeVisible()
  expect(screen.getByText('用户选择 680 ms')).toBeVisible()
  expect(screen.getByText('启动请求已受理 未采集')).toBeVisible()
})

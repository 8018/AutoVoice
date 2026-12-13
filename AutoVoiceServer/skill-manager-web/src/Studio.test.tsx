import {render,screen} from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import {afterEach,expect,it,vi} from 'vitest'
import Studio from './Studio'

const example={input:'翻译这一句',expected:'ok',requiredTool:'',forbiddenTool:'lookup',fixtures:[]}
const draft={id:'translate',name:'翻译',revision:1,instructions:'仅翻译',bindings:[],examples:[example]}
const workspace={snapshot:'abc',state:{ready:true,tools:[],drafts:[draft,{...draft,id:'second',name:'检索'}]}}
const response=(data:unknown)=>Promise.resolve(new Response(JSON.stringify(data)))

afterEach(()=>vi.unstubAllGlobals())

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

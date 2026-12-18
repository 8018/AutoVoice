import {fireEvent,render,screen,waitFor,act,cleanup,within} from "@testing-library/react";
import {afterEach,it,expect,vi} from "vitest";
import App from "./App";

const summary = {
  from:1000,to:10000,asOfMs:11000,metricVersion:"v1",device:"",devices:["A"],snapshot:"key",
  total:6,abnormal:3,missingStart:0,conflictRounds:0,badPayloadRounds:0,
  primary:{arbiter:1,execution:1,playback:1,none:3},
  arbiter:{failed:1,routed:3,fallback:1,absent:1},execution:{applied:2,failed:1,rejected:1,absent:2},
  playback:{failed:1,completed:1,interrupted:1,pending:1,absent:2},
  cache:{hit:0,miss:0,mixed:0,absent:6},route:{absent:6},
  span:{valid:5,missing:1,invalid:0,meanMs:300,p50Ms:300,p95Ms:500,p99Ms:500}
};
const fact = {utteranceId:"B",deviceId:"A",startMs:2000,endMs:2200,spanMs:200,arbiter:"routed",execution:"applied",playback:"failed",primary:"playback"};
const respond = (url:string) => {
  if (url.includes("navigation")) return Response.json({operations:[]});
  if (url.includes("/rounds/B?")) return Response.json({fact,events:[{id:1,matched:true,tsMs:2300,stage:"tts_play_end",level:"error",payload:{event:"failed"}}]});
  if (url.includes("/rounds?")) return Response.json({items:[fact],total:1,page:1});
  return Response.json(summary);
};
afterEach(() => {
  // Unmount while pending React effects can still use the browser stubs.
  cleanup();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

it.each([401,403,404])("never falls back to anonymous history on %i", async status => {
  const http = vi.fn(async () => new Response(null,{status}));
  vi.stubGlobal("fetch",http);
  render(<App/>);
  expect(await screen.findByRole("alert")).toHaveTextContent(status===404?"尚未启用":"管理权限");
  expect(screen.queryByText("实时轮次")).toBeNull();
  expect(http).toHaveBeenCalledTimes(1);
});

it("rechecks a changed snapshot and handles unavailable audio",async()=>{
  let expired = true;
  vi.stubGlobal("fetch",vi.fn(async (url:string)=>{
    if(url.includes("/quality/rounds?") && expired){expired=false;return new Response(null,{status:409})}
    if(url.includes("/telemetry/rounds/")) return Response.json({summary:{}});
    return respond(url);
  }));
  render(<App/>);
  fireEvent.click(await screen.findByRole("button",{name:/应用轮次/}));
  expect(await screen.findByText(/数据已更新/)).toBeVisible();
  expect(await screen.findByRole("button",{name:"清除筛选"})).toBeVisible();
  fireEvent.change(await screen.findByLabelText("跨度下限"),{target:{value:"100"}});
  fireEvent.click(screen.getByText("筛选"));
  fireEvent.click(await screen.findByRole("button",{name:/查看 B/}));
  fireEvent.click(await screen.findByText("读取诊断录音"));
  expect(await screen.findByText("无录音")).toBeVisible();
  fireEvent.click(screen.getByText("返回列表"));
  await screen.findByText("B");
  fireEvent.click(screen.getByText("返回总览"));
  expect(await screen.findByText("小样本")).toBeVisible();
});

it("accepts fixed and preset windows and device filters",async()=>{
  const http=vi.fn(async (url:string)=>respond(url));
  vi.stubGlobal("fetch",http);
  render(<App/>);
  await screen.findByText("小样本");
  fireEvent.change(screen.getByLabelText("设备"),{target:{value:"A"}});
  await screen.findByText("小样本");
  expect(http.mock.calls.some(([url])=>url.includes("device=A"))).toBe(true);
  fireEvent.change(screen.getByLabelText("时间范围"),{target:{value:"1"}});
  await screen.findByText("小样本");
  fireEvent.change(screen.getByLabelText("时间范围"),{target:{value:"0"}});
  fireEvent.change(screen.getByLabelText("开始"),{target:{value:"2026-12-01T09:00"}});
  fireEvent.change(screen.getByLabelText("结束"),{target:{value:"2026-12-01T10:00"}});
  fireEvent.click(screen.getByText("应用范围"));
  await screen.findByText("小样本");
  const navCalls=()=>http.mock.calls.filter(([url])=>url.includes("navigation")).length;
  const previous=navCalls();
  fireEvent.click(screen.getByText("刷新"));
  await waitFor(()=>expect(navCalls()).toBeGreaterThan(previous));
  fireEvent.click(screen.getByText("编辑范围"));
  expect(screen.getByLabelText("开始")).toBeVisible();
});

it.each([/明确异常/,/缺少结束/,/轮次跨度 P95/,/时间异常/,/仲裁失败 1 轮/])("opens %s",async name=>{
  vi.stubGlobal("fetch",vi.fn(async (url:string)=>respond(url)));
  render(<App/>);
  fireEvent.click(await screen.findByRole("button",{name}));
  expect(await screen.findByText("B")).toBeVisible();
  fireEvent.click(screen.getByText("返回总览"));
  expect(await screen.findByText("小样本")).toBeVisible();
});

it("shares window, freezes and drills into failed playback",async()=>{
  const http=vi.fn(async (url:string)=>respond(url));
  vi.stubGlobal("fetch",http);
  render(<App/>);
  expect(await screen.findByRole("button",{name:/明确异常.*3\/6/})).toBeVisible();
  expect(screen.getByText("小样本")).toBeVisible();
  expect(http.mock.calls.some(([url])=>url.includes("navigation") && url.includes("to=9999"))).toBe(true);
  fireEvent.click(screen.getByRole("button",{name:"播放失败 1"}));
  fireEvent.click(await screen.findByRole("button",{name:/查看 B/}));
  expect(await screen.findByText(/tts_play_end/)).toBeVisible();
  expect(screen.getByText(/封包后事件/)).toBeVisible();
  expect(http.mock.calls.some(([url])=>url.includes("playback=failed") && url.includes("snapshot=key"))).toBe(true);
  fireEvent.click(screen.getByText("返回列表"));
  expect(await screen.findByText("B")).toBeVisible();
  fireEvent.click(screen.getByText("回到实时"));
  await waitFor(()=>expect(screen.queryByText("返回列表")).toBeNull());
});

it("clears protected data on 401 and retries stale summaries",async()=>{
  vi.useFakeTimers();
  let status=200;
  vi.stubGlobal("fetch",vi.fn(async (url:string)=>status===200?respond(url):new Response(null,{status})));
  await act(async()=>{render(<App/>)});
  status=503;
  await act(async()=>{await vi.advanceTimersByTimeAsync(5000)});
  expect(screen.getByText(/数据已过期/)).toBeVisible();
  status=401;
  await act(async()=>{await vi.advanceTimersByTimeAsync(5000)});
  expect(screen.queryByText("小样本")).toBeNull();
  expect(screen.getByText(/管理权限/)).toBeVisible();
});

it("shows cloud recognition first and both complete transcripts as text in detail",async()=>{
  const asrCloud = "<img src=x onerror=alert(1)>" + "测试地点".repeat(80);
  const asrLocal = "途经示例公园";
  const sample = {...fact,asrCloud,asrLocal};
  vi.stubGlobal("fetch",vi.fn(async (url:string)=>{
    if(url.includes("/quality/rounds?")) return Response.json({items:[sample],total:1,page:1});
    if(url.includes("/quality/rounds/B?")) return Response.json({fact:sample,events:[]});
    return respond(url);
  }));
  render(<App/>);
  fireEvent.click(await screen.findByRole("button",{name:/应用轮次/}));
  const table = within(await screen.findByRole("table"));
  expect(table.getByRole("columnheader",{name:"识别结果"})).toBeVisible();
  expect(table.getByText("云端")).toBeVisible();
  expect(table.getByText(asrCloud)).toBeVisible();
  expect(table.queryByText(asrLocal)).toBeNull();
  expect(table.queryByRole("img")).toBeNull();
  fireEvent.click(table.getByRole("button",{name:"查看 B"}));
  const detail = within(await screen.findByRole("group",{name:"识别结果"}));
  expect(detail.getByText("云端识别").nextElementSibling?.textContent).toBe(asrCloud);
  expect(detail.getByText("本地识别").nextElementSibling?.textContent).toBe(asrLocal);
  expect(detail.queryByRole("img")).toBeNull();
});

it("distinguishes a missing field, local fallback and unrecoverable redaction",async()=>{
  const items = [
    {...fact,asrCloud:"[redacted]",asrLocal:null},
    {...fact,utteranceId:"C",asrCloud:"  ",asrLocal:"本地地点"},
    {...fact,utteranceId:"D",asrCloud:"[redacted]",asrLocal:"可见本地结果"},
    {...fact,utteranceId:"E"}
  ];
  vi.stubGlobal("fetch",vi.fn(async (url:string)=>{
    if(url.includes("/quality/rounds?")) return Response.json({items,total:items.length,page:1});
    if(url.includes("/quality/rounds/B?")) return Response.json({fact:items[0],events:[]});
    return respond(url);
  }));
  render(<App/>);
  fireEvent.click(await screen.findByRole("button",{name:/应用轮次/}));
  const table = within(await screen.findByRole("table"));
  const rows = table.getAllByRole("row");
  expect(rows[1]).toHaveTextContent("云端历史已脱敏，不可恢复");
  expect(rows[2]).toHaveTextContent("本地本地地点");
  expect(rows[3]).toHaveTextContent("本地可见本地结果");
  expect(rows[4]).toHaveTextContent("无记录");
  expect(table.queryByText("[redacted]")).toBeNull();
  fireEvent.click(table.getByRole("button",{name:"查看 B"}));
  const detail = within(await screen.findByRole("group",{name:"识别结果"}));
  expect(detail.getByText("云端识别").nextElementSibling).toHaveTextContent("历史已脱敏，不可恢复");
  expect(detail.getByText("本地识别").nextElementSibling).toHaveTextContent("无记录");
});

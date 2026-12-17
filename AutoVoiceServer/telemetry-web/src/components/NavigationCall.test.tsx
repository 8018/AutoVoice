import { render,screen } from "@testing-library/react";
import { expect,it } from "vitest";
import Timeline from "./Timeline";
import type { TelemetryEvent } from "../types";

function event(stage:string,payload:Record<string,unknown>,callId="a"):TelemetryEvent {
  return {stage:"navigation_"+stage,tsMs:12,level:"info",payload:{callId,...payload}};
}

it("collapses two rejection phases and keeps the selected results once per stop",()=>{
  const events = [event("arguments",{phase:"bound",stops:[{destination:{label:"东湖"}}]})];
  for (const stopIndex of [0,1]) {
    events.push(event("query",{stopIndex,tool:"maps_text_search",parsedResultCount:20,outcome:"ok"}));
    for (let n=0;n<20;n++) {
      const pass = n<2-stopIndex;
      for (const phase of pass ? ["selected","final_selection"] : ["place","detail"])
        events.push(event("candidate",{stopIndex,phase,candidate:{ref:"v"+n},reason:pass?"selected":"place_identity_mismatch"}));
    }
    events.push(event("stop",{stopIndex,candidateCount:2-stopIndex,outcome:"resolved"}));
  }
  events.push(event("result",{outcome:"resolved",durationMs:1297}));
  const {container}=render(<Timeline events={events}/>);
  expect(container.querySelectorAll("li")).toHaveLength(1);
  for(const text of ["地点搜索 2 次","高德返回候选 40 个","匹配成功 3 个","匹配失败 37 个","已合并 74 条失败日志","未保存名称（v0）","地点不匹配 × 19"])
    expect(container.textContent).toContain(text);
});

it("shows the actual arguments, search names and winners without mixing calls",()=>{
  const poi={ref:"v1"};
  const events=[
    event("arguments",{phase:"model",stops:[{destination:{label:"广场"}}]}),
    event("arguments",{phase:"bound",stops:[{destination:poi,constraints:{openNow:true}}],city:{label:"武汉市"}}),
    event("query",{stopIndex:0,tool:"maps_around_search",radius:500,parsedResultCount:2,results:[poi,{label:"东湖"}],outcome:"ok"}),
    event("query",{stopIndex:0,tool:"maps_search_detail",parsedResultCount:1,outcome:"ok"}),
    event("stop",{stopIndex:0,outcome:"resolved",selected:[poi],rejected:{category_mismatch:1}}),
    event("wait",{durationMs:284}),
    event("result",{outcome:"resolved",durationMs:600,qualityPlaces:{v1:"A&B·广场（1号楼/2F）"}}),
    event("query",{stopIndex:0,tool:"maps_text_search",parsedResultCount:-1,outcome:"error",query:poi},"b"),
    event("trace_truncated",{},"b"),
    event("operation",{reason:"other"}),
  ];
  const {container}=render(<Timeline events={events}/>);
  expect(screen.getAllByText("导航工具调用")).toHaveLength(2);
  expect(container.querySelector("b")).toHaveTextContent("A&B·广场（1号楼/2F）");
  for(const text of ["高德返回候选 2 个","A&B·广场（1号楼/2F）、东湖","类别不匹配 × 1","模型参数","营业中 是","半径 500","限流等待 284 ms","记录不完整","高德返回候选 未知","未保存名称（v1）","reason=other"])
    expect(container.textContent).toContain(text);
});

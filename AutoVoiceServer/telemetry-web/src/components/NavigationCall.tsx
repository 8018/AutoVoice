import type { TelemetryEvent } from "../types";

type Fields = Record<string, unknown>;
const fields = (v: unknown): Fields => v && typeof v === "object" ? v as Fields : {};
const array = (v: unknown): unknown[] => Array.isArray(v) ? v : [];
const stages = new Set(["navigation_arguments", "navigation_query", "navigation_wait",
  "navigation_candidate", "navigation_stop", "navigation_result", "navigation_trace_truncated"]);

export function groupNavigation(events: TelemetryEvent[]) {
  const calls = new Map<string, TelemetryEvent[]>();
  const rows = new Map<TelemetryEvent, TelemetryEvent[]>();
  for (const e of events) {
    const id = e.payload.callId;
    if (!stages.has(e.stage) || typeof id !== "string" || !id) continue;
    let call = calls.get(id);
    if (!call) {
      call = [];
      calls.set(id, call);
      rows.set(e, call);
    } else rows.set(e, []);
    call.push(e);
  }
  return rows;
}

const terms: Record<string,string> = {
  place_identity_mismatch: "地点不匹配", category_mismatch: "类别不匹配",
  geocode_identity_mismatch: "地址不匹配", missing_coordinates: "缺少坐标",
  resolved: "已匹配", no_candidates: "无候选", conditions_unverified: "条件未核实",
  saved_place: "已保存地点", error: "失败", cancelled: "已取消", qps_error: "限流",
  maps_text_search: "关键词搜索", maps_around_search: "周边搜索", maps_geo: "地理编码",
  maps_regeocode: "逆地理编码", maps_search_detail: "地点详情",
};
const translate = (v: unknown) => Object.prototype.hasOwnProperty.call(terms,String(v)) ? terms[String(v)] : String(v ?? "未记录");
const params: Record<string,string> = {
  keywords:"关键词", keyword:"关键词", query:"查询", city:"城市", district:"区域",
  reference:"参照点", entrance:"出入口", locationReferenceCity:"定位城市",
  brand:"品牌", category:"类别", alias:"别名", feature:"特征", openNow:"营业中",
  limit:"上限", radius:"半径", offset:"偏移", page:"页码", page_size:"每页", pageSize:"每页",
  citylimit:"限定城市", routePreviewPreference:"路线偏好", address:"地址", id:"地点编号",
};

// Legacy traces can report the same rejection in both detail and place phases.
function legacyFailures(rows: Fields[]) {
  const rejected = rows.filter(p => !["selected","passed_filter","hit","coordinates_enriched"].includes(String(p.reason)));
  const unique = new Map(rejected.map(p => [fields(p.candidate).ref ?? p.sequence, String(p.reason)]));
  const counts: Record<string,number> = Object.create(null);
  for (const reason of unique.values()) counts[reason] = (counts[reason] ?? 0) + 1;
  return { counts, logs: rejected.length };
}

export default function NavigationCall({events,offset}:{events:TelemetryEvent[],offset:number}) {
  const rows = (stage:string) => events.filter(e => e.stage === "navigation_"+stage).map(e => e.payload);
  const result = rows("result")[0];
  const labels = fields(result?.qualityPlaces);
  function name(value:unknown):string {
    const p = fields(value);
    if (p.label) return String(p.label);
    if (p.ref) {
      const label = labels[String(p.ref)];
      if (typeof label === "string") return label;
      return "未保存名称（"+p.ref+"）";
    }
    return "未记录";
  }
  function parameters(p:Fields):string {
    const parts = Object.entries(params).filter(([k]) => p[k] != null).map(([k,title]) => {
      const v = p[k];
      return title+" "+(typeof v === "object" ? name(v) : typeof v === "boolean" ? (v?"是":"否") : String(v));
    });
    if (p.locationPresent) parts.push("含定位");
    if (p.chargingPlanPresent) parts.push("含充电计划");
    return parts.join(" · ");
  }
  function argumentsText(p:Fields) {
    const stops = array(p.stops).map(fields).map(s => {
      const condition = parameters(fields(s.constraints));
      return name(s.destination)+(condition ? "（"+condition+"）" : "");
    });
    return [stops.join(" → "),parameters(p)].filter(Boolean).join(" · ") || "参数不可用";
  }
  const args = rows("arguments");
  const bound = args.find(p => p.phase === "bound") ?? args[0];
  const model = args.find(p => p.phase === "model");
  const queries = rows("query");
  const searches = queries.filter(p => ["maps_text_search","maps_around_search"].includes(String(p.tool)));
  const total = searches.every(p => Number(p.parsedResultCount) >= 0)
    ? searches.reduce((n,p) => n+Number(p.parsedResultCount),0)+" 个" : "未知";
  const waits = rows("wait").reduce((n,p) => n+Number(p.durationMs ?? 0),0);
  const candidates = rows("candidate");
  const stops = rows("stop");
  const indexes = new Set([...stops,...candidates,...queries].map(p => Number(p.stopIndex)).filter(i => i>=0));
  const matches = [...indexes].sort((a,b)=>a-b).map(index => {
    const stop = stops.find(p => p.stopIndex === index);
    const legacy = candidates.filter(p => p.stopIndex === index);
    const old = legacyFailures(legacy);
    const phase = legacy.some(p => p.phase === "selected") ? "selected" : "final_selection";
    const selected = stop?.selected ?? legacy.filter(p => p.phase === phase && p.reason === "selected").map(p => p.candidate);
    const reasons = Object.entries(stop?.rejected ? fields(stop.rejected) : old.counts);
    return { index, stop, names:array(selected).map(name), reasons, logs:old.logs,
      success:Number(stop?.candidateCount ?? array(selected).length),
      failed:reasons.reduce((n,[,v])=>n+Number(v),0) };
  });
  const logs = matches.reduce((n,m)=>n+m.logs,0);
  const complete = matches.length > 0 && matches.every(m=>m.stop) && !rows("trace_truncated").length;
  return <li className="tl-row tl-nav">
    <span className="tl-stage">导航工具调用</span>
    <span className="tl-dt">+{offset} ms</span>
    <div className="nav-summary">
      <strong>1 次 · 地点搜索 {searches.length} 次 · 高德返回候选 {total}</strong>
      {complete && <strong> · 匹配成功 {matches.reduce((n,m)=>n+m.success,0)} 个 · 匹配失败 {matches.reduce((n,m)=>n+m.failed,0)} 个</strong>}
      <div>调用参数 {bound ? argumentsText(bound) : "未记录"}</div>
      {matches.map(m => <div key={m.index}>第 {m.index+1} 站 {translate(m.stop?.outcome)}
        {m.names.length > 0 && <b> {m.names.join("、")}</b>}
        {m.reasons.map(([r,n]) => <span key={r}> {translate(r)} × {String(n)}</span>)}
      </div>)}
      <div className="hint">{translate(result?.outcome)}{result && " · "+result.durationMs+" ms"}
        {waits > 0 && " · 限流等待 "+waits+" ms"}
        {logs > 0 && " · 已合并 "+logs+" 条失败日志"}
        {(!result || rows("trace_truncated").length>0) && " · 记录不完整"}</div>
      <details><summary>查看搜索结果与参数</summary>
        {model && bound && argumentsText(model)!==argumentsText(bound) && <div>模型参数 {argumentsText(model)}</div>}
        {queries.map((p,i) => <div key={i}>
          <strong>{Number(p.stopIndex)>=0 && "第 "+(Number(p.stopIndex)+1)+" 站 "}{translate(p.tool)}</strong>
          {" "+parameters(p)+" · "+(p.durationMs ?? "—")+" ms"}
          {p.outcome !== "ok" && " · "+translate(p.outcome)}
          {Number(p.parsedResultCount)>=0 && " · "+p.parsedResultCount+" 个"}
          {array(p.results).length ? <div>{array(p.results).map(name).join("、")}</div>
            : Number(p.parsedResultCount)>0 && "（未记录名称）"}
        </div>)}
      </details>
    </div>
  </li>;
}

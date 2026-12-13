import { useState } from "react";
import RawRounds from "./RawRounds";
import NavigationStats from "./components/NavigationStats";
import QualityOverview from "./components/QualityOverview";
import QualityDrilldown from "./components/QualityDrilldown";
import { useQuality } from "./useQuality";
import type { Filters } from "./qualityApi";
import "./quality.css";

function local(ms:number) {
  const date = new Date(ms);
  return new Date(ms - date.getTimezoneOffset()*60000).toISOString().slice(0,23);
}

export default function App() {
  const q = useQuality();
  const s = q.data;
  const [filter,setFilter] = useState<Filters>({});
  const [editing,setEditing] = useState(false);
  const [notice,setNotice] = useState("");
  const [reload,setReload] = useState(false);
  if (q.state === "disabled") return <RawRounds denied={q.denied}/>;
  if (q.state === "unauthorized") return <main className="app" role="alert">需要遥测管理权限，请重新登录。</main>;
  if (q.raw) return <><div className="app quality"><button onClick={()=>q.setRaw(false)}>← 质量总览</button></div><RawRounds denied={q.denied}/></>;
  function drill(next:Filters) {
    setNotice("");
    setFilter(next);
    q.setFrozen(true);
  }
  function live() {
    setNotice("");
    setReload(false);
    q.change(q.device,q.hours);
  }
  return <div className="app quality">
    <header className="topbar">
      <div><small>AUTOVOICE / 遥测</small><h1>语音质量总览</h1></div>
      <div className="qcontrols">
        <button onClick={()=>{live();q.setRaw(true)}}>原始轮次 ↗</button>
        <select aria-label="设备" value={q.device} onChange={e=>{setReload(false);setNotice("");q.change(e.target.value,q.hours,q.fixed)}}>
          <option value="">全部设备</option>
          {[...new Set([...(s?.devices??[]),q.device])].filter(Boolean).map(d=><option key={d}>{d}</option>)}
        </select>
        <select aria-label="时间范围" value={editing || q.fixed ? 0 : q.hours} onChange={e=>{
          const h=Number(e.target.value);
          setEditing(!h);
          if(h){setReload(false);setNotice("");q.change(q.device,h)}
        }}>
          <option value="1">最近 1 小时</option><option value="24">最近 24 小时</option>
          <option value="168">最近 7 天</option><option value="0">固定时间</option>
        </select>
        {q.fixed && !editing && <button onClick={()=>setEditing(true)}>编辑范围</button>}
        {q.frozen || q.fixed ? <button onClick={live}>回到实时</button> : null}
        {!q.frozen && (!reload || !s) && <button onClick={q.refresh}>刷新</button>}
      </div>
    </header>
    {editing && <form className="qcontrols" onSubmit={e=>{
      e.preventDefault();
      const form=new FormData(e.currentTarget);
      const from=Date.parse(String(form.get("from"))),to=Date.parse(String(form.get("to")));
      if (!(from>=0 && to>from && to-from<=604800000)) {setNotice("结束时间须晚于开始，跨度最多 7 天");return}
      setEditing(false);setNotice("");setReload(false);q.change(q.device,q.hours,{from,to});
    }}>
      <label>开始 <input type="datetime-local" name="from" step="0.001" required defaultValue={local(s?.from??Date.now()-86400000)}/></label>
      <label>结束 <input type="datetime-local" name="to" step="0.001" required defaultValue={local(s?.to??Date.now())}/></label>
      <button>应用范围</button>
    </form>}
    {notice && <p role="status">{notice}</p>}
    {q.state==="loading" && <p role="status">正在核对轮次…</p>}
    {q.state==="stale" && <p role="alert">数据已过期，请检查连接后刷新。</p>}
    {s && <>
      <p className="qmeta">{q.frozen||reload?"已冻结":q.fixed?"固定范围":"自动更新"} {local(s.from).replace("T"," ")} 至 {local(s.to).replace("T"," ")}（不含结束，{Intl.DateTimeFormat().resolvedOptions().timeZone}） 更新于 {new Date(s.asOfMs).toLocaleTimeString()} · {s.metricVersion}</p>
      {q.frozen || reload ? <QualityDrilldown key={s.snapshot} summary={s} initial={filter} denied={q.denied}
        back={()=>{setReload(false);q.setFrozen(false);setNotice("")}}
        changed={active=>{
          setNotice("数据已更新，已保留筛选并从第一页重新加载。");
          setFilter(active);setReload(true);q.change(q.device,q.hours,{from:s.from,to:s.to});
        }}/> : <QualityOverview s={s} drill={drill}/>}
      <NavigationStats key={q.generation} device={q.device} from={s.from} until={s.to} denied={q.denied}/>
    </>}
  </div>;
}

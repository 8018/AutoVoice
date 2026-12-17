import { useEffect, useState } from "react";
import { query, type Detail, type Fact, type Page, type Summary, type Filters } from "../qualityApi";
import { labels, stages } from "../qualityLabels";
import { fetchRound } from "../api";
import Timeline from "./Timeline";
import AudioPlayer from "./AudioPlayer";

function recognition(fact: Fact) {
  const channels = [
    { source: "云端", text: fact.asrCloud?.trim() },
    { source: "本地", text: fact.asrLocal?.trim() },
  ];
  return channels.map(({ source, text }) => {
    const redacted = text?.toLowerCase() === "[redacted]";
    return { source, recorded: !!text, readable: !!text && !redacted,
      value: redacted ? "历史已脱敏，不可恢复" : text || "无记录" };
  });
}

function RecognitionPreview({ fact }: { fact: Fact }) {
  const channels = recognition(fact);
  const best = channels.find(c => c.readable) ?? channels.find(c => c.recorded);
  if (!best) return <small>无记录</small>;
  return <>
    <span className="qasr-source">{best.source}</span>
    <span className="qasr-preview" dir="auto">{best.value}</span>
  </>;
}

function RecognitionDetail({ fact }: { fact: Fact }) {
  return <div className="qasr-detail" role="group" aria-label="识别结果">
    <h3>识别结果</h3>
    <dl>{recognition(fact).map(c => <div key={c.source}>
      <dt>{c.source}识别</dt>
      <dd dir="auto">{c.value}</dd>
    </div>)}</dl>
  </div>;
}

function Recording({id,denied}:{id:string;denied:()=>void}) {
  const [src,setSrc]=useState("");
  const [message,setMessage]=useState("");
  useEffect(()=>()=>{if(src) URL.revokeObjectURL(src)},[src]);
  async function play(){
    setMessage("读取中…");
    try {
      const path=(await fetchRound(id))?.summary.audioPath;
      if(!path){setMessage("无录音");return}
      const response=await fetch("/api/telemetry/audio/"+encodeURIComponent(path));
      if(response.status===401){denied();return}
      if(!response.ok) throw new Error();
      setSrc(URL.createObjectURL(await response.blob()));
    } catch(e) {
      if(e instanceof Error && e.message==="http 401") denied();
      else setMessage("录音文件不可用");
    }
  }
  return src?<AudioPlayer src={src}/>:<button disabled={!!message} onClick={play}>{message||"读取诊断录音"}</button>;
}

type Props = {
  summary:Summary;initial:Filters;denied:()=>void;back:()=>void;changed:(active:Filters)=>void
};

export default function QualityDrilldown({summary:s,initial,denied,back,changed}:Props){
  const [filters,setFilters]=useState(initial);
  const [base,setBase]=useState(initial);
  const [page,setPage]=useState(1);
  const [id,setId]=useState("");
  const [rows,setRows]=useState<Page>();
  const [detail,setDetail]=useState<Detail>();
  const [error,setError]=useState("");
  const [retry,setRetry]=useState(0);
  useEffect(()=>{
    const abort=new AbortController();
    setError("");setDetail(undefined);setRows(undefined);
    async function load(){
      const snapshot=s.snapshot;
      try {
        if(id){
          const result=await query<Detail>(s,"rounds/"+encodeURIComponent(id),{snapshot},abort.signal);
          if(!abort.signal.aborted) setDetail(result);
        } else {
          const result=await query<Page>(s,"rounds",{...filters,page:String(page),snapshot},abort.signal);
          if(!abort.signal.aborted) setRows(result);
        }
      } catch(status) {
        if(abort.signal.aborted) return;
        if(status===401) denied();
        else if(status===409) changed(filters);
        else setError(status===404?"轮次已清理或不可用":"查询失败，请重试");
      }
    }
    void load();
    return ()=>abort.abort();
  },[s,page,filters,id,retry,denied,changed]);

  return <section>
    <div className="qcontrols">
      <button onClick={()=>id?setId(""):back()}>{id?"返回列表":"返回总览"}</button>
      <h2>{id?"轮次 "+id:"匹配轮次"}</h2>
      {!id && <button onClick={()=>{setPage(1);setBase({});setFilters({})}}>清除筛选</button>}
      {Object.entries(filters).map(([k,v])=><span key={k}>{labels[k]} · {labels[v]??v}</span>)}
    </div>
    {error && <p role="alert">{error} <button onClick={()=>setRetry(retry+1)}>重试</button></p>}
    {!error&&!rows&&!detail&&<p role="status">读取证据中…</p>}
    {rows&&<>
      <form className="qcontrols" onSubmit={e=>{
        e.preventDefault();
        const values=Object.fromEntries([...new FormData(e.currentTarget)].filter(([,v])=>v)) as Filters;
        if(values.maxMs && Number(values.maxMs)<=Number(values.minMs||0)){setError("跨度上限须大于下限");return}
        setPage(1);setFilters({...base,...values});
      }}>
        {stages.filter(k=>!base[k]).map(k=><select key={k} name={k} aria-label={labels[k]} defaultValue={filters[k]||""}>
          <option value="">全部{labels[k]}结果</option>
          {Object.keys(s[k]).map(v=><option value={v} key={v}>{labels[k]} · {labels[v]}</option>)}
        </select>)}
        <input name="minMs" aria-label="跨度下限" defaultValue={filters.minMs} type="number" min="0" placeholder="跨度 ≥ ms"/>
        <input name="maxMs" aria-label="跨度上限" defaultValue={filters.maxMs} type="number" min="1" placeholder="跨度 < ms"/>
        <button>筛选</button>
      </form>
      <div className="qscroll"><table className="qrounds"><thead><tr>{["轮次","识别结果","设备","开始时间","仲裁","执行","播放","跨度"].map(h=><th key={h}>{h}</th>)}</tr></thead>
        <tbody>{rows.items.map(f=><tr key={f.utteranceId}>
          <td><button className="qround-id" title={f.utteranceId} aria-label={"查看 "+f.utteranceId} onClick={()=>setId(f.utteranceId)}>{f.utteranceId}</button></td>
          <td className="qasr-cell"><RecognitionPreview fact={f}/></td>
          <td>{f.deviceId||"未标识"}</td><td>{new Date(f.startMs).toLocaleString()}</td>
          {stages.map(k=><td key={k} className={f[k]==="failed"?"qalert":""}>{labels[f[k]]}</td>)}
          <td>{f.spanMs===null?"—":f.spanMs+" ms"}</td>
        </tr>)}</tbody>
      </table></div>
      <div className="qcontrols">共 {rows.total} 轮 · 第 {page} 页
        <button disabled={page===1} onClick={()=>setPage(page-1)}>上一页</button>
        <button disabled={page*50>=rows.total} onClick={()=>setPage(page+1)}>下一页</button>
      </div>
    </>}
    {detail&&<>
      <RecognitionDetail fact={detail.fact}/>
      <p>开始 {new Date(detail.fact.startMs).toISOString()} · 封包 {detail.fact.endMs ? new Date(detail.fact.endMs).toISOString() : "无记录"}</p>
      <p>{stages.map(k=>labels[k]+" · "+labels[detail.fact[k]]).join(" ")}</p>
      <h3>命中证据</h3>
      {detail.events.filter(e=>e.matched).map(e=><pre key={e.id}>{e.stage} {new Date(e.tsMs).toISOString()} {detail.fact.endMs && e.tsMs>detail.fact.endMs?"封包后事件（按事件时间）":""} {JSON.stringify(e.payload)}</pre>)}
      {!detail.events.some(e=>e.matched)&&<p>无阶段终态证据</p>}
      <Recording id={id} denied={denied}/>
      <h3>完整时间线</h3>
      <Timeline events={detail.events.map(e=>({...e,payload:e.payload??{}}))}/>
    </>}
  </section>;
}

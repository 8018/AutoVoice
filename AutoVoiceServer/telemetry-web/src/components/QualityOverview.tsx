import type { Summary, Filters } from "../qualityApi";
import { labels, stages } from "../qualityLabels";

const pct = (n:number,d:number) => d ? (100*n/d).toFixed(1)+"%" : "—";
const ms = (n:number|null) => n===null?"—":Math.round(n)+" ms";

export default function QualityOverview({s,drill}:{s:Summary;drill:(f:Filters)=>void}) {
  const {total,span,cache}=s;
  const lookups=cache.hit+cache.miss;
  return <main>
    <div className="qcards">
      <button onClick={()=>drill({})}>应用轮次<strong>{total}</strong><small>按开始时间 · 含文本输入</small></button>
      <button className="qalert" onClick={()=>drill({abnormal:"true"})}>明确异常<strong>{s.abnormal}/{total}</strong><small>{pct(s.abnormal,total)} · 按轮去重</small></button>
      <button onClick={()=>drill({spanState:"missing"})}>缺少结束<strong>{span.missing}/{total}</strong><small>{pct(span.missing,total)} · 可能仍在处理</small></button>
      <button onClick={()=>drill({spanState:"valid"})}>轮次跨度 P95<strong>{ms(span.p95Ms)}</strong><small>{span.valid} 个有效样本</small></button>
    </div>
    {total===0 && <p role="status">所选范围内暂无应用轮次</p>}
    <div className="qcolumns">
      <section><h2>阶段证据</h2><small>有记录的轮次 / 全部轮次。执行与播放可选。</small>
        {stages.map(k=><div className="qstage" key={k}>
          <b>{labels[k]} {total-s[k].absent}/{total}</b>
          <div className="qbar"><i style={{width:total?pct(total-s[k].absent,total):0}}/></div>
          <div className="qcontrols">{Object.entries(s[k]).map(([result,count])=>
            <button key={result} disabled={!count} aria-label={labels[k]+labels[result]+" "+count}
              className={result==="failed"&&count?"qalert":""} onClick={()=>drill({[k]:result})}>
              {labels[result]} {count}{result!=="absent" && count>0 && " · "+pct(count,total-s[k].absent)}</button>)}</div>
        </div>)}
      </section>
      <section><h2>异常主因</h2><small>按仲裁、执行、播放依次归类，每轮只计一次。</small>
        {stages.slice().sort((a,b)=>s.primary[b]-s.primary[a]).map(k=>
          <button key={k} className="qrow" disabled={!s.primary[k]} onClick={()=>drill({primary:k})}>
            {labels[k]}失败 <b>{s.primary[k]} 轮</b></button>)}
        <h2>轮次跨度 {span.valid>0 && span.valid<20 && <small>小样本</small>}</h2>
        <div className="qmetrics">{Object.entries({均值:span.meanMs,P50:span.p50Ms,P95:span.p95Ms,P99:span.p99Ms}).map(([k,v])=>
          <div key={k}><small>{k}</small><b>{ms(v)}</b></div>)}</div>
        <p>应用封包结束减开始，未覆盖全部播报。排除 {total-span.valid} 轮。</p>
        <button onClick={()=>drill({spanState:"invalid"})}>时间异常 {span.invalid}</button>
      </section>
    </div>
    <section className="qnotes">
      <p>缓存命中 {pct(cache.hit,lookups)}（{cache.hit}/{lookups}） · 混合 {cache.mixed} · 无记录 {cache.absent}</p>
      <p>云端路由 {Object.entries(s.route).map(([k,n])=>(labels[k]??k)+" "+n).join(" ")}</p>
      <p>采集完整率未知 · 缺开始 {s.missingStart}（单列） · 载荷异常 {s.badPayloadRounds} · 回执冲突 {s.conflictRounds}</p>
    </section>
  </main>;
}

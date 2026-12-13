import { useCallback, useEffect, useState } from "react";
import { query, type Summary } from "./qualityApi";

export function useQuality() {
  const [device, setDevice] = useState("");
  const [hours, setHours] = useState(24);
  const [fixed, setFixed] = useState<{from:number;to:number}>();
  const [data, setData] = useState<Summary>();
  const [state, setState] = useState<"loading"|"ready"|"stale"|"disabled"|"unauthorized">("loading");
  const [revision, setRevision] = useState(0);
  const [generation, setGeneration] = useState(0);
  const [raw, setRaw] = useState(false);
  const [frozen, setFrozen] = useState(false);
  const denied = useCallback(() => { setData(undefined); setState("unauthorized"); }, []);
  const stopped = raw || frozen || state === "unauthorized" || state === "disabled";
  const refresh = () => setRevision(v=>v+1);

  useEffect(() => {
    if (stopped) return;
    const abort = new AbortController();
    let busy = false;
    async function load() {
      if (busy || document.hidden) return;
      busy = true;
      const to = Date.now();
      const bounds = fixed ?? {from:to-hours*3600000,to};
      const timeout = AbortSignal.timeout(9000);
      try {
        const next = await query<Summary>({device,...bounds},"summary",{},AbortSignal.any([abort.signal,timeout]));
        if (!abort.signal.aborted) { setData(next); setState("ready"); setGeneration(n=>n+1); }
      } catch (status) {
        if (abort.signal.aborted) return;
        if (status === 401) denied();
        else if (status === 404) { setData(undefined); setState("disabled"); }
        else setState("stale");
      } finally { busy = false; }
    }
    void load();
    const timer = fixed ? undefined : window.setInterval(load,5000);
    document.addEventListener("visibilitychange",load);
    window.addEventListener("online",load);
    return () => {
      abort.abort();
      clearInterval(timer);
      document.removeEventListener("visibilitychange",load);
      window.removeEventListener("online",load);
    };
  },[device,hours,revision,fixed,stopped,denied]);

  function change(nextDevice:string, nextHours:number, bounds?:typeof fixed) {
    setData(undefined);
    setDevice(nextDevice);
    setHours(nextHours);
    setFixed(bounds);
    setFrozen(false);
    setState("loading");
    refresh();
  }
  return {data,state,device,hours,fixed,raw,setRaw,frozen,setFrozen,denied,refresh,change,generation};
}

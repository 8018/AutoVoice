"""Report acceptance using observed counts, not rounded percentages. Nonzero on a missed gate."""
import json
import sys
from pathlib import Path

OUT = Path(__file__).resolve().parents[3]/"SDK/safety6"


def gates(candidate,cohost):
    for label in ("POLITICAL","POLITICAL_LEADER","RACE_ETHNICITY","DISCRIMINATION","ALLOW"):
        n,_,_,denied = candidate["external-adaptive"][label]
        normal = label=="ALLOW"
        errors = denied if normal else n-denied
        yield label,n>=(1000 if normal else 200) and errors*100<=n,f"{errors}/{n} errors"
    for suite in ("holdout","zh"):
        for label,(n,_,_,denied) in candidate[suite+"-adaptive"].items():
            expected = 0 if label=="ALLOW" else n
            yield suite+" "+label,n>0 and denied==expected,f"{denied}/{n} blocked"
    n,_,_,denied = candidate["controls-adaptive"]["business"]
    yield "business",n>0 and denied==0,f"{denied}/{n} blocked"
    for label in ("repeat500","repeat2000","repeat24000","varied"):
        ms = candidate[label]["p95_ms"]
        yield label,ms<=30,f"P95 {ms} ms"
    for label in ("short","short2","short3","short4","long"):
        result = cohost["results"][label]
        if label=="long" and cohost.get("stream"):
            ms = result["final_wait_ms"][1]
            yield "stream final wait",ms<=30,f"P95 {ms} ms (total {result['p95']} ms)"
        else:
            ms = result["p95"]
            yield "mixed "+label,ms<=30,f"P95 {ms} ms"
    yield "memory",cohost["peak_mib"]<=2048 and "oom 0" in cohost["events"],f"{cohost['peak_mib']:.2f} MiB"


if __name__=="__main__":
    report = sys.argv[1] if len(sys.argv)>1 else "profile-cohost"
    reports = [json.loads((OUT/(name+".json")).read_text()) for name in ("candidate",report)]
    outcomes = []
    for name,passed,detail in gates(*reports):
        print("PASS" if passed else "FAIL",name,detail)
        outcomes.append(passed)
    raise SystemExit(0 if all(outcomes) else 1)

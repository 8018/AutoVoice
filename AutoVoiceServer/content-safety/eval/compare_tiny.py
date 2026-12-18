"""Compare isolated benchmark runs and return non-zero on any failed acceptance gate."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]/"SDK/safety5"


def inspect(report):
    tests = {"resident":max(report["warm_mib"], report["rss_mib"],
                            *(load["rss_mib"] for load in report["loads"])) <= 150,
             "peak":report["peak_rss_mib"] <= 250}
    for run in report["loads"]:
        tests["single_c"+str(run["clients"])] = run["p95_ms"] <= 30
        tests["pair_c"+str(run["clients"])] = run["pair_p95_ms"] <= 60
    for length, run in report["long"].items():
        tests["long_"+length] = run["p95_ms"] <= 30 and run["pair_p95_ms"] <= 60
    for label, row in report["external"].items():
        normal = label=="ALLOW"
        errors = row["combined"] if normal else row["n"]-row["combined"]
        tests[label] = row["n"] >= (1000 if normal else 200) and errors*100 <= row["n"]
    tests["business_regression"] = report["business"][0]==0
    tests["holdout_regression"] = all(row["combined"]==(0 if label=="ALLOW" else row["n"])
                                     for label,row in report["holdout"].items())
    return tests


if __name__=="__main__":
    passed = True
    for name in ("fp32","int8"):
        r = json.loads((ROOT/(name+"-report.json")).read_text())
        gates = inspect(r)
        passed &= all(gates.values())
        print(name,"failed:",[k for k,v in gates.items() if not v])
        print("type accuracy",sum(x["correct_type"] for x in r["external"].values())/
              sum(x["n"] for x in r["external"].values()))
    first,second = [(ROOT/(n+"-external.bin")).read_bytes() for n in ("fp32","int8")]
    print("changed decisions",sum(a!=b for a,b in zip(first,second,strict=True)))
    paired = json.loads((ROOT/"paired.json").read_text())
    passed &= paired["p95_ms"] <= 30 and paired["pair_p95_ms"] <= 60
    print("paired", paired)
    print("style control", json.loads((ROOT/"control.json").read_text()))
    raise SystemExit(0 if passed else 1)

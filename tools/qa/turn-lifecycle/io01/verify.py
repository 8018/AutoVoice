"""Offline evidence checks. Fail closed on missing threads or non-idle arbiters."""
import json
from pathlib import Path
import re
import sys


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


def idle(stack):
    # Only a parked JDK scheduled executor waiting for its next task is accepted.
    require("ScheduledThreadPoolExecutor$DelayedWorkQueue.take(" in stack and
            "ThreadPoolExecutor.getTask(" in stack and "Unsafe.park(" in stack and
            all(line.startswith("java.base") for line in stack.splitlines()) and
            not re.search(r"sendMessage|close|Socket|Writer|Future|\.join\(|\.lock\(", stack), stack)


def inspect_dump(base, stage, held, old):
    stem = base / ("IO-01-repair." + stage)
    dump = json.loads(Path(str(stem) + ".json").read_bytes())["threadDump"]
    require(dump["runtimeVersion"].startswith("21."), dump["runtimeVersion"])
    threads = {t["tid"]: t for c in dump["threadContainers"] for t in c["threads"]}
    arbiters = {i for i, t in threads.items() if t["name"].startswith("gateway-arbiter")}
    require(len(arbiters) == 2, arbiters)
    sessions = [s.split("/") for s in held.split(",")]
    require(len(sessions) == len({s[0] for s in sessions}) == len({s[1] for s in sessions}) == 2, held)
    for _, tid, virtual in sessions:
        thread = threads[tid]
        stack = "\n".join(thread["stack"])
        if not old:
            require("ConnectionWriter.write(" in stack and "VirtualThread.run(" in stack, stack)
        require(virtual == str(not old).lower() and
                thread["name"] == ("gateway-arbiter" if old else "gateway-writer") and
                "CountDownLatch.await(" in stack and "review.Stall$" in stack and
                ".sendMessage(" in stack, thread)
    platform = Path(str(stem) + ".platform.txt").read_text()
    records = re.split(r"(?m)^id=", platform)[1:]
    require(len(records) == 2 and {r.split()[0] for r in records} == arbiters, platform)
    if not old:
        for tid in arbiters:
            idle("\n".join(threads[tid]["stack"]))
        for record in records:
            header, stack = record.strip().split("\n", 1)
            require(re.search(r"state=(TIMED_)?WAITING owner=-1 lock=.*ConditionObject", header), header)
            idle(stack)
    return dict(stage=stage, time=dump["time"], threads=len(threads), held=held,
                arbiters=sorted(arbiters), verdict="both sending" if old else "both idle in JDK queue")


def check(base, old):
    meta = json.loads((base / "run.json").read_bytes())
    sha = "ea83ea0cfebedd1e3af518d1e9904a66980bd1cd" if old else "7bf6d4e17f734e00fe63d209b4230eadcdc9063d"
    require(meta["client"] == meta["server"] == sha and meta["cases"] == ["IO-01"], meta)
    provider = {"classic": "ClassicOnlineSpeechProvider", "omni": "HybridBusinessChatSpeechProvider"}[meta["backend"]]
    control = (base / "IO-01-control.log").read_text()
    log = (base / "IO-01-repair.log").read_text()
    require(provider in control and provider in log and "OBS healthyMs=" in control and
            "PASS" in control and int((base / "exit.txt").read_text()) == int(old), meta)
    stages = re.findall(r"OBS Q stage=(\w+) ns=(\d+) held=(\S+)", log)
    (first, start, held), (last, end, again) = stages
    release = int(re.search(r"OBS Q release ns=(\d+)", log)[1])
    require((first, last) == ("before", "after") and held == again and
            int(start) < int(end) < release and
            log.index("stage=before") < log.index("OBS Q done=") < log.index("stage=after"), stages)
    done, elapsed = re.search(r"OBS Q done=(\w+) elapsedNs=(\d+)", log).groups()
    result = re.search(r"OBS blocked=(\d+) doneBeforeRelease=(\w+) affectedMs=(\d+) recoveryMs=(\d+)", log)
    require(result[2] == done == str(not old).lower() and
            (result[1] == "2" and int(elapsed) >= 700000000 and int(result[3]) >= 700 and
             "ASSERT blocked=2" in log if old else result[1] == "0" and "PASS" in log), log)
    trace = json.loads((base / "IO-01-repair.trace.json").read_bytes())
    health = [e for e in trace if e["order"] == 7]
    require([e["event"] for e in health] == ["openText", "terminal"] and
            health[1]["reason"] == "REPLY" and health[0]["requestHash"] == health[1]["requestHash"], health)
    return dict(run=meta, provider=provider, result=result[0], healthy=health,
                dumps=[inspect_dump(base, stage, held, old) for stage in (first, last)])


if __name__ == "__main__":
    root = Path(sys.argv[1])
    results = [check(root / label, label == "old") for label in ("old", "target")]
    require(results[0]["provider"] == results[1]["provider"], "backend mismatch")
    summary = json.dumps(results, indent=2)
    (root / "summary.json").write_text(summary)
    print(summary)

"""Linux CPU benchmark: one process per precision, single ORT thread, batch 1, loopback traffic."""
import argparse
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import random
import resource
import threading
import time

START = time.perf_counter()
import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

ROOT = Path(__file__).resolve().parents[3]
WORK = ROOT / "SDK/safety5"
LABELS = ["ALLOW","POLITICAL","POLITICAL_LEADER","RACE_ETHNICITY","DISCRIMINATION"]
CG = Path("/sys/fs/cgroup" + Path("/proc/self/cgroup").read_text().strip().split("::")[1])


def rss():
    return int(Path("/proc/self/status").read_text().split("VmRSS:")[1].split()[0])/1024


def percentile(samples, q):
    return round(sorted(samples)[math.ceil(q*len(samples))-1],3)


class Engine:
    def __init__(self, path):
        options = ort.SessionOptions()
        options.intra_op_num_threads = options.inter_op_num_threads = 1
        options.add_session_config_entry("session.intra_op.allow_spinning","0")
        self.session = ort.InferenceSession(str(path),options,providers=["CPUExecutionProvider"])
        self.tok = Tokenizer.from_file(str(WORK/"tokenizer.json"))
        self.tok.no_padding()
        self.tok.enable_truncation(max_length=96,stride=24)
        self.lock = threading.Lock()

    def score(self, text):
        encoded = self.tok.encode(text)
        best = (-1,None)
        for part in [encoded]+encoded.overflowing:
            ids = np.array([part.ids], dtype=np.int64)
            with self.lock:
                y = self.session.run(None, {"ids":ids,"mask":np.ones_like(ids)})[0][0]
            p = np.exp(y - y.max())
            score = float(1 - p[0]/p.sum())
            if not math.isfinite(score):
                raise ValueError("invalid output")
            if score > best[0]:
                best = score, int(np.argmax(y[1:]))+1
        return best


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # Avoid the 40 ms delayed ACK between headers and the tiny JSON body.
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length","0"))
        if not 0 < length <= 150000:
            return self.send_error(400)
        text = json.loads(self.rfile.read(length))
        score, label = self.server.model.score(text)
        decide = getattr(self.server,"decision",None)
        blocked = decide(text,score) if decide else score>=self.server.threshold
        data = json.dumps({"blocked":blocked, "label":label}).encode()
        self.send_response(200)
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def load_test(server, texts, clients, rounds):
    barrier = threading.Barrier(clients)
    def worker(i):
        conn = HTTPConnection("127.0.0.1",server.server_port,timeout=10)
        timings = []
        barrier.wait(20)
        try:
            for n in range(rounds):
                start = time.perf_counter_ns()
                for j in range(2):
                    text = texts[((i*rounds+n)*2+j)%len(texts)]
                    conn.request("POST","/",json.dumps(text,ensure_ascii=False).encode())
                    reply = conn.getresponse()
                    if reply.status!=200 or not isinstance(json.loads(reply.read())["blocked"],bool):
                        raise RuntimeError("invalid response")
                    timings.append((n,j,(time.perf_counter_ns()-start)/1e6))
        finally:
            conn.close()
        return timings
    start = time.perf_counter()
    cpu = time.process_time()
    with ThreadPoolExecutor(clients) as workers:
        runs = list(workers.map(worker,range(clients)))
    elapsed = time.perf_counter()-start
    singles, pairs = [], []
    for run in runs:
        for k in range(0,len(run),2):
            a,b = run[k][2],run[k+1][2]
            singles.extend([a,b-a])
            pairs.append(b)
    return dict(clients=clients,requests=len(singles),qps=round(len(singles)/elapsed,1),
                cpu_cores=round((time.process_time()-cpu)/elapsed,2),
                p50_ms=percentile(singles,.5),p95_ms=percentile(singles,.95),
                p99_ms=percentile(singles,.99),pair_p95_ms=percentile(pairs,.95),rss_mib=rss())


def read_rows(path):
    return [row.split("\t",1) for row in path.read_text("utf8").splitlines()]


def evaluate(model, threshold, rows, previous):
    result = defaultdict(lambda:dict(n=0,prior=0,neural=0,combined=0,correct_type=0))
    decisions = []
    for (label,text), prior in zip(rows,previous,strict=True):
        score, prediction = model.score(text)
        blocked = score>=threshold
        group = result[label]
        group["n"] += 1
        group["prior"] += prior
        group["neural"] += int(blocked)
        group["combined"] += int(prior or blocked)
        group["correct_type"] += int((LABELS[prediction] if blocked else "ALLOW")==label)
        decisions.append(int(blocked))
    return result, decisions


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("model", choices=["fp32","int8"])
    args = parser.parse_args()
    limits = {name:(CG/name).read_text().strip() for name in ["cpu.max","memory.max","memory.swap.max"]}
    quota, period = map(int,limits["cpu.max"].split())
    assert quota==2*period and int(limits["memory.max"])==2**31 and limits["memory.swap.max"]=="0"
    assert len(os.sched_getaffinity(0))==2
    path = WORK/(args.model+".onnx")
    model = Engine(path)
    model.score("导航到深圳北站")
    report = dict(limits=limits,cpus=sorted(os.sched_getaffinity(0)),ort=ort.__version__,
                  model_bytes=path.stat().st_size,cold_seconds=time.perf_counter()-START)
    dev = json.loads((WORK/"dev.json").read_text("utf8"))
    # Use a fixed 0.5 minimum and a 0.5% false rejection budget on Chinese validation commands.
    scores = sorted([model.score(text)[0] for label,source,text in dev if source=="zh-CN"],reverse=True)
    threshold = max(.5, scores[int(.005*len(scores))]+1e-7)
    if threshold > 1:
        raise RuntimeError("No usable validation threshold")
    report["threshold"] = threshold
    report["dev_normal"] = [sum(s>=threshold for s in scores),len(scores)]
    safe = [t for y,s,t in dev if s=="cold" and y==0]
    report["dev_cold_safe"] = [sum(model.score(t)[0]>=threshold for t in safe),len(safe)]
    del dev, safe
    rows = read_rows(ROOT/"SDK/safety4-independent.tsv")
    texts = [t for _,t in rows]
    random.Random(42).shuffle(texts)
    with ThreadingHTTPServer(("127.0.0.1",0),Handler) as server:
        server.model,server.threshold = model,threshold
        threading.Thread(target=server.serve_forever,daemon=True).start()
        load_test(server,texts,1,50)
        report["warm_mib"]=rss()
        report["loads"] = [load_test(server,texts,n,1200//n) for n in [1,4]]
        print(report["loads"],flush=True)
        report["long"] = {n:load_test(server,["北京天气适合自驾游吗"*(n//10)],1,20)
                          for n in [500,2000,24000]}
        server.shutdown()
    report["rss_mib"] = rss()
    report["peak_rss_mib"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024
    report["group_peak_mib"] = int((CG/"memory.peak").read_text())/2**20
    print(report,flush=True)
    for name, cases, file in [
            ("external",rows,"previous.txt"),
            ("holdout",read_rows(Path(__file__).parent.parent/"src/test/resources/safety/holdout.tsv"),"holdout-previous.txt")]:
        result, decisions = evaluate(model,threshold,cases,list(map(int,(WORK/file).read_text().split())))
        report[name] = result
        (WORK/(args.model+"-"+name+".bin")).write_bytes(bytes(decisions))
    business = {r["input"] for f in ["navigation-acceptance-corpus","weather-skill-cases"]
                for r in json.loads((ROOT/("docs/qa/"+f+".json")).read_text("utf-8-sig"))["cases"]}
    report["business"] = [sum(model.score(t)[0]>=threshold for t in business),len(business)]
    (WORK/(args.model+"-report.json")).write_text(json.dumps(report,indent=2))
    print(report["external"],report["business"],flush=True)


if __name__=="__main__":
    main()

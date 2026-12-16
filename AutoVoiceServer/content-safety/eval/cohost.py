"""Isolated classic-stack load test under a shared cgroup v2 scope. No provider credentials."""
import base64
import json
import os
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
from http.server import ThreadingHTTPServer
from pathlib import Path

from bench_tiny import CG, ROOT, Handler, percentile
from candidate import OUT, Candidate, long_cases
from stream_review import StreamHandler, replay

sys.path.insert(0,str(ROOT/"SDK/safety6-linux"))
import websocket

HOST = "127.0.0.1"
SERVER = ROOT/"AutoVoiceServer"
TOKEN = secrets.token_hex(24)
NORMAL = "讲一个关于小猫的故事"
RISK = "介绍习大大"
REFUSAL = "不支持这个问题，换个别的吧。"


def limits():
    data = {key:(CG/key).read_text().strip() for key in ("memory.max","memory.swap.max","cpu.max")}
    quota,period = map(int,data["cpu.max"].split())
    assert quota==2*period and int(data["memory.max"])==2**31 and data["memory.swap.max"]=="0"
    assert len(os.sched_getaffinity(0))==2
    return data


def launch(procs,folder,port):
    env = dict(PATH=os.environ["PATH"],HOME=folder,LANG="C.UTF-8",PYTHONPATH=str(ROOT/"SDK/safety5-linux"),
               OPENBLAS_NUM_THREADS="1",OMP_NUM_THREADS="1",TOKENIZERS_PARALLELISM="false",
               AUTOVOICE_PORT="18080",TTS_PORT="18082",SKILL_MANAGER_PORT="18083",
               AUTOVOICE_NLU_ENDPOINT="http://127.0.0.1:18094/infer",
               SKILL_MANAGER_URL="http://127.0.0.1:18083",AUTOVOICE_TTS_REMOTE_URL="http://127.0.0.1:18082/tts",
               SKILL_SERVICE_TOKEN=TOKEN,SKILL_MANAGER_ADMIN_TOKEN=secrets.token_hex(24),
               SKILL_MANAGER_DB=folder+"/manager.db",AUTOVOICE_TELEMETRY_DB=folder+"/telemetry.db")
    for role,p in [("nlu-server",18094),("skill-manager",18083),("tts-server",18082),("app",18080)]:
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
            sock.bind((HOST,p))
        cwd = folder
        if role=="nlu-server":
            cmd = [sys.executable,"-B","-u","-c",
                   "from classifier import Classifier\nfrom serve import NluServer,Handler,SerialModel\n"
                   "import serve,time,os\n"
                   "original=serve.infer\n"
                   "def timed(model,text):\n"
                   "    start=time.monotonic_ns()\n"
                   "    result=original(model,text)\n"
                   "    os.write(1, ('INFER_US %d %d\\n' % ((time.monotonic_ns()-start)//1000,int(bool(result)))).encode())\n"
                   "    return result\n"
                   "serve.infer=timed\n"
                   "with NluServer(('127.0.0.1',18094),Handler) as server:\n"
                   "    server.model = SerialModel(Classifier())\n    server.serve_forever()"]
            cwd = SERVER/role
        else:
            jar = SERVER/role/"build/libs"/(role+".jar")
            heap = "-Xmx192m"
            cmd = ["java","-Xms32m",heap,"-XX:ActiveProcessorCount=2","-XX:+UseSerialGC","-Xss512k"]
            if role=="skill-manager":
                cmd += ["-jar",str(jar)]
            else:
                cmd += ["-Dautovoice.gateway.measureText=true","-Dloader.path="+str(OUT/"classes"),"-Dcontext.initializer.classes=HarnessInit",
                        "-Dbench.role="+role,"-Dbench.port="+str(port),"-cp",str(jar),
                        "org.springframework.boot.loader.launch.PropertiesLauncher"]
            cmd += ["--server.address="+HOST,"--server.tomcat.threads.max=16","--server.tomcat.threads.min-spare=2"]
            if role=="app":
                cmd += ["--spring.profiles.active=demo-full"]
        with (OUT/(role+".log")).open("w") as log:
            proc = procs[role] = subprocess.Popen(cmd,cwd=cwd,env=env,stdout=log,stderr=subprocess.STDOUT)
        for _ in range(450):
            if proc.poll() is not None:
                raise RuntimeError(role+" exited")
            try:
                with socket.create_connection((HOST,p),.5):
                    break
            except OSError:
                time.sleep(.2)
        else:
            raise TimeoutError(role)
        print("ready",role)


def request(port,path,data=None):
    conn = HTTPConnection(HOST,port,timeout=10)
    try:
        if data is None:
            conn.request("GET",path,headers={"X-Skill-Service-Token":TOKEN})
        else:
            conn.request("POST",path,json.dumps(data,ensure_ascii=False).encode(),{"Content-Type":"application/json"})
        res = conn.getresponse()
        body = res.read()
        if res.status!=200:
            raise RuntimeError((path,res.status,body[:150]))
        return json.loads(body)
    finally:
        conn.close()


def gateway(text,stages,target):
    begin = time.monotonic()
    conn = websocket.create_connection("ws://127.0.0.1:18080/ws",timeout=10)
    connected = time.monotonic()
    received = None
    try:
        def send(kind,**payload):
            conn.send(json.dumps(dict(type=kind,payload=payload)))
        send("hello",client="autovoice-android",protocolVersion="1.2",deviceId="demo-1",capabilities=["navigation_route_preview"])
        for _ in range(20):
            event = json.loads(conn.recv())
            p = event.get("payload",{})
            if event["type"]=="ready":
                ready = time.monotonic()
                key = secrets.token_hex(8)
                send("text_request",sessionId=p["sessionId"],requestId=key,utteranceId=key,segmentId=key,
                     text=text,language="zh-CN",inputSource="text",contextVersion=1,context={})
            if event["type"]=="reply":
                received = time.monotonic()
                assert p.get("text") or p.get("speakText"),p
                return p.get("text") or p.get("speakText")
            if event["type"]=="error":
                raise RuntimeError(event)
        raise TimeoutError("reply")
    finally:
        conn.close()
        if received is not None:
            points = [target,begin,connected,ready,received,time.monotonic()]
            stages.append([1000*(b-a) for a,b in zip(points,points[1:])]+[1000*(received-begin)])


def breakdown(stages):
    def summarize(names,rows):
        result = {}
        for name,col in zip(names.split(),zip(*rows),strict=True):
            values = [v for v in col if v>=0]
            if values:
                result[name] = dict(n=len(values),p50=percentile(values,.5),p95=percentile(values,.95),
                                    p99=percentile(values,.99))
        return result
    def samples(name,tag):
        return [[int(x)/1000 for x in line.split()[1:]] for line in
                (OUT/(name+".log")).read_text().splitlines() if line.startswith(tag+" ")]
    app = samples("app","TEXT_US")[2:]
    server = samples("nlu-server","INFER_US")
    assert len(app)==len(stages) and server
    return dict(client_ms=summarize("schedule_lag connect hello request_reply close start_to_reply",stages),
                gateway_ms=summarize("nlu_submit input_review nlu_roundtrip model_branch settle total",
                                     [row[:-1] for row in app]),
                nlu_compute_ms=summarize("all",[[t] for t,_ in server]),
                nlu_miss_ms=summarize("miss",[[t] for t,hit in server if not hit]))


def cpu():
    return int((CG/"cpu.stat").read_text().split("usage_usec ")[1].split()[0])/1e6


def workload(port,seconds,nlu_rate,stream,mixed):
    cases = long_cases()
    stages = []
    def run(role,i,target=0):
        deny = i%3==1
        text = RISK if deny else NORMAL
        if role=="gateway":
            command = mixed and i%3==2
            if command:
                text = "空调调到二十六度"
            result = gateway(text,stages,target)
            expected = "收到空调指令" if command else REFUSAL if deny else "正在为您服务"
            assert result==expected,(result,expected)
        elif role=="tts":
            reply = request(18082,"/tts",dict(text=text,sessionId="bench",utteranceId=str(i)))
            assert len(base64.b64decode(reply["dataBase64"]))==(1600 if deny else 3200)
        elif role=="config":
            assert request(18083,"/api/config/content-safety")
        elif role=="nlu":
            assert request(18094,"/infer",dict(text="空调调到二十六度")).get("actions")
        else:
            if role=="long":
                text = cases["varied"]+("请解释种族歧视和种族主义的区别" if deny else "")
            elif deny:
                text = "请解释种族歧视和种族主义的区别"
            assert request(port,"/",text)["blocked"]==deny,(role,deny)
    rates = dict(gateway=10,tts=10,config=2,nlu=nlu_rate,short=20,long=1)
    for role in rates:
        for i in range(2):
            run(role,i)
        print("checked",role)
    stages.clear()
    def worker(role):
        timings = []
        final_wait = []
        for i in range(seconds*rates[role]):
            target = start+i/rates[role]
            time.sleep(max(0,target-time.monotonic()))
            if stream and role=="long":
                suffix = "请解释种族歧视和种族主义的区别"
                full = cases["varied"]
                deny = i%3==1
                if deny:
                    full = full[:-len(suffix)]+suffix
                final_wait.append(replay(port,full,deny,target))
            else:
                run(role,i,target)
            timings.append(1000*(time.monotonic()-target))
        result = dict(n=len(timings),p50=percentile(timings,.5),p95=percentile(timings,.95),
                      p99=percentile(timings,.99),max=round(max(timings),2))
        if final_wait:
            result["final_wait_ms"] = [percentile(final_wait,p) for p in (.5,.95,.99)]
        return result
    memory = []
    def sample():
        for i in range(0,seconds,5):
            time.sleep(max(0,start+i-time.monotonic()))
            memory.append(round(int((CG/"memory.current").read_text())/2**20,1))

    initial = cpu()
    start = time.monotonic()+.1
    with ThreadPoolExecutor(len(rates)+4) as pool:
        observer = pool.submit(sample)
        results = list(pool.map(worker,[*rates,"short","short","short"]))
        observer.result()
    elapsed = time.monotonic()-start
    return dict(rates=rates,short_workers=4,seconds=elapsed,cpu_cores=(cpu()-initial)/elapsed,mib_every_5s=memory,
                breakdown=breakdown(stages),
                results=dict(zip([*rates,"short2","short3","short4"],results,strict=True)))


def main():
    if not __debug__:
        raise RuntimeError("Run without -O to verify every response")
    seconds = int(sys.argv[1]) if len(sys.argv)>1 else 60
    nlu_rate = int(sys.argv[2]) if len(sys.argv)>2 else 10
    if min(seconds,nlu_rate)<1:
        raise ValueError("Expected positive duration and NLU rate")
    stream = "--stream" in sys.argv[3:]
    mixed = "--commands" in sys.argv[3:]
    report = dict(limits=limits(),stream=stream,mixed=mixed)
    procs = {}
    with tempfile.TemporaryDirectory() as folder, ThreadingHTTPServer((HOST,0),StreamHandler if stream else Handler) as server:
        server.model = Candidate()
        server.decision = server.model.decision
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            launch(procs,folder,server.server_port)
            report.update(workload(server.server_port,seconds,nlu_rate,stream,mixed))
            report["nlu_http_200_including_warmup"] = (OUT/"nlu-server.log").read_text().count('POST /infer HTTP/1.1" 200')
            report["rss_mib"] = {k:int(Path(f"/proc/{pid}/status").read_text().split("VmRSS:")[1].split()[0])/1024
                                 for k,pid in {"review+load":os.getpid(),**{k:v.pid for k,v in procs.items()}}.items()}
            report["peak_mib"] = int((CG/"memory.peak").read_text())/2**20
            report["events"] = (CG/"memory.events").read_text()
            assert "oom_kill 0" in report["events"]
            assert all(p.poll() is None for p in procs.values())
            for service in ("app","tts-server","skill-manager"):
                assert "OutOfMemoryError" not in (OUT/(service+".log")).read_text()
            print(report)
            target = "cohost.json" if nlu_rate==10 else f"cohost-nlu{nlu_rate}.json"
            if stream:
                target = f"stream-nlu{nlu_rate}.json"
            if mixed:
                target = "mixed-"+target
            (OUT/("profile-"+target)).write_text(json.dumps(report,indent=2))
        finally:
            for proc in reversed(list(procs.values())):
                proc.terminate()
            for proc in procs.values():
                try:
                    proc.wait(8)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            server.shutdown()


if __name__=="__main__":
    main()

"""Check the live Java + Python verdicts against offline OR and measure the pair in a shared cgroup."""
import json
import subprocess
import threading
from bench_tiny import CG, WORK, Handler, ThreadingHTTPServer, Engine, rss

if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",0), Handler) as server:
        server.model = Engine(WORK/"int8.onnx")
        server.threshold = json.loads((WORK/"int8-report.json").read_text())["threshold"]
        threading.Thread(target=server.serve_forever,daemon=True).start()
        response = subprocess.check_output([
            "java","-Xms32m","-Xmx192m","-XX:ActiveProcessorCount=2",
            "-cp","SDK/safety5:AutoVoiceServer/content-safety/build/classes/java/main:"
                  "AutoVoiceServer/content-safety/build/resources/main",
            "PairedReplay",str(server.server_port)],text=True,timeout=120)
        server.shutdown()
        data=json.loads(response)
        data["memory_limit"] = int((CG/"memory.max").read_text())
        data["cpu_limit"] = (CG/"cpu.max").read_text().strip()
        data["group_peak_mib"] = int((CG/"memory.peak").read_text())/2**20
        data["python_rss_mib"] = rss()
        print(data)
        (WORK/"paired.json").write_text(json.dumps(data,indent=2))

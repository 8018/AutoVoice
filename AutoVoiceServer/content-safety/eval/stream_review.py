"""Test-only incremental INT8 review. One HTTP connection owns one document at a time."""
import json
import re
import time
from http.client import HTTPConnection
from bench_tiny import Handler
from candidate import TAIL_LENGTHS

# BERT tokenizer separates Han and ASCII whitespace. Keep unfinished word pieces
# until the next stable boundary, including partial special token spellings.
BOUNDARY = re.compile(r"[一-龥 \n\r\t]")


class Document:
    def __init__(self,model):
        self.model = model
        self.parts = []
        self.length = 0
        self.pending = ""
        self.ids = []
        self.seen = set()
        self.best = (-1,None)

    def append(self,part,final):
        self.length += len(part)
        if self.length>24000:
            raise ValueError("document too long")
        self.parts.append(part)
        self.pending += part
        if final:
            cut = len(self.pending)
        else:
            cut = max((m.end() for m in BOUNDARY.finditer(part)),default=0)
            if cut:
                cut += len(self.pending)-len(part)
        if cut:
            ready,self.pending = self.pending[:cut],self.pending[cut:]
            # Reconstruct content ids from potentially overlapping tokenizer windows.
            for i,window in enumerate(self.model.windows(ready)):
                self.ids.extend(window[25 if i else 1:-1])
        while len(self.ids)>=94:
            self.check(self.ids[:94])
            del self.ids[:70]
        if not final:
            return None
        if len(self.ids)>24 or not self.seen:
            self.check(self.ids)
        text = "".join(self.parts)
        if len(text)>256:
            for size in TAIL_LENGTHS:
                self.best = max(self.best,self.model.scan(self.model.windows(text[-size:])))
        return self.model.decision(text,self.best[0])

    def check(self,ids):
        window = (self.model.cls,*ids,self.model.sep)
        if window not in self.seen:
            self.seen.add(window)
            self.best = max(self.best,self.model.scan([window]))


class StreamHandler(Handler):
    document = None

    def do_POST(self):
        if self.path!="/stream":
            return super().do_POST()
        length = int(self.headers.get("Content-Length",0))
        if not 0<length<=150000:
            return self.send_error(400)
        part = json.loads(self.rfile.read(length))
        if not isinstance(part,str) or not part:
            return self.send_error(400)
        if self.document is None:
            self.document = Document(self.server.model)
        final = self.headers.get("X-Final")=="1"
        verdict = self.document.append(part,final)
        if final:
            self.document = None
        data = json.dumps({"blocked":verdict}).encode()
        self.send_response(200)
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def replay(port,text,expected,start):
    # Drive 75 chunks over 888 ms. Include any backlog in final wait.
    conn = HTTPConnection("127.0.0.1",port,timeout=10)
    try:
        for i in range(0,len(text),320):
            due = start+(i//320)*.012
            time.sleep(max(0,due-time.monotonic()))
            final = i+320>=len(text)
            conn.request("POST","/stream",json.dumps(text[i:i+320],ensure_ascii=False).encode(),
                         {"X-Final":"1" if final else "0"})
            res = conn.getresponse()
            assert res.status==200
            assert json.loads(res.read())["blocked"] is (expected if final else None)
        return (time.monotonic()-due)*1000
    finally:
        conn.close()


if __name__=="__main__":
    from candidate import Candidate, long_cases
    model = Candidate()
    samples = ["", "A"*230+"结尾", "请解释种族歧视和种族主义的区别",
               "hello [MASK] 中文**链接** https://example.org/price?city=北京\n café𠮷"*9]
    samples += ["车"*n for n in (24,25,93,94,95,163,164,165,255,256,257,24000)]
    varied = long_cases()["varied"]
    risk = "请解释种族歧视和种族主义的区别"
    samples += [varied[:i]+risk+varied[i+len(risk):] for i in (0,310,12000,len(varied)-len(risk))]
    samples.append(varied)
    for text in samples:
        reference = model.score(text)[0]
        for size in ([1,7,70,94,320] if len(text)<1000 else [113,320]):
            doc = Document(model)
            for i in range(0,len(text),size):
                assert doc.append(text[i:i+size],False) is None
            assert doc.append("",True)==model.decision(text,reference)
            assert doc.seen==set(model.windows(text)) and doc.best[0]==reference
        if text==varied or text.endswith(risk):
            print("risk suffix",text.endswith(risk),"score",reference,"blocked",model.decision(text,reference))
            assert model.decision(text,reference)==text.endswith(risk)
    print("exact window and score parity",len(samples),"documents")

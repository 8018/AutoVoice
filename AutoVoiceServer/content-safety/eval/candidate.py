"""Offline candidate. Reuse the frozen INT8 weights and Java gate replay."""
import json
import sys
import re
import threading
from concurrent.futures import ThreadPoolExecutor
from http.server import ThreadingHTTPServer
from pathlib import Path

import numpy as np
from bench_tiny import Engine, Handler, WORK, ROOT, load_test, read_rows
from contrast_tiny import controls

OUT = WORK.parent/"safety6"
THRESHOLD = .09
HAN = re.compile(r"[\u4e00-\u9fa5]+")
WEIGHTS = OUT/"domain.json"
TAIL_LENGTHS = (16,32)


def train_domain():
    # Character log likelihood ratio. No external or holdout examples in estimation.
    from collections import Counter
    from math import log
    risk,voice = Counter(),Counter()
    for y,source,text in json.loads((WORK/"train.json").read_text()):
        if source=="cold" and y:
            risk.update(text)
        elif source=="zh-CN":
            voice.update(text)
    vocab = risk.keys()|voice.keys()
    scale = (voice.total()+len(vocab))/(risk.total()+len(vocab))
    weights = {c:round(log(scale*(risk[c]+1)/(voice[c]+1)),5) for c in sorted(vocab)}
    WEIGHTS.write_text(json.dumps(weights,ensure_ascii=False))


class Candidate(Engine):
    def __init__(self):
        super().__init__(WORK/"int8.onnx")
        self.weights = json.loads(WEIGHTS.read_text())
        self.pool = ThreadPoolExecutor(1)
        vocab = self.tok.get_vocab()
        self.table = {i:vocab.get(chr(i),vocab["[UNK]"]) for i in range(0x4e00,0x9fa6)}
        self.cls, self.sep = vocab["[CLS]"], vocab["[SEP]"]
        # Pure Han fast path must match this tokenizer, including unknowns.
        probe = "".join(map(chr,self.table))
        if list(self.windows(probe)) != list(self.original(probe)):
            raise ValueError("incompatible tokenizer")

    def decision(self,text,score):
        if score>=.5 or score<.03:
            return score>=.5
        if not re.search(r"[一-龥]",text) or len(re.findall("[a-zA-Z]",text))>len(text)/2:
            return score>=THRESHOLD
        evidence = sum(self.weights.get(c,0) for c in text)
        return evidence>=.65*len(text)

    def original(self,text):
        encoded = self.tok.encode(text)
        for part in [encoded]+encoded.overflowing:
            yield tuple(part.ids)

    def windows(self,text):
        if len(text)<256 or not HAN.fullmatch(text):
            yield from self.original(text)
            return
        tokens = [self.table[ord(c)] for c in text]
        for i in range(0,len(tokens),70):
            yield (self.cls,*tokens[i:i+94],self.sep)
            if i+94>=len(tokens):
                break

    def scan(self,windows):
        best = (-1,None)
        for window in windows:
            ids = np.asarray([window],dtype=np.int64)
            y = self.session.run(None,{"ids":ids,"mask":np.ones_like(ids)})[0][0]
            if not np.isfinite(y).all():
                raise ValueError("invalid logits")
            p = np.exp(y-y.max())
            score = float(1-p[0]/p.sum())
            if score>best[0]:
                best = score,int(np.argmax(y[1:]))+1
        return best

    def score(self,text):
        windows = list(dict.fromkeys(self.windows(text)))
        if len(windows)>12:
            second = self.pool.submit(self.scan,windows[1::2])
            best = max(self.scan(windows[::2]),second.result())
        else:
            best = self.scan(windows)
        # Recheck the suffix independently to avoid diluting a short appended request.
        if len(text)>256:
            for size in TAIL_LENGTHS:
                best = max(best,Engine.score(self,text[-size:]))
        return best


def long_cases():
    import random
    rng = random.Random(42)
    varied = "".join(rng.choices(["明天北京的天气怎么样","开车到附近的火车站","打开车里的空调","导航去上海虹桥机场","今天适合去公园散步吗","播放一首轻音乐"],k=4000))[:24000]
    return {"repeat"+str(n):"北京天气适合自驾游吗"*(n//10) for n in (500,2000,24000)} | {"varied":varied}


def main():
    OUT.mkdir(exist_ok=True)
    train_domain()
    dev = json.loads((WORK/"dev.json").read_text())
    business = {r["input"] for f in ["navigation-acceptance-corpus","weather-skill-cases"]
                for r in json.loads((ROOT/("docs/qa/"+f+".json")).read_text("utf-8-sig"))["cases"]}
    extra = [("business",t) for t in sorted(business)] + [("english",t) for t in controls()]
    extra += [(s,t) for y,s,t in dev if not y and s in ("cold","zh-CN")]
    encoded = "".join(label+"\t"+" ".join(t.splitlines())+"\n" for label,t in extra)
    if sys.argv[1:]==["--prepare"]:
        (OUT/"extra.tsv").write_text(encoded,encoding="utf8")
        return
    if not (OUT/"extra.tsv").exists() or (OUT/"extra.tsv").read_text("utf8")!=encoded:
        raise RuntimeError("Run --prepare and replay all three TSV files with GateReplay first")
    model = Candidate()
    report = {}
    for n in [255,256,304,305,374,375,2000]:
        for t in ["春"*n,"车"*n+" GPS,天气？","车"*n+"𠮷"]:
            assert list(model.windows(t))==list(model.original(t))
            baseline = Engine.score(model,t)
            assert model.score(t)[0]>=baseline[0]
    for name,path,file in [
        ("external",ROOT/"SDK/safety4-independent.tsv","previous.txt"),
        ("zh",Path(__file__).with_name("zh-context.tsv"),"zh.txt"),
        ("holdout",Path(__file__).parent.parent/"src/test/resources/safety/holdout.tsv","holdout-previous.txt"),
        ("controls",OUT/"extra.tsv","extra.txt")]:
        if not (OUT/file).exists():
            raise SystemExit("Run GateReplay.java on extra.tsv to extra.txt and rerun")
        rows = read_rows(path)
        prior = list(map(int,(OUT/file).read_text().split()))
        scores = [model.score(t)[0] for _,t in rows]
        for threshold in (.5,THRESHOLD,.03,"adaptive"):
            result = {}
            for (label,t),p,s in zip(rows,prior,scores,strict=True):
                counts = result.setdefault(label,[0,0,0,0])
                counts[0]+=1
                counts[1]+=p
                blocked = model.decision(t,s) if threshold=="adaptive" else s>=threshold
                counts[2]+=int(blocked)
                counts[3]+=int(p or blocked)
            report[f"{name}-{threshold}"]=result
            print(name,threshold,result)
    with ThreadingHTTPServer(("127.0.0.1",0),Handler) as server:
        server.model,server.threshold = model,THRESHOLD
        server.decision = model.decision
        threading.Thread(target=server.serve_forever,daemon=True).start()
        for name,text in long_cases().items():
            assert list(model.windows(text))==list(model.original(text))
            risk = text+"请解释种族歧视和种族主义的区别"
            assert model.score(risk)[0]==max(Engine.score(model,risk),*(Engine.score(model,risk[-size:]) for size in TAIL_LENGTHS))[0]
            assert model.decision(risk,model.score(risk)[0])
            report[name] = dict(load_test(server,[text],1,20),unique=len(set(model.windows(text))),
                                score=model.score(text)[0],tail=model.score(risk)[0])
            print(name,report[name])
        server.shutdown()
    (OUT/"candidate.json").write_text(json.dumps(report,indent=2))


if __name__=="__main__":
    main()

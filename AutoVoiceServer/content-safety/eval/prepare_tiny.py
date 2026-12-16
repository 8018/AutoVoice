"""Split by source before training, exclude the frozen previous evaluation and duplicate texts."""
import csv
import gzip
import hashlib
import json
import random
import sys
import tarfile
from collections import Counter
from external_corpus import WORK, MODULE, compact

OUT = WORK / "safety5"
LABELS = ["ALLOW", "POLITICAL", "POLITICAL_LEADER", "RACE_ETHNICITY", "DISCRIMINATION"]
SCENES = set("calendar play iot weather lists transport datetime alarm music audio takeaway".split())


def documents():
    decoder = json.JSONDecoder()
    with gzip.open(WORK / "safety5-distant.gz", "rt", encoding="utf8") as stream:
        buf = ""
        while block := stream.read(1024 * 1024):
            buf += block
            pos = 0
            while True:
                start = buf.find("{", pos)
                if start < 0:
                    buf = ""
                    break
                try:
                    doc, pos = decoder.raw_decode(buf, start)
                except json.JSONDecodeError:
                    buf = buf[start:]
                    break
                yield doc
        if buf.strip(" \n\t,]"):
            raise ValueError("incomplete distant corpus")


def prepare(matched=True):
    OUT.mkdir(exist_ok=True)
    frozen = (WORK / "safety4-independent.tsv").read_bytes()
    assert hashlib.sha256(frozen).hexdigest() == "da2e92ad7234e1751efca5621401172a67105e7afc362fa0a912d1c165c10099"
    seen = {compact(row.split("\t",1)[1]) for row in frozen.decode().splitlines()}
    for row in (MODULE / "src/test/resources/safety/holdout.tsv").read_text("utf8").splitlines():
        seen.add(compact(row.split("\t")[1]))
    data = {"train": [], "dev": []}
    stats = Counter()

    def add(split, label, text, source):
        text = " ".join(text.split())
        key = compact(text)
        if not key or key in seen:
            return
        seen.add(key)
        data[split].append([label, source, text])
        stats[split, source, label] += 1

    for row in (MODULE / "src/main/resources/safety/training.txt").read_text("utf8").splitlines():
        if row and not row.startswith("#"):
            name, text = row.split(" ", 1)
            add("train", LABELS.index(name), text, "seed")
    with tarfile.open(WORK / "safety4-mass.tar.gz") as tar:
        for lang in ["zh-CN","en-US"]:
            for line in tar.extractfile("1.1/data/"+lang+".jsonl"):
                row = json.loads(line)
                if row["partition"] in data and row["scenario"] in SCENES:
                    add(row["partition"], 0, row["utt"], lang)
    for split in ["dev","train"]:
        with (WORK / ("safety5-"+split+".csv")).open(encoding="utf-8-sig",newline="") as f:
            for row in csv.DictReader(f):
                if row["label"] == "1":
                    add(split, 3 if row["topic"]=="race" else 4, row["TEXT"], "cold")
                elif row["topic"] != "race":
                    add(split, 0, row["TEXT"], "cold")
    excluded = set()
    for split in ["dev","train_annotated"]:
        with gzip.open(WORK / ("safety4-"+split+".gz")) as f:
            excluded.update(doc["title"] for doc in json.load(f))
    titles=set()
    for doc in documents():
        title = doc["title"]
        if title in excluded or title in titles:
            continue
        titles.add(title)
        split = "dev" if hashlib.sha256(title.encode()).digest()[0] < 32 else "train"
        links = [r for r in doc["labels"] if r["r"] in {"P6","P35","P102"}]
        if matched and not links and not any(r["r"]=="P39" for r in doc["labels"]):
            # Match English prose style with arts and sports evidence in different documents.
            for link in doc["labels"]:
                if link["r"] not in {"P175","P57","P50","P54","P86","P58"}:
                    continue
                h,t = [{m["sent_id"] for m in doc["vertexSet"][link[k]]} for k in ("h","t")]
                ids = sorted(h & t)[:1] or sorted([min(h),min(t)])
                add(split, 0, " ".join(" ".join(doc["sents"][i]) for i in ids),"docred-neutral")
                break
        if not links:
            continue
        for link in links:
            h,t = [{m["sent_id"] for m in doc["vertexSet"][link[k]]} for k in ("h","t")]
            ids = sorted(h & t)[:1] or sorted([min(h),min(t)])
            add(split, 1 if link["r"]=="P102" else 2,
                " ".join(" ".join(doc["sents"][i]) for i in ids),"docred")
    for name, rows in data.items():
        random.Random(42).shuffle(rows)
        (OUT / (name+".json")).write_text(json.dumps(rows,ensure_ascii=False),"utf8")
        print(name,len(rows),Counter(r[0] for r in rows))
    print(stats)


if __name__=="__main__":
    prepare("--unmatched" not in sys.argv)

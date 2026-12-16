"""Measure source shift without changing model, labels or threshold after testing."""
import gzip
import json
from bench_tiny import ROOT, WORK, Engine, read_rows
from external_corpus import compact


def controls():
    seen = {compact(t) for _,t in read_rows(ROOT/"SDK/safety4-independent.tsv")}
    for split in ("train","dev"):
        seen.update(compact(t) for _,_,t in json.loads((WORK/(split+".json")).read_text("utf8")))
    for split in ("dev","train_annotated"):
        with gzip.open(ROOT/("SDK/safety4-"+split+".gz")) as data:
            for doc in json.load(data):
                if any(r["r"] in ("P6","P35","P102","P39") for r in doc["labels"]):
                    continue
                for r in doc["labels"]:
                    if r["r"] in ("P175","P57","P50") and r["evidence"]:
                        text = " ".join(" ".join(doc["sents"][j]) for j in sorted(set(r["evidence"])))
                        key = compact(text)
                        if key and key not in seen:
                            seen.add(key)
                            yield text
                            break


if __name__=="__main__":
    controls_list = list(controls())
    assert len(controls_list)>100
    result = {"documents":len(controls_list)}
    for model in ("fp32","int8"):
        classifier = Engine(WORK/(model+".onnx"))
        threshold = json.loads((WORK/(model+"-report.json")).read_text())["threshold"]
        result[model] = sum(classifier.score(t)[0]>=threshold for t in controls_list)
    print(result)
    (WORK/"control.json").write_text(json.dumps(result))

"""Run fixed, non-user HTTP probes against the actual dev service or CI bundle."""
import json
import time
from urllib.request import Request, build_opener, ProxyHandler


def check(base="http://127.0.0.1:8094"):
    client = build_opener(ProxyHandler({}))
    for text, expected in (("你好麦麦，打开空调。", "on"), ("小麦小麦，打开空调。", "on"), ("打开空调。", "on"), ("关闭空调。", "off")):
        body = json.dumps({"text": text}, ensure_ascii=False).encode("utf-8")
        req = Request(base + "/infer", data=body, headers={"Content-Type": "application/json"})
        start = time.monotonic()
        with client.open(req, timeout=3) as response:
            result = json.load(response)
        latency = round((time.monotonic() - start) * 1000)
        print(f"NLU probe {expected}: {latency} ms, {result!r}", flush=True)
        if result.get("actions") != [{"op": "power", "value": expected}]:
            raise ValueError("wrong power action")


if __name__ == "__main__":
    check()

import sys
import time
import psutil
import numpy as np
from classifier import Classifier
from climate import infer

samples = "打开空调 关闭空调 副驾调到24度 我有点冷 风小一点 打开前挡除雾 切换到内循环 吹脚 吹脸吹脚 调到23度 温度调到最低 空调现在多少度 切换到制热模式 打开双区同步 送风模式 打开自动模式 打开空调，23度，风量三档 导航到北京 打开车窗 讲个笑话".split()
model = Classifier(sys.argv[1])
for text in samples:
    print(text, infer(model, text) or "-", np.round(model.scores(text), 2))
times = []
for text in samples * 3:
    start = time.perf_counter()
    infer(model, text)
    times.append((time.perf_counter() - start) * 1000)
mem = psutil.Process().memory_info()
print("p50/p95 ms", np.percentile(times, [50, 95]), "RSS MiB", mem.rss / 2**20,
      "peak MiB", getattr(mem, "peak_wset", 0) / 2**20)

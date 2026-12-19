# 轻量内容审核实验复现

独立实验目录。线上模型、动态策略、Android 及 Omni 不加载此处的候选模型。测试结束后回环服务自动关闭。

## 依赖与数据

从仓库根目录执行。开发机使用 Windows Python 3.13、CPU PyTorch 2.9.1、Transformers 4.57.6、ONNX 1.19.1、ONNX Runtime 1.31.1、JDK 21。压测使用 x86-64 WSL Ubuntu 26.04、Python 3.14、ONNX Runtime 1.24.4、NumPy 2.4.3、tokenizers 0.22.2 和 Java 21。需支持 systemd 用户级 cgroup v2。按需使用虚拟环境。临时依赖、模型和数据都放在 SDK，不写入源代码。

- [UER 中文 RoBERTa Tiny](https://huggingface.co/uer/roberta-tiny-wwm-chinese-cluecorpussmall/tree/6a4e70f3f8bcc2a64ce655e92ceeebb10ad1cafa) 的 config.json、pytorch_model.bin、tokenizer_config.json、special_tokens_map.json 和 vocab.txt 放在 SDK/safety5-bert。训练脚本用 SHA-256 校验初始权重，并使用 weights_only 模式读取。
- 按[上线前验收](../../../docs/99-archive/qa/content-safety-preflight-2026-12-16.md)准备固定 4,311 条外部样本及源文件。训练脚本对比留出集与评估集的归一化文本，移除重复项。切分中未用评估标签训练模型。
- [COLD 训练集](https://raw.githubusercontent.com/thu-coai/COLDataset/main/COLDataset/train.csv)和[验证集](https://raw.githubusercontent.com/thu-coai/COLDataset/main/COLDataset/dev.csv)分别存为 SDK/safety5-train.csv 和 SDK/safety5-dev.csv。训练分区的攻击性标签比测试分区的群体攻击标签更宽泛。地域与性别非攻击性评论作困难反例。
- [DocRED 远程监督集](https://huggingface.co/datasets/thunlp/docred/resolve/main/data/train_distant.json.gz)存为 SDK/safety5-distant.gz。排除有人工标注的文档标题。按标题散列划分训练与验证，抽取 P6、P35、P102 以及文艺、体育对照关系的实体共现句或两实体各自出现的句子。弱标签会引入噪声。
- MASSIVE 的中文和英文助手指令只取训练和验证分区。另加入原有 154 条业务样本，训练时共出现 11 次。外部集、32 条手写保留样本和已有业务样本均作复测，不能充当全新盲测。

## 训练、量化与对照

```powershell
$env:PYTHONPATH = "$(Resolve-Path SDK/safety5-py);$(Resolve-Path SDK/safety3-py)"
$env:HF_HUB_OFFLINE = '1'
$env:TOKENIZERS_PARALLELISM = 'false'
$evalDir = 'AutoVoiceServer/content-safety/eval'
python "$evalDir/prepare_tiny.py"
python "$evalDir/train_tiny.py"
$cp = 'AutoVoiceServer/content-safety/build/classes/java/main;AutoVoiceServer/content-safety/build/resources/main'
java -cp $cp "$evalDir/GateReplay.java" SDK/safety4-independent.tsv SDK/safety5/previous.txt
java -cp $cp "$evalDir/GateReplay.java" AutoVoiceServer/content-safety/src/test/resources/safety/holdout.tsv SDK/safety5/holdout-previous.txt
javac -cp $cp -d SDK/safety5 "$evalDir/PairedReplay.java"
```

需预先在 AutoVoiceServer 编译 `:content-safety:classes`。复现首轮时给 prepare_tiny.py 加 `--unmatched`，避免覆盖已有报告请先另存 SDK/safety5。三轮全量微调，按验证集交叉熵选最佳权重。输入上限 96 token，长输入分窗重叠 24 token，整句取最大风险。风险分为 1 减 ALLOW 概率，五分类互斥。动态 INT8 量化对 MatMul 和 Gather 生效，其余部分保留浮点。分类器与原 Java 审核器按或关系组合。

## 限额压测

在 Linux 侧运行。按实际拓扑选择两个不同物理核对应的逻辑 CPU。SDK/safety5-linux 是本机 Linux 依赖目录。

```bash
export PYTHONPATH="$PWD/SDK/safety5-linux"
export SAFETY_CPUS=0,2
bash AutoVoiceServer/content-safety/eval/run_tiny.sh
```

每次运行核对 cpu.max、memory.max、memory.swap.max 和亲和性。单线程 ORT、批量 1。固定乱序请求，先预热 100 次，再测各 2,400 次的单客户端及 4 客户端闭环负载。另对 500、2,000、24,000 字符的重复中文文本分别回放 40 次。P95 为最近秩。连续两次请求耗时只估算两次审核的成本，不包含模型生成、语音识别和播放。低延迟 HTTP 连接启用 TCP_NODELAY。

PairedReplay 在同一限额内用 4 个线程请求原 Java 判定与回环服务。JVM 参数为 -Xms32m -Xmx192m -XX:ActiveProcessorCount=2。逐条断言与离线组合结果一致。为方便配对，4,311 条中首条重复一次。联调不启动全量业务 JVM 或其他生产组件。

输出为 SDK/safety5 下的 fp32-report.json、int8-report.json、paired.json 和 control.json。compare_tiny.py 在性能或审核指标未通过时返回非零。性能预算为常驻 150 MiB、峰值 250 MiB、单次 P95 30 ms、连续两次 60 ms。各风险组拦截率至少 99%，常规业务误拒率至多 1%。对照集只用于诊断文体偏差，不将其标签视为已人工确认的放行标签。

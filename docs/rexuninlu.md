# 云端空调理解与端侧模拟

音频只经过一次在线 ASR。每轮首次非空 final 同时启动 RexUniNLU 与现有业务链，partial 只供展示。导航保持原路。模型只负责空调语义分类，确定性解析器从原文提取数值、方向、分区和动作顺序。分数不是校准概率。拒识、超时和服务不可用释放在线候选，LLM 不得代发空调动作。只有仲裁赢家可下发。

端云使用 Intent 1.0。climate.apply 的 string 槽 actions 是 JSON 数组，见 shared/contracts/climate-actions.schema.json 与 shared/fixtures/climate-apply.json。按原顺序一次提交最多八步，任一非法则拒绝整批。端侧兼容历史 power_on、power_off 和 set_temperature。温度单位摄氏度，风量单位档。绝对值越界拒绝，相对值在端侧截断。未指定分区时同步控制双区，否则调主驾。单区指令解除同步，恢复同步以主驾为准。状态查询只读端侧 Mock，不由云端猜测。

面板和语音共享内存状态。重启恢复默认值。车窗与导航独立。

## 模型构建和验证

在 AutoVoiceServer/nlu-server 目录的独立 Python 3.13 环境执行 bash build.sh。
构建脚本从 [ModelScope 中文 Base](https://modelscope.cn/models/iic/nlp_deberta_rex-uninlu_chinese-base)
下载权重、分词器及模型源码，按 snapshot.sha256 校验后才导入。上游文件变化时构建失败，
审核新版本及测试结果后才能更新清单。权重与导出产物不提交到 Git。
运行时仅依赖 ONNX Runtime CPU、NumPy、tokenizers，无需 PyTorch、GPU 或 NPU。

推理使用单标签分类提示，保留每个标签独立的位置编码和注意力掩码。分类输入共 72 个 token，
含提示词与分隔符。超长、空白、非空调得分占优、空调最高分低于 0.45 或无法完整解析时不发动作。
模型给出候选域，climate.py 解析具体动作和槽位，climate-domain 依据共享契约验证。
这是受限的中文口令集合，不保证任意自然语言都能识别。加入新表达时同时补正例和拒识例。
并发上限为两条在途 HTTP 请求，服务单线程推理，满载直接放弃该候选。
启动监听前用本次加载的模型预计算“打开空调、开启空调、开空调、关闭空调、关掉空调、关空调”六个固定输入的分数。
每次请求仍执行完整解析和原有分数校验。固定输入可直接读取分数，其他输入仍串行推理。网关保留 450 毫秒超时，部署 Java 包不会替换独立 NLU 服务。
原有路由枚举 nlu-traditional 保持兼容，决策原因改为 nlu_won。

### 2026-12-12 本机测试

Windows，单推理线程。每个格式单独启动进程，先预热，再重复 20 条短句三轮。
计时包含分词、推理和槽位解析，不含 HTTP、ASR、LLM 与 TTS。运行 python benchmark.py rex.ort 可复测。
RSS 为进程采样值，峰值取 Windows peak_wset。数据不代表阿里云 ECS 性能。

| 模型 | P50 ms | P95 ms | RSS MiB | 峰值 MiB |
| --- | ---: | ---: | ---: | ---: |
| ONNX FP32 | 340 | 355 | 500 | 739 |
| ONNX INT8 | 180 | 207 | 229 | 523 |
| 预优化 INT8 ORT | 178 | 184 | 226 | 349 |

三种格式均命中 17 个空调样例，拒识导航、车窗和闲聊各一条。该集合用于调试标签，不能作为独立准确率评估。
P50 尚高于原先 150 ms 目标。服务绑定 127.0.0.1:8094，不能直接对公网开放。
首次 dev 部署见 [部署说明](../AutoVoiceServer/deploy/README.md)。部署前确认 2 GiB 主机在网关、
Skill Manager、TTS 同时运行时的空闲内存。部署后观察 systemd 的 MemoryPeak、CPUUsageNSec、
OOM 事件、并发超时及端到端语音延迟。若资源不足，关闭服务并将 AUTOVOICE_NLU_ENDPOINT 置空后重启网关。

## 端侧验收

在车辆概览展开模拟空调。说“打开空调，调到二十三度，风量三档”，检查两区为 23 度、风量 3 档。
将副驾调到 24 度，检查同步解除，主驾仍为 23 度。再问“副驾现在多少度”，应按本机状态播报。
打开同步后应以主驾为准。测试越界值、混合车窗指令和否定句时，空调状态应不变。
端侧独立离线链路按现有规则保留，测试云端时需核对决策来源。

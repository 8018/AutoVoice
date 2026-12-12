"""Offline build only. Use the verified ModelScope snapshot on PYTHONPATH."""
import hashlib
import sys
from pathlib import Path
import torch
from transformers import AutoConfig, AutoTokenizer
from rex.model.model import RexModel
from rex.model.utils_mod import DebertaV2Model2dAttnMask
from rex.model.rotary import RotaryEmbedding
from onnxruntime.quantization import quantize_dynamic, QuantType
import onnxruntime as ort
from classifier import inputs

root = Path(sys.argv[1])
weights = root / "pytorch_model.bin"
with weights.open("rb") as fp:
    assert hashlib.file_digest(fp, "sha256").hexdigest() == "5be51d21f54d10f2d7741b403058c8e310c42f7b994454cab5ca024aea0382d2"
torch.set_num_threads(1)
tok = AutoTokenizer.from_pretrained(root, local_files_only=True)
tok.add_special_tokens({"additional_special_tokens": ["[PREFIX]", "[TYPE]", "[CLASSIFY]", "[MULTICLASSIFY]"]})
tok.backend_tokenizer.save("tokenizer.json")


class Scores(RexModel):
    def __init__(self):
        # The checkpoint already contains the resized embedding table.
        torch.nn.Module.__init__(self)
        cfg = AutoConfig.from_pretrained(root)
        state = torch.load(weights, weights_only=True, map_location="cpu")
        cfg.vocab_size, h = state["plm.embeddings.word_embeddings.weight"].shape
        self.args = cfg
        self.plm = DebertaV2Model2dAttnMask(cfg)
        self.ffnq = torch.nn.Linear(h, h)
        self.ffnk = torch.nn.Linear(h, h)
        self.rotary_emb = RotaryEmbedding(h)
        self.sigmoid = torch.nn.Sigmoid()
        state.pop("plm.embeddings.position_ids", None)
        self.load_state_dict(state)

    def forward(self, ids, mask, positions):
        return super().forward(ids, mask, torch.zeros_like(ids), positions)["prob"]


args, _, _ = inputs(tok.backend_tokenizer, "打开空调")
with torch.no_grad():
    model = Scores().eval()
    torch.onnx.export(model, tuple(torch.from_numpy(a) for a in args.values()),
                      "rex.onnx", input_names=list(args), opset_version=17, dynamo=False)
quantize_dynamic("rex.onnx", "rex-int8.onnx", weight_type=QuantType.QInt8,
                 # Keep pairwise products in range on AVX2 hosts without VNNI.
                 reduce_range=True,
                 op_types_to_quantize=["MatMul", "Gather"])

# Freeze optimized operators off-host to avoid allocating optimizer workspaces on ECS.
opts = ort.SessionOptions()
opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED
opts.optimized_model_filepath = "rex.ort"
ort.InferenceSession("rex-int8.onnx", opts, providers=["CPUExecutionProvider"])

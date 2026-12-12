import numpy as np
from tokenizers import Tokenizer
import onnxruntime as ort

SIZE = 72
LABELS = ["空调温度", "空调吹风方向", "除雾", "内外循环", "制冷制热", "自动模式", "双区同步", "导航", "其他"]
HINT = "[PREFIX]" + "".join("[TYPE]" + label for label in LABELS)


def inputs(tok, text):
    tokens = tok.encode(HINT, "[CLASSIFY]" + text).ids
    if len(tokens) > SIZE:
        raise ValueError("too long")
    starts = [i for i, t in enumerate(tokens) if t == tok.token_to_id("[TYPE]")]
    cls = tokens.index(tok.token_to_id("[CLASSIFY]"))
    if len(starts) != len(LABELS) or tokens.count(tok.token_to_id("[CLASSIFY]")) != 1:
        raise ValueError("reserved token")
    ids = np.zeros((1, SIZE), dtype=np.int64)
    ids[0, :len(tokens)] = tokens
    pos = np.zeros_like(ids)
    pos[0, 1] = 1
    mask = np.zeros((1, SIZE, SIZE), dtype=np.int64)
    mask[0, :len(tokens), :len(tokens)] = 1
    # Rex resets positions for each label and masks attention between labels.
    for start, end in zip(starts, starts[1:] + [cls - 1]):
        pos[0, start:end] = np.arange(2, 2 + end - start)
        mask[0, start:end, starts[0]:cls-1] = 0
        mask[0, start:end, start:end] = 1
    pos[0, cls-1:len(tokens)] = pos.max() + 1 + np.arange(len(tokens)-cls+1)
    return {"ids": ids, "mask": mask, "positions": pos}, starts, cls


class Classifier:
    def __init__(self, path="rex.ort"):
        self.tok = Tokenizer.from_file("tokenizer.json")
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        opts.add_session_config_entry("session.intra_op.allow_spinning", "0")
        self.session = ort.InferenceSession(path, opts, providers=["CPUExecutionProvider"])

    def scores(self, text):
        args, starts, cls = inputs(self.tok, text)
        prob = self.session.run(None, args)[0][0]
        return ((prob[cls, starts] + prob[starts, cls]) / 2).tolist()

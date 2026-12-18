"""CPU fine-tune, validate, then export a dynamic-shape text classifier and weight-quantized candidate."""
import hashlib
import json
import random
import time
import torch
from torch import nn
from transformers import BertModel, BertTokenizerFast
from prepare_tiny import OUT, WORK, LABELS

BASE = WORK/"safety5-bert"
MAX = 96
BATCH = 96


class Model(nn.Module):
    def __init__(self):
        super().__init__()
        self.bert = BertModel.from_pretrained(BASE, local_files_only=True, weights_only=True,
                                               attn_implementation="eager", add_pooling_layer=False)
        self.head = nn.Sequential(nn.Dropout(.1), nn.Linear(128, len(LABELS)))

    def forward(self, ids, mask):
        y = self.bert(input_ids=ids, attention_mask=mask).last_hidden_state
        features = (y * mask.unsqueeze(2)).sum(1) / mask.sum(1,keepdim=True)
        return self.head(features)


def batches(name, tokenizer):
    rows = json.loads((OUT/(name+".json")).read_text("utf8"))
    if name=="train":
        rows += [r for r in rows if r[1]=="seed"]*10
    tokens = tokenizer([r[2] for r in rows],truncation=True,max_length=MAX)["input_ids"]
    indices = sorted(range(len(rows)),key=lambda i:len(tokens[i]))
    result = []
    for n in range(0,len(indices),BATCH):
        idx = indices[n:n+BATCH]
        width = max(len(tokens[i]) for i in idx)
        ids = torch.tensor([tokens[i]+[0]*(width-len(tokens[i])) for i in idx])
        result.append((ids, ids.ne(0).long(), torch.tensor([rows[i][0] for i in idx]),
                       [rows[i][1] for i in idx]))
    return result


def export(model):
    import onnx
    from onnxruntime.quantization import quantize_dynamic, QuantType
    model.eval()
    ids = torch.ones((1,12),dtype=torch.long)
    fp = OUT/"fp32.onnx"
    torch.onnx.export(model,(ids,ids),fp,input_names=["ids","mask"],output_names=["logits"],
                      dynamic_axes={"ids":{0:"batch",1:"length"},"mask":{0:"batch",1:"length"},
                                    "logits":{0:"batch"}},opset_version=17,dynamo=False)
    onnx.checker.check_model(str(fp))
    target = OUT/"int8.onnx"
    quantize_dynamic(str(fp),str(target),weight_type=QuantType.QInt8,op_types_to_quantize=["MatMul","Gather"])
    onnx.checker.check_model(str(target))


def main():
    start = time.monotonic()
    with (BASE/"pytorch_model.bin").open("rb") as f:
        assert hashlib.file_digest(f,'sha256').hexdigest() == "35f53ca6d452c8d5be3f7886817cdbe898256959086f756bec666200bc72d4de"
    torch.set_num_threads(8)
    torch.manual_seed(42)
    random.seed(42)
    tokenizer = BertTokenizerFast.from_pretrained(BASE,local_files_only=True)
    tokenizer.backend_tokenizer.save(str(OUT/"tokenizer.json"))
    model = Model()
    print("parameters",sum(p.numel() for p in model.parameters()))
    train, dev = [batches(n,tokenizer) for n in ("train","dev")]
    optimizer = torch.optim.AdamW([{"params":model.bert.parameters(),"lr":.00012},
                                   {"params":model.head.parameters(),"lr":.001}],foreach=True)
    loss_fn = nn.CrossEntropyLoss()
    scheduler = torch.optim.lr_scheduler.OneCycleLR(optimizer,[.00012,.001],epochs=3,
                                                    steps_per_epoch=len(train),pct_start=.08)
    best = float("inf")
    for epoch in range(3):
        model.train()
        random.shuffle(train)
        for i,(ids,mask,labels,_) in enumerate(train):
            optimizer.zero_grad(set_to_none=True)
            loss = loss_fn(model(ids,mask),labels)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(),1.)
            optimizer.step()
            scheduler.step()
            if i%100==0:
                print(epoch,i,round(loss.item(),4),round(time.monotonic()-start,1))
        model.eval()
        with torch.no_grad():
            logits = torch.cat([model(x,m) for x,m,_,_ in dev])
            y = torch.cat([y for _,_,y,_ in dev])
            val = loss_fn(logits,y).item()
            print("dev",epoch,val,logits.argmax(1).eq(y).float().mean().item())
            if val < best:
                best = val
                torch.save(model.state_dict(), OUT/"best.pt")
    model.load_state_dict(torch.load(OUT/"best.pt", weights_only=True))
    export(model)
    print("finished",time.monotonic()-start)


if __name__=="__main__":
    main()

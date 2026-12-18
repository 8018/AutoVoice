"""Offline CPU acceptance fixture. Use only with the synthetic requests in LocalModelSwitchTest."""
import argparse
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

NAMES = ("Qwen2.5-0.5B-Instruct", "Qwen3-0.6B")


def load(path):
    tokenizer = AutoTokenizer.from_pretrained(path, local_files_only=True, trust_remote_code=False)
    model = AutoModelForCausalLM.from_pretrained(path, local_files_only=True, use_safetensors=True,
                                                trust_remote_code=False, dtype=torch.float32)
    return tokenizer, model.eval()


@torch.inference_mode()
def answer(pair, messages):
    tokenizer, model = pair
    prompt = tokenizer.apply_chat_template(messages, tokenize=False, add_generation_prompt=True,
                                           enable_thinking=False)
    inputs = tokenizer(prompt, return_tensors="pt", add_special_tokens=False)
    result = model.generate(**inputs, do_sample=False, max_new_tokens=12, pad_token_id=tokenizer.eos_token_id)
    return tokenizer.decode(result[0, inputs.input_ids.shape[1]:], skip_special_tokens=True).strip()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-length", 0))
        if self.path != "/v1/chat/completions" or not 0 < length <= 16384:
            return self.send_error(400)
        req = json.loads(self.rfile.read(length))
        name = req.get("model")
        if name not in self.server.models or req.get("tools") or req.get("stream"):
            return self.send_error(400)
        text = answer(self.server.models[name], req["messages"])
        payload = json.dumps({"model": name, "choices": [{"finish_reason": "stop", "message":
                             {"role": "assistant", "content": text}}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("directories", nargs=2, type=Path)
    args = parser.parse_args()
    torch.set_num_threads(4)
    with HTTPServer(("127.0.0.1", 18764), Handler) as server:
        server.models = {}
        for name, path in zip(NAMES, args.directories):
            pair = load(path)
            assert pair[1].config.model_type == ("qwen2" if name.startswith("Qwen2") else "qwen3")
            server.models[name] = pair
            print(name, pair[1].num_parameters(), flush=True)
        print("READY", flush=True)
        server.serve_forever()

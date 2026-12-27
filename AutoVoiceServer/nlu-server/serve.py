"""One CPU worker, loopback only. No transcript logging."""
import json
from threading import BoundedSemaphore, Lock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from climate import infer


class NluServer(ThreadingHTTPServer):
    """Serve grammar misses and precomputed commands while the model is occupied."""
    def __init__(self, *args):
        super().__init__(*args)
        self.slots = BoundedSemaphore(8)

    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()


class SerialModel:
    # Only fixed classifier inputs, never user transcripts. infer() still parses
    # the entire request and applies both score checks, including for rejections.
    POWER_COMMANDS = ("打开空调", "开启空调", "开空调", "关闭空调", "关掉空调", "关空调")

    def __init__(self, model):
        self.model = model
        self.lock = Lock()
        self._power_scores = {text: tuple(model.scores(text)) for text in self.POWER_COMMANDS}

    def scores(self, text):
        if text in self._power_scores:
            return self._power_scores[text]
        with self.lock:
            return self.model.scores(text)


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(1)

    def do_POST(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if self.path != "/infer" or not 0 < size <= 1024:
                return self.send_error(400)
            text = json.loads(self.rfile.read(size))["text"]
            if not isinstance(text, str):
                return self.send_error(400)
            result = infer(self.server.model, text)
        except (ValueError, KeyError, TypeError):
            result = {}
        data = json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        try:
            self.end_headers()
            self.wfile.write(data)
        except ConnectionError:
            # The gateway can abandon a slow inference before headers or body.
            self.close_connection = True


if __name__ == "__main__":
    from classifier import Classifier

    # Start accepting requests only after the current model is warm.
    model = SerialModel(Classifier())
    with NluServer(("127.0.0.1", 8094), Handler) as server:
        server.model = model
        server.serve_forever()

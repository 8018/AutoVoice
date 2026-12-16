"""One CPU worker, loopback only. No transcript logging."""
import json
from threading import BoundedSemaphore, Lock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from climate import infer


class NluServer(ThreadingHTTPServer):
    """Let grammar misses finish while the single model worker is occupied."""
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
    def __init__(self, model):
        self.model = model
        self.lock = Lock()

    def scores(self, text):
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
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    from classifier import Classifier

    with NluServer(("127.0.0.1", 8094), Handler) as server:
        server.model = SerialModel(Classifier())
        server.serve_forever()

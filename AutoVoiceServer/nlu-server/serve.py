"""One CPU worker, loopback only. No transcript logging."""
import json
from http.server import BaseHTTPRequestHandler, HTTPServer
from classifier import Classifier
from climate import infer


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
    with HTTPServer(("127.0.0.1", 8094), Handler) as server:
        server.model = Classifier()
        server.serve_forever()

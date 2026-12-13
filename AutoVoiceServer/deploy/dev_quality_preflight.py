"""Short-lived dev HTTP and TLS reachability check. No gateway proxy, no persistent files."""
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import re
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import time


class Probe(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/.well-known/acme-challenge/" + self.server.challenge:
            self.send_error(404)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(self.server.challenge.encode("ascii"))
        self.server.confirmed.set()

    def log_message(self, *args):
        pass


def main(challenge):
    if not re.fullmatch("[0-9a-f]{32}", challenge):
        raise ValueError("Invalid probe")
    root = subprocess.check_output(["systemctl", "show", "autovoice-dev-gateway.service",
                                    "-p", "WorkingDirectory", "--value"]).decode().strip()
    if root != "/opt/autovoice-dev":
        raise RuntimeError("Unexpected deployment target")
    print("Python", sys.version.split()[0], "SQLite backup supported:",
          hasattr(__import__("sqlite3").Connection, "backup"))
    print("Available tools:", [cmd for cmd in ("nginx", "certbot", "openssl", "caddy", "systemctl")
                               if shutil.which(cmd)])
    print("Platform", [s for s in Path("/etc/os-release").read_text().splitlines() if s.startswith("ID=")])
    with ExitStack() as stack:
        temp = stack.enter_context(tempfile.TemporaryDirectory())
        subprocess.check_call(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                               "-subj","/CN=temporary-probe","-keyout","key","-out","cert"],
                              stderr=subprocess.DEVNULL,cwd=temp)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(temp+"/cert",temp+"/key")
        servers = []
        for port in (80,443):
            try:
                server = HTTPServer(("0.0.0.0",port), Probe)
            except OSError as err:
                print("Port",port,"not available:",err.strerror,flush=True)
                continue
            stack.callback(server.server_close)
            server.confirmed = threading.Event()
            server.challenge = challenge
            if port == 443:
                server.socket = tls.wrap_socket(server.socket,server_side=True)
            threading.Thread(target=server.serve_forever,daemon=True).start()
            servers.append(server)
            print("Temporary listener ready:",port,flush=True)
        deadline = time.monotonic()+65
        for server in servers:
            server.confirmed.wait(max(0,deadline-time.monotonic()))
            print("External reachability", server.server_port, server.confirmed.is_set(),flush=True)
        if len(servers)!=2 or not all(s.confirmed.is_set() for s in servers):
            raise SystemExit("Preflight incomplete. No deployment changes made.")


if __name__=="__main__":
    main(sys.argv[1])

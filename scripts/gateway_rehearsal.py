"""Exercise the reviewed gateway templates against fresh loopback doubles only.

Requires explicit trusted nginx and openssl binaries and psutil. No external URLs,
service credentials, user configuration or production certificates are accepted.
"""
from __future__ import annotations

import argparse
from contextlib import ExitStack, closing, contextmanager
import hashlib
from http.client import HTTPConnection, HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import select
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time

from test_gateway_routes import NGINX, UPSTREAMS, check_routes

HOST = "127.0.0.1"
# Pin reviewed executable configuration, including includes. Do not run arbitrary
# directives or silently forward to a newly added upstream on template drift.
REVIEWED = {
    "nginx.conf": "fe9a854fd81d6f125edbdf900b28d963904d12daa8d1b340e546b491476f18e2",
    "nginx.prod.conf.template": "72bd2658869823f93f46f7ebe32806458e1e7467677c7ca95c2e424e5c230b21",
    "proxy-common.inc": "0ffb6d390274d94d3788e4e66a9e44fd6052c5e666639a2fb6b16bf7371a41de",
}
STREAM = "/api/v1/events/stream"
LOGOUT = "/api/v1/auth/logout"
LOGIN = "/api/v1/auth/login"
UPLOAD = "/ai/v1/knowledge/docs/upload"
COOKIES = ("yz_session=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
           "yz_csrf=; Path=/; Max-Age=0; SameSite=Lax")


class GateError(Exception):
    pass


class MissingTool(GateError):
    pass


def require(condition, name):
    if not condition:
        raise GateError(name)


def reviewed(name):
    path = NGINX / name
    require(not path.is_symlink() and path.is_file(), "template file")
    text = path.read_text(encoding="utf-8-sig")
    require(hashlib.sha256(text.encode()).hexdigest() == REVIEWED[name], "template drift")
    return re.sub(r"(?m)^\s*#.*$", "", text)


def configuration(prod, ports, http_port, tls_port):
    values = [*ports.values(), http_port, tls_port]
    require(set(ports) == set(UPSTREAMS) and len(values) == len(set(values))
            and all(type(n) is int and 1024 <= n <= 65535 for n in values), "port set")
    template = reviewed("nginx.prod.conf.template" if prod else "nginx.conf")
    template = template.replace("include /etc/nginx/conf.d/proxy-common.inc;", reviewed("proxy-common.inc"))
    template = template.replace("resolver 127.0.0.11 valid=30s ipv6=off;", "")
    template = template.replace("listen 80;", f"listen {HOST}:{http_port};")
    template = template.replace("listen 443 ssl;", f"listen {HOST}:{tls_port} ssl;")
    template = template.replace("${SERVER_NAME}", "fixture.invalid").replace("${TLS_CERT_PATH}", "fixture.crt")
    template = template.replace("${TLS_KEY_PATH}", "fixture.key").replace("/var/log/nginx/", "logs/")
    for app, endpoint in UPSTREAMS.items():
        template = template.replace("http://" + endpoint + ";", f"http://{HOST}:{ports[app]};")
    require("include /" not in template and "${" not in template and "resolver " not in template,
            "unresolved directive")
    return """daemon off;
master_process off;
worker_processes 1;
pid logs/nginx.pid;
error_log logs/main.log crit;
events { worker_connections 256; }
http {
    access_log off;
    client_body_temp_path body;
    proxy_temp_path proxy;
    fastcgi_temp_path fastcgi;
    uwsgi_temp_path uwsgi;
    scgi_temp_path scgi;
""" + template + "\n}\n"


class Upstream(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        lab = self.server.lab
        if self.headers.get("X-Fixture") != lab.marker:
            self.send_error(403)
            return
        lab.calls.append((self.server.app, self.command, self.path))
        if self.path == "/api/v1/fixture/drop":
            return
        if self.path == "/api/v1/fixture/timeout":
            select.select([self.connection], [], [], 75)
            return
        trace = self.headers.get_all("X-Request-Id", [])
        ok = (len(trace) == 1 and self.headers.get("X-Forwarded-Proto") == lab.scheme
              and self.headers.get("Host") == "fixture.invalid")
        if self.path == STREAM:
            ok &= self.headers.get("Last-Event-ID") == "8"
            if ok:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("X-Request-Id", trace[0])
                self.end_headers()
                self.wfile.write(b"id: 9\ndata: {}\n\n")
                self.wfile.flush()
                if select.select([self.connection], [], [], 8)[0] and not self.connection.recv(1):
                    lab.closed.set()
                return
        status = 200
        if self.path == LOGOUT:
            ok &= self.headers.get("Cookie") == "yz_session=fixture; yz_csrf=fixture"
            if self.headers.get("X-CSRF-Token") != "fixture":
                status = 403
        if self.path == "/api/v1/orders/checkout":
            ok &= self.headers.get("X-Tenant-Id") == "fixture" and self.headers.get("X-Idempotency-Key") == lab.marker
        if not ok:
            status = 400
        body = json.dumps({"requestId": trace[0] if len(trace) == 1 else None, "app": self.server.app}).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-Request-Id", "upstream-copy")
        self.send_header("Content-Length", str(len(body)))
        if status == 200 and self.path == LOGOUT:
            for cookie in COOKIES:
                self.send_header("Set-Cookie", cookie)
        self.end_headers()
        self.wfile.write(body)

    do_POST = do_GET


class Lab:
    def __init__(self, prod):
        self.scheme = "https" if prod else "http"
        self.marker = secrets.token_hex(16)
        self.calls = []
        self.closed = threading.Event()
        self.ports = {}

    def start(self, stack):
        for app in UPSTREAMS:
            server = ThreadingHTTPServer((HOST, 0), Upstream)
            server.lab, server.app = self, app
            server.handle_error = lambda *_: None
            thread = threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True)
            thread.start()
            self.ports[app] = server.server_port
            stack.callback(server.server_close)
            stack.callback(thread.join, 2)
            stack.callback(server.shutdown)


def allocated(pid, ports):
    import psutil
    try:
        listeners = {tuple(c.laddr) for c in psutil.Process(pid).net_connections(kind="tcp4")
                     if c.status == psutil.CONN_LISTEN}
        return listeners == {(HOST, p) for p in ports}
    except psutil.NoSuchProcess:
        return False


def tls_context(root, openssl, launch):
    (root / "fixture.cnf").write_text("[req]\ndistinguished_name=dn\n[dn]\n", encoding="ascii")
    subprocess.run([openssl, "req", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1",
                    "-config", "fixture.cnf", "-subj", "/CN=fixture.invalid",
                    "-addext", "subjectAltName=IP:127.0.0.1", "-out", "fixture.crt",
                    "-keyout", "fixture.key"], check=True, timeout=15, **launch)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cafile=str(root / "fixture.crt"))
    return context


@contextmanager
def gateway(lab, nginx, openssl):
    with tempfile.TemporaryDirectory(prefix="yz-gate-") as tmp:
        root = Path(tmp)
        (root / "logs").mkdir()
        env = {k: os.environ[k] for k in ("SYSTEMROOT", "WINDIR", "COMSPEC") if k in os.environ}
        env.update(HOME=tmp, USERPROFILE=tmp, TMP=tmp, TEMP=tmp, TMPDIR=tmp)
        launch = dict(cwd=root, env=env, stdin=subprocess.DEVNULL,
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        prod = lab.scheme == "https"
        if prod:
            context = tls_context(root, openssl, launch)
        with socket.socket() as plain, socket.socket() as tls:
            plain.bind((HOST, 0))
            tls.bind((HOST, 0))
            http_port, tls_port = plain.getsockname()[1], tls.getsockname()[1]
            (root / "fixture.conf").write_text(configuration(prod, lab.ports, http_port, tls_port), encoding="utf8")
            cmd = [nginx, "-p", root.as_posix() + "/", "-e", "stderr", "-c", "fixture.conf"]
        subprocess.run([*cmd, "-t"], timeout=10, check=True, **launch)
        ports = {http_port, tls_port} if prod else {http_port}
        child = subprocess.Popen(cmd, **launch)
        try:
            until = time.monotonic() + 8
            while child.poll() is None and not allocated(child.pid, ports) and time.monotonic() < until:
                time.sleep(.05)

            def connect(timeout, plain=False):
                require(child.poll() is None and allocated(child.pid, ports), "listener ownership")
                if prod and not plain:
                    return HTTPSConnection(HOST, tls_port, timeout=timeout, context=context)
                return HTTPConnection(HOST, http_port, timeout=timeout)

            yield connect, root
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(5)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(5)


def run_cases(lab, connect):
    prod = lab.scheme == "https"
    stats = []

    def request(path, expected, app=None, method="GET", headers=(), size=0, repeat_id=False, plain=False):
        before = len(lab.calls)
        with closing(connect(70 if expected == 504 else 5, plain)) as client:
            client.putrequest(method, path, skip_host=True, skip_accept_encoding=True)
            client.putheader("Host", "fixture.invalid")
            client.putheader("X-Fixture", lab.marker)
            client.putheader("X-Request-Id", "probe-1")
            if repeat_id:
                client.putheader("X-Request-Id", "probe-2")
            for key, value in headers:
                client.putheader(key, value)
            if method == "POST":
                client.putheader("Content-Length", str(size))
            client.endheaders()
            with client.getresponse() as reply:
                require(reply.status == expected, "HTTP status")
                ids = reply.headers.get_all("X-Request-Id", [])
                require(len(ids) == 1 and (re.fullmatch("[a-f0-9]{32}", ids[0]) if repeat_id
                                          else ids[0] == "probe-1"), "trace uniqueness")
                require(lab.calls[before:] == ([(app, method, path)] if app else []), "route or method")
                if path == STREAM:
                    require(reply.headers.get_content_type() == "text/event-stream"
                            and reply.read(16) == b"id: 9\ndata: {}\n\n", "unbuffered first frame")
                elif path == "/":
                    portal = reply.read(8192).decode("utf-8")
                    require(reply.headers.get_content_type() == "text/html"
                            and '<a href="/h5/">' in portal and '<a href="/b/">' in portal,
                            "site navigation")
                elif expected == 301:
                    require(reply.headers.get("Location") == "https://fixture.invalid" + path, "redirect")
                elif app and expected in (200, 403):
                    data = json.loads(reply.read(2048))
                    require(data == {"requestId": ids[0], "app": app}, "JSON trace")
                    cookies = reply.headers.get_all("Set-Cookie", [])
                    require(cookies == (list(COOKIES) if path == LOGOUT and expected == 200 else []),
                            "logout cookie headers")
                else:
                    require(lab.marker.encode() not in reply.read(2048), "error privacy")
        if path == STREAM:
            require(lab.closed.wait(7), "upstream stream closure")
        stats.append(expected)

    if prod:
        request("/h5/", 301, plain=True)
    request("/", 200)
    request("/healthz", 200)
    request("/h5/", 200, "h5")
    request("/b/", 200, "b")
    request("/api/v1/events/recent?limit=3", 200, "api", repeat_id=True)
    request("/api/v1/orders/checkout", 200, "api", "POST",
            [("X-Tenant-Id", "fixture"), ("X-Idempotency-Key", lab.marker)])
    request("/ai/v1/qa/ask", 200, "ai", "POST")
    request(UPLOAD, 200, "ai", "POST")
    request(UPLOAD, 413, method="POST", size=6 * 1024**2 + 1)
    if prod:
        request("/api/v1/merchant/media/item", 413, method="POST", size=2 * 1024**2 + 1)
        request("/ai/v1/qa/ask", 413, method="POST", size=1024**2 + 1)
    session = [("Cookie", "yz_session=fixture; yz_csrf=fixture")]
    request(LOGOUT, 403, "api", "POST", session)
    request(LOGOUT, 200, "api", "POST", session + [("X-CSRF-Token", "fixture")])
    request(STREAM, 200, "api", headers=[("Last-Event-ID", "8")])
    if prod:
        for _ in range(6):
            request(LOGIN, 200, "api", "POST")
        request(LOGIN, 429, method="POST")
    request("/api/v1/fixture/drop", 502, "api")
    request("/api/v1/fixture/timeout", 504, "api")
    return stats


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--nginx", type=Path, required=True)
    parser.add_argument("--openssl", type=Path, required=True)
    options = parser.parse_args()
    for name, path in vars(options).items():
        if not (path.is_absolute() and path.is_file() and path.stem.lower() == name):
            raise MissingTool("trusted executable required")
    import psutil
    if not hasattr(psutil.Process, "net_connections"):
        raise MissingTool("psutil 6 required")
    check_routes()
    summary = {}
    for prod in (False, True):
        with ExitStack() as stack:
            lab = Lab(prod)
            lab.start(stack)
            with gateway(lab, options.nginx, options.openssl) as (connect, root):
                statuses = run_cases(lab, connect)
                logs = (root / "logs/access.log").read_text(encoding="utf8")
                require(len(logs.splitlines()) == len(statuses) and "trace=probe-1 " in logs
                        and lab.marker not in logs and "/api/" not in logs and "yz_session" not in logs,
                        "access log scope")
                summary[lab.scheme] = {"statuses": statuses, "upstream": len(lab.calls)}
    print(json.dumps({"scope": "isolated nginx with synthetic upstreams", "checks": summary}))


if __name__ == "__main__":
    try:
        main()
    except MissingTool as exc:
        print("Gateway check unavailable:", exc, file=sys.stderr)
        sys.exit(2)
    except GateError as exc:
        print("Gateway check stopped:", exc, file=sys.stderr)
        sys.exit(1)
    except (ImportError, OSError, subprocess.SubprocessError, ValueError, RuntimeError) as exc:
        print("Gateway check unavailable or failed:", type(exc).__name__, file=sys.stderr)
        sys.exit(2)

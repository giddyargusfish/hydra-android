#!/usr/bin/env python3
"""Local test server for the Android engine checks (runs on the CI runner).

GET/HEAD /data/<name>?size=N&bps=B&token=T[&norange=1]
    deterministic bytes; B limits each connection. An expired token gets 403.
GET /expire/<token>   GET /peak/<name>
"""
import hashlib
import re
import select
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

lock = threading.Lock()
expired, active, peak, cache = set(), {}, {}, {}


def content(size):
    with lock:
        if size not in cache:
            data = b"".join(hashlib.sha256(str(i).encode()).digest() for i in range(size // 32 + 1))
            cache[size] = data[:size]
        return cache[size]


def open_by_client(sock):
    """False once the client has closed, even if our thread has not noticed yet."""
    try:
        if not select.select([sock], [], [], 0)[0]:
            return True
        return sock.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT) != b""
    except (OSError, ValueError):
        return False


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, code, body=b""):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        url = urlsplit(self.path)
        parts = url.path.strip("/").split("/")
        if len(parts) != 2:
            return self.reply(404)
        kind, name = parts
        if kind == "expire":
            expired.add(name)
            return self.reply(200, b"ok")
        if kind == "peak":
            return self.reply(200, str(peak.get(name, 0)).encode())
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        token = q.get("token", "a")
        if token in expired:
            return self.reply(403)
        data = content(int(q["size"]))
        bps = int(q.get("bps", 0))
        start, end, code = 0, len(data) - 1, 200
        ranges = "norange" not in q
        m = re.match(r"bytes=(\d+)-(\d*)$", self.headers.get("Range", ""))
        if m and ranges:
            start = int(m[1])
            end = min(int(m[2]) if m[2] else end, end)
            if start > end:
                return self.reply(416)
            code = 206
        self.send_response(code)
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("ETag", '"%s-%d"' % (name, len(data)))
        self.send_header("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT")
        if ranges:
            self.send_header("Accept-Ranges", "bytes")
        if code == 206:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, len(data)))
        self.end_headers()
        if self.command == "HEAD":
            return
        with lock:
            # Count only transfers the client still holds open: a connection it
            # dropped stays here until the next write fails, and would be counted twice.
            active.setdefault(name, set()).add(self.connection)
            peak[name] = max(peak.get(name, 0), sum(map(open_by_client, active[name])))
        try:
            step = max(1024, bps // 10) if bps else 65536
            pos = start
            while pos <= end:
                # An expired link also cuts transfers that are already open.
                if token in expired:
                    self.close_connection = True
                    return
                chunk = data[pos:min(pos + step, end + 1)]
                self.wfile.write(chunk)
                pos += len(chunk)
                if bps:
                    time.sleep(len(chunk) / bps)
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True
        finally:
            with lock:
                active[name].discard(self.connection)


class Server(ThreadingHTTPServer):
    request_queue_size = 512
    daemon_threads = True


if __name__ == "__main__":
    Server(("0.0.0.0", 8000), Handler).serve_forever()

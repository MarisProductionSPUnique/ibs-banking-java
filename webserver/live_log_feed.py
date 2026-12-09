"""Collect recent Nginx events over loopback and expose a restricted snapshot."""

import hmac
import json
import os
import re
import socket
from collections import deque
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock, Thread

MAX_EVENTS = 500
SYSLOG = re.compile(r"^<(\d{1,3})>[A-Za-z]{3}\s+\d{1,2} \d{2}:\d{2}:\d{2} (ibs_access|ibs_error): (.*)$")
REQUEST_ID = re.compile(r"[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
TIMESTAMP = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:Z|[+-]\d{2}:\d{2})")
METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD"}
ROUTES = {
    "/", "/web-health", "/loans.html", "/api/health", "/api/runtime-health",
    "/api/login", "/api/logout", "/api/accounts", "/api/transfer",
    "/api/beneficiaries", "/api/transactions", "/api/loans",
}
ERROR_LEVELS = ("emerg", "alert", "crit", "error", "warn", "notice", "info", "debug")
ERROR_EVENTS = (
    "upstream timed out", "upstream prematurely closed connection", "connect() failed",
    "no live upstreams", "upstream sent invalid header", "client intended to send too large body",
    "client closed connection", "connection reset by peer", "permission denied",
)


def route(path):
    if path in ROUTES:
        return path
    if path.startswith("/api/loans/"):
        return "/api/loans/*"
    return "OTHER"


def access_line(message):
    data = json.loads(message)
    if not isinstance(data, dict):
        raise ValueError("Invalid access event")
    when, request_id, method, path, status, duration = (
        data.get(field) for field in ("time", "requestId", "method", "path", "status", "durationSec")
    )
    if (
        not isinstance(when, str) or not TIMESTAMP.fullmatch(when)
        or not isinstance(request_id, str) or not REQUEST_ID.fullmatch(request_id)
        or not isinstance(method, str) or method not in METHODS
        or not isinstance(path, str) or type(status) is not int or not 100 <= status <= 599
        or type(duration) not in (float, int) or not 0 <= duration < 86400
    ):
        raise ValueError("Invalid access event")
    line = f"{when} requestId={request_id} method={method} path={route(path)} status={status} durationSec={duration:.3f}"
    app_id = data.get("appRequestId")
    if isinstance(app_id, str) and REQUEST_ID.fullmatch(app_id):
        line += f" appRequestId={app_id}"
    return line


def error_line(priority, message):
    level = ERROR_LEVELS[int(priority) % 8].upper()
    description = message.split(", client:", 1)[0].lower()
    event = next((item for item in ERROR_EVENTS if item in description), "Nginx diagnostic event")
    request = re.search(r', request: "([A-Z]+) (/[^ ?"]*)', message)
    details = ""
    if request and request[1] in METHODS:
        details = f" method={request[1]} path={route(request[2])}"
    when = datetime.now(timezone.utc).isoformat(timespec="seconds")
    return f"{when} {level} event={event}{details}"


class RecentLogs:
    def __init__(self):
        self.lock = Lock()
        self.records = {name: deque(maxlen=MAX_EVENTS) for name in ("access.log", "error.log")}

    def receive(self, packet):
        match = SYSLOG.fullmatch(packet.decode("utf-8", errors="replace").rstrip("\r\n"))
        if not match:
            return
        priority, tag, message = match.groups()
        if tag == "ibs_access":
            try:
                name, line = "access.log", access_line(message)
            except ValueError:
                return
        else:
            name, line = "error.log", error_line(priority, message)
        with self.lock:
            self.records[name].append(line)

    def snapshot(self):
        with self.lock:
            return {name: "".join(line + "\n" for line in rows) for name, rows in self.records.items()}


def handler(logs, secret):
    class LogFeed(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/snapshot":
                self.reply(404, {"error": "Unknown route"})
                return
            key = self.headers.get("X-IBS-Live-Log-Key", "").encode()
            if len(secret) < 32 or not hmac.compare_digest(secret, key):
                self.reply(401, {"error": "Log feed authorization required"})
                return
            self.reply(200, {"logs": logs.snapshot()})

        def reply(self, status, value):
            payload = json.dumps(value).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, _format, *_args):
            pass

    return LogFeed


def collect(udp, logs):
    while True:
        packet, _ = udp.recvfrom(8192)
        logs.receive(packet)


def main():
    logs = RecentLogs()
    secret = os.environ.get("IBS_LIVE_LOG_KEY", "").encode()
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind(("127.0.0.1", 18514))
        with ThreadingHTTPServer(("127.0.0.1", 18765), handler(logs, secret)) as server:
            Thread(target=collect, args=(udp, logs), daemon=True).start()
            print("IBS Nginx log feed ready", flush=True)
            server.serve_forever()


if __name__ == "__main__":
    main()

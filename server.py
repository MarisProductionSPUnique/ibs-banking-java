from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess

ROOT = Path(__file__).resolve().parent
APPS = {"ibs", "eimp"}
TIERS = {"web", "app"}
TOOLS = {name: shutil.which(name) for name in ("ls", "cat", "head", "tail", "grep", "wc")}
WORKBENCH_URL = "https://support-access-hub.onrender.com/sql"
TERMINAL_URL = "https://support-access-hub.onrender.com/unix"


def command_args(command, log):
    args = shlex.split(command)
    other_log, other_server = (
        ("application.log", "Application server · Tomcat") if log == "access.log"
        else ("access.log", "Web server · Apache")
    )
    if len(args) >= 2 and args[0] in {"cat", "head", "tail", "grep", "wc", "ls"} and args[-1] == other_log:
        raise ValueError(
            f"{other_log} belongs to {other_server}. "
            f"Change the Server selection and run again, or use {log} on this server."
        )
    if args in (["ls"], ["ls", "-l"]):
        return [*args, "--", log]
    if len(args) == 2 and args[0] in {"cat", "head", "tail"} and args[1] == log:
        return [args[0], "--", log]
    if (len(args) == 4 and args[0] in {"head", "tail"} and args[1] == "-n"
            and args[2].isascii() and args[2].isdecimal() and 1 <= int(args[2]) <= 100
            and args[3] == log):
        return [*args[:3], "--", log]
    if args == ["wc", "-l", log]:
        return ["wc", "-l", "--", log]
    if len(args) in (3, 4) and args[0] == "grep" and args[-1] == log:
        flags = args[1:-2]
        pattern = args[-2]
        if (not flags or flags[0] in {"-i", "-n", "-in", "-ni"}) and pattern:
            return ["grep", "-F", *flags, "--", pattern, log]
    raise ValueError(f"Use help to see the supported commands for {log}.")


def run(payload):
    if not isinstance(payload, dict):
        raise ValueError("Expected a command object.")
    app, tier, command = (payload.get(key) for key in ("app", "tier", "command"))
    if not all(isinstance(value, str) for value in (app, tier, command)):
        raise ValueError("Choose an application and server, then enter a command.")
    if app not in APPS or tier not in TIERS or not command.strip() or len(command) > 256:
        raise ValueError("Choose an application and server and enter up to 256 characters.")
    log = "access.log" if tier == "web" else "application.log"
    if command.strip() == "help":
        return {"stdout": f'ls -l\ncat {log}\nhead -n 5 {log}\ntail -n 5 {log}\ngrep -in "ERROR" {log}\nwc -l {log}\n\ngrep matches literal text.', "stderr": "", "exit": 0}
    args = command_args(command, log)
    binary = TOOLS[args[0]]
    if binary is None:
        raise RuntimeError(f"{args[0]} is missing from this Linux installation.")
    result = subprocess.run(
        [binary, *args[1:]], cwd=ROOT / "fixtures" / app / tier,
        env={"LC_ALL": "C", "TZ": "UTC"}, stdin=subprocess.DEVNULL,
        capture_output=True, encoding="utf-8", errors="replace", timeout=3,
    )
    return {"stdout": result.stdout, "stderr": result.stderr, "exit": result.returncode}


class Handler(BaseHTTPRequestHandler):
    def send_body(self, status, kind, body):
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_json(self, status, value):
        self.send_body(status, "application/json; charset=utf-8", json.dumps(value).encode())

    def do_GET(self):
        path = self.path.split("?", 1)[0]
        hosted_terminal = os.environ.get("PORT") and path in {"/", "/unix"}
        if path == "/sql" or hosted_terminal:
            location = WORKBENCH_URL if path == "/sql" else TERMINAL_URL
            self.send_response(303)
            self.send_header("Location", location)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if self.path not in {"/", "/unix"}:
            self.send_error(404)
            return
        self.send_body(200, "text/html; charset=utf-8", (ROOT / "index.html").read_bytes())

    def do_POST(self):
        if self.path == "/sql":
            self.send_json(403, {"error": "Open SQL Workbench through SupportAccess Hub.", "url": WORKBENCH_URL})
            return
        if self.path != "/run":
            self.send_error(404)
            return
        if os.environ.get("PORT"):
            self.send_json(403, {"error": "Open Unix Terminal through SupportAccess Hub.", "url": TERMINAL_URL})
            return
        try:
            size = int(self.headers.get("Content-Length", 0))
            if not 0 < size <= 16000 or self.headers.get_content_type() != "application/json":
                raise ValueError("Send a JSON command of up to 16 KB.")
            payload = json.loads(self.rfile.read(size))
            if not isinstance(payload, dict):
                raise ValueError("Expected a command object.")
            result = run(payload)
            status = 200
        except (ValueError, TypeError) as error:
            result, status = {"error": str(error)}, 400
        except subprocess.TimeoutExpired:
            result, status = {"error": "Command timed out."}, 504
        except (OSError, RuntimeError):
            result, status = {"error": "The Linux command could not be started."}, 500
        self.send_json(status, result)


if __name__ == "__main__":
    port = os.environ.get("PORT")
    address = ("0.0.0.0", int(port)) if port else ("127.0.0.1", 8787)
    print(f"Training terminal at http://{address[0]}:{address[1]}", flush=True)
    with ThreadingHTTPServer(address, Handler) as server:
        server.serve_forever()

"""Smoke test real log events from local instances of the IBS app and Nginx."""

import json
import os
import re
import subprocess
import sys
import tempfile
import time
from contextlib import ExitStack
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

SECRET = "local-test-only-log-feed-key-0123456789"
APP = "http://127.0.0.1:18080"
WEB = "http://127.0.0.1:18081"
LOG_FEED = "/api/support/terminal-logs"


def get(url, authorize=False):
    headers = {"X-IBS-Live-Log-Key": SECRET} if authorize else {}
    try:
        with urlopen(Request(url, headers=headers), timeout=3) as response:
            return response.status, response.read()
    except HTTPError as error:
        with error:
            return error.code, error.read()


def request_id(url, supplied=None):
    headers = {"X-Request-ID": supplied} if supplied is not None else {}
    try:
        response = urlopen(Request(url, headers=headers), timeout=3)
    except HTTPError as error:
        response = error
    with response:
        return response.status, response.headers["X-Request-ID"]


def wait_for(url, authorize=False):
    for _ in range(50):
        try:
            if get(url, authorize=authorize)[0] == 200:
                return
        except URLError:
            pass
        time.sleep(0.25)
    raise AssertionError(f"Timed out waiting for {url}")


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def start(stack, folder, name, argv, env):
    output = stack.enter_context((folder / f"{name}.log").open("wb"))
    process = subprocess.Popen(argv, stdout=output, stderr=subprocess.STDOUT, env=env)
    stack.callback(stop, process)
    return process


def read_feed(base):
    status, body = get(base + LOG_FEED, authorize=True)
    assert status == 200, (base, status)
    return json.loads(body)["logs"]


def wait_for_log(base, filename, fragment):
    for _ in range(30):
        if fragment in read_feed(base)[filename]:
            return
        time.sleep(0.1)
    raise AssertionError(f"{fragment!r} missing from {filename}")


def main():
    with tempfile.TemporaryDirectory(prefix="ibs-log-smoke-") as directory:
        folder = Path(directory)
        proxy = Path("webserver/nginx.conf").read_text(encoding="utf-8")
        proxy = proxy.replace("listen 8080;", "listen 127.0.0.1:18081;")
        proxy = proxy.replace("https://ibs-banking-appserver.onrender.com", APP)
        config = folder / "nginx.conf"
        temp_paths = " ".join(f"{name}_temp_path {folder}/{name};" for name in (
            "client_body", "proxy", "fastcgi", "uwsgi", "scgi"
        ))
        config.write_text(
            f"pid {folder}/nginx.pid;\nerror_log stderr;\nevents {{}}\nhttp {{ {temp_paths}\n{proxy}\n}}",
            encoding="utf-8",
        )
        env = {**os.environ, "IBS_LIVE_LOG_KEY": SECRET, "PORT": "18080"}
        try:
            with ExitStack() as stack:
                app = start(stack, folder, "app", ["java", "-jar", "target/banking-1.0.0.jar"], env)
                start(stack, folder, "feed", [sys.executable, "webserver/live_log_feed.py"], env)
                wait_for(APP + "/api/health")
                wait_for("http://127.0.0.1:18765/snapshot", authorize=True)
                subprocess.run(["nginx", "-t", "-c", str(config), "-p", str(folder)], check=True)
                start(stack, folder, "nginx", [
                    "nginx", "-c", str(config), "-p", str(folder), "-g", "daemon off;",
                ], env)
                wait_for(WEB + "/web-health")
                assert get(APP + LOG_FEED)[0] == 401
                assert get(WEB + LOG_FEED)[0] == 401
                status, rid = request_id(WEB + "/api/accounts", "a" * 32)
                assert status == 401
                assert re.fullmatch(r"[0-9a-f]{32}", rid) and rid != "a" * 32
                wait_for_log(WEB, "access.log", "requestId=" + rid)
                wait_for_log(APP, "application.log", "requestId=" + rid)
                direct_id = "b" * 32
                assert request_id(APP + "/api/health", direct_id) == (200, direct_id)
                wait_for_log(APP, "application.log", "requestId=" + direct_id + " - event=CONTROLLER_START operation=BankingApplication.health")
                assert any("requestId=" + direct_id in line and "event=CONTROLLER_END" in line and "status=200" in line for line in read_feed(APP)["application.log"].splitlines())
                status, fallback = request_id(APP + "/api/health", "invalid id")
                assert status == 200 and re.fullmatch(r"[0-9a-f-]{36}", fallback)
                wait_for_log(WEB, "access.log", "method=GET path=/api/accounts status=401")
                wait_for_log(APP, "application.log", "method=GET path=/api/accounts status=401")
                wait_for_log(APP, "catalina.out", "org.apache.catalina.")
                stop(app)
                assert get(WEB + "/api/health")[0] == 502
                wait_for_log(WEB, "error.log", "connect() failed")
        except Exception:
            for log in sorted(folder.glob("*.log")):
                print(log.name, log.read_text(encoding="utf-8", errors="replace")[-4000:])
            raise
    print("Verified both log feed gates and actual Nginx, IBS application, and Tomcat events.")


if __name__ == "__main__":
    main()

import json
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from http.server import ThreadingHTTPServer
from threading import Thread

from live_log_feed import RecentLogs, handler


class LogFeedTests(unittest.TestCase):
    def setUp(self):
        self.logs = RecentLogs()
        event = {
            "time": "2026-12-09T08:30:00+00:00", "requestId": "a" * 32,
            "appRequestId": "00000000-0000-0000-0000-000000000001",
            "method": "POST", "path": "/api/login", "status": 401, "durationSec": 0.013,
        }
        self.logs.receive(("<190>Dec  9 08:30:00 ibs_access: " + json.dumps(event)).encode())
        self.logs.receive((
            '<187>Dec  9 08:30:01 ibs_error: upstream timed out while reading response header, '
            'client: 192.0.2.1, request: "GET /api/accounts?sample=private HTTP/1.1"'
        ).encode())

    def test_output_uses_only_safe_http_fields(self):
        logs = self.logs.snapshot()
        self.assertIn("method=POST path=/api/login status=401", logs["access.log"])
        self.assertIn("appRequestId=00000000-0000-0000-0000-000000000001", logs["access.log"])
        self.assertIn("upstream timed out method=GET path=/api/accounts", logs["error.log"])
        self.assertNotIn("private", logs["error.log"])
        self.assertNotIn("192.0.2.1", logs["error.log"])
        self.logs.receive(b"<190>Dec  9 08:31:00 ibs_access: {}")
        self.assertEqual(self.logs.snapshot(), logs)

    def test_snapshot_requires_the_feed_key(self):
        secret = b"only-a-local-feed-test-key-1234567"
        with ThreadingHTTPServer(("127.0.0.1", 0), handler(self.logs, secret)) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                url = f"http://127.0.0.1:{server.server_port}/snapshot"
                with self.assertRaises(HTTPError) as error:
                    urlopen(url, timeout=3)
                self.assertEqual(error.exception.code, 401)
                error.exception.close()
                with urlopen(Request(url, headers={"X-IBS-Live-Log-Key": secret.decode()}), timeout=3) as response:
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    self.assertEqual(json.load(response)["logs"], self.logs.snapshot())
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()

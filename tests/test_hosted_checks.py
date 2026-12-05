import json
import socket
from http.server import ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from unittest import TestCase
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from pulsebench.checks import CheckError, HostedChecks, PinnedHTTPSConnection, probe, target_url
from pulsebench.server import handler


class HostedCheckTests(TestCase):
    def test_rejects_unsupported_targets_and_private_resolutions(self):
        for url in ("http://example.com", "https://127.0.0.1", "https://[::1]",
                    "https://example.com:8080", "https://user@example.com",
                    "https://example.com/health?token=abc", "https://example.com\r/"):
            with self.subTest(url=url), self.assertRaises(CheckError):
                target_url(url)
        with patch("pulsebench.checks.socket.getaddrinfo", return_value=[
            (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("93.184.215.14", 443)),
            (socket.AF_INET, socket.SOCK_STREAM, 6, "", ("127.0.0.1", 443)),
        ]), patch("pulsebench.checks.PinnedHTTPSConnection") as connection:
            sample = probe("https://example.com/health")
            self.assertFalse(sample["ok"])
            self.assertEqual(sample["error"], "Destination is not a public IPv4 host.")
            connection.assert_not_called()

    def test_tls_uses_the_hostname_but_the_connection_uses_the_checked_ip(self):
        connection = PinnedHTTPSConnection("example.com", "93.184.215.14")
        with patch("pulsebench.checks.socket.create_connection") as connect:
            with patch.object(connection._context, "wrap_socket") as tls:
                connection.connect()
        connect.assert_called_once_with(("93.184.215.14", 443), connection.timeout)
        tls.assert_called_once_with(connect.return_value, server_hostname="example.com")

    def test_workspace_checks_require_a_token_and_scheduler_has_its_own_token(self):
        checks = HostedChecks(Mock(), "workspace-token", "scheduler-token")
        checks.list = Mock(return_value={"checks": [], "scheduled": True})
        checks.add = Mock(return_value="new-check")
        checks.check = Mock(return_value={"ok": True, "status": 200})
        checks.run_batch = Mock(return_value={"checked": 1, "configured": 1})
        report = json.loads(Path("deploy/vercel/report.json").read_text())
        with ThreadingHTTPServer(("127.0.0.1", 0), handler(report, None, checks=checks)) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            base = f"http://127.0.0.1:{server.server_port}"

            def call(path, token, payload=None):
                return urlopen(Request(base + path, headers={"Authorization": f"Bearer {token}"},
                                       data=json.dumps(payload).encode() if payload is not None else None), timeout=2)

            try:
                for route, token in (("/api/checks", ""), ("/api/checks", "scheduler-token"),
                                     ("/api/schedule", "workspace-token")):
                    with self.assertRaises(HTTPError) as denied:
                        call(route, token)
                    self.assertEqual(denied.exception.code, 401)
                    denied.exception.close()
                checks.run_batch.assert_not_called()
                with call("/api/checks", "workspace-token") as response:
                    self.assertEqual(json.load(response)["checks"], [])
                    self.assertIn("no-store", response.headers["Cache-Control"])
                with call("/api/checks", "workspace-token",
                          {"action": "add", "name": "API", "url": "https://example.com/health"}) as response:
                    self.assertEqual(response.status, 201)
                checks.add.assert_called_once_with("API", "https://example.com/health")
                with call("/api/checks", "workspace-token", {"action": "run", "id": "new-check"}) as response:
                    self.assertTrue(json.load(response)["sample"]["ok"])
                with call("/api/schedule", "scheduler-token") as response:
                    self.assertEqual(json.load(response)["checked"], 1)
            finally:
                server.shutdown()
                thread.join()

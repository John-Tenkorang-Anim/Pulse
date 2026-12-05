from contextlib import closing
from datetime import datetime, timedelta, timezone
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import unittest

from pulsebench.collector import publish
from pulsebench.server import database_from_config, handler
from pulsebench.telemetry import KEY_PREFIX, RedisTelemetry


class TestStore(RedisTelemetry):
    """Stand in for Redis REST while keeping the application HTTP flow intact."""
    def __init__(self):
        super().__init__("", "", "viewer-secret", "ingest-secret", ("primary", "secondary"))
        self.rows = {}

    def command(self, command, *args):
        if command == "MGET":
            return [self.rows.get(key) for key in args]
        if command != "EVAL":
            raise AssertionError(command)
        _, keys, key, revision, body = args
        assert keys == 1 and key.startswith(KEY_PREFIX)
        if key in self.rows and json.loads(self.rows[key])["revision"] >= revision:
            return 0
        self.rows[key] = body
        return 1


class RemoteTelemetryTests(unittest.TestCase):
    def test_local_collector_recovers_after_database_initialization(self):
        report = json.loads(Path("deploy/vercel/report.json").read_text())
        with TemporaryDirectory() as directory:
            database = Path(directory, "probe data.db")
            config = Path(directory, "monitor config.txt")
            config.write_text(f"# db_path=ignored.db\ndb_path = {database}\n")
            self.assertEqual(database_from_config(config), database)
            app = handler(report, database, monitor_config=config)
            with ThreadingHTTPServer(("127.0.0.1", 0), app) as server:
                thread = Thread(target=server.serve_forever, daemon=True)
                thread.start()
                url = f"http://127.0.0.1:{server.server_port}/api/live"
                try:
                    def expect_wait(code):
                        with self.assertRaises(HTTPError) as result:
                            urlopen(url, timeout=2)
                        with result.exception as response:
                            details = json.load(response)
                            self.assertEqual(response.code, 503)
                        self.assertEqual(details["code"], code)
                        self.assertEqual(details["database"], str(database))
                        self.assertTrue(details["retry"])
                        self.assertIn("monitor config.txt", details["start_command"])

                    expect_wait("database_missing")
                    self.assertFalse(database.exists(), "The reader must not create a placeholder database.")
                    with closing(sqlite3.connect(database)) as connection:
                        expect_wait("database_uninitialized")
                        connection.execute("""CREATE TABLE probe_results (
                            id INTEGER PRIMARY KEY, node_id TEXT, host TEXT, port INTEGER,
                            latency_ms INTEGER, reachable INTEGER, probed_at TEXT)""")
                        now = datetime.now(timezone.utc).isoformat()
                        connection.execute("INSERT INTO probe_results VALUES (1, ?, ?, ?, ?, ?, ?)",
                                           ("test", "localhost", 443, 5, 1, now))
                        connection.commit()
                    with urlopen(url, timeout=2) as response:
                        snapshot = json.load(response)
                    self.assertEqual(snapshot["source"], "sqlite")
                    self.assertEqual(snapshot["services"][0]["status"], "UP")
                finally:
                    server.shutdown()
                    thread.join()

    def test_remote_flow_and_default_port_conflict_message(self):
        report_file = Path("deploy/vercel/report.json")
        store = TestStore()
        app = handler(json.loads(report_file.read_text()), None, store)
        with TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), app) as server:
            database = Path(directory, "pulse.db")
            now = datetime.now(timezone.utc)
            with sqlite3.connect(database) as connection:
                connection.execute("""CREATE TABLE probe_results (
                    id INTEGER PRIMARY KEY, node_id TEXT, host TEXT, port INTEGER,
                    latency_ms INTEGER, reachable INTEGER, probed_at TEXT)""")
                for host, samples, delay in (
                    ("new.example", [5] * 8 + [100], 0),
                    ("failed.example", [5, None], 0),
                    ("old.example", [5], 180),
                ):
                    for index, latency in enumerate(samples):
                        observed_at = now - timedelta(seconds=delay + len(samples) - index)
                        connection.execute(
                            "INSERT INTO probe_results VALUES (NULL, ?, ?, ?, ?, ?, ?)",
                            ("node1", host, 443, latency or 0, int(latency is not None),
                             observed_at.isoformat()),
                        )
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            base = f"http://127.0.0.1:{server.server_port}"

            def request(path, token=None, payload=None):
                headers = {"Authorization": f"Bearer {token}"} if token else {}
                data = json.dumps(payload).encode() if payload is not None else None
                return urlopen(Request(base + path, data=data, headers=headers), timeout=3)

            try:
                for token in (None, "ingest-secret"):
                    with self.assertRaises(HTTPError) as denied:
                        request("/api/live", token)
                    self.assertEqual(denied.exception.code, 401)
                    denied.exception.close()
                with self.assertRaises(HTTPError) as denied:
                    request("/api/ingest", "viewer-secret", {})
                self.assertEqual(denied.exception.code, 401)
                denied.exception.close()
                with self.assertRaises(HTTPError) as invalid:
                    request("/api/ingest", "ingest-secret", {"collector": "unknown"})
                self.assertEqual(invalid.exception.code, 400)
                invalid.exception.close()
                result = publish(base, "ingest-secret", "primary", database)
                self.assertEqual(result, {"accepted": True, "services": 3})
                with request("/api/live", "viewer-secret") as response:
                    self.assertIn("no-store", response.headers["Cache-Control"])
                    result = json.load(response)
                self.assertEqual(result["source"], "remote")
                self.assertEqual(result["collectors"], [{"id": "primary", "received": True},
                                                        {"id": "secondary", "received": False}])
                by_host = {item["name"].split(" / ")[1]: item for item in result["services"]}
                self.assertEqual(by_host["failed.example:443"]["status"], "DOWN")
                self.assertEqual(by_host["failed.example:443"]["events"][0]["kind"], "outage")
                self.assertTrue(by_host["old.example:443"]["stale"])
                self.assertTrue(by_host["new.example:443"]["latency_spike"])
                baseline = by_host["new.example:443"]["baseline_ms"]
                self.assertEqual(baseline, 5)
                original = json.loads(store.rows[KEY_PREFIX + "primary"])
                with request("/api/ingest", "ingest-secret", original) as response:
                    self.assertFalse(json.load(response)["accepted"])
                conflict = subprocess.run(
                    [sys.executable, "-m", "pulsebench.server", "--report", str(report_file),
                     "--port", str(server.server_port)], capture_output=True, text=True, timeout=4)
                self.assertEqual(conflict.returncode, 1)
                self.assertIn("--port 0", conflict.stderr)
                self.assertNotIn("Traceback", conflict.stderr)
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()

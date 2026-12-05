import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from urllib.error import HTTPError
from urllib.request import urlopen
from http.server import ThreadingHTTPServer

from pulsebench.data import HORIZON, SPLITS, examples, simulate
from pulsebench.model import unpack
from pulsebench.pipeline import run
from pulsebench.server import handler, live_snapshot


class BenchmarkTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.report = run()

    def test_forecast_features_do_not_depend_on_future(self):
        scenario = simulate(300)
        service = next(iter(scenario.telemetry))
        tick = 10
        series = scenario.telemetry[service]
        altered = (*series[:tick + 1], *(None for _ in range(len(series) - tick - 1)))
        from dataclasses import replace
        counterfactual = replace(scenario, telemetry={service: altered})
        before = next(row for row in examples(scenario) if row[:2] == (service, tick))
        after = next(row for row in examples(counterfactual) if row[:2] == (service, tick))
        self.assertEqual(before[2], after[2])
        self.assertEqual((before[3], after[3]), (0, 1))

    def test_splits_are_disjoint_and_test_topology_is_held_out(self):
        all_seeds = [seed for seeds in SPLITS.values() for seed in seeds]
        self.assertEqual(len(all_seeds), len(set(all_seeds)))
        self.assertNotEqual(simulate(0).graph, simulate(300).graph)

    def test_gate_and_artifact(self):
        self.assertTrue(self.report["promotion_gate_passed"])
        forecasts = self.report["forecast"]
        deploy = forecasts[self.report["active_model"]]["test"]
        self.assertLessEqual(deploy["false_alerts_per_scenario"], self.report["false_alert_budget"])
        self.assertGreater(deploy["median_lead_ticks"], 0)
        unpack(self.report["model"])
        with self.assertRaisesRegex(ValueError, "schema mismatch"):
            unpack({**self.report["model"], "feature_hash": "wrong"})

    def test_live_read_only_uses_java_probe_schema(self):
        with TemporaryDirectory() as directory:
            database = Path(directory, "pulse.db")
            with sqlite3.connect(database) as connection:
                connection.execute("""CREATE TABLE probe_results (
                    id INTEGER PRIMARY KEY, node_id TEXT, host TEXT, port INTEGER,
                    latency_ms INTEGER, reachable INTEGER, probed_at TEXT)""")
                connection.executemany("INSERT INTO probe_results VALUES (?, ?, ?, ?, ?, ?, ?)", [
                    (tick, "local", "localhost", 8080, 4, int(tick != 9),
                     f"2026-01-01T12:00:0{tick}Z") for tick in range(10)
                ])
            service, = live_snapshot(database)["services"]
            self.assertEqual(service["series"][-1], None)
            self.assertEqual(service["status"], "DOWN")
            self.assertGreater(service["anomaly"], 0)
            with self.assertRaises(sqlite3.Error):
                live_snapshot(Path(directory, "missing.db"))

    def test_http_replay_only_reveals_ground_truth_after_failure(self):
        scenario = next(s for s in map(simulate, SPLITS["test"]) if s.root)
        with ThreadingHTTPServer(("127.0.0.1", 0), handler(self.report, None)) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            base = f"http://127.0.0.1:{server.server_port}"
            try:
                with urlopen(base, timeout=2) as response:
                    self.assertIn("Service monitor", response.read().decode())
                for tick in (scenario.failure - 1, scenario.failure):
                    with urlopen(f"{base}/api/replay?seed={scenario.id}&tick={tick}", timeout=2) as response:
                        data = json.load(response)
                    self.assertEqual(data["horizon"], HORIZON)
                    self.assertEqual(bool(data["truth"]), tick == scenario.failure)
                    self.assertTrue(all(len(service["series"]) == tick + 1 for service in data["services"]))
                experiment = f"{base}/api/replay?seed=300&service=cache&severity=70"
                frames = {}
                for pattern, tick in (("ramp", 25), ("ramp", 35), ("abrupt", 25)):
                    with urlopen(f"{experiment}&pattern={pattern}&tick={tick}", timeout=2) as response:
                        frames[pattern, tick] = json.load(response)
                before, after = frames["ramp", 25], frames["ramp", 35]
                self.assertIsNone(before["truth"])
                self.assertEqual(after["truth"]["root"], "cache")
                self.assertIsNotNone(frames["abrupt", 25]["truth"])
                self.assertTrue(all(event["tick"] <= 25 for event in before["events"]))
                for early, late in zip(before["services"], after["services"]):
                    self.assertEqual(early["risk_history"], late["risk_history"][:26])
                    self.assertEqual(early["series"], late["series"][:26])
                self.assertIn({"tick": 30, "service": "cache", "kind": "outage"}, after["events"])
                with self.assertRaises(HTTPError) as invalid_fault:
                    urlopen(f"{base}/api/replay?service=unknown", timeout=2)
                self.assertEqual(invalid_fault.exception.code, 400)
                invalid_fault.exception.close()
                threshold_results = []
                for threshold in (0, 1):
                    with urlopen(f"{base}/api/report?model=logistic&threshold={threshold}", timeout=2) as response:
                        threshold_results.append(json.load(response))
                self.assertGreater(threshold_results[0]["alerts"], threshold_results[1]["alerts"])
                self.assertGreater(threshold_results[0]["recall"], threshold_results[1]["recall"])
                with self.assertRaises(HTTPError) as error:
                    urlopen(f"{base}/api/replay?seed=0", timeout=2)
                self.assertEqual(error.exception.code, 400)
                error.exception.close()
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()

"""Loopback workbench for simulated incidents and read-only Pulse SQLite telemetry."""
import argparse
from collections import defaultdict
from contextlib import closing
from datetime import datetime
from functools import lru_cache
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sqlite3
from urllib.parse import parse_qs, urlsplit

from .data import DURATION, FEATURES, HORIZON, WINDOW, SPLITS, Fault, GRAPHS, features, simulate
from .diagnostics import anomaly, rank
from .model import unpack
from .pipeline import heuristic

ASSETS = Path(__file__).resolve().parents[1] / "lab"


@lru_cache(maxsize=32)
def replay(seed, fault=None):
    return simulate(seed, fault)


def snapshot(seed, tick, models, active_model, fault=None, threshold=1.0):
    scenario = replay(seed, fault)
    forecast, calibration = models

    def predict(values):
        if active_model == "health_heuristic":
            return heuristic(values)
        if active_model == "logistic":
            return forecast.probability(values)
        return calibration.probability((forecast.logit(values),))

    evidence = {}
    services = []
    events = []
    for name, series in scenario.telemetry.items():
        history = series[:tick + 1]
        evidence[name] = max(anomaly(series, t) for t in range(max(0, tick - 3), tick + 1))
        risk_history = [None] * len(history)
        contributions = {}
        above_threshold = False
        for index, latency in enumerate(history):
            if index and (latency is None) != (history[index - 1] is None):
                events.append({"tick": index, "service": name,
                               "kind": "outage" if latency is None else "recovery"})
            if index < WINDOW - 1 or latency is None:
                above_threshold = False
                continue
            values = features(history[index - WINDOW + 1:index + 1])
            risk = predict(values)
            risk_history[index] = risk
            if risk >= threshold and not above_threshold:
                events.append({"tick": index, "service": name, "kind": "threshold", "risk": risk})
            above_threshold = risk >= threshold
            if index == tick and active_model != "health_heuristic":
                contributions = dict(zip(FEATURES, forecast.terms(values)))
        services.append({"name": name, "status": "DOWN" if history[-1] is None else "UP",
                         "series": history, "risk": risk_history[-1], "risk_history": risk_history,
                         "anomaly": evidence[name], "contributions": contributions})
    truth = None
    if scenario.root and tick >= scenario.failure:
        root_history = next(service["risk_history"] for service in services
                            if service["name"] == scenario.root)
        warning_tick = next((index for index in range(scenario.failure - HORIZON, scenario.failure)
                             if root_history[index] is not None and root_history[index] >= threshold), None)
        truth = {"root": scenario.root, "onset": scenario.onset, "failure": scenario.failure,
                 "lead_ticks": None if warning_tick is None else scenario.failure - warning_tick}
    return {"services": services, "dependencies": scenario.graph, "horizon": HORIZON,
            "ranking": rank(scenario.graph, evidence) if any(evidence.values()) else [],
            "model": active_model, "threshold": threshold, "injected": fault is not None,
            "events": sorted(events, key=lambda event: -event["tick"]),
            "truth": truth}


def live_snapshot(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=2)) as connection:
        connection.execute("PRAGMA query_only = ON")
        rows = connection.execute("""
            SELECT node_id, host, port, latency_ms, reachable, probed_at
            FROM probe_results ORDER BY id DESC LIMIT 5000
        """).fetchall()
    groups = defaultdict(list)
    for node, host, port, latency, reachable, timestamp in rows:
        group = groups[(node, host, port)]
        if len(group) < 48:
            group.append((latency if reachable else None, timestamp))
    services = []
    for (node, host, port), samples in sorted(groups.items()):
        series, timestamps = zip(*sorted(reversed(samples), key=lambda sample: datetime.fromisoformat(sample[1].replace("Z", "+00:00"))))
        services.append({"name": f"{node} / {host}:{port}", "series": series,
                         "status": "DOWN" if series[-1] is None else "UP",
                         "anomaly": anomaly(series, len(series) - 1),
                         "observed_at": timestamps[-1], "risk": None})
    return {"services": services}


def handler(report, database):
    models = unpack(report["model"])
    active_model = report["active_model"]
    if active_model not in {"health_heuristic", "logistic", "calibrated_logistic"}:
        raise ValueError("unrecognized active model")
    public_report = {key: value for key, value in report.items() if key != "model"}

    class WorkbenchHandler(BaseHTTPRequestHandler):
        def send(self, status, body, mime="application/json"):
            self.send_response(status)
            self.send_header("Content-Type", f"{mime}; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-cache")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'")
            self.end_headers()
            self.wfile.write(body)

        def respond(self, value, status=200):
            self.send(status, json.dumps(value, allow_nan=False).encode())

        def do_GET(self):
            url = urlsplit(self.path)
            assets = {"/": ("index.html", "text/html"), "/app.js": ("app.js", "text/javascript"),
                      "/style.css": ("style.css", "text/css")}
            if url.path in assets:
                filename, mime = assets[url.path]
                self.send(200, (ASSETS / filename).read_bytes(), mime)
            elif url.path == "/api/report":
                self.respond(public_report)
            elif url.path == "/api/replay":
                query = parse_qs(url.query)
                try:
                    seed = int(query.get("seed", ["300"])[0])
                    tick = int(query.get("tick", ["7"])[0])
                    service = query.get("service", [None])[0]
                    pattern = query.get("pattern", ["ramp"])[0]
                    severity = int(query.get("severity", ["65"])[0])
                    if (seed not in SPLITS["test"] or not 0 <= tick < DURATION
                            or (service is not None and service not in GRAPHS[1])
                            or pattern not in {"ramp", "abrupt"} or not 10 <= severity <= 100):
                        raise ValueError
                except ValueError:
                    self.respond({"error": "Invalid experiment. Check the seed, tick, target service, pattern, and severity."}, 400)
                    return
                fault = Fault(service, pattern, severity) if service else None
                threshold = public_report["forecast"][active_model]["threshold"]
                self.respond(snapshot(seed, tick, models, active_model, fault, threshold))
            elif url.path == "/api/live" and database:
                try:
                    self.respond(live_snapshot(database))
                except sqlite3.Error:
                    self.respond({"error": "Cannot read Pulse probe telemetry. Check the database path and schema."}, 503)
            elif url.path == "/api/live":
                self.respond({"error": "Start the workbench with --database PATH to view live telemetry."}, 503)
            else:
                self.respond({"error": "Route unavailable."}, 404)

    return WorkbenchHandler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, default=Path("artifacts/report.json"))
    parser.add_argument("--database", type=Path)
    parser.add_argument("--port", type=int, default=8090)
    args = parser.parse_args()
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"))
        request_handler = handler(report, args.database)
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(f"Cannot load benchmark report ({error}). Run python3 -m pulsebench.pipeline.")
    with ThreadingHTTPServer(("127.0.0.1", args.port), request_handler) as server:
        print(f"Pulse Workbench at http://127.0.0.1:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

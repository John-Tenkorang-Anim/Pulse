"""Loopback workbench for simulated incidents and read-only Pulse SQLite telemetry."""
import argparse
import errno
from functools import lru_cache
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
from shlex import join as shell_join
import sqlite3
from urllib.parse import parse_qs, urlsplit

from .checks import CheckError, HostedChecks
from .data import DURATION, FEATURES, HORIZON, WINDOW, SPLITS, Fault, GRAPHS, examples, features, simulate
from .diagnostics import anomaly, rank
from .model import unpack
from .pipeline import alert_metrics, heuristic
from .telemetry import MAX_BODY, RedisTelemetry, TelemetryUnavailable, checked_snapshot, read_probe_windows, summarize

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "lab"
BUNDLED_REPORT = ROOT / "deploy" / "vercel" / "report.json"


@lru_cache(maxsize=32)
def replay(seed, fault=None):
    return simulate(seed, fault)


def risk_predictor(models, active_model):
    forecast, calibration = models

    def predict(values):
        if active_model == "health_heuristic":
            return heuristic(values)
        if active_model == "logistic":
            return forecast.probability(values)
        return calibration.probability((forecast.logit(values),))

    return predict


def snapshot(seed, tick, models, active_model, fault=None, threshold=1.0):
    scenario = replay(seed, fault)
    forecast, _ = models
    predict = risk_predictor(models, active_model)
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
    return {"source": "sqlite", "services": summarize(read_probe_windows(path))}


def database_from_config(config):
    # Java resolves relative SQLite paths from the process working directory.
    value = None
    for line in config.read_text(encoding="utf-8").splitlines():
        key, separator, candidate = line.strip().partition("=")
        if separator and key.strip() == "db_path" and candidate.strip():
            value = candidate.strip()
    if value is None:
        raise ValueError(f"{config} has no db_path setting.")
    return Path(value)


def handler(report, database, remote=None, checks=None, monitor_config=None):
    models = unpack(report["model"])
    active_model = report["active_model"]
    if active_model not in {"health_heuristic", "logistic", "calibrated_logistic"}:
        raise ValueError("unrecognized active model")
    public_report = {key: value for key, value in report.items() if key != "model"}

    @lru_cache(maxsize=3)
    def policy_scores(model):
        predict = risk_predictor(models, model)
        return [(scenario, [(service, tick, predict(values), label)
                            for service, tick, values, label in examples(scenario)])
                for scenario in map(simulate, SPLITS["policy"])]

    class WorkbenchHandler(BaseHTTPRequestHandler):
        def send(self, status, body, mime="application/json"):
            self.send_response(status)
            self.send_header("Content-Type", f"{mime}; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "private, no-store" if urlsplit(self.path).path.startswith("/api/") else "no-cache")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'")
            self.end_headers()
            self.wfile.write(body)

        def respond(self, value, status=200):
            self.send(status, json.dumps(value, allow_nan=False).encode())

        def do_GET(self):
            url = urlsplit(self.path)
            assets = {"/": ("index.html", "text/html"), "/app.js": ("app.js", "text/javascript"),
                      "/style.css": ("style.css", "text/css"), "/checks.js": ("checks.js", "text/javascript"),
                      "/fonts/geist.woff2": ("fonts/geist.woff2", "font/woff2")}
            if url.path in assets:
                filename, mime = assets[url.path]
                self.send(200, (ASSETS / filename).read_bytes(), mime)
            elif url.path == "/api/report":
                query = parse_qs(url.query)
                if "threshold" not in query:
                    self.respond(public_report)
                    return
                try:
                    threshold = float(query["threshold"][0])
                    model = query.get("model", [active_model])[0]
                    if not 0 <= threshold <= 1 or model not in public_report["forecast"]:
                        raise ValueError
                except ValueError:
                    self.respond({"error": "Select a model and a threshold between 0 and 1."}, 400)
                    return
                self.respond(alert_metrics(policy_scores(model), threshold))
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
            elif url.path == "/api/checks":
                self.hosted("list")
            elif url.path == "/api/schedule":
                self.hosted("schedule")
            elif url.path == "/api/live":
                self.get_live()
            else:
                self.respond({"error": "Route unavailable."}, 404)

        def get_live(self):
            if database:
                def database_status(code, error, retry=False):
                    self.respond({"code": code, "error": error, "database": str(database),
                                  "retry": retry, "start_command": shell_join(
                                      ["java", "-jar", "pulse-server.jar", str(monitor_config or "config.txt")])}, 503)

                try:
                    database.stat()
                    snapshot_data = live_snapshot(database)
                except FileNotFoundError:
                    database_status("database_missing", "The local probe database has not been created at this path.", True)
                except sqlite3.OperationalError as error:
                    sqlite_code = getattr(error, "sqlite_errorcode", 0) & 255
                    if sqlite_code in (sqlite3.SQLITE_BUSY, sqlite3.SQLITE_LOCKED):
                        database_status("database_busy", "The probe database is temporarily busy.", True)
                    elif str(error) == "no such table: probe_results":
                        database_status("database_uninitialized", "This SQLite file has no Pulse probe table yet.", True)
                    else:
                        database_status("database_unavailable", "The configured file could not be read as a Pulse probe database.")
                except (sqlite3.Error, OSError, ValueError):
                    database_status("database_unavailable", "The configured file could not be read as a Pulse probe database.")
                else:
                    self.respond(snapshot_data)
            elif remote is None:
                self.respond({"code": "not_configured", "error": "This deployment has no telemetry source configured."}, 503)
            elif not remote.authorized(self.headers.get("Authorization")):
                message = ("The viewer token was rejected." if self.headers.get("Authorization")
                           else "Enter the Pulse viewer token to open this workspace.")
                self.respond({"code": "token_required", "error": message}, 401)
            else:
                try:
                    self.respond(remote.read())
                except (TelemetryUnavailable, ValueError):
                    self.respond({"code": "storage_unavailable", "error": "The remote telemetry store is unavailable."}, 503)

        def hosted(self, action):
            if checks is None:
                self.respond({"code": "not_configured", "error": "Hosted checks are not enabled for this deployment."}, 503)
                return
            if not checks.authorized(self.headers.get("Authorization"), scheduled=action == "schedule"):
                self.respond({"code": "token_required", "error": "Enter a valid workspace token."}, 401)
                return
            try:
                if action == "list":
                    self.respond(checks.list())
                elif action == "schedule":
                    self.respond(checks.run_batch())
                else:
                    size = int(self.headers.get("Content-Length", "0"))
                    if not 0 < size <= 2048:
                        raise CheckError("Invalid check request size.", 413)
                    payload = json.loads(self.rfile.read(size))
                    if not isinstance(payload, dict):
                        raise CheckError("Expected a check request.")
                    operation = payload.get("action")
                    if operation == "add":
                        self.respond({"id": checks.add(payload.get("name"), payload.get("url"))}, 201)
                    elif operation == "run":
                        self.respond({"sample": checks.check(payload.get("id"))})
                    elif operation == "remove":
                        checks.remove(payload.get("id"))
                        self.respond({"removed": True})
                    else:
                        raise CheckError("Unknown check operation.")
            except CheckError as error:
                self.respond({"error": str(error)}, error.status)
            except ValueError:
                self.respond({"error": "Invalid check request."}, 400)
            except TelemetryUnavailable:
                self.respond({"code": "storage_unavailable", "error": "The workspace store is unavailable."}, 503)

        def do_POST(self):
            path = urlsplit(self.path).path
            if path in {"/api/checks", "/api/schedule"}:
                self.hosted("schedule" if path == "/api/schedule" else "mutate")
                return
            if path != "/api/ingest":
                self.respond({"error": "Route unavailable."}, 404)
                return
            if remote is None:
                self.respond({"error": "Remote ingestion is not configured."}, 503)
                return
            if not remote.authorized(self.headers.get("Authorization"), write=True):
                self.respond({"error": "An ingest token is required."}, 401)
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                length = 0
            if not 0 < length <= MAX_BODY:
                self.respond({"error": "Invalid snapshot size."}, 413)
                return
            try:
                snapshot = checked_snapshot(json.loads(self.rfile.read(length)), remote.collectors)
            except (ValueError, OverflowError):
                self.respond({"error": "Invalid collector snapshot. Check collector ID, server time and probe fields."}, 400)
                return
            try:
                accepted = remote.publish(snapshot)
            except TelemetryUnavailable:
                self.respond({"error": "The telemetry store is unavailable."}, 503)
                return
            self.respond({"accepted": accepted, "services": len(snapshot["services"])})

    return WorkbenchHandler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    generated_report = ROOT / "artifacts" / "report.json"
    parser.add_argument("--report", type=Path, default=generated_report if generated_report.is_file() else BUNDLED_REPORT)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--database", type=Path, help="SQLite probe database")
    source.add_argument("--config", type=Path, help="Read db_path from the Java monitor configuration")
    parser.add_argument("--port", type=int, default=8090)
    args = parser.parse_args()
    try:
        database = database_from_config(args.config) if args.config else args.database
    except (OSError, ValueError) as error:
        parser.error(f"Cannot read the monitor configuration: {error}")
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"))
        request_handler = handler(report, database, RedisTelemetry.from_environment(),
                                  HostedChecks.from_environment(), monitor_config=args.config)
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(f"Cannot load benchmark report ({error}). Run python3 -m pulsebench.pipeline.")
    try:
        server = ThreadingHTTPServer(("127.0.0.1", args.port), request_handler)
    except OSError as error:
        if error.errno == errno.EADDRINUSE:
            parser.exit(1, f"Pulse port {args.port} is already in use. Stop the older process or pass --port 0 to choose a free port.\n")
        raise
    with server:
        address = f"http://127.0.0.1:{server.server_port}"
        print(f"Pulse Workbench at {address}", flush=True)
        if database:
            print(f"Local Collectors at {address}/#collectors · reading {database.absolute()}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

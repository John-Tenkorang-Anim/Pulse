"""Probe windows and authenticated remote snapshot storage."""
from collections import defaultdict
from contextlib import closing
from datetime import datetime, timezone
from hmac import compare_digest
import json
from math import isfinite
import os
from pathlib import Path
import re
import sqlite3
from statistics import median
from urllib.error import URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from .diagnostics import anomaly, reference_latencies

WINDOW_SIZE = 48
SERVICE_LIMIT = 64
MAX_BODY = 256 * 1024
STALE_SECONDS = 60
COLLECTOR_ID = re.compile(r"[a-zA-Z0-9_-]{1,40}")
KEY_PREFIX = "pulse:telemetry:v1:"
SAVE_WINDOW = """
local previous = redis.call('GET', KEYS[1])
if previous and cjson.decode(previous).revision >= tonumber(ARGV[1]) then
    return 0
end
redis.call('SET', KEYS[1], ARGV[2], 'EX', 86400)
return 1
"""


class TelemetryUnavailable(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def timestamp(value):
    if not isinstance(value, str) or len(value) > 40:
        raise ValueError("Invalid probe timestamp.")
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() is None:
        raise ValueError("Probe timestamps require a timezone.")
    return parsed.astimezone(timezone.utc)


def read_probe_windows(path: Path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=2)) as db:
        rows = db.execute("""
            SELECT node_id, host, port, latency_ms, reachable, probed_at
            FROM probe_results ORDER BY id DESC LIMIT 5000
        """).fetchall()
    groups = defaultdict(list)
    for node, host, port, latency, reachable, observed_at in rows:
        name = f"{node} / {host}:{port}"
        if name not in groups and len(groups) >= SERVICE_LIMIT:
            continue
        if len(groups[name]) < WINDOW_SIZE:
            groups[name].append([observed_at, latency if reachable else None])
    return [{"name": name, "probes": sorted(reversed(samples), key=lambda p: timestamp(p[0]))}
            for name, samples in sorted(groups.items())]


def summarize(services, now=None, collector=None):
    now = now or datetime.now(timezone.utc)
    results = []
    for item in services:
        times, series = zip(*item["probes"])
        age = max(0, round((now - timestamp(times[-1])).total_seconds()))
        status = "DOWN" if series[-1] is None else "UP"
        reference = reference_latencies(series, len(series) - 1)
        score = anomaly(series, len(series) - 1)
        events = []
        for index in range(1, len(series)):
            if (series[index] is None) != (series[index - 1] is None):
                events.append({"kind": "outage" if series[index] is None else "recovery",
                               "at": times[index], "index": index})
        results.append({"id": f"{collector}/{item['name']}" if collector else item["name"],
                        "name": item["name"], "collector": collector, "series": series,
                        "timestamps": times, "status": status, "stale": age >= STALE_SECONDS,
                        "age_seconds": age, "observed_at": times[-1], "risk": None,
                        "success_rate": sum(value is not None for value in series) / len(series),
                        "baseline_ms": median(reference) if len(reference) >= 8 else None,
                        "latency_spike": status == "UP" and score >= 5,
                        "anomaly": score, "events": events})
    return results


def checked_snapshot(payload, allowed, now=None):
    now = now or datetime.now(timezone.utc)
    if not isinstance(payload, dict):
        raise ValueError("Expected a snapshot object.")
    collector = payload.get("collector")
    revision = payload.get("revision")
    services = payload.get("services")
    if not isinstance(collector, str) or collector not in allowed:
        raise ValueError("Unknown collector ID.")
    if type(revision) is not int or abs(revision / 1000 - now.timestamp()) > 300:
        raise ValueError("Snapshot time must be within five minutes of the server clock.")
    if not isinstance(services, list) or len(services) > SERVICE_LIMIT:
        raise ValueError("Invalid service window count.")
    names = set()
    sanitized = []
    for service in services:
        if not isinstance(service, dict):
            raise ValueError("Invalid service window.")
        name, probes = service.get("name"), service.get("probes")
        if not isinstance(name, str) or not 1 <= len(name) <= 200 or name in names:
            raise ValueError("Invalid or duplicate service name.")
        if not isinstance(probes, list) or not 1 <= len(probes) <= WINDOW_SIZE:
            raise ValueError("Invalid probe window.")
        names.add(name)
        previous = None
        window = []
        for probe in probes:
            if not isinstance(probe, list) or len(probe) != 2:
                raise ValueError("Invalid probe sample.")
            observed_at = timestamp(probe[0])
            latency = probe[1]
            if (previous and observed_at < previous) or observed_at.timestamp() > now.timestamp() + 60:
                raise ValueError("Probe timestamps must be chronological.")
            if latency is not None and (type(latency) not in {int, float}
                                        or not 0 <= latency <= 600_000 or not isfinite(latency)):
                raise ValueError("Invalid probe latency.")
            window.append([observed_at.isoformat(), latency])
            previous = observed_at
        sanitized.append({"name": name, "probes": window})
    return {"collector": collector, "revision": revision, "services": sanitized}


class RedisREST:
    def __init__(self, url, token):
        self.url = url
        self.token = token

    @classmethod
    def from_environment(cls):
        url = os.getenv("UPSTASH_REDIS_REST_URL", "")
        token = os.getenv("UPSTASH_REDIS_REST_TOKEN", "")
        if urlsplit(url).scheme == "https" and token:
            return cls(url, token)
        return None

    def command(self, *args):
        request = Request(self.url, json.dumps(args).encode(), method="POST",
                          headers={"Authorization": f"Bearer {self.token}", "Content-Type": "application/json"})
        try:
            with build_opener(NoRedirect()).open(request, timeout=5) as response:
                value = json.load(response)
            if "error" in value:
                raise TelemetryUnavailable
            return value["result"]
        except (URLError, TimeoutError, ValueError, KeyError, OSError) as error:
            raise TelemetryUnavailable from error


class RedisTelemetry(RedisREST):
    def __init__(self, url, token, viewers, writers, collectors):
        super().__init__(url, token)
        self.viewers = viewers
        self.writers = writers
        self.collectors = collectors

    @classmethod
    def from_environment(cls):
        redis = RedisREST.from_environment()
        viewers = os.getenv("PULSE_VIEW_TOKEN", "")
        writers = os.getenv("PULSE_INGEST_TOKEN", "")
        collectors = tuple(dict.fromkeys(value.strip() for value in
                            os.getenv("PULSE_COLLECTORS", "primary").split(",") if value.strip()))
        if not (redis and viewers and writers and viewers != writers
                and 1 <= len(collectors) <= 16 and all(COLLECTOR_ID.fullmatch(name) for name in collectors)):
            return None
        return cls(redis.url, redis.token, viewers, writers, collectors)

    def authorized(self, header, write=False):
        token = self.writers if write else self.viewers
        return compare_digest((header or "").encode(), f"Bearer {token}".encode())

    def publish(self, payload):
        return self.command("EVAL", SAVE_WINDOW, 1, KEY_PREFIX + payload["collector"],
                            payload["revision"], json.dumps(payload, separators=(",", ":"))) == 1

    def read(self):
        values = self.command("MGET", *(KEY_PREFIX + collector for collector in self.collectors))
        services = []
        sources = []
        for collector, value in zip(self.collectors, values):
            snapshot = json.loads(value) if value else None
            sources.append({"id": collector, "received": bool(snapshot)})
            if snapshot:
                services.extend(summarize(snapshot["services"], collector=collector))
        return {"source": "remote", "services": services, "collectors": sources}

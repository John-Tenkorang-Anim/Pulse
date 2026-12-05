"""Publish recent Java probe history from a monitoring host to a Pulse deployment."""
import argparse
import json
import os
from pathlib import Path
import sqlite3
import sys
from time import sleep, time_ns
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, build_opener

from .telemetry import COLLECTOR_ID, MAX_BODY, NoRedirect, read_probe_windows


def publish(url, token, collector, database):
    services = read_probe_windows(database)
    payload = json.dumps({"collector": collector, "revision": time_ns() // 1_000_000,
                          "services": services}, separators=(",", ":")).encode()
    if len(payload) > MAX_BODY:
        raise ValueError("Probe window is too large to publish.")
    request = Request(url.rstrip("/") + "/api/ingest", payload, method="POST",
                      headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
    with build_opener(NoRedirect()).open(request, timeout=10) as response:
        return json.load(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", type=Path, required=True)
    parser.add_argument("--url", required=True, help="HTTPS origin of the deployed workbench")
    parser.add_argument("--id", default="primary", help="Collector ID configured on the deployment")
    parser.add_argument("--interval", type=int, default=15)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    url = urlsplit(args.url)
    token = os.getenv("PULSE_INGEST_TOKEN")
    if (url.scheme != "https" or not url.hostname or url.username or url.password
            or url.path not in {"", "/"} or url.query or url.fragment):
        parser.error("--url must be an HTTPS origin, such as https://pulse.example.com.")
    if not token or not COLLECTOR_ID.fullmatch(args.id) or args.interval < 5:
        parser.error("Set PULSE_INGEST_TOKEN, provide a valid collector ID, and use an interval of at least 5 seconds.")
    delay = args.interval
    try:
        while True:
            try:
                outcome = publish(args.url, token, args.id, args.database)
                print(f"{args.id}: {outcome['services']} service windows uploaded", flush=True)
                delay = args.interval
                if args.once:
                    return
            except (sqlite3.Error, HTTPError, URLError, TimeoutError, OSError, ValueError) as error:
                print(f"Collector upload failed: {error}", file=sys.stderr, flush=True)
                if args.once:
                    raise SystemExit(1) from None
                delay = max(args.interval, min(delay * 2, 120))
            sleep(delay)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()

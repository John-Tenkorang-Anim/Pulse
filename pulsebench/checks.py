"""Persistent workspace checks for public HTTPS health endpoints."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from hashlib import sha256
from hmac import compare_digest
from http.client import HTTPSConnection, HTTPException
from ipaddress import ip_address
import json
import os
import re
import socket
import ssl
from time import monotonic
from urllib.parse import urlsplit
from uuid import uuid4

from .telemetry import RedisREST

LIMIT = 12
HISTORY = 96
CHECK_TIMEOUT = 4
KEY = "pulse:{https-checks}"
HOSTNAME = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
PATH = re.compile(r"[A-Za-z0-9/._~!$&'()*+,;=:@%\-]*")
CHECK_ID = re.compile(r"[a-f0-9]{24}")
ADD = """
if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 1 then return 'duplicate' end
if redis.call('HLEN', KEYS[1]) >= tonumber(ARGV[3]) then return 'limit' end
redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
return 'created'
"""
CLAIM = """
if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
if not redis.call('SET', KEYS[2], ARGV[3], 'NX', 'EX', 60) then return 0 end
return 1
"""
SAVE = """
if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
if redis.call('GET', KEYS[3]) ~= ARGV[3] then return 0 end
redis.call('LPUSH', KEYS[2], ARGV[4])
redis.call('LTRIM', KEYS[2], 0, tonumber(ARGV[5])-1)
return 1
"""
REMOVE = """
if redis.call('HDEL', KEYS[1], ARGV[1]) == 0 then return 0 end
redis.call('DEL', KEYS[2], KEYS[3])
return 1
"""
READ_HISTORY = """
local histories = {}
for index, key in ipairs(KEYS) do
    histories[index] = redis.call('LRANGE', key, 0, tonumber(ARGV[1])-1)
end
return histories
"""


class CheckError(ValueError):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def target_url(value):
    if (not isinstance(value, str) or not 1 <= len(value) <= 512 or not value.isascii()
            or any(ord(char) <= 32 or ord(char) == 127 for char in value)):
        raise CheckError("Enter a valid public HTTPS URL.")
    try:
        target = urlsplit(value)
        host = target.hostname or ""
        valid = (target.scheme == "https" and not target.username and not target.password
                 and "@" not in target.netloc and target.port in {None, 443}
                 and len(host) <= 253 and HOSTNAME.fullmatch(host)
                 and not host.rsplit(".", 1)[-1].isdigit()
                 and "?" not in value and "#" not in value and PATH.fullmatch(target.path))
    except ValueError:
        valid = False
    if not valid:
        raise CheckError("Use a public HTTPS hostname on port 443, with an optional path and no query or credentials.")
    return f"https://{host}{target.path or '/'}"


def public_ipv4(host):
    addresses = socket.getaddrinfo(host, 443, socket.AF_INET, socket.SOCK_STREAM)
    ips = [ip_address(entry[4][0]) for entry in addresses]
    if not ips or any(not ip.is_global or ip.is_multicast or ip.is_reserved for ip in ips):
        raise CheckError("The hostname must resolve only to public IPv4 addresses.")
    return str(ips[0])


class PinnedHTTPSConnection(HTTPSConnection):
    def __init__(self, host, address):
        super().__init__(host, port=443, timeout=CHECK_TIMEOUT)
        self.address = address

    def connect(self):
        with_socket = socket.create_connection((self.address, self.port), self.timeout)
        try:
            self.sock = self._context.wrap_socket(with_socket, server_hostname=self.host)
        except OSError:
            with_socket.close()
            raise


def probe(url):
    target = urlsplit(url)
    started = datetime.now(timezone.utc).isoformat()
    start = monotonic()
    http_status = None
    error = None
    try:
        address = public_ipv4(target.hostname)
        connection = PinnedHTTPSConnection(target.hostname, address)
        try:
            connection.request("GET", target.path, headers={"User-Agent": "Pulse-Health-Check/1.0",
                                                            "Connection": "close"})
            http_status = connection.getresponse().status
        finally:
            connection.close()
        if not 200 <= http_status < 300:
            error = f"HTTP {http_status}"
    except CheckError:
        error = "Destination is not a public IPv4 host."
    except socket.gaierror:
        error = "DNS lookup failed."
    except (TimeoutError, socket.timeout):
        error = "HTTPS check timed out."
    except ssl.SSLError:
        error = "TLS verification or handshake failed."
    except (OSError, HTTPException):
        error = "HTTPS connection failed."
    return {"at": started, "ok": error is None, "status": http_status,
            "latency_ms": round((monotonic() - start) * 1000), "error": error}


def sample_state(samples):
    if not samples:
        return "pending"
    return "healthy" if samples[-1]["ok"] else "failing"


class HostedChecks:
    def __init__(self, redis, token, cron_secret=None, run_probe=probe):
        self.redis = redis
        self.token = token
        self.cron_secret = cron_secret
        self.run_probe = run_probe

    @classmethod
    def from_environment(cls):
        redis = RedisREST.from_environment()
        token = os.getenv("PULSE_MONITOR_TOKEN", "")
        cron = os.getenv("CRON_SECRET", "")
        if redis and len(token) >= 16 and token != cron:
            return cls(redis, token, cron)
        return None

    def authorized(self, header, scheduled=False):
        token = self.cron_secret if scheduled else self.token
        return bool(token) and compare_digest((header or "").encode(), f"Bearer {token}".encode())

    @staticmethod
    def history_key(check_id):
        return f"{KEY}:history:{check_id}"

    def list(self):
        records = [json.loads(value) for value in self.redis.command("HVALS", KEY)]
        histories = self.redis.command("EVAL", READ_HISTORY, len(records),
                                      *(self.history_key(item["id"]) for item in records), HISTORY) if records else []
        checks = []
        for record, history in zip(records, histories):
            samples = [json.loads(sample) for sample in reversed(history)]
            checks.append({"id": record["id"], "name": record["name"], "url": record["url"],
                           "samples": samples, "state": sample_state(samples)})
        return {"checks": sorted(checks, key=lambda item: (item["name"].lower(), item["id"])),
                "scheduled": bool(self.cron_secret), "history_limit": HISTORY}

    def add(self, name, url):
        url = target_url(url)
        if name is not None and (not isinstance(name, str) or len(name.strip()) > 70
                                 or any(ord(char) < 32 for char in name)):
            raise CheckError("Use a display name of at most 70 characters.")
        check_id = sha256(url.encode()).hexdigest()[:24]
        record = {"id": check_id, "name": (name or "").strip() or urlsplit(url).hostname,
                  "url": url, "version": uuid4().hex}
        created = self.redis.command("EVAL", ADD, 1, KEY, check_id, json.dumps(record), LIMIT)
        if created == "duplicate":
            raise CheckError("This HTTPS endpoint is already monitored.", 409)
        if created == "limit":
            raise CheckError(f"This workspace supports up to {LIMIT} checks.", 409)
        return check_id

    def check(self, check_id):
        if not isinstance(check_id, str) or not CHECK_ID.fullmatch(check_id):
            raise CheckError("Invalid check ID.")
        raw = self.redis.command("HGET", KEY, check_id)
        if raw is None:
            raise CheckError("Check no longer exists.", 404)
        lease = f"{KEY}:lease:{check_id}"
        lease_token = uuid4().hex
        if not self.redis.command("EVAL", CLAIM, 2, KEY, lease, check_id, raw, lease_token):
            raise CheckError("This endpoint was just checked. Wait one minute between checks.", 429)
        result = self.run_probe(json.loads(raw)["url"])
        saved = self.redis.command("EVAL", SAVE, 3, KEY, self.history_key(check_id), lease,
                                   check_id, raw, lease_token, json.dumps(result), HISTORY)
        if not saved:
            raise CheckError("The check changed while the request was running.", 409)
        return result

    def remove(self, check_id):
        if not isinstance(check_id, str) or not CHECK_ID.fullmatch(check_id):
            raise CheckError("Invalid check ID.")
        if not self.redis.command("EVAL", REMOVE, 3, KEY, self.history_key(check_id), f"{KEY}:lease:{check_id}", check_id):
            raise CheckError("Check no longer exists.", 404)

    def run_batch(self):
        def check_one(check_id):
            try:
                self.check(check_id)
                return True
            except CheckError as error:
                if error.status in {404, 409, 429}:
                    return False
                raise

        ids = self.redis.command("HKEYS", KEY)
        with ThreadPoolExecutor(max_workers=4) as pool:
            return {"checked": sum(pool.map(check_one, ids)), "configured": len(ids)}



---

Now the full documentation:

---

## Pulse

**A concurrent TCP health-check daemon with predictive scoring, live terminal dashboard, and alert streaming**

---

### Overview

Pulse is a lightweight, self-contained service health monitor written in Java. Given a list of TCP endpoints, it probes all of them concurrently on a fixed schedule, tracks their health history, and computes a real-time **Pulse Score** — a 0–100 predictive health index derived from reliability, latency trend, and stability. It surfaces this data through two interfaces simultaneously: a live-updating terminal dashboard and a TCP event stream that any program can subscribe to.

There are no external dependencies, no infrastructure setup, and no configuration beyond a plain text file. You run one command and immediately have a live, predictive view of your service mesh.

---

### Motivation

Observability tools like Prometheus and Datadog tell you whether a service is currently up or down. They do not tell you whether a service is trending toward failure. A service that is technically UP but whose latency has been climbing for three probe cycles and whose reliability has dropped from 100% to 80% is not healthy — it is failing slowly, and no lightweight tool surfaces that signal before the outage happens.

Pulse fills that gap. The Pulse Score aggregates reliability, latency trajectory, and behavioral stability into a single number that moves before status changes. A score dropping from 95 to 71 is a warning. A score below 40 is a prediction. This gives operators time to act rather than react.

---

### Features

**Probing**
- Concurrent probing of N endpoints via a fixed thread pool — all endpoints probed simultaneously regardless of individual timeouts
- Configurable probe interval (default 5s) and connection timeout (default 3s)
- Probe history maintained per endpoint as a sliding window of the last 10 results

**Pulse Score**
- Per-endpoint score from 0–100 computed after every probe cycle
- Three weighted components: reliability (50%), latency health (30%), stability (20%)
- Trend indicator comparing current score to previous: `▲` improving, `▼` degrading, `—` stable
- Score drop events emitted when score falls more than 10 points in one cycle
- Score tier classification: Healthy (95–100), Watch (70–94), At Risk (40–69), Critical (0–39)

**Alerting**
- Three-tier alert classification: `DEGRADED` (latency above threshold), `DOWN` (single failure), `CRITICAL` (three or more consecutive failures)
- `RECOVERY` events when a previously degraded or down endpoint returns to healthy
- `SCORE_DROP` events when the Pulse Score falls more than 10 points in a single cycle
- Per-endpoint uptime percentage tracked across the lifetime of the process

**Dashboard**
- Live terminal dashboard that redraws in place every second using ANSI escape codes — no flicker, no scrolling
- Color-coded status rows: green for UP, yellow for DEGRADED / Watch score, red for DOWN / CRITICAL / At Risk or Critical score
- ASCII latency bar scaled to a configurable maximum latency
- Pulse Score column with trend indicator per endpoint
- Recent alert log at the bottom showing the last 5 events with timestamps

**Subscriber stream**
- TCP subscriber server on a configurable port — any number of clients connect via `nc` or programmatically
- Newline-delimited JSON event stream: alert events and score events both streamed
- Dead subscriber detection and automatic cleanup
- No subscriber can block or slow the probe pipeline

---

### Pulse Score — how it works

The score is computed after every probe cycle from the last 10 `ProbeResult` entries in the endpoint's history:

**Reliability (50% weight)**
```
reliability = (successful probes in window / window size) × 100
```

**Latency health (30% weight)**
```
baseline = configurable threshold (default 200ms)
avg_latency = mean of latencyMs across successful probes in window
latency_health = max(0, 100 - ((avg_latency / baseline) × 100))
```
A service averaging exactly at threshold scores 50. Well below threshold scores near 100. Above threshold scores toward 0.

**Stability (20% weight)**
```
transitions = number of status changes in window (UP→DOWN, DOWN→UP, etc.)
stability = max(0, 100 - (transitions × 20))
```
Zero transitions scores 100. Five or more transitions scores 0. A flapping service is treated as unhealthy even if it is currently UP.

**Final score**
```
score = (reliability × 0.5) + (latency_health × 0.3) + (stability × 0.2)
```

All arithmetic on a `LinkedList<ProbeResult>` capped at 10 entries. No library needed.

---

### Architecture

```
Probe Pool  ──▶  Raw Queue  ──▶  Alert Engine  ──▶  Alert Queue  ──▶  Broadcaster  ──▶  TCP Subscribers
                                      │
                                      ▼
                                 State Map  ──▶  Dashboard
```

**Probe Pool** — a `ScheduledExecutorService` with one thread per endpoint. Each thread attempts a TCP connection on the configured interval, measures round-trip latency, and puts a `ProbeResult` into the raw queue.

**Alert Engine** — a single thread that consumes `ProbeResult` objects from the raw queue, updates per-endpoint state and history, computes the Pulse Score, applies alert and score-drop rules, and emits `AlertEvent` objects into the alert queue.

**Dashboard** — a scheduled thread that wakes every second, reads the shared state map, and redraws the terminal in place.

**Broadcaster** — a single thread that consumes `AlertEvent` objects from the alert queue, serializes them to JSON, and writes to every connected subscriber. Dead connections detected via `PrintWriter.checkError()` and removed.

**Subscriber Server** — a dedicated thread running a `ServerSocket` that accepts incoming TCP connections and adds each client's `PrintWriter` to the shared subscriber list.

---

### Data model

```
ProbeResult    — host, port, latencyMs, reachable, timestamp

EndpointState  — host, port, currentStatus, latencyMs,
                 consecutiveDownCount, totalProbes, successfulProbes,
                 history (LinkedList capped at 10),
                 pulseScore (0–100), prevPulseScore,
                 lastChange

AlertEvent     — host, type, message, score (nullable), trend (nullable), timestamp

AlertType      — UP | DOWN | CRITICAL | DEGRADED | RECOVERY | SCORE_DROP
```

---

### Concurrency model

| Shared structure | Writer(s) | Reader(s) | Mechanism |
|---|---|---|---|
| Raw queue | Probe threads | Alert Engine | `LinkedBlockingQueue` |
| Alert queue | Alert Engine | Broadcaster | `LinkedBlockingQueue` |
| State map | Alert Engine | Dashboard | `ConcurrentHashMap` |
| Subscriber list | Subscriber Server, Broadcaster | Broadcaster | `CopyOnWriteArrayList` |

The Alert Engine is the sole writer to `EndpointState` objects, eliminating the need for locks on individual state fields.

---

### Configuration

```
# config.txt
# host:port, one per line
# lines starting with # are ignored

probe_interval_seconds=5
latency_threshold_ms=200
subscriber_port=9000
connection_timeout_ms=3000

api.example.com:443
db.example.com:5432
auth.example.com:8080
cache.example.com:6379
```

---

### Usage

```bash
javac -d out src/**/*.java
java -cp out Main config.txt
```

```bash
# subscribe to the live event stream
nc localhost 9000
```

---

### Alert event format

```json
{"host":"auth.example.com","type":"CRITICAL","message":"DOWN 3 consecutive times","score":31,"trend":"DOWN","ts":"2026-04-07T14:32:01Z"}
{"host":"api.example.com","type":"SCORE_DROP","message":"Score dropped 94 → 83","score":83,"trend":"DOWN","ts":"2026-04-07T14:32:06Z"}
{"host":"auth.example.com","type":"RECOVERY","message":"UP after 4m 12s","score":61,"trend":"UP","ts":"2026-04-07T14:36:13Z"}
```

---

### Project structure

```
Pulse/
├── src/
│   ├── Main.java
│   ├── Prober.java
│   ├── AlertEngine.java
│   ├── ScoreEngine.java
│   ├── Dashboard.java
│   ├── Broadcaster.java
│   ├── SubscriberServer.java
│   ├── ProbeResult.java
│   ├── EndpointState.java
│   └── AlertEvent.java
├── test/
│   ├── ProberTest.java
│   ├── AlertEngineTest.java
│   ├── ScoreEngineTest.java
│   └── BroadcasterTest.java
├── config.txt
└── README.md
```

---

### What this demonstrates

Pulse exercises four distinct concurrency patterns — thread pool fan-out, producer-consumer pipelines, lock-free shared state with concurrent collections, and concurrent iteration with `CopyOnWriteArrayList` — alongside the full TCP client-server lifecycle. The Pulse Score adds a novel predictive layer computed entirely from a sliding window of probe history, demonstrating that meaningful signal can be extracted from raw telemetry data without external libraries or ML infrastructure. Every component is independently testable and the system is designed so that no single slow subscriber or unreachable endpoint can block or degrade any other part of the pipeline.
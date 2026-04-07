# Pulse — System Specification

## 1. Purpose

Pulse is a concurrent TCP health-check daemon. It probes a configured
list of endpoints on a fixed schedule, computes a predictive health
score per endpoint from probe history, renders a live terminal
dashboard, and streams structured alert events to TCP subscribers.

## 2. System boundaries

Input:
  - config.txt at startup (endpoints + configuration parameters)
  - TCP connections from subscribers at runtime

Output:
  - Terminal dashboard (redrawn every 1 second)
  - Newline-delimited JSON events to each connected TCP subscriber

The program runs until killed. It has no graceful shutdown command.

## 3. Configuration

config.txt format:

  probe_interval_seconds=5
  latency_threshold_ms=200
  subscriber_port=9000
  connection_timeout_ms=3000

  api.example.com:443
  db.example.com:5432

Rules:
  - Lines starting with # are ignored
  - Blank lines are ignored
  - Key=value lines are parsed as configuration parameters
  - host:port lines are parsed as endpoints
  - Malformed lines are logged as warnings and skipped
  - At least one valid endpoint must exist or the program exits with
    a clear error message

## 4. Data model

### ProbeResult
Immutable. Produced by Prober. Consumed by AlertEngine.

  host        String   — hostname or IP. Never null.
  port        int      — 1 to 65535.
  latencyMs   long     — measured round-trip in ms. Exactly -1 if unreachable.
  reachable   boolean  — true if TCP connection succeeded.
  timestamp   Instant  — when probe executed. Never null.

Invariants:
  reachable=true  implies latencyMs >= 0
  reachable=false implies latencyMs == -1

### AlertEvent
Immutable. Produced by AlertEngine. Consumed by Broadcaster and Dashboard.

  host       String     — the endpoint this event concerns. Never null.
  type       AlertType  — one of: UP, DOWN, CRITICAL, DEGRADED, RECOVERY, SCORE_DROP
  message    String     — human-readable description. Never null.
  score      int        — Pulse Score at time of event. 0 to 100.
  trend      Trend      — one of: UP, DOWN, STABLE
  timestamp  Instant    — when event was generated. Never null.

### EndpointState
Mutable. Created by AlertEngine on first probe. Written only by
AlertEngine. Read by Dashboard.

  host                 String            — never null, never changes after creation
  port                 int               — never changes after creation
  currentStatus        Status            — UP, DOWN, DEGRADED, CRITICAL
  latencyMs            long              — most recent successful latency. -1 if never succeeded.
  consecutiveDownCount int               — resets to 0 on any successful probe. Never negative.
  totalProbes          int               — increments on every probe. Never decreases.
  successfulProbes     int               — increments on reachable=true. Never exceeds totalProbes.
  history              LinkedList        — capped at 10. Oldest entry removed when full.
  pulseScore           int               — 0 to 100. Recomputed after every probe.
  prevPulseScore       int               — pulseScore from previous cycle.
  lastChange           Instant           — timestamp of most recent status transition. Null if never changed.

Invariants:
  successfulProbes <= totalProbes
  history.size() <= 10
  consecutiveDownCount >= 0
  pulseScore in [0, 100]

## 5. Component specifications

### Prober
Responsibility: attempt one TCP connection to one endpoint, measure
latency, return a ProbeResult.

probe(host, port) → ProbeResult
  - Records start time
  - Creates a Socket
  - Calls socket.connect(new InetSocketAddress(host, port), timeout)
  - On success: latencyMs = now - start, reachable = true
  - On any exception (timeout, refused, unreachable): latencyMs = -1, reachable = false
  - Always closes socket in finally block
  - Never throws — all exceptions caught internally

### ScoreEngine
Responsibility: compute the Pulse Score from an EndpointState's history.

computeScore(EndpointState state) → int
  - Returns 0 if history is empty
  - Computes reliability = (successful in window / window size) * 100
  - Computes latency_health = max(0, 100 - ((avg_latency / threshold) * 100))
    where avg_latency is the mean of latencyMs across reachable=true entries only
    and threshold is latency_threshold_ms from config
    latency_health = 100 if no successful probes exist in window (avoid division)
  - Computes stability:
      count status transitions in history (each UP→DOWN or DOWN→UP is one transition)
      stability = max(0, 100 - (transitions * 20))
  - Returns round((reliability * 0.5) + (latency_health * 0.3) + (stability * 0.2))
  - Return value is always in [0, 100]

### AlertEngine
Responsibility: consume ProbeResults, update EndpointState, apply alert
rules, emit AlertEvents.

Runs on a single dedicated thread.
Reads from: rawQueue (BlockingQueue<ProbeResult>)
Writes to:  state (ConcurrentHashMap<String, EndpointState>)
            alertQueue (BlockingQueue<AlertEvent>)

Processing loop (runs forever until thread interrupted):
  1. take() from rawQueue — blocks until available
  2. look up or create EndpointState for host:port
  3. add ProbeResult to history, trim if > 10
  4. increment totalProbes
  5. if reachable:
       increment successfulProbes
       update latencyMs
       reset consecutiveDownCount to 0
       if latencyMs > threshold AND currentStatus != DEGRADED:
         set currentStatus = DEGRADED
         emit DEGRADED event
       else if currentStatus was DOWN or CRITICAL or DEGRADED:
         emit RECOVERY event
         set currentStatus = UP
       else:
         set currentStatus = UP
  6. if not reachable:
       increment consecutiveDownCount
       if consecutiveDownCount >= 3 AND currentStatus != CRITICAL:
         set currentStatus = CRITICAL
         emit CRITICAL event
       else if currentStatus != CRITICAL:
         set currentStatus = DOWN
         emit DOWN event
  7. compute new pulseScore via ScoreEngine
  8. if pulseScore < prevPulseScore - 10:
       emit SCORE_DROP event
  9. update prevPulseScore

Alert events are only emitted on status transitions, not on every probe.
Exception: SCORE_DROP emits whenever the condition is met.

### Dashboard
Responsibility: read state map and render terminal UI every 1 second.

Runs on a ScheduledExecutorService, period = 1 second.
Reads from: state (ConcurrentHashMap) — never writes
Reads from: recentAlerts (LinkedList<AlertEvent> capped at 5) — maintained
            by Dashboard itself, populated by watching alertQueue

Render sequence:
  1. print \033[H  (cursor home — no flicker)
  2. print header: "PULSE  —  N endpoints  —  last check HH:MM:SS"
  3. print blank line
  4. for each EndpointState in state.values():
       print color code based on currentStatus
       print host, status, latency bar, latencyMs, uptime%, score, trend indicator
       print \033[0m (reset color)
  5. print blank line
  6. print "recent alerts" header
  7. print last 5 AlertEvents from recentAlerts

Latency bar: 10 chars wide. Each filled char represents
(latency_threshold_ms / 10) ms. Capped at 10 filled chars.
Example: threshold=200ms, latency=80ms → 4 filled chars → ████░░░░░░

Uptime: (successfulProbes / totalProbes) * 100, formatted to 1 decimal place.

### Broadcaster
Responsibility: consume AlertEvents and write JSON to all subscribers.

Runs on a single dedicated thread.
Reads from:  alertQueue (BlockingQueue<AlertEvent>)
Reads/writes: subscribers (CopyOnWriteArrayList<PrintWriter>)

Processing loop:
  1. take() from alertQueue
  2. serialize AlertEvent to JSON string
  3. iterate subscribers
  4. call println(json) on each PrintWriter
  5. call checkError() — if true, connection is dead, add to removal list
  6. after iteration, removeAll(dead) from subscribers

JSON format:
  {"host":"...","type":"...","message":"...","score":N,"trend":"...","ts":"..."}

### SubscriberServer
Responsibility: accept TCP connections and register subscribers.

Runs on a single dedicated thread.
Writes to: subscribers (CopyOnWriteArrayList<PrintWriter>)

  1. create ServerSocket on configured port
  2. call setReuseAddress(true)
  3. loop forever:
       Socket client = serverSocket.accept()
       PrintWriter writer = new PrintWriter(client.getOutputStream(), true)
       subscribers.add(writer)
       log "subscriber connected: " + client.getInetAddress()

No per-client thread needed — Pulse never reads from subscribers.

### Main
Responsibility: parse config, construct shared data structures, start
all components in dependency order.

Startup sequence:
  1. parse config.txt — exit with error if not found or no valid endpoints
  2. construct shared structures:
       rawQueue    = new LinkedBlockingQueue<>()
       alertQueue  = new LinkedBlockingQueue<>()
       state       = new ConcurrentHashMap<>()
       subscribers = new CopyOnWriteArrayList<>()
  3. construct components, injecting shared structures via constructors
  4. start in this order:
       SubscriberServer  (must be ready before any events fire)
       AlertEngine       (must be ready before probes start)
       Broadcaster       (must be ready before AlertEngine emits)
       Dashboard         (can start any time)
       Probe Pool        (start last — this triggers all data flow)
  5. print "\033[2J" (clear screen once)
  6. block main thread (Thread.currentThread().join() or similar)

## 6. Concurrency model

Shared structure       Writers                    Readers          Mechanism
─────────────────────────────────────────────────────────────────────────────
rawQueue               Probe threads              AlertEngine      LinkedBlockingQueue
alertQueue             AlertEngine                Broadcaster      LinkedBlockingQueue
                                                  Dashboard
state                  AlertEngine                Dashboard        ConcurrentHashMap
subscribers            SubscriberServer           Broadcaster      CopyOnWriteArrayList
                       Broadcaster (removes)

AlertEngine is the sole writer to EndpointState fields.
No locks are needed on EndpointState itself.
ConcurrentHashMap guarantees safe concurrent reads from Dashboard.

## 7. Error handling

Condition                        Behavior
──────────────────────────────────────────────────────────────────────────
config.txt not found             print error, exit(1)
no valid endpoints in config     print error, exit(1)
malformed config line            log warning, skip line, continue
subscriber port already in use   print error, exit(1)
probe connection refused         ProbeResult(reachable=false)
probe timeout                    ProbeResult(reachable=false)
subscriber disconnects           checkError() detects it, removed next broadcast cycle
exception in probe thread        caught, logged, ProbeResult(reachable=false) produced

## 8. Constants and defaults

  PROBE_INTERVAL_SECONDS   = 5
  LATENCY_THRESHOLD_MS     = 200
  SUBSCRIBER_PORT          = 9000
  CONNECTION_TIMEOUT_MS    = 3000
  HISTORY_WINDOW_SIZE      = 10
  CRITICAL_THRESHOLD       = 3     (consecutive downs before CRITICAL)
  SCORE_DROP_THRESHOLD     = 10    (point drop to trigger SCORE_DROP event)
  RECENT_ALERTS_SIZE       = 5     (alerts shown in dashboard)
  DASHBOARD_REFRESH_MS     = 1000
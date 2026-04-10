
```markdown
# Pulse — System Specification

## 1. Purpose

Pulse is a concurrent, distributed TCP health-check daemon with
persistent storage, peer-to-peer mesh awareness, and deep
learning-based anomaly detection. Each Pulse node probes a configured
list of endpoints, persists all probe history to a local SQLite
database, participates in a peer TCP mesh for global health visibility,
computes a predictive Pulse Score from probe history, and runs a
trained autoencoder per endpoint to detect latency anomalies that
rule-based thresholds miss.

## 2. System boundaries

Input:
  - config.txt at startup
  - TCP connections from human subscribers at runtime
  - TCP connections from peer Pulse nodes at runtime

Output:
  - Terminal dashboard (redrawn every 1 second)
  - Newline-delimited JSON alert stream to TCP subscribers
  - pulse.db (SQLite database, written continuously)

## 3. Configuration

config.txt format:

  node_id=node-a
  probe_interval_seconds=5
  latency_threshold_ms=200
  subscriber_port=9000
  peer_port=9001
  connection_timeout_ms=3000
  db_path=pulse.db
  anomaly_threshold=0.7
  training_min_samples=50
  peers=192.168.1.10:9001,192.168.1.11:9001

  api.example.com:443
  db.example.com:5432
  auth.example.com:8080

Rules:
  - Lines starting with # are ignored
  - Blank lines are ignored
  - key=value lines are configuration
  - host:port lines are endpoints
  - peers is comma-separated peer addresses
  - node_id must be unique across the mesh
  - No peers = standalone mode

## 4. Database schema

### table: probe_results
Stores every probe attempt. Written by DatabaseWriter.
Read by AnomalyEngine (training) and Dashboard (historical stats).

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  host         TEXT    NOT NULL
  port         INTEGER NOT NULL
  latency_ms   INTEGER NOT NULL   -- -1 if unreachable
  reachable    INTEGER NOT NULL   -- 1 = true, 0 = false
  probed_at    TEXT    NOT NULL   -- ISO-8601 timestamp

  INDEX: (node_id, host, port, probed_at)

### table: alert_events
Stores every alert event emitted. Written by DatabaseWriter.
Read by Dashboard (historical alert log).

  id            INTEGER PRIMARY KEY AUTOINCREMENT
  node_id       TEXT    NOT NULL
  host          TEXT    NOT NULL
  alert_type    TEXT    NOT NULL
  message       TEXT    NOT NULL
  score         INTEGER NOT NULL
  anomaly_score REAL    NOT NULL
  trend         TEXT    NOT NULL
  emitted_at    TEXT    NOT NULL

  INDEX: (host, emitted_at)

### table: autoencoder_weights
Stores trained autoencoder weights per endpoint.
Written by AnomalyEngine after training.
Read by AnomalyEngine at startup and after retraining.

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  host         TEXT    NOT NULL
  port         INTEGER NOT NULL
  weights_json TEXT    NOT NULL   -- JSON-serialized weight matrices
  trained_at   TEXT    NOT NULL
  sample_count INTEGER NOT NULL

  UNIQUE (node_id, host, port)

### table: node_sessions
Stores when this node started and last checkpointed.
Written by Main at startup and on a 60-second schedule.

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  started_at   TEXT    NOT NULL
  last_seen_at TEXT    NOT NULL

## 5. Data model

### ProbeResult
Immutable. Produced by Prober. Consumed by AlertEngine
and DatabaseWriter.

  nodeId      String
  host        String
  port        int
  latencyMs   long     -- -1 if unreachable
  reachable   boolean
  timestamp   Instant

Invariants:
  reachable=true  implies latencyMs >= 0
  reachable=false implies latencyMs == -1

### AlertEvent
Immutable. Produced by AlertEngine. Consumed by Broadcaster,
Dashboard, and DatabaseWriter.

  nodeId        String
  host          String
  type          AlertType
  message       String
  score         int        -- 0 to 100
  anomalyScore  double     -- 0.0 to 1.0
  trend         Trend
  timestamp     Instant

AlertType: UP | DOWN | CRITICAL | DEGRADED | RECOVERY |
           SCORE_DROP | ANOMALY | SPLIT_BRAIN |
           NODE_WARN | NODE_LOST

### EndpointState
Mutable. Written only by AlertEngine. Read by Dashboard
and QuorumEngine.

  nodeId               String
  host                 String
  port                 int
  currentStatus        Status
  latencyMs            long
  consecutiveDownCount int
  totalProbes          int
  successfulProbes     int
  history              LinkedList<ProbeResult>  -- capped at 10
  pulseScore           int
  prevPulseScore       int
  anomalyScore         double
  lastChange           Instant

Invariants:
  successfulProbes <= totalProbes
  history.size() <= 10
  consecutiveDownCount >= 0
  pulseScore in [0, 100]
  anomalyScore in [0.0, 1.0]

### NodeState
Mutable. Written by PeerManager. Read by Dashboard
and QuorumEngine.

  nodeId        String
  address       String
  status        NodeStatus   -- CONNECTED | DEGRADED | LOST
  lastHeartbeat Instant
  rttMs         long

### QuorumResult
Immutable. Produced by QuorumEngine.

  host        String
  port        int
  totalNodes  int
  upVotes     int
  downVotes   int
  verdict     Verdict  -- HEALTHY | DEGRADED | CRITICAL | SPLIT_BRAIN
  timestamp   Instant

Invariants:
  upVotes + downVotes == totalNodes

### AnomalyModel
Mutable. One per endpoint. Owned by AnomalyEngine.

  host          String
  port          int
  inputWeights  double[][]   -- [hiddenSize][inputSize]
  outputWeights double[][]   -- [inputSize][hiddenSize]
  inputBias     double[]     -- [hiddenSize]
  outputBias    double[]     -- [inputSize]
  trained       boolean
  sampleCount   int

  inputSize  = AUTOENCODER_INPUT_SIZE  (10)
  hiddenSize = AUTOENCODER_HIDDEN_SIZE (4)

### PeerMessage
Immutable. Sent and received over peer TCP connections.

  type       MessageType  -- HELLO | HEARTBEAT | PROBE_RESULT | ALERT_EVENT
  senderId   String
  payload    String       -- JSON body
  timestamp  Instant

## 6. Component specifications

### pulse.service.Prober
Responsibility: attempt one TCP connection to one endpoint,
measure latency, return a ProbeResult. Never throws.

  probe(host, port) → ProbeResult
    - record startTime = System.currentTimeMillis()
    - new Socket(), socket.connect(new InetSocketAddress(host, port), timeout)
    - success: latencyMs = now - start, reachable = true
    - any exception: latencyMs = -1, reachable = false
    - always close socket in finally block

### pulse.service.ScoreEngine
Responsibility: compute Pulse Score from EndpointState history.
Pure arithmetic. No I/O. No threads.

  computeScore(EndpointState state, int latencyThreshold) → int
    - returns 0 if history empty
    - reliability    = (successful in window / window size) * 100
    - latency_health = max(0, 100 - ((avg_latency / threshold) * 100))
                       avg_latency = mean latencyMs of reachable entries
                       returns 100 if no reachable entries in window
    - transitions    = status changes in history
    - stability      = max(0, 100 - (transitions * 20))
    - score = round((reliability*0.5) + (latency_health*0.3) + (stability*0.2))
    - always returns value in [0, 100]

### pulse.service.AnomalyEngine
Responsibility: train a per-endpoint autoencoder on stored latency
history, run inference on each new probe, produce an anomaly score.

Runs on a single dedicated thread.
Reads from:  anomalyQueue (BlockingQueue<ProbeResult>)
             DatabaseWriter.loadLatencyHistory() at startup and retrain
Writes to:   anomalyScores (ConcurrentHashMap<String, Double>)
             DatabaseWriter.saveWeights() after training

Autoencoder architecture:
  Input:  window of AUTOENCODER_INPUT_SIZE (10) normalized latency values
  Hidden: AUTOENCODER_HIDDEN_SIZE (4) neurons, ReLU activation
  Output: AUTOENCODER_INPUT_SIZE (10) neurons, linear activation
  Loss:   mean squared error between input and reconstruction
  Training: stochastic gradient descent, one sample at a time

  start()
    - for each configured endpoint:
        load saved weights from database
        if weights exist: restore AnomalyModel, trained=true
        else: initialize with small random weights

  processingLoop()
    - take() from anomalyQueue
    - look up AnomalyModel for host:port
    - if sampleCount < TRAINING_MIN_SAMPLES:
        record sample, increment sampleCount
        set anomalyScore = 0.0
        if sampleCount just reached TRAINING_MIN_SAMPLES:
          call trainModel()
    - else:
        reconstructionError = MSE(forward(input), input)
        anomalyScore = sigmoid(reconstructionError * ANOMALY_SCALE)
        put into anomalyScores map
        if sampleCount % RETRAIN_INTERVAL == 0:
          call trainModel()

  trainModel(AnomalyModel model)
    - load last 200 latency values from database
    - normalize: value / latency_threshold_ms, clamp to [0, 2]
    - build sliding windows of size 10
    - SGD for TRAINING_EPOCHS passes:
        forward:  hidden = relu(inputWeights * input + inputBias)
                  output = outputWeights * hidden + outputBias
        loss:     MSE(output, input)
        backward: gradients via chain rule
        update:   w = w - LEARNING_RATE * gradient
    - save weights to database
    - set model.trained = true

  normalize(latencyMs, threshold) → double
    - if latencyMs == -1: return 2.0
    - return min(2.0, latencyMs / (double) threshold)

  sigmoid(x) → double
    - return 1.0 / (1.0 + Math.exp(-x))

  relu(x) → double
    - return Math.max(0.0, x)

  MSE(double[] output, double[] input) → double
    - mean of (output[i] - input[i])^2 across all i

### pulse.service.AlertEngine
Responsibility: consume ProbeResults, update EndpointState,
read anomaly scores, apply all alert rules, emit AlertEvents.

Runs on a single dedicated thread.
Reads from:  rawQueue (BlockingQueue<ProbeResult>)
             anomalyScores (ConcurrentHashMap<String, Double>)
Writes to:   state (ConcurrentHashMap<String, EndpointState>)
             alertQueue (BlockingQueue<AlertEvent>)
             anomalyQueue (BlockingQueue<ProbeResult>)
             dbQueue (BlockingQueue<Object>)

State map key: nodeId + ":" + host + ":" + port

Processing loop:
  1.  take() from rawQueue
  2.  put copy into anomalyQueue
  3.  put copy into dbQueue
  4.  look up or create EndpointState for nodeId:host:port
  5.  add ProbeResult to history, trim if > 10
  6.  increment totalProbes
  7.  if reachable:
        increment successfulProbes
        update latencyMs
        reset consecutiveDownCount to 0
        if latencyMs > threshold AND status != DEGRADED:
          set status = DEGRADED, emit DEGRADED
        else if status was DOWN, CRITICAL, or DEGRADED:
          emit RECOVERY, set status = UP
        else:
          set status = UP
  8.  if not reachable:
        increment consecutiveDownCount
        if consecutiveDownCount >= 3 AND status != CRITICAL:
          set status = CRITICAL, emit CRITICAL
        else if status != CRITICAL:
          set status = DOWN, emit DOWN
  9.  compute pulseScore via ScoreEngine
  10. if pulseScore < prevPulseScore - SCORE_DROP_THRESHOLD:
        emit SCORE_DROP
  11. update prevPulseScore
  12. read anomalyScore from anomalyScores (default 0.0 if absent)
  13. update state.anomalyScore
  14. if anomalyScore > anomaly_threshold AND model.trained:
        emit ANOMALY
  15. trigger QuorumEngine.evaluate(host, port)

Status-change alerts emit on transitions only, not every probe.
ANOMALY emits whenever threshold exceeded and model is trained.
All AlertEvents carry current anomalyScore at time of emission.

### pulse.service.QuorumEngine
Responsibility: compute cross-node consensus per endpoint.
Called directly by AlertEngine on the AlertEngine thread.

  evaluate(host, port) → QuorumResult
    - collect all EndpointState entries matching host:port
      across all nodeIds in the state map
    - upVotes   = count where status is UP or DEGRADED
    - downVotes = count where status is DOWN or CRITICAL
    - if upVotes > 0 AND downVotes > 0:
        verdict = SPLIT_BRAIN
        emit SPLIT_BRAIN if not already in that state for this endpoint
    - else if downVotes > totalNodes / 2: verdict = CRITICAL
    - else if downVotes > 0:             verdict = DEGRADED
    - else:                              verdict = HEALTHY
    - return QuorumResult

### pulse.service.PeerManager
Responsibility: maintain outbound TCP mesh connections, send
local events to peers, receive remote ProbeResults.

Threads:
  - one sender thread per peer
  - one receiver thread per peer
  - one heartbeat thread (global)
  - one watchdog thread (global)

Writes to:  rawQueue, nodeStates
Reads from: alertQueue snapshot

  connectToPeer(address)
    - TCP connect, send HELLO, start receiver thread
    - on failure: retry every PEER_RECONNECT_INTERVAL_MS

  sendToPeer(nodeId, message)
    - println(json) to peer PrintWriter
    - on checkError(): mark DEGRADED, reconnect

  receiveFromPeer(nodeId)
    - readLine() loop, null = EOF = mark LOST, reconnect
    - PROBE_RESULT → deserialize, put into rawQueue
    - HEARTBEAT    → update lastHeartbeat, compute RTT
    - ALERT_EVENT  → log only (no re-emit, prevents loops)

  heartbeatLoop
    - every HEARTBEAT_INTERVAL_MS: HEARTBEAT to all CONNECTED peers

  watchdogLoop
    - every 5s: check all NodeStates
    - > NODE_DEGRADED_TIMEOUT_MS → DEGRADED, emit NODE_WARN
    - > NODE_LOST_TIMEOUT_MS     → LOST, emit NODE_LOST

### pulse.network.DatabaseWriter
Responsibility: persist ProbeResults and AlertEvents to SQLite.
Sole owner of the JDBC connection.

Runs on a single dedicated thread.
Reads from: dbQueue (BlockingQueue<Object>)

  initSchema()
    - CREATE TABLE IF NOT EXISTS for all four tables
    - CREATE INDEX IF NOT EXISTS for indexed columns

  processing loop
    - take() from dbQueue
    - instanceof ProbeResult → insertProbeResult()
    - instanceof AlertEvent  → insertAlertEvent()

  insertProbeResult(ProbeResult r)
    - PreparedStatement INSERT into probe_results
    - all fields bound by position, never string-concatenated

  insertAlertEvent(AlertEvent e)
    - PreparedStatement INSERT into alert_events

  loadLatencyHistory(nodeId, host, port, limit) → List<Long>
    - SELECT latency_ms WHERE reachable=1 ORDER BY probed_at DESC LIMIT ?
    - returns latencyMs values newest first

  loadWeights(nodeId, host, port) → Optional<AnomalyModel>
    - SELECT weights_json WHERE node_id=? AND host=? AND port=?
    - deserialize JSON to AnomalyModel
    - return empty if no trained model exists

  saveWeights(AnomalyModel model)
    - INSERT OR REPLACE INTO autoencoder_weights
    - serialize weight matrices to JSON

### pulse.network.Broadcaster
Responsibility: consume AlertEvents, write JSON to all
human subscribers.

Runs on a single dedicated thread.
Reads from:    alertQueue (BlockingQueue<AlertEvent>)
Reads/writes:  subscribers (CopyOnWriteArrayList<PrintWriter>)

  processing loop
    - take() from alertQueue
    - serialize to JSON via JsonFormatter
    - println() to each subscriber
    - checkError() → collect dead → removeAll(dead)

### pulse.network.SubscriberServer
Responsibility: accept inbound TCP connections from human subscribers.

Runs on a single dedicated thread.

  - ServerSocket on subscriber_port
  - setReuseAddress(true)
  - loop: accept() → new PrintWriter(autoFlush=true) → subscribers.add()

### pulse.network.PeerServer
Responsibility: accept inbound TCP connections from peer nodes.

Runs on a single dedicated thread.

  - ServerSocket on peer_port
  - setReuseAddress(true)
  - loop: accept() → readLine() HELLO → extract nodeId →
          register connection → start PeerManager receiver thread

### pulse.dashboard.Dashboard
Responsibility: render full global mesh state to terminal
every 1 second. Never writes to any shared structure.

Runs on a ScheduledExecutorService, period = 1 second.
Reads from: state, nodeStates, anomalyScores, recentAlerts

Render sequence:
  1. AnsiCodes.HOME
  2. header: "PULSE MESH  —  N nodes  —  node-id  —  HH:MM:SS"
  3. blank line
  4. endpoint table:
       one row per unique (host, port) across all nodes
       columns: ENDPOINT | per-node view | QUORUM | SCORE | ANOMALY | TREND
       N/A for nodes that do not probe that endpoint
  5. blank line
  6. node health section:
       per NodeState: id, status, last seen Ns ago, RTT
  7. blank line
  8. recent alerts (last 5)

Color codes:
  UP / HEALTHY      AnsiCodes.GREEN
  DEGRADED / Watch  AnsiCodes.YELLOW
  DOWN / CRITICAL   AnsiCodes.RED
  ANOMALY           AnsiCodes.MAGENTA
  LOST / SPLIT      AnsiCodes.MAGENTA
  reset             AnsiCodes.RESET

Latency bar: 10 chars, each = threshold/10 ms.
Uptime: (successfulProbes / totalProbes) * 100, 1 decimal place.
Anomaly column: "training" if model not trained, else 0.00–1.00.
               shown in magenta if score > anomaly_threshold.

### pulse.config.PulseConfig
Responsibility: parse config.txt into typed fields.
Read once at startup. Immutable after construction.

  fields:
    nodeId                  String
    probeIntervalSeconds    int
    latencyThresholdMs      int
    subscriberPort          int
    peerPort                int
    connectionTimeoutMs     int
    dbPath                  String
    anomalyThreshold        double
    trainingMinSamples      int
    peers                   List<String>
    endpoints               List<EndpointAddress>

  parse(path) → PulseConfig
    - read file line by line
    - skip blank lines and lines starting with #
    - key=value → parse as config parameter
    - host:port → parse as endpoint, add to endpoints list
    - unknown key → log warning, continue
    - missing required field → throw IllegalArgumentException
    - no valid endpoints → throw IllegalArgumentException

  EndpointAddress:
    host  String
    port  int

### pulse.util.AnsiCodes
Constants only. No instantiation.

  RESET   = "\033[0m"
  GREEN   = "\033[1;32m"
  YELLOW  = "\033[1;33m"
  RED     = "\033[1;31m"
  MAGENTA = "\033[1;35m"
  HOME    = "\033[H"
  CLEAR   = "\033[2J"

### pulse.util.JsonFormatter
Static methods only. No instantiation.
Formats model objects to JSON strings for output.

  format(AlertEvent)  → String
  format(ProbeResult) → String   -- for peer transmission
  format(PeerMessage) → String

### pulse.util.JsonParser
Static methods only. No instantiation.
Parses incoming JSON strings to model objects.

  parsePeerMessage(String json)  → PeerMessage
  parseProbeResult(String json)  → ProbeResult
  parseAlertEvent(String json)   → AlertEvent

### pulse.util.TimeUtils
Static methods only. No instantiation.

  formatTime(Instant)            → String   -- HH:MM:SS for dashboard
  formatIso(Instant)             → String   -- ISO-8601 for JSON
  secondsSince(Instant)          → long     -- for "last seen Ns ago"

### Main
Responsibility: parse config, initialize database, construct and
start all components in dependency order.

Startup sequence:
  1.  parse config.txt via PulseConfig — exit(1) on error
  2.  construct shared structures:
        rawQueue      = new LinkedBlockingQueue<>()
        alertQueue    = new LinkedBlockingQueue<>()
        anomalyQueue  = new LinkedBlockingQueue<>()
        dbQueue       = new LinkedBlockingQueue<>()
        state         = new ConcurrentHashMap<>()
        nodeStates    = new ConcurrentHashMap<>()
        anomalyScores = new ConcurrentHashMap<>()
        subscribers   = new CopyOnWriteArrayList<>()
  3.  start components in this order:
        DatabaseWriter     (must be ready before anything writes)
        PeerServer         (ready before peers connect)
        SubscriberServer   (ready before subscribers connect)
        AnomalyEngine      (loads saved weights, ready before probes)
        AlertEngine        (ready before probes start)
        Broadcaster        (ready before AlertEngine emits)
        PeerManager        (connect to configured peers)
        Dashboard          (any time)
        Probe Pool         (last — triggers all data flow)
  4.  insert node_sessions record via dbQueue
  5.  print AnsiCodes.CLEAR once
  6.  block main thread: Thread.currentThread().join()

## 7. Concurrency model

Shared structure   Writers                       Readers                     Mechanism
──────────────────────────────────────────────────────────────────────────────────────────
rawQueue           Probe threads, PeerManager    AlertEngine                 LinkedBlockingQueue
alertQueue         AlertEngine                   Broadcaster, Dashboard      LinkedBlockingQueue
anomalyQueue       AlertEngine                   AnomalyEngine               LinkedBlockingQueue
dbQueue            AlertEngine, Main             DatabaseWriter              LinkedBlockingQueue
state              AlertEngine                   Dashboard, QuorumEngine     ConcurrentHashMap
nodeStates         PeerManager watchdog          Dashboard, QuorumEngine     ConcurrentHashMap
anomalyScores      AnomalyEngine                 AlertEngine, Dashboard      ConcurrentHashMap
subscribers        SubscriberServer              Broadcaster                 CopyOnWriteArrayList
                   Broadcaster (removes)

AlertEngine is sole writer to EndpointState fields.
AnomalyEngine is sole writer to AnomalyModel fields.
PeerManager watchdog is sole writer to NodeState fields.
DatabaseWriter holds the sole JDBC connection.
No locks needed on individual state objects.

## 8. Peer-to-peer message protocol

All messages: newline-delimited JSON over TCP.

HELLO:
  {"type":"HELLO","senderId":"node-a","ts":"..."}

HEARTBEAT:
  {"type":"HEARTBEAT","senderId":"node-a","ts":"..."}

PROBE_RESULT:
  {"type":"PROBE_RESULT","senderId":"node-a",
   "payload":{"nodeId":"node-a","host":"api.example.com",
              "port":443,"latencyMs":42,"reachable":true,"ts":"..."}}

ALERT_EVENT:
  {"type":"ALERT_EVENT","senderId":"node-a",
   "payload":{"host":"...","type":"CRITICAL","message":"...",
              "score":31,"anomalyScore":0.82,"trend":"DEGRADING","ts":"..."}}

## 9. Subscriber event format

{"host":"auth.example.com","type":"CRITICAL",
 "message":"DOWN 3 consecutive times",
 "score":31,"anomalyScore":0.0,"trend":"DEGRADING",
 "ts":"2026-04-07T14:32:01Z"}

{"host":"api.example.com","type":"ANOMALY",
 "message":"reconstruction error 0.84 exceeds threshold 0.70",
 "score":88,"anomalyScore":0.84,"trend":"STABLE",
 "ts":"2026-04-07T14:33:14Z"}

{"host":"db.example.com","type":"SPLIT_BRAIN",
 "message":"reachable from node-a, node-c — unreachable from node-b",
 "score":67,"anomalyScore":0.12,"trend":"DEGRADING",
 "ts":"2026-04-07T14:34:02Z"}

## 10. Error handling

Condition                          Behavior
────────────────────────────────────────────────────────────────────────
config.txt not found               print error, exit(1)
no valid endpoints                 print error, exit(1)
malformed config line              log warning, skip, continue
subscriber port in use             print error, exit(1)
peer port in use                   print error, exit(1)
database file unwritable           print error, exit(1)
probe refused or timeout           ProbeResult(reachable=false)
peer connection refused            retry every PEER_RECONNECT_INTERVAL_MS
peer disconnects mid-session       mark LOST, reconnect, continue
subscriber disconnects             checkError() detects, removed next cycle
exception in probe thread          caught, logged, ProbeResult(reachable=false)
duplicate nodeId in mesh           log warning, reject HELLO, close connection
AnomalyEngine not yet trained      anomalyScore=0.0, no ANOMALY alerts emitted
JDBC exception in writer           log error, skip row, continue

## 11. Package structure

  pulse/
  ├── model/
  │   ├── ProbeResult.java
  │   ├── AlertEvent.java
  │   ├── AlertType.java       (enum)
  │   ├── EndpointState.java
  │   ├── NodeState.java
  │   ├── NodeStatus.java      (enum)
  │   ├── QuorumResult.java
  │   ├── Verdict.java         (enum)
  │   ├── AnomalyModel.java
  │   ├── PeerMessage.java
  │   ├── MessageType.java     (enum)
  │   ├── Status.java          (enum)
  │   └── Trend.java           (enum)
  │
  ├── service/
  │   ├── Prober.java
  │   ├── AlertEngine.java
  │   ├── ScoreEngine.java
  │   ├── AnomalyEngine.java
  │   ├── QuorumEngine.java
  │   └── PeerManager.java
  │
  ├── network/
  │   ├── SubscriberServer.java
  │   ├── PeerServer.java
  │   ├── Broadcaster.java
  │   └── DatabaseWriter.java
  │
  ├── util/
  │   ├── AnsiCodes.java
  │   ├── JsonFormatter.java
  │   ├── JsonParser.java
  │   └── TimeUtils.java
  │
  ├── config/
  │   └── PulseConfig.java
  │
  ├── dashboard/
  │   └── Dashboard.java
  │
  └── Main.java

## 12. Build order

  1.  model/Status, Trend, AlertType,
      NodeStatus, Verdict, MessageType   enums, no logic
  2.  model/ProbeResult                  record
  3.  model/AlertEvent                   record
  4.  model/QuorumResult                 record
  5.  model/PeerMessage                  record
  6.  model/EndpointState                mutable, fields + constructor
  7.  model/NodeState                    mutable, fields + constructor
  8.  model/AnomalyModel                 mutable, fields + weight init
  9.  config/PulseConfig                 parses config.txt
  10. util/AnsiCodes                     constants only
  11. util/TimeUtils                     Instant formatting helpers
  12. util/JsonFormatter                 formats models to JSON strings
  13. util/JsonParser                    parses JSON strings to models
  14. service/Prober                     test in isolation
  15. service/ScoreEngine                test in isolation
  16. network/DatabaseWriter             test against real .db file
  17. service/AnomalyEngine              test with synthetic latency data
  18. service/QuorumEngine               test with fake state
  19. service/AlertEngine                test with fake ProbeResults
  20. service/PeerManager                test with two local instances
  21. network/Broadcaster                test with real socket subscriber
  22. network/SubscriberServer           test accepts connection
  23. network/PeerServer                 test alongside PeerManager
  24. dashboard/Dashboard                test with fake state
  25. Main                               integration

## 13. Dependencies

  sqlite-jdbc   org.xerial:sqlite-jdbc:3.45.1.0
  junit-5       org.junit.jupiter:junit-jupiter:5.10.0

  All other dependencies are Java standard library.
  No ML framework. No JSON library — hand-written formatter
  and parser using String operations.

## 14. Constants and defaults

  PROBE_INTERVAL_SECONDS      = 5
  LATENCY_THRESHOLD_MS        = 200
  SUBSCRIBER_PORT             = 9000
  PEER_PORT                   = 9001
  CONNECTION_TIMEOUT_MS       = 3000
  HISTORY_WINDOW_SIZE         = 10
  CRITICAL_THRESHOLD          = 3
  SCORE_DROP_THRESHOLD        = 10
  RECENT_ALERTS_SIZE          = 5
  DASHBOARD_REFRESH_MS        = 1000
  HEARTBEAT_INTERVAL_MS       = 2000
  NODE_DEGRADED_TIMEOUT_MS    = 10000
  NODE_LOST_TIMEOUT_MS        = 30000
  PEER_RECONNECT_INTERVAL_MS  = 10000
  AUTOENCODER_INPUT_SIZE      = 10
  AUTOENCODER_HIDDEN_SIZE     = 4
  TRAINING_MIN_SAMPLES        = 50
  TRAINING_EPOCHS             = 50
  LEARNING_RATE               = 0.01
  RETRAIN_INTERVAL            = 100
  ANOMALY_SCALE               = 5.0
  ANOMALY_THRESHOLD           = 0.7
```

Copy that directly into `SPEC.md` in your repo root, then commit it:

```bash
git add SPEC.md
git commit -m "docs: add full system specification"
git push
```

Then start on step 1 of the build order — the enums in `pulse/model/`.
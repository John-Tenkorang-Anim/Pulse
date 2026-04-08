
---

### What database and deep learning add that makes sense

**Database — SQLite via JDBC**
Pulse currently holds all state in memory. When you restart it, all history is gone. A database gives you:
- Persistent probe history across restarts
- Ability to query patterns: "show me all probes for api.example.com in the last hour"
- Historical uptime calculations over days, not just the current session

SQLite is the right choice here — no server, no setup, one `.db` file, accessed via JDBC. This teaches you: schema design, CRUD operations, connection management, and crucially — how to access a database safely from multiple threads (connection pooling).

**Deep learning — anomaly detection with a simple autoencoder**
The Pulse Score is good but it is rule-based — you hardcoded the weights. The deep learning addition: train a tiny autoencoder on an endpoint's "normal" latency pattern, then use reconstruction error to detect anomalies that rules miss.

An autoencoder learns what normal looks like. When it sees something abnormal — a latency spike at 2am that wouldn't trigger your threshold, or a subtle oscillation pattern — its reconstruction error spikes. That spike is your anomaly signal.

No PyTorch, no external library. You implement a minimal two-layer autoencoder in pure Java: input layer → hidden layer → output layer, trained with backpropagation on the stored probe history. This teaches you: matrix operations, activation functions, forward pass, backprop, gradient descent — all from scratch. That is genuinely impressive on a resume.

The signal it produces becomes a new field: `anomalyScore` (0.0–1.0) per endpoint, shown in the dashboard and included in alert events.

---

Now the final complete spec:

---

```markdown
# Pulse — Final System Specification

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
Read by AnomalyEngine (training), Dashboard (historical stats).

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  host         TEXT    NOT NULL
  port         INTEGER NOT NULL
  latency_ms   INTEGER NOT NULL   -- -1 if unreachable
  reachable    INTEGER NOT NULL   -- 1 = true, 0 = false
  probed_at    TEXT    NOT NULL   -- ISO-8601 timestamp

  INDEX: (node_id, host, port, probed_at)
  — used by AnomalyEngine when loading training data

### table: alert_events
Stores every alert event emitted. Written by DatabaseWriter.
Read by Dashboard (historical alert log).

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  host         TEXT    NOT NULL
  alert_type   TEXT    NOT NULL
  message      TEXT    NOT NULL
  score        INTEGER NOT NULL
  anomaly_score REAL   NOT NULL   -- 0.0 to 1.0
  trend        TEXT    NOT NULL
  emitted_at   TEXT    NOT NULL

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
  — upsert on retrain

### table: node_sessions
Stores when this node started and last checkpointed.
Written by Main at startup and on a 60-second schedule.

  id           INTEGER PRIMARY KEY AUTOINCREMENT
  node_id      TEXT    NOT NULL
  started_at   TEXT    NOT NULL
  last_seen_at TEXT    NOT NULL

## 5. Data model (Java)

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
Mutable. One per endpoint. Owned and managed by AnomalyEngine.
Represents a trained two-layer autoencoder.

  host          String
  port          int
  inputWeights  double[][]   -- [hiddenSize][inputSize]
  outputWeights double[][]   -- [inputSize][hiddenSize]
  inputBias     double[]     -- [hiddenSize]
  outputBias    double[]     -- [inputSize]
  trained       boolean      -- false until TRAINING_MIN_SAMPLES reached
  sampleCount   int

  inputSize  = AUTOENCODER_INPUT_SIZE (10) -- window of 10 latency values
  hiddenSize = AUTOENCODER_HIDDEN_SIZE (4) -- compressed representation

### PeerMessage
Immutable. Sent and received over peer TCP connections.

  type       MessageType  -- HELLO | HEARTBEAT | PROBE_RESULT | ALERT_EVENT
  senderId   String
  payload    String       -- JSON body
  timestamp  Instant

## 6. Component specifications

### Prober
Responsibility: attempt one TCP connection, measure latency,
return ProbeResult. Never throws.

  probe(host, port) → ProbeResult
    - record startTime = System.currentTimeMillis()
    - new Socket(), socket.connect(new InetSocketAddress(host, port), timeout)
    - success: latencyMs = now - start, reachable = true
    - any exception: latencyMs = -1, reachable = false
    - always close socket in finally block

### DatabaseWriter
Responsibility: persist ProbeResults and AlertEvents to SQLite
without blocking the probe pipeline.

Runs on a single dedicated thread.
Reads from: dbQueue (BlockingQueue<Object>)
            accepts both ProbeResult and AlertEvent

  start()
    - opens JDBC connection: "jdbc:sqlite:" + db_path
    - creates tables if not exist (schema above)
    - creates indexes
    - loops: take() from dbQueue, dispatch by type:
        ProbeResult  → INSERT INTO probe_results
        AlertEvent   → INSERT INTO alert_events

  insertProbeResult(ProbeResult r)
    - PreparedStatement INSERT into probe_results
    - all fields bound by position, never concatenated (SQL injection)

  insertAlertEvent(AlertEvent e)
    - PreparedStatement INSERT into alert_events

  loadLatencyHistory(nodeId, host, port, limit) → List<Long>
    - SELECT latency_ms FROM probe_results
      WHERE node_id=? AND host=? AND port=? AND reachable=1
      ORDER BY probed_at DESC LIMIT ?
    - returns latencyMs values, newest first
    - called by AnomalyEngine when loading training data

  loadWeights(nodeId, host, port) → Optional<AnomalyModel>
    - SELECT weights_json FROM autoencoder_weights
      WHERE node_id=? AND host=? AND port=?
    - deserializes JSON back to AnomalyModel
    - returns empty if no trained model exists

  saveWeights(AnomalyModel model)
    - INSERT OR REPLACE INTO autoencoder_weights
    - serializes weight matrices to JSON

  Note: DatabaseWriter is the only component that holds a JDBC
  connection. All database access goes through it via the dbQueue
  or direct method calls from AnomalyEngine (which runs on its
  own thread — no concurrent JDBC access).

### AnomalyEngine
Responsibility: train a per-endpoint autoencoder on stored latency
history, run inference on each new probe result, produce an
anomaly score.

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
        load saved weights from database via DatabaseWriter
        if weights exist: restore AnomalyModel, trained=true
        else: initialize AnomalyModel with small random weights

  processingLoop()
    - take() from anomalyQueue
    - look up AnomalyModel for host:port
    - if model.sampleCount < TRAINING_MIN_SAMPLES:
        record sample, increment sampleCount
        do not run inference yet, set anomalyScore = 0.0
        if sampleCount just reached TRAINING_MIN_SAMPLES:
          call trainModel(model)
    - else:
        run inference: reconstructionError = forward(input) - input (MSE)
        anomalyScore = sigmoid(reconstructionError * ANOMALY_SCALE)
        put anomalyScore into anomalyScores map
        if anomalyScore > anomaly_threshold:
          this signal is picked up by AlertEngine on next cycle
        if sampleCount % RETRAIN_INTERVAL == 0:
          call trainModel(model) to retrain on full history

  trainModel(AnomalyModel model)
    - load last 200 latency values from database
    - normalize: value / latency_threshold_ms (clamp to [0, 2])
    - build sliding windows of size 10
    - run SGD for TRAINING_EPOCHS (50) passes over windows:
        for each window:
          forward pass: hidden = relu(inputWeights * input + inputBias)
                        output = outputWeights * hidden + outputBias
          loss = MSE(output, input)
          backward pass: compute gradients via chain rule
          update weights: w = w - LEARNING_RATE * gradient
    - save updated weights to database via DatabaseWriter
    - set model.trained = true

  normalize(latencyMs, threshold) → double
    - if latencyMs == -1: return 2.0  (unreachable = max anomaly input)
    - return min(2.0, latencyMs / (double) threshold)

  sigmoid(x) → double
    - return 1.0 / (1.0 + Math.exp(-x))

  relu(x) → double
    - return Math.max(0.0, x)

  MSE(output[], input[]) → double
    - return mean of (output[i] - input[i])^2 across all i

Constants:
  AUTOENCODER_INPUT_SIZE  = 10
  AUTOENCODER_HIDDEN_SIZE = 4
  TRAINING_MIN_SAMPLES    = 50
  TRAINING_EPOCHS         = 50
  LEARNING_RATE           = 0.01
  RETRAIN_INTERVAL        = 100   -- retrain every 100 new samples
  ANOMALY_SCALE           = 5.0   -- scales reconstruction error before sigmoid

### AlertEngine
Responsibility: consume ProbeResults, update EndpointState,
read anomaly scores, apply all alert rules, emit AlertEvents.

Runs on a single dedicated thread.
Reads from:  rawQueue (BlockingQueue<ProbeResult>)
             anomalyScores (ConcurrentHashMap<String, Double>)
Writes to:   state (ConcurrentHashMap<String, EndpointState>)
             alertQueue (BlockingQueue<AlertEvent>)
             anomalyQueue (BlockingQueue<ProbeResult>)
             dbQueue (BlockingQueue<Object>)

Processing loop:
  1.  take() from rawQueue
  2.  put copy into anomalyQueue (for AnomalyEngine)
  3.  put copy into dbQueue (for DatabaseWriter)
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
  12. read anomalyScore from anomalyScores map (default 0.0 if absent)
  13. update state.anomalyScore
  14. if anomalyScore > anomaly_threshold AND model is trained:
        emit ANOMALY alert
  15. trigger QuorumEngine.evaluate(host, port)

AlertEvents carry the current anomalyScore at time of emission.
Status-change alerts only emit on transitions, not every probe.
ANOMALY alerts emit whenever the threshold is exceeded and the
model is trained.

### ScoreEngine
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

### QuorumEngine
Responsibility: compute cross-node consensus for each endpoint
after every probe. Emit SPLIT_BRAIN if nodes disagree.
Called directly by AlertEngine (same thread, no queue).

  evaluate(host, port) → QuorumResult
    - collect all EndpointState entries matching host:port across all nodeIds
    - upVotes   = count where status is UP or DEGRADED
    - downVotes = count where status is DOWN or CRITICAL
    - if upVotes > 0 AND downVotes > 0:
        verdict = SPLIT_BRAIN
        emit SPLIT_BRAIN if not already in that state for this endpoint
    - else if downVotes > totalNodes / 2: verdict = CRITICAL
    - else if downVotes > 0: verdict = DEGRADED
    - else: verdict = HEALTHY
    - return QuorumResult

### Dashboard
Responsibility: render full global mesh state every 1 second.
Reads from state, nodeStates, anomalyScores, recentAlerts.
Never writes to any shared structure.

Render sequence:
  1. \033[H  (cursor home, no full clear after startup)
  2. header: "PULSE MESH  —  N nodes  —  node-id  —  HH:MM:SS"
  3. endpoint table:
       columns: ENDPOINT | per-node status+latency | QUORUM | SCORE | ANOMALY | TREND
       N/A for nodes that don't probe that endpoint
  4. node health section:
       per NodeState: id, status, last seen Ns ago, RTT
  5. recent alerts (last 5 from recentAlerts LinkedList)

Color codes:
  UP / HEALTHY      \033[1;32m   bold green
  DEGRADED / Watch  \033[1;33m   bold yellow
  DOWN / CRITICAL   \033[1;31m   bold red
  ANOMALY           \033[1;35m   bold magenta
  LOST / SPLIT      \033[1;35m   bold magenta
  reset             \033[0m

Anomaly column: shows anomalyScore as 0.00–1.00.
If model not yet trained: shows "training"
If score > threshold: shown in magenta

Latency bar: 10 chars, each char = threshold/10 ms.
Uptime: (successfulProbes / totalProbes) * 100, 1 decimal.

### PeerManager
Responsibility: maintain outbound TCP mesh connections,
send local events to peers, receive remote ProbeResults.

Threads per peer:
  - one sender thread (writes outbound messages)
  - one receiver thread (reads inbound messages)
Global threads:
  - one heartbeat thread (HEARTBEAT every 2s to all peers)
  - one watchdog thread (checks lastHeartbeat every 5s)

Writes to:  rawQueue (remote ProbeResults)
            nodeStates (ConcurrentHashMap)
Reads from: alertQueue snapshot (forwarded to peers)

  connectToPeer(address)
    - TCP connect, send HELLO, start receiver thread
    - on failure: retry every PEER_RECONNECT_INTERVAL_MS

  sendToPeer(nodeId, message)
    - println(json) to peer PrintWriter
    - on checkError(): mark DEGRADED, reconnect

  receiveFromPeer(nodeId)
    - readLine() loop
    - null → mark LOST, reconnect
    - PROBE_RESULT → deserialize, put into rawQueue
    - HEARTBEAT    → update lastHeartbeat, compute RTT
    - ALERT_EVENT  → log only (no re-emit, prevents loops)

  heartbeatLoop
    - every HEARTBEAT_INTERVAL_MS: send HEARTBEAT to all CONNECTED peers

  watchdogLoop
    - every 5s: check all NodeStates
    - > NODE_DEGRADED_TIMEOUT_MS since heartbeat → DEGRADED, NODE_WARN
    - > NODE_LOST_TIMEOUT_MS since heartbeat → LOST, NODE_LOST

### PeerServer
Responsibility: accept inbound peer TCP connections.

  - ServerSocket on peer_port
  - setReuseAddress(true)
  - accept() → read HELLO → register → start PeerManager receiver thread

### Broadcaster
Responsibility: consume AlertEvents, write JSON to human subscribers.

  - take() from alertQueue
  - serialize to JSON (include anomalyScore field)
  - println() to each subscriber PrintWriter
  - checkError() → collect dead → removeAll

### SubscriberServer
Responsibility: accept human TCP subscriber connections.

  - ServerSocket on subscriber_port
  - setReuseAddress(true)
  - accept() → PrintWriter → subscribers.add()

### Main
Startup sequence:
  1. parse config.txt — exit(1) if missing or no valid endpoints
  2. initialize SQLite database via DatabaseWriter.initSchema()
  3. load saved autoencoder weights for all endpoints from database
  4. construct shared structures:
       rawQueue      = new LinkedBlockingQueue<>()
       alertQueue    = new LinkedBlockingQueue<>()
       anomalyQueue  = new LinkedBlockingQueue<>()
       dbQueue       = new LinkedBlockingQueue<>()
       state         = new ConcurrentHashMap<>()
       nodeStates    = new ConcurrentHashMap<>()
       anomalyScores = new ConcurrentHashMap<>()
       subscribers   = new CopyOnWriteArrayList<>()
  5. start components in this order:
       DatabaseWriter    (must be ready before anything writes)
       PeerServer        (ready before peers connect)
       SubscriberServer  (ready before subscribers connect)
       AnomalyEngine     (loads weights, ready before probes start)
       AlertEngine       (ready before probes start)
       Broadcaster       (ready before AlertEngine emits)
       PeerManager       (connect to peers)
       Dashboard         (any time)
       Probe Pool        (last — triggers all data flow)
  6. insert node session record into database
  7. \033[2J (clear screen once)
  8. block main thread

## 7. Concurrency model

Shared structure   Writers                      Readers                      Mechanism
─────────────────────────────────────────────────────────────────────────────────────────
rawQueue           Probe threads, PeerManager   AlertEngine                  LinkedBlockingQueue
alertQueue         AlertEngine                  Broadcaster, Dashboard       LinkedBlockingQueue
anomalyQueue       AlertEngine                  AnomalyEngine                LinkedBlockingQueue
dbQueue            AlertEngine                  DatabaseWriter               LinkedBlockingQueue
state              AlertEngine                  Dashboard, QuorumEngine      ConcurrentHashMap
nodeStates         PeerManager                  Dashboard, QuorumEngine      ConcurrentHashMap
anomalyScores      AnomalyEngine                AlertEngine, Dashboard       ConcurrentHashMap
subscribers        SubscriberServer             Broadcaster                  CopyOnWriteArrayList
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

Condition                        Behavior
────────────────────────────────────────────────────────────────────────
config.txt not found             print error, exit(1)
no valid endpoints               print error, exit(1)
malformed config line            log warning, skip, continue
subscriber port in use           print error, exit(1)
peer port in use                 print error, exit(1)
database file unwritable         print error, exit(1)
probe refused or timeout         ProbeResult(reachable=false)
peer connection refused          retry every PEER_RECONNECT_INTERVAL_MS
peer disconnects                 mark LOST, reconnect, continue
subscriber disconnects           checkError() detects, removed next cycle
exception in probe thread        caught, logged, ProbeResult(reachable=false)
duplicate nodeId in mesh         log warning, reject HELLO, close
AnomalyEngine not yet trained    anomalyScore=0.0, no ANOMALY alerts
JDBC exception in writer         log error, skip row, continue

## 11. Build order

  1.  ProbeResult           record, no logic
  2.  AlertEvent            record, no logic
  3.  EndpointState         fields + constructor
  4.  NodeState             fields + constructor
  5.  QuorumResult          record, no logic
  6.  AnomalyModel          fields + constructor + weight init
  7.  PeerMessage           record + JSON serialization helpers
  8.  Prober                single method, test in isolation
  9.  ScoreEngine           pure arithmetic, test in isolation
  10. DatabaseWriter        schema init + CRUD, test against real SQLite file
  11. AnomalyEngine         train + infer, test with synthetic latency data
  12. AlertEngine           test with fake ProbeResults, verify all alert types
  13. QuorumEngine          test with multi-node fake state
  14. Dashboard             test with fake state, verify ANSI output
  15. Broadcaster           test with real ServerSocket subscriber
  16. SubscriberServer      test accepts connection, adds to list
  17. PeerManager           test with two local Pulse instances
  18. PeerServer            test alongside PeerManager
  19. Main                  integration — wire everything, run full system

## 12. Dependencies (all via Maven or manual jar download)

  sqlite-jdbc    — JDBC driver for SQLite
                   org.xerial:sqlite-jdbc:3.45.1.0
  junit-5        — testing
                   org.junit.jupiter:junit-jupiter:5.10.0

  Everything else is Java standard library.
  No ML framework. No JSON library — serialize by string formatting,
  deserialize by String.split() or a minimal hand-written parser.

## 13. Constants and defaults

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

---

## Implementation order and approach

Follow section 11 exactly. The discipline is:

**Records first** (1–7) — no logic, just data shapes. These compile in minutes and give you types to work with everywhere else.

**Isolated pure components next** (8–9) — `Prober` and `ScoreEngine` have zero dependencies on the rest of the system. Write them, test them completely, never touch them again.

**Database layer before anything that needs persistence** (10) — `DatabaseWriter` must exist before `AnomalyEngine` can load weights and before `AlertEngine` can persist results. Test it standalone against a real `.db` file using SQLite Browser to inspect what was written.

**Deep learning component standalone** (11) — `AnomalyEngine` is the hardest component. Build and test it completely in isolation with synthetic data before connecting it to anything. Feed it 60 fake latency values manually, verify it trains, verify reconstruction error is low for normal inputs and high for anomalous ones.

**Alert logic** (12–13) — once data shapes, probing, scoring, database, and anomaly detection all work independently, `AlertEngine` and `QuorumEngine` just assemble them.

**Output components** (14–16) — Dashboard, Broadcaster, SubscriberServer are all consumers of already-working state. Straightforward once the producers work.

**Networking mesh last** (17–18) — `PeerManager` and `PeerServer` are the most complex networking components. Do them last so you're debugging peer-to-peer topology with a fully working single-node system underneath.

**Integration** (19) — `Main` should be almost trivial by this point. Construction and startup ordering only.
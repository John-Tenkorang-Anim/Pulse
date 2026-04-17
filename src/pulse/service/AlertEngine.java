package src.pulse.service;

import src.pulse.model.*;

import java.time.Instant;
import java.util.LinkedList;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

import static src.pulse.util.PulseConstants.*;

/**
 * Consumes raw probe results, maintains per-endpoint health state,
 * and emits transition-only alerts to downstream consumers.
 * Runs on a single dedicated thread.
 */
public class AlertEngine {

    private static final Logger LOGGER = Logger.getLogger(AlertEngine.class.getName());

    private final BlockingQueue<ProbeResult>             rawQueue;
    private final BlockingQueue<ProbeResult>             anomalyQueue;
    private final BlockingQueue<AlertEvent>              alertQueue;
    private final BlockingQueue<Object>                  dbQueue;
    private final ConcurrentHashMap<String, EndpointState> state;
    private final ConcurrentHashMap<String, Double>      anomalyScores;

    private final QuorumEngine quorumEngine;

    private final int    latencyThresholdMs;
    private final double anomalyThreshold;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "alert-engine");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;


    /**
     * Constructs the AlertEngine with all required dependencies.
     *
     * @param rawQueue       incoming probe results from the {@link Prober}
     * @param anomalyQueue   downstream queue feeding the {@link AnomalyEngine}
     * @param alertQueue     outbound queue for all emitted alerts
     * @param dbQueue        persistence queue consumed by the DatabaseWriter
     * @param state          global endpoint state table (nodeId:host:port → state)
     * @param anomalyScores  live anomaly scores published by the AnomalyEngine
     * @param quorumEngine   cross-node consensus engine
     * @param latencyThresholdMs latency ceiling (ms) above which an endpoint
     *                           is considered degraded
     * @param anomalyThreshold   anomaly score ceiling (0.0–1.0) above which
     *                           an ANOMALY alert is emitted
     */
    public AlertEngine(BlockingQueue<ProbeResult> rawQueue,
                       BlockingQueue<ProbeResult> anomalyQueue,
                       BlockingQueue<AlertEvent>  alertQueue,
                       BlockingQueue<Object>      dbQueue,
                       ConcurrentHashMap<String, EndpointState> state,
                       ConcurrentHashMap<String, Double>        anomalyScores,
                       QuorumEngine quorumEngine,
                       int          latencyThresholdMs,
                       double       anomalyThreshold) {

        this.rawQueue          = Objects.requireNonNull(rawQueue,      "rawQueue must not be null");
        this.anomalyQueue      = Objects.requireNonNull(anomalyQueue,  "anomalyQueue must not be null");
        this.alertQueue        = Objects.requireNonNull(alertQueue,    "alertQueue must not be null");
        this.dbQueue           = Objects.requireNonNull(dbQueue,       "dbQueue must not be null");
        this.state             = Objects.requireNonNull(state,         "state map must not be null");
        this.anomalyScores     = Objects.requireNonNull(anomalyScores, "anomalyScores must not be null");
        this.quorumEngine      = Objects.requireNonNull(quorumEngine,  "quorumEngine must not be null");
        this.latencyThresholdMs = latencyThresholdMs;
        this.anomalyThreshold   = anomalyThreshold;
    }


    /**
     * Starts the processing loop on a dedicated daemon thread.
     * Each iteration blocks on {@code rawQueue.take()}, ensuring
     * the engine idles when no probes are arriving.
     */
    public void start() {
        executor.submit(() -> {
            LOGGER.info("AlertEngine started successfully.");
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    ProbeResult result = rawQueue.take();              // step 1
                    processResult(result);
                } catch (InterruptedException e) {
                    LOGGER.log(Level.WARNING, "AlertEngine interrupted, stopping...", e);
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in AlertEngine loop", e);
                }
            }
            LOGGER.info("AlertEngine loop terminated.");
        });
    }

    /**
     * Signals the processing loop to stop and shuts down the executor,
     * awaiting up to 3 seconds for graceful termination.
     */
    public void stop() {
        running = false;
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                LOGGER.warning("AlertEngine executor failed to terminate gracefully.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }


    /**
     * Processes a single {@link ProbeResult} through the full 15-step
     * alert evaluation pipeline.
     *
     * @param result the probe result to evaluate
     */
    private void processResult(ProbeResult result) {
        String host = result.host();
        int    port = result.port();
        String key  = stateKey(result.nodeId(), host, port);

        // steps 2–3: fan-out copies to anomaly and persistence pipelines
        enqueue(anomalyQueue, result, "anomalyQueue");                
        enqueue(dbQueue,      result, "dbQueue");                     

        // step 4: look up or create EndpointState
        EndpointState es = state.computeIfAbsent(key,
            k -> new EndpointState(result.nodeId(), host, port));

        // step 5: append to history, trim if > HISTORY_WINDOW_SIZE
        LinkedList<ProbeResult> history = es.getHistory();
        history.addLast(result);
        while (history.size() > HISTORY_WINDOW_SIZE) {
            history.removeFirst();
        }

        // step 6: increment total probes
        es.setTotalProbes(es.getTotalProbes() + 1);

        // steps 7–8: reachability-based status transitions
        if (result.reachable()) {
            handleReachable(es, result);
        } else {
            handleUnreachable(es, result);
        }

        // step 9: compute pulse score
        int pulseScore = ScoreEngine.computeScore(es, latencyThresholdMs);
        es.setPulseScore(pulseScore);

        // steps 10–11: score-drop detection
        int prevScore = es.getPrevPulseScore();
        if (prevScore - pulseScore >= SCORE_DROP_THRESHOLD) {           
            emitAlert(es, AlertType.SCORE_DROP,
                String.format("Pulse score dropped from %d to %d (delta %d)",
                    prevScore, pulseScore, prevScore - pulseScore));
        }
        es.setPrevPulseScore(pulseScore);                               

        // steps 12–14: anomaly evaluation
        double currentAnomaly = anomalyScores.getOrDefault(
            host + ":" + port, 0.0);                                    
        es.setAnomalyScore(currentAnomaly);                             

        if (currentAnomaly > anomalyThreshold && isModelTrained(host, port)) { 
            emitAlert(es, AlertType.ANOMALY,
                String.format("Anomaly score %.3f exceeds threshold %.3f",
                    currentAnomaly, anomalyThreshold));
        }

        // step 15: trigger quorum evaluation
        quorumEngine.evaluate(host, port);
    }


    /**
     * Handles probe results where the endpoint was reachable.
     * Manages transitions to UP, DEGRADED, and RECOVERY states.
     *
     * @param es     the mutable endpoint state
     * @param result the reachable probe result
     */
    private void handleReachable(EndpointState es, ProbeResult result) {
        // step 7a: increment successful probes
        es.setSuccessfulProbes(es.getSuccessfulProbes() + 1);

        // step 7b: update latency
        es.setLatencyMs(result.latencyMs());

        // step 7c: reset consecutive down count
        es.setConsecutiveDownCount(0);

        Status previous = es.getCurrentStatus();

        if (result.latencyMs() > latencyThresholdMs && previous != Status.DEGRADED) {
            // step 7d: latency exceeded threshold — transition to DEGRADED
            es.setCurrentStatus(Status.DEGRADED);
            es.setLastChange(Instant.now());
            emitAlert(es, AlertType.DEGRADED,
                String.format("Latency %d ms exceeds threshold %d ms",
                    result.latencyMs(), latencyThresholdMs));

        } else if (previous == Status.DOWN
                || previous == Status.CRITICAL
                || previous == Status.DEGRADED) {
            // step 7e: was previously impaired — emit RECOVERY, set UP
            es.setCurrentStatus(Status.UP);
            es.setLastChange(Instant.now());
            emitAlert(es, AlertType.RECOVERY,
                String.format("Endpoint recovered from %s", previous));

        } else {
            // step 7f: already healthy — stay UP
            es.setCurrentStatus(Status.UP);
        }
    }

    /**
     * Handles probe results where the endpoint was unreachable.
     * Manages transitions to DOWN and CRITICAL states.
     *
     * @param es     the mutable endpoint state
     * @param result the unreachable probe result
     */
    private void handleUnreachable(EndpointState es, ProbeResult result) {
        // step 8a: increment consecutive down count
        int downCount = es.getConsecutiveDownCount() + 1;
        es.setConsecutiveDownCount(downCount);

        Status previous = es.getCurrentStatus();

        if (downCount >= CRITICAL_THRESHOLD && previous != Status.CRITICAL) {
            // step 8b: exceeded critical threshold — transition to CRITICAL
            es.setCurrentStatus(Status.CRITICAL);
            es.setLastChange(Instant.now());
            emitAlert(es, AlertType.CRITICAL,
                String.format("Endpoint unreachable for %d consecutive probes", downCount));

        } else if (previous != Status.CRITICAL) {
            // step 8c: below critical threshold but not yet critical — set DOWN
            es.setCurrentStatus(Status.DOWN);
            es.setLastChange(Instant.now());
            emitAlert(es, AlertType.DOWN,
                String.format("Endpoint unreachable (consecutive: %d)", downCount));
        }
        // If already CRITICAL, do not re-emit — transition-only policy
    }


    /**
     * Computes the current {@link Trend} and constructs an {@link AlertEvent},
     * then routes it to both the alert queue and the persistence queue.
     *
     * @param es      the current endpoint state at time of emission
     * @param type    the alert classification
     * @param message a human-readable description of the alert
     */
    private void emitAlert(EndpointState es, AlertType type, String message) {
        Trend trend = computeTrend(es);

        AlertEvent event = new AlertEvent(
            es.getNodeId(),
            es.getHost(),
            type,
            message,
            es.getPulseScore(),
            es.getAnomalyScore(),
            trend,
            Instant.now()
        );

        LOGGER.info(() -> String.format("[ALERT] %s | %s:%d | score=%d anomaly=%.3f | %s",
            type, es.getHost(), es.getPort(), es.getPulseScore(),
            es.getAnomalyScore(), message));

        enqueue(alertQueue, event, "alertQueue");
        enqueue(dbQueue,    event, "dbQueue");
    }


    /**
     * Builds the composite state-map key: {@code nodeId:host:port}.
     *
     * @param nodeId the observing node
     * @param host   the target host
     * @param port   the target port
     * @return the composite key string
     */
    private String stateKey(String nodeId, String host, int port) {
        return nodeId + ":" + host + ":" + port;
    }

    /**
     * Derives the current health {@link Trend} from the pulse score delta.
     *
     * @param es the current endpoint state
     * @return IMPROVING if score rose, DEGRADING if it fell, STABLE otherwise
     */
    private Trend computeTrend(EndpointState es) {
        int current  = es.getPulseScore();
        int previous = es.getPrevPulseScore();

        if (current > previous) {
            return Trend.IMPROVING;
        } else if (current < previous) {
            return Trend.DEGRADING;
        }
        return Trend.STABLE;
    }

    /**
     * Checks whether the anomaly model for a given endpoint has been trained.
     * This is determined by the presence of a non-zero anomaly score in the
     * scores map, which is only published after training completes.
     *
     * @param host the endpoint host
     * @param port the endpoint port
     * @return true if the model has produced at least one inferred score
     */
    private boolean isModelTrained(String host, int port) {
        // The AnomalyEngine publishes 0.0 before training completes and
        // only writes real scores post-training. A key being present with
        // any value (including 0.0) indicates the model pipeline has run.
        return anomalyScores.containsKey(host + ":" + port);
    }

    /**
     * Puts an item into a {@link BlockingQueue}, handling interruption
     * cleanly by restoring the interrupt flag.
     *
     * @param queue     the target queue
     * @param item      the item to enqueue
     * @param queueName human-readable name used in log messages
     * @param <T>       the queue element type
     */
    private <T> void enqueue(BlockingQueue<T> queue, T item, String queueName) {
        try {
            queue.put(item);
        } catch (InterruptedException e) {
            LOGGER.log(Level.WARNING,
                String.format("AlertEngine interrupted while writing to %s", queueName), e);
            Thread.currentThread().interrupt();
        }
    }
}

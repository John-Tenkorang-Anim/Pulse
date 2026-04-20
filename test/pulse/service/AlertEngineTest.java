package test.pulse.service;

import src.pulse.model.AlertEvent;
import src.pulse.model.AlertType;
import src.pulse.model.EndpointState;
import src.pulse.model.ProbeResult;
import src.pulse.service.AlertEngine;
import src.pulse.service.QuorumEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Alert Emission Pipeline Pipeline and State Logic")
public class AlertEngineTest {

    private AlertEngine alertEngine;
    private LinkedBlockingQueue<ProbeResult> alertInQueue;
    private LinkedBlockingQueue<AlertEvent> broadcastOutQueue;
    
    private LinkedBlockingQueue<ProbeResult> anomalyQueue;
    private LinkedBlockingQueue<Object> dbQueue;
    private ConcurrentHashMap<String, EndpointState> state;
    private ConcurrentHashMap<String, Double> anomalyScores;
    private CopyOnWriteArrayList<AlertEvent> recentAlerts;
    private QuorumEngine quorumEngine;

    @BeforeEach
    void setUp() {
        alertInQueue = new LinkedBlockingQueue<>();
        broadcastOutQueue = new LinkedBlockingQueue<>();
        anomalyQueue = new LinkedBlockingQueue<>();
        dbQueue = new LinkedBlockingQueue<>();
        state = new ConcurrentHashMap<>();
        anomalyScores = new ConcurrentHashMap<>();
        recentAlerts = new CopyOnWriteArrayList<>();
        quorumEngine = new QuorumEngine(state, broadcastOutQueue);

        alertEngine = new AlertEngine(
            alertInQueue, anomalyQueue, broadcastOutQueue, dbQueue,
            state, anomalyScores, recentAlerts, quorumEngine, 500, 0.8
        );
        alertEngine.start();
    }

    @AfterEach
    void tearDown() {
        if (alertEngine != null) {
            alertEngine.stop();
        }
    }

    @Test
    @DisplayName("Should suppress emissions entirely for perfectly healthy ongoing routing")
    void testReachableProbeNoAlert() throws InterruptedException {
        ProbeResult success = new ProbeResult("node-a", "github.com", 443, 40, true, Instant.now());
        alertInQueue.add(success);

        Thread.sleep(100);

        assertTrue(broadcastOutQueue.isEmpty(), "Zero alerts strictly expected for non-degraded connections");
    }

    @Test
    @DisplayName("Should detect continuous consecutive failures and emit DOWN states repeatedly before CRITICAL")
    void testUnreachableProbeEmitsDownAlert() throws InterruptedException {
        // Requires 3 consecutive drops
        for (int i = 0; i < 3; i++) {
            ProbeResult failure = new ProbeResult("node-a", "github.com", 443, -1, false, Instant.now());
            alertInQueue.add(failure);
        }

        Thread.sleep(150);

        assertEquals(3, broadcastOutQueue.size(), "Alert logic emits DOWN for each failure until CRITICAL threshold");
    }

    @Test
    @DisplayName("State machine should immediately emit RECOVERY alerts upon consecutive successful reconnects")
    void testStateFlopRecoveryEmitsCorrectly() throws InterruptedException {
        // Drop state fully
        for (int i = 0; i < 3; i++) { alertInQueue.add(new ProbeResult("n", "x.com", 443, -1, false, Instant.now())); }
        Thread.sleep(150);
        
        broadcastOutQueue.clear(); // We verified this in the previous test

        // Establish recovery debounce limit
        for (int i = 0; i < 3; i++) { alertInQueue.add(new ProbeResult("n", "x.com", 443, 50, true, Instant.now())); }
        Thread.sleep(150);

        assertEquals(1, broadcastOutQueue.size(), "System must notify mesh of full state restorations");
        AlertEvent event = broadcastOutQueue.poll();
        assertEquals(AlertType.RECOVERY, event.type(), "Restored connectivity must trigger RECOVERY states");
    }
}

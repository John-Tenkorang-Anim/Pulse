package test.pulse.service;

import src.pulse.model.AlertEvent;
import src.pulse.model.EndpointState;
import src.pulse.model.ProbeResult;
import src.pulse.model.QuorumResult;
import src.pulse.model.Status;
import src.pulse.model.Verdict;
import src.pulse.service.QuorumEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Quorum Protocol Parity Tests")
public class QuorumEngineTest {

    private QuorumEngine quorumEngine;
    private ConcurrentHashMap<String, EndpointState> masterState;
    private LinkedBlockingQueue<AlertEvent> alertQueue;

    @BeforeEach
    void setUp() {
        masterState = new ConcurrentHashMap<>();
        alertQueue = new LinkedBlockingQueue<>();
        quorumEngine = new QuorumEngine(masterState, alertQueue);
    }

    private void addState(String nodeId, String host, int port, Status status) {
        String key = nodeId + ":" + host + ":" + port;
        EndpointState es = masterState.computeIfAbsent(key, k -> new EndpointState(nodeId, host, port));
        es.setCurrentStatus(status);
        if (status == Status.UP) {
            es.getHistory().addLast(new ProbeResult(nodeId, host, port, 10, true, Instant.now()));
            es.setTotalProbes(1);
            es.setSuccessfulProbes(1);
        } else if (status == Status.DOWN) {
            es.getHistory().addLast(new ProbeResult(nodeId, host, port, -1, false, Instant.now()));
            es.setTotalProbes(1);
            es.setSuccessfulProbes(0);
        }
    }

    @Test
    @DisplayName("Should successfully vote HEALTHY when all known peers return UP states")
    void testHealthyQuorum() {
        addState("node1", "github.com", 443, Status.UP);
        addState("node2", "github.com", 443, Status.UP);
        addState("node3", "github.com", 443, Status.UP);

        QuorumResult result = quorumEngine.evaluate("github.com", 443);
        assertEquals(Verdict.HEALTHY, result.verdict(), "Consensus should be perfectly aligned to HEALTHY");
    }

    @Test
    @DisplayName("Should assert SPLIT_BRAIN safety catch when mixed peer parity occurs")
    void testSplitBrainParityCatch() {
        addState("node1", "github.com", 443, Status.UP); // One node sees it up
        addState("node2", "github.com", 443, Status.DOWN); // The rest see it down
        addState("node3", "github.com", 443, Status.DOWN);

        QuorumResult result = quorumEngine.evaluate("github.com", 443);
        assertEquals(Verdict.SPLIT_BRAIN, result.verdict(), "Mesh parity must halt alerts and trigger SPLIT_BRAIN safety");
    }

    @Test
    @DisplayName("Should cast CRITICAL consensus when 100% of reporting nodes agree on DOWN states")
    void testCriticalQuorum() {
        addState("node1", "github.com", 443, Status.DOWN);
        addState("node2", "github.com", 443, Status.DOWN);
        addState("node3", "github.com", 443, Status.DOWN);

        QuorumResult result = quorumEngine.evaluate("github.com", 443);
        assertEquals(Verdict.CRITICAL, result.verdict(), "100% downstream breakage must flag CRITICAL alignment");
    }

    @Test
    @DisplayName("Should gracefully ignore UNKNOWN statuses from fresh/disconnected peers without poisoning votes")
    void testUnknownPeersOmittedFromParity() {
        addState("node1", "github.com", 443, Status.DOWN); // 1 node firmly down
        addState("node2", "github.com", 443, Status.UNKNOWN); // 1 node just booted, unknown (No votes)
        
        QuorumResult result = quorumEngine.evaluate("github.com", 443);
        // By the class's math logic, 1 down out of 1 voting = >0.5 threshold = CRITICAL.
        assertEquals(Verdict.CRITICAL, result.verdict(), "Unknown votes should not contribute mathematically to Parity");
    }
}

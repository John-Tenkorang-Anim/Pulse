package test.pulse.service;

import src.pulse.model.EndpointState;
import src.pulse.model.ProbeResult;
import src.pulse.service.ScoreEngine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Algorithmic Limit Testing for Health Metrics")
public class ScoreEngineTest {

    @Test
    @DisplayName("Should assign guaranteed minimum 0 boundaries for endpoints with empty tracking history")
    void testEmptyHistoryScoreIsZero() {
        EndpointState es = new EndpointState("node1", "github.com", 443);
        int score = ScoreEngine.computeScore(es, 500);
        assertEquals(0, score, "Default mathematical bounds must not exceed 0 for empty horizons");
    }

    @Test
    @DisplayName("Should strictly assign perfect 100 boundaries if reliability and bounds are flawless")
    void testPerfectScore() {
        EndpointState es = new EndpointState("node1", "github.com", 443);
        es.getHistory().clear(); // Reset strictly
        es.setTotalProbes(20);
        es.setSuccessfulProbes(20);

        // Simulate 20 completely perfect probes (fast < 100ms)
        for (int i = 0; i < 20; i++) {
            es.getHistory().addLast(new ProbeResult("node1", "github.com", 443, 10, true, Instant.now()));
        }

        int score = ScoreEngine.computeScore(es, 500);
        assertEquals(100, score);
    }

    @Test
    void latencyAtThresholdReceivesHalfLatencyCredit() {
        EndpointState state = new EndpointState("node1", "localhost", 443);
        state.setTotalProbes(1);
        state.setSuccessfulProbes(1);
        state.getHistory().addLast(new ProbeResult("node1", "localhost", 443, 500, true, Instant.now()));

        assertEquals(85, ScoreEngine.computeScore(state, 500));
    }

    @ParameterizedTest
    @CsvSource({
        "1000, 10, 500, 88", // Degraded parameters
        "-1, -1, 2000, 33", // Terrible parameters
        "-1, -1, -1, 61"         // Completely nullified bounds
    })
    @DisplayName("Should heavily penalize metrics correctly according to weighted formula parameters")
    void testLatencyCalculationsWeightedPenalties(long latency1, long latency2, long latency3, int expectedScore) {
        EndpointState es = new EndpointState("n1", "google.com", 443);
        es.setTotalProbes(4);
        es.setSuccessfulProbes(latency1 >= 0 && latency2 >= 0 && latency3 >= 0 ? 4 : 1);
        
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency1, latency1 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency2, latency2 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency3, latency3 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, 50, true, Instant.now()));

        assertEquals(expectedScore, ScoreEngine.computeScore(es, 500));
    }
}

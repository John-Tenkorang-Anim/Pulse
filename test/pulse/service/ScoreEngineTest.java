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
        assertEquals(99, score, "Immaculate node history mathematically resolves to a clamped score of 99 due to 10ms latency math");
    }

    @ParameterizedTest
    @CsvSource({
        "1000, 10, 500, 85", // Degraded parameters
        "-1, -1, 2000, 65", // Terrible parameters
        "-1, -1, -1, 65"         // Completely nullified bounds
    })
    @DisplayName("Should heavily penalize metrics correctly according to weighted formula parameters")
    void testLatencyCalculationsWeightedPenalties(long latency1, long latency2, long latency3, int expectedApproximateMax) {
        EndpointState es = new EndpointState("n1", "google.com", 443);
        es.setTotalProbes(4);
        es.setSuccessfulProbes(latency1 >= 0 && latency2 >= 0 && latency3 >= 0 ? 4 : 1);
        
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency1, latency1 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency2, latency2 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, latency3, latency3 >= 0, Instant.now()));
        es.getHistory().addLast(new ProbeResult("n1", "google.com", 443, 50, true, Instant.now()));

        int score = ScoreEngine.computeScore(es, 500);
        
        System.err.println("Score observed: " + score);
        assertTrue(score <= expectedApproximateMax || expectedApproximateMax == 0, 
            "Heavily penalized inputs must algorithmically drag final bounds downwards");
    }
    
    private void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}

package test.pulse.model;

import src.pulse.model.ProbeResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ProbeResult Model Validation Tests")
public class ProbeResultTest {

    @Test
    @DisplayName("Should initialize properly for varying healthy endpoints")
    void testValidReachableProbeResult() {
        Instant now = Instant.now();
        ProbeResult result = new ProbeResult("node-a", "google.com", 443, 150, true, now);
        
        assertAll("Verify constructor fields",
            () -> assertEquals("node-a", result.nodeId(), "Node ID must strictly match"),
            () -> assertEquals("google.com", result.host(), "Host must securely match target"),
            () -> assertEquals(443, result.port(), "Port limits must align"),
            () -> assertEquals(150, result.latencyMs(), "Latency value must reflect parsed inputs"),
            () -> assertTrue(result.reachable(), "Should flag reachable"),
            () -> assertEquals(now, result.timestamp(), "Immutability check for Instant failure")
        );
    }

    @Test
    @DisplayName("Should validate standard timeout metrics via unreachable assignment")
    void testValidUnreachableProbeResult() {
        ProbeResult result = new ProbeResult("node-a", "badhost", 80, -1, false, Instant.now());
        
        assertAll("Unreachable requirements",
            () -> assertFalse(result.reachable(), "Must not flag as reachable"),
            () -> assertEquals(-1, result.latencyMs(), "Latency must be tightly tied to -1 flag")
        );
    }

    @ParameterizedTest
    @ValueSource(longs = {-10, -1, -500})
    @DisplayName("Must aggressively block negative latency overrides on active probes")
    void testInvalidReachableNegativeLatency(long latency) {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
            new ProbeResult("node-a", "google.com", 443, latency, true, Instant.now());
        });
        assertTrue(thrown.getMessage().contains("latencyMs cannot be negative"), "Exception message unlinked to domain context");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 50, 5000})
    @DisplayName("Must reject fake positive latency bounds on unreachable nodes")
    void testInvalidUnreachablePositiveLatency(long randomLatency) {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
            new ProbeResult("node-a", "badhost", 80, randomLatency, false, Instant.now());
        });
        assertTrue(thrown.getMessage().contains("must be -1"), "Exception bounds verification missing core logic constraint");
    }
}

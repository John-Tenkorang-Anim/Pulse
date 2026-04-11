package src.pulse.model;

import java.time.Instant;

public record ProbeResult(
    String nodeId,
    String host,
    int port,
    long latencyMs,
    boolean reachable,
    Instant timestamp
) {
        public ProbeResult {
        if (!reachable && latencyMs != -1) {
            throw new IllegalArgumentException("If unreachable, latencyMs must be -1.");
        }
        
        if (reachable && latencyMs < 0) {
            throw new IllegalArgumentException("If reachable, latencyMs cannot be negative.");
        }
    }
}
    
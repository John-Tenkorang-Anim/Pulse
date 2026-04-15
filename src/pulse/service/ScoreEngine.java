package src.pulse.service;

import src.pulse.model.*;
import java.util.Objects;

public class ScoreEngine {

    // Prevent instantiation of purely functional utility class
    private ScoreEngine() {}

    /**
     * Computes a normalized health score (0-100) derived from recent endpoint history.
     * Considers reliability, latency ratio against threshold, and flip-flop stability.
     * 
     * @param state the current Mutable EndpointState
     * @param latencyThreshold the configured system ceiling for expected latency in ms
     * @return the computed pulse score clamped between 0 and 100
     */
    public static int computeScore(EndpointState state, int latencyThreshold) {
        Objects.requireNonNull(state, "State must not be null");

        if (state.getHistory().isEmpty()){
            return 0;
        }

        double reliability = (double) state.getSuccessfulProbes() / Math.max(1, state.getTotalProbes()) * 100.0;
        double latencyHealth = 100.0;
        long totalLatency = 0;
        int count  = 0;
        for (ProbeResult result: state.getHistory()) {
            if (result.reachable()) {
                totalLatency += result.latencyMs();
                count++;
            }
        }

        if (count > 0) {
            long avgLatency = totalLatency / count;
            // Use double division to preserve granularity before scaling
            latencyHealth = Math.max(0, 100.0 - (((double) avgLatency / latencyThreshold) * 100.0));
        }
        int transitions = state.getConsecutiveDownCount();
        double stability = Math.max(0, 100.0 - (transitions * 20.0));
        
        double score = (reliability * 0.5) + (latencyHealth * 0.3) + (stability * 0.2);
        
        // Clamp bounds to 0-100 defensively
        int result = (int) Math.round(score);
        return Math.max(0, Math.min(100, result));

    }

}

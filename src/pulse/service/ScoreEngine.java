package src.pulse.service;

import src.pulse.model.*;

public class ScoreEngine {

    private ScoreEngine() {}

    public static int computeScore(EndpointState state, int latencyThreshold) {

        if (state.getHistory().isEmpty()){return 0;}
        double reliability = (double) state.getSuccessfulProbes() / state.getTotalProbes() * 100;
        double latencyHealth = 100.0;
        long total_latency = 0;
        int count  = 0;
        for (ProbeResult result: state.getHistory()) {
            if (result.reachable() == true) {
                total_latency += result.latencyMs();
                count ++;
            }
        }

        if (count > 0) {
            long avg_latency = total_latency / count;
            latencyHealth = Math.max(0, 100 - ((avg_latency / latencyThreshold) * 100));
        }
        int transitions = state.getConsecutiveDownCount();
        double stability = Math.max(0, 100 - (transitions * 20));
        double score = (reliability * 0.5) + (latencyHealth * 0.3) + (stability * 0.2);
        return (int) Math.round(score);

    }

}

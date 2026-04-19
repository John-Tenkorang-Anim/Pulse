package src.pulse.util;

import src.pulse.model.AlertEvent;
import src.pulse.model.PeerMessage;
import src.pulse.model.ProbeResult;

/**
 * Formats model objects to newline-delimited JSON strings for output.
 * Static methods only. No instantiation.
 */
public class JsonFormatter {

    private JsonFormatter() {}

    public static String format(AlertEvent a) {

        return String.format(
            "{\"nodeId\":\"%s\",\"host\":\"%s\",\"type\":\"%s\",\"message\":\"%s\",\"score\":%d,\"anomalyScore\":%s,\"trend\":\"%s\",\"ts\":\"%s\"}",
            a.nodeId(), 
            a.host(), 
            a.type().name(), 
            a.message(), 
            a.score(), 
            a.anomalyScore(), 
            a.trend().name(), 
            TimeUtils.formatIso(a.timestamp())
        );
    }

    public static String format(ProbeResult p) {
        return String.format(
            "{\"nodeId\":\"%s\",\"host\":\"%s\",\"port\":%d,\"latencyMs\":%d,\"reachable\":%b,\"ts\":\"%s\"}",
            p.nodeId(), 
            p.host(), 
            p.port(), 
            p.latencyMs(), 
            p.reachable(), 
            TimeUtils.formatIso(p.timestamp())
        );
    }

    public static String format(PeerMessage m) {

        if (m.payload() == null || m.payload().isEmpty()) {
            return String.format(
                "{\"type\":\"%s\",\"senderId\":\"%s\",\"ts\":\"%s\"}",
                m.type().name(), 
                m.senderId(), 
                TimeUtils.formatIso(m.timestamp())
            );
        } else {

            return String.format(
                "{\"type\":\"%s\",\"senderId\":\"%s\",\"payload\":%s,\"ts\":\"%s\"}",
                m.type().name(), 
                m.senderId(), 
                m.payload(), 
                TimeUtils.formatIso(m.timestamp())
            );
        }
    }

    public static String format(src.pulse.model.EndpointState e) {
        StringBuilder histArray = new StringBuilder("[");
        var history = e.getHistory();
        for (int i = 0; i < history.size(); i++) {
            histArray.append(format(history.get(i)));
            if (i < history.size() - 1) histArray.append(",");
        }
        histArray.append("]");

        return String.format(
            "{\"nodeId\":\"%s\",\"host\":\"%s\",\"port\":%d,\"status\":\"%s\",\"latencyMs\":%d,\"totalProbes\":%d,\"successfulProbes\":%d,\"score\":%d,\"anomalyScore\":%s,\"history\":%s}",
            e.getNodeId(),
            e.getHost(),
            e.getPort(),
            e.getCurrentStatus().name(),
            e.getLatencyMs(),
            e.getTotalProbes(),
            e.getSuccessfulProbes(),
            e.getPulseScore(),
            e.getAnomalyScore(),
            histArray.toString()
        );
    }

    public static String format(src.pulse.model.NodeState n) {
        return String.format(
            "{\"nodeId\":\"%s\",\"address\":\"%s\",\"status\":\"%s\",\"lastHeartbeat\":\"%s\",\"rttMs\":%d}",
            n.getNodeId(),
            n.getAddress(),
            n.getStatus().name(),
            TimeUtils.formatIso(n.getLastHeartbeat()),
            n.getRttMs()
        );
    }
}

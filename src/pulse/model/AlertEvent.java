package src.pulse.model;

import java.time.Instant;

public record AlertEvent(
    String nodeId,
    String host,
    AlertType type,
    String message,
    int score,
    double anomalyScore,
    Trend trend,
    Instant timestamp
) {

}

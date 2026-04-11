package src.pulse.model;

import java.time.Instant;

public record QuorumResult(
    String host,
    int port,
    int totalNodes,
    int upVotes,
    int downVotes,
    Verdict verdict,
    Instant timestamp
) {
    public QuorumResult {
        if (upVotes + downVotes != totalNodes) {
            throw new IllegalArgumentException("upVotes + downVotes must equal totalNodes");
        }
    }
}
    
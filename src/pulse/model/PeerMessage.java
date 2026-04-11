package src.pulse.model;

import java.time.Instant;

public record PeerMessage(
    MessageType type,
    String senderId,
    String payload,
    Instant timestamp
) {
    
}

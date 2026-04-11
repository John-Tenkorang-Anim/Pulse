package src.pulse.model;
import java.time.Instant;

public class NodeState {
    private final String nodeId;
    private final String address;
    private NodeStatus status;
    private Instant lastHeartbeat;
    private long rttMs;

    public NodeState(String nodeId, String address) {
        this.nodeId = nodeId;
        this.address = address;
        this.status = NodeStatus.LOST;
        this.lastHeartbeat = Instant.now();
        this.rttMs = -1;
    } 

    public void setStatus(NodeStatus status) {
        this.status = status;
    }

    public void setLastHeartbeat(Instant lastHeartbeat) {
        this.lastHeartbeat = lastHeartbeat;
    }

    public void setRttMs(long rttMs) {
        this.rttMs = rttMs;
    }
    public String getNodeId() {
        return nodeId;
    }

    public String getAddress() {
        return address;
    }

    public NodeStatus getStatus() {
        return status;
    }

    public Instant getLastHeartbeat() {
        return lastHeartbeat;
    }

    public long getRttMs() {
        return rttMs;
    }
}

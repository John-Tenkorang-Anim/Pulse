package src.pulse.model;
import java.time.Instant;
import java.util.LinkedList;
import java.util.Objects;
import src.pulse.util.PulseConstants;

/**
 * Mutable state object tracking the volatile health metrics of a specific endpoint.
 * Only the AlertEngine thread writes to this state directly.
 */
public class EndpointState {

    private final String nodeId;
    private final String host;
    private final int port;
    private Status currentStatus;
    private long latencyMs;
    private int consecutiveDownCount;
    private int totalProbes;
    private int successfulProbes;
    private LinkedList<ProbeResult> history;
    private int pulseScore;
    private int prevPulseScore;
    private double anomalyScore;
    private Instant lastChange;

    /**
     * Constructs an initial UNKNOWN EndpointState.
     * 
     * @param nodeId the local node observing this state
     * @param host the target host
     * @param port the target TCP port
     */
    public EndpointState(String nodeId, String host, int port) {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.host = Objects.requireNonNull(host, "host must not be null");
        this.port = port;
        this.currentStatus = Status.UNKNOWN;
        this.latencyMs = -1;
        this.consecutiveDownCount = 0;
        this.totalProbes = 0;
        this.successfulProbes = 0;
        this.history = new LinkedList<>();
        this.pulseScore = 0;
        this.prevPulseScore = 0;
        this.anomalyScore = 0.0;
        this.lastChange = Instant.now();
    }

    public void setCurrentStatus(Status currentStatus) {this.currentStatus = currentStatus;}
    public void setLatencyMs(long latencyMs) {this.latencyMs = latencyMs;}
    public void setConsecutiveDownCount(int consecutiveDownCount) {this.consecutiveDownCount = consecutiveDownCount;}
    public void setTotalProbes(int totalProbes) {this.totalProbes = totalProbes;}
    public void setSuccessfulProbes(int successfulProbes) {
        if (successfulProbes > totalProbes) {
            throw new IllegalArgumentException(String.format("Successful probes (%d) cannot be greater than total probes (%d)", successfulProbes, totalProbes));
        }
        this.successfulProbes = successfulProbes;
    }

    public void setHistory(LinkedList<ProbeResult> history) {
        if (history.size() > PulseConstants.HISTORY_WINDOW_SIZE){
            throw new IllegalArgumentException(String.format("History size (%d) cannot be greater than maximum configured window (%d)", history.size(), PulseConstants.HISTORY_WINDOW_SIZE));
        }
        this.history = history;
    }

    public void setPulseScore(int pulseScore) {
        if (pulseScore < 0 || pulseScore > 100) {
            throw new IllegalArgumentException(String.format("Pulse score (%d) must fall bounds [0, 100]", pulseScore));
        }
        this.pulseScore = pulseScore;
    }

    public void setPrevPulseScore(int prevPulseScore) {this.prevPulseScore = prevPulseScore;}

    public void setAnomalyScore(double anomalyScore) {
        if (anomalyScore < 0.0 || anomalyScore > 1.0) {
            throw new IllegalArgumentException(String.format("Anomaly score (%.2f) must fall bounds [0.0, 1.0]", anomalyScore));
        } 
        this.anomalyScore = anomalyScore;
    }

    public void setLastChange(Instant lastChange) {this.lastChange = lastChange;}
    public String getNodeId() {return nodeId;}

    public String getHost() {return host;}

    public int getPort() {return port;}

    public Status getCurrentStatus() {return currentStatus;}

    public long getLatencyMs() {return latencyMs;}

    public int getConsecutiveDownCount() {return consecutiveDownCount;}

    public int getTotalProbes() {return totalProbes;}

    public int getSuccessfulProbes() {return successfulProbes;}

    public LinkedList<ProbeResult> getHistory() {return history;}

    public int getPulseScore() {return pulseScore;}

    public int getPrevPulseScore() {return prevPulseScore;}

    public double getAnomalyScore() {return anomalyScore;}

    public Instant getLastChange() {return lastChange;}
}
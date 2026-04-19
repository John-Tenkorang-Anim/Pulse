package src.pulse.service;

import src.pulse.model.ProbeResult;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;


/**
 * Attempts a single TCP connection to one endpoint and measures latency.
 * Blocks during network operation. Never throws.
 */
public class Prober {

    private static final Logger LOGGER = Logger.getLogger(Prober.class.getName());

    private final String nodeId;
    private final int timeoutMs;

    /**
     * Constructs a Prober that measures TCP connection latencies.
     * 
     * @param nodeId the node identifier executing the probes
     * @param timeoutMs the maximum blocked time for connection attempts
     */
    public Prober(String nodeId, int timeoutMs) {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.timeoutMs = timeoutMs;
    }

    /**
     * Attempt a TCP connection to the target host and port.
     * Blocks during network operation. Does not throw.
     * 
     * @param host the target hostname or IP address
     * @param port the target TCP port
     * @return a ProbeResult representing the outcome
     */
    public ProbeResult probe(String host, int port) {
        Objects.requireNonNull(host, "host must not be null");
        long startTime = System.currentTimeMillis();

        try (Socket socket = new Socket()){

            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            long latencyMs = System.currentTimeMillis() - startTime;
            return new ProbeResult(this.nodeId, host, port, latencyMs, true, Instant.now());

        } catch (Exception e) {
            LOGGER.log(Level.FINE, () -> String.format("Probe failed for %s:%d - %s", host, port, e.getMessage()));
            return new ProbeResult(this.nodeId, host, port, -1, false, Instant.now());
        }
    }

}



package src.pulse.service;

import src.pulse.model.ProbeResult;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.time.Instant;


public class Prober {

    private final String nodeId;
    private final int timeoutMs;

    public Prober (String nodeId, int timeoutMs) {
        this.nodeId = nodeId;
        this.timeoutMs = timeoutMs;
    };

    public ProbeResult probe(String host, int port) {
        long startTime = System.currentTimeMillis();

        try (Socket socket = new Socket()){

            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            long latencyMs = System.currentTimeMillis() - startTime;
            return new ProbeResult(this.nodeId, host, port, latencyMs, true, Instant.now());

        } catch (Exception e) {
            return new ProbeResult(this.nodeId, host, port, -1, false, Instant.now());

        }

    };

}



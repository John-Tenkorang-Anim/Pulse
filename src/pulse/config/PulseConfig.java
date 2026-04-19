package src.pulse.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses config.txt into typed fields.
 * Read once at startup. Immutable after construction.
 */
public class PulseConfig {

    private static final Logger LOGGER = Logger.getLogger(PulseConfig.class.getName());

    private static final Pattern KEY_VALUE = Pattern.compile("^([\\w_]+)\\s*=\\s*(.+)$");
    private static final Pattern ENDPOINT  = Pattern.compile("^([\\w.\\-]+):(\\d+)$");

    public static class EndpointAddress {
        private final String host;
        private final int port;

        public EndpointAddress(String host, int port) {
            this.host = host;
            this.port = port;
        }

        public String getHost() { return host; }
        public int getPort() { return port; }

        @Override
        public String toString() { return host + ":" + port; }
    }

    private final String nodeId;
    private final int probeIntervalSeconds;
    private final int latencyThresholdMs;
    private final int subscriberPort;
    private final int peerPort;
    private final int connectionTimeoutMs;
    private final String dbPath;
    private final double anomalyThreshold;
    private final int trainingMinSamples;
    private final List<String> peers;
    private final List<EndpointAddress> endpoints;

    private PulseConfig(String nodeId, int probeIntervalSeconds, int latencyThresholdMs, int subscriberPort, 
                        int peerPort, int connectionTimeoutMs, String dbPath, double anomalyThreshold, 
                        int trainingMinSamples, List<String> peers, List<EndpointAddress> endpoints) {
        this.nodeId = nodeId;
        this.probeIntervalSeconds = probeIntervalSeconds;
        this.latencyThresholdMs = latencyThresholdMs;
        this.subscriberPort = subscriberPort;
        this.peerPort = peerPort;
        this.connectionTimeoutMs = connectionTimeoutMs;
        this.dbPath = dbPath;
        this.anomalyThreshold = anomalyThreshold;
        this.trainingMinSamples = trainingMinSamples;
        this.peers = peers;
        this.endpoints = endpoints;
    }

    public static PulseConfig parse(String path) throws IOException {
        
        String pNodeId = null;
        Integer pProbeIntervalSeconds = null;
        Integer pLatencyThresholdMs = null;
        Integer pSubscriberPort = null;
        Integer pPeerPort = null;
        Integer pConnectionTimeoutMs = null;
        String pDbPath = null;
        Double pAnomalyThreshold = null;
        Integer pTrainingMinSamples = null;
        List<String> pPeers = new ArrayList<>();
        List<EndpointAddress> pEndpoints = new ArrayList<>();

        List<String> lines = Files.readAllLines(Paths.get(path));

        for (String line : lines) {
            line = line.trim();

            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            Matcher kvMatcher = KEY_VALUE.matcher(line);
            if (kvMatcher.matches()) {
                String key = kvMatcher.group(1);
                String value = kvMatcher.group(2);

                switch (key) {
                    case "node_id":                pNodeId = value; break;
                    case "probe_interval_seconds": pProbeIntervalSeconds = Integer.parseInt(value); break;
                    case "latency_threshold_ms":   pLatencyThresholdMs = Integer.parseInt(value); break;
                    case "subscriber_port":        pSubscriberPort = Integer.parseInt(value); break;
                    case "peer_port":              pPeerPort = Integer.parseInt(value); break;
                    case "connection_timeout_ms":  pConnectionTimeoutMs = Integer.parseInt(value); break;
                    case "db_path":                pDbPath = value; break;
                    case "anomaly_threshold":      pAnomalyThreshold = Double.parseDouble(value); break;
                    case "training_min_samples":   pTrainingMinSamples = Integer.parseInt(value); break;
                    case "peers":
                        for (String p : value.split(",")) {
                            if (!p.trim().isEmpty()) pPeers.add(p.trim());
                        }
                        break;
                    default:
                        LOGGER.warning("Unknown configuration key: " + key);
                }
                continue;
            }

            Matcher epMatcher = ENDPOINT.matcher(line);
            if (epMatcher.matches()) {
                String host = epMatcher.group(1);
                int port = Integer.parseInt(epMatcher.group(2));
                pEndpoints.add(new EndpointAddress(host, port));
                continue;
            }

            LOGGER.warning("Malformed line ignored: " + line);
        }

        if (pNodeId == null || pProbeIntervalSeconds == null || pLatencyThresholdMs == null ||
            pSubscriberPort == null || pPeerPort == null || pConnectionTimeoutMs == null ||
            pDbPath == null || pAnomalyThreshold == null || pTrainingMinSamples == null) {
            throw new IllegalArgumentException("CRITICAL ERROR: Missing required fields in config.txt!");
        }

        if (pEndpoints.isEmpty()) {
            throw new IllegalArgumentException("CRITICAL ERROR: No valid endpoints found in config.txt!");
        }
        return new PulseConfig(pNodeId, pProbeIntervalSeconds, pLatencyThresholdMs, pSubscriberPort, pPeerPort,
                pConnectionTimeoutMs, pDbPath, pAnomalyThreshold, pTrainingMinSamples, pPeers, pEndpoints);
    }

    public String getNodeId() { return nodeId; }
    public int getProbeIntervalSeconds() { return probeIntervalSeconds; }
    public int getLatencyThresholdMs() { return latencyThresholdMs; }
    public int getSubscriberPort() { return subscriberPort; }
    public int getPeerPort() { return peerPort; }
    public int getConnectionTimeoutMs() { return connectionTimeoutMs; }
    public String getDbPath() { return dbPath; }
    public double getAnomalyThreshold() { return anomalyThreshold; }
    public int getTrainingMinSamples() { return trainingMinSamples; }
    public List<String> getPeers() { return peers; }
    public List<EndpointAddress> getEndpoints() { return endpoints; }
}

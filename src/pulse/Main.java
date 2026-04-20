package src.pulse;

import src.pulse.config.PulseConfig;
import src.pulse.config.PulseConfig.EndpointAddress;
import src.pulse.dashboard.Dashboard;
import src.pulse.model.*;
import src.pulse.network.*;
import src.pulse.service.*;
import src.pulse.util.AnsiCodes;

import java.io.PrintWriter;
import java.time.Instant;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point for the Pulse health-check system.
 * Parses configuration, constructs all shared structures, and starts
 * every component in dependency order as defined by the specification.
 */
public class Main {

    private static final Logger LOGGER = Logger.getLogger(Main.class.getName());

    public static void main(String[] args) {

        PulseConfig config;
        try {
            String configPath = args.length > 0 ? args[0] : "config.txt";
            config = PulseConfig.parse(configPath);
            LOGGER.info("Configuration loaded: " + config.getNodeId());
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Failed to parse configuration", e);
            System.exit(1);
            return;
        }

        BlockingQueue<ProbeResult> rawQueue     = new LinkedBlockingQueue<>();
        BlockingQueue<AlertEvent>  alertQueue   = new LinkedBlockingQueue<>();
        BlockingQueue<ProbeResult> anomalyQueue = new LinkedBlockingQueue<>();
        BlockingQueue<Object>      dbQueue      = new LinkedBlockingQueue<>();

        ConcurrentHashMap<String, EndpointState> state         = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, NodeState>     nodeStates    = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, Double>        anomalyScores = new ConcurrentHashMap<>();

        CopyOnWriteArrayList<PrintWriter>  subscribers  = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<AlertEvent>   recentAlerts = new CopyOnWriteArrayList<>();

        DatabaseWriter db = new DatabaseWriter(dbQueue, config.getDbPath());
        db.initSchema();
        db.start();

        PeerManager peerManager = new PeerManager(
            rawQueue, alertQueue, nodeStates,
            config.getNodeId(), config.getPeers()
        );
        PeerServer peerServer = new PeerServer(config.getPeerPort(), peerManager);
        peerServer.start();

        SubscriberServer subscriberServer = new SubscriberServer(subscribers, config.getSubscriberPort());
        subscriberServer.start();

        AnomalyEngine anomalyEngine = new AnomalyEngine(
            anomalyQueue, anomalyScores, db,
            config.getNodeId(), config.getLatencyThresholdMs()
        );
        anomalyEngine.start();

        QuorumEngine quorumEngine = new QuorumEngine(state, alertQueue);
        AlertEngine alertEngine = new AlertEngine(
            rawQueue, anomalyQueue, alertQueue, dbQueue,
            state, anomalyScores, recentAlerts, quorumEngine,
            config.getLatencyThresholdMs(), config.getAnomalyThreshold()
        );
        alertEngine.start();

        Broadcaster broadcaster = new Broadcaster(alertQueue, subscribers);
        broadcaster.start();

        try {
            int webPort = System.getenv("PORT") != null ? Integer.parseInt(System.getenv("PORT")) : 8080;
            WebServer webServer = new WebServer(webPort, state, nodeStates, recentAlerts);
            webServer.start();
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Failed to start WebServer", e);
        }

        peerManager.start();

        Dashboard dashboard = new Dashboard(
            state, nodeStates, anomalyScores, recentAlerts,
            config.getNodeId(), config.getLatencyThresholdMs(),
            config.getAnomalyThreshold()
        );
        dashboard.start();

        Prober prober = new Prober(config.getNodeId(), config.getConnectionTimeoutMs());
        ScheduledExecutorService probePool = Executors.newScheduledThreadPool(
            config.getEndpoints().size(),
            r -> {
                Thread t = new Thread(r, "probe-pool");
                t.setDaemon(true);
                return t;
            }
        );

        for (EndpointAddress ep : config.getEndpoints()) {
            probePool.scheduleAtFixedRate(() -> {
                ProbeResult result = prober.probe(ep.getHost(), ep.getPort());
                try {
                    rawQueue.put(result);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 0, config.getProbeIntervalSeconds(), TimeUnit.SECONDS);
        }

        db.saveNodeSession(config.getNodeId(), Instant.now());

        System.out.print(AnsiCodes.CLEAR);
        System.out.flush();

        LOGGER.info("Pulse mesh fully initialized. Node: " + config.getNodeId());
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            LOGGER.info("Main thread interrupted, shutting down...");
            Thread.currentThread().interrupt();
        }
    }
}

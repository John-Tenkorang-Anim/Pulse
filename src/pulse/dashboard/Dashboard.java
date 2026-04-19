package src.pulse.dashboard;

import src.pulse.model.*;
import src.pulse.util.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;

import static src.pulse.util.PulseConstants.*;

/**
 * Renders the full global mesh state to the terminal every 1 second.
 * Read-only — never writes to any shared structure.
 * Runs on a ScheduledExecutorService.
 */
public class Dashboard {

    private static final Logger LOGGER = Logger.getLogger(Dashboard.class.getName());

    private static final String DIM       = "\033[2m";
    private static final String WHITE     = "\033[1;37m";
    private static final String CYAN      = "\033[1;36m";
    private static final String DIM_RED   = "\033[2;31m";
    private static final String CLEAR_EOL = "\033[K";

    private static final int BAR_LENGTH   = 10;
    private static final int GAUGE_LENGTH = 5;
    private static final char[] SPARK = {'▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'};

    private final ConcurrentHashMap<String, EndpointState> state;
    private final ConcurrentHashMap<String, NodeState> nodeStates;
    private final ConcurrentHashMap<String, Double> anomalyScores;
    private final CopyOnWriteArrayList<AlertEvent> recentAlerts;

    private final String nodeId;
    private final int latencyThresholdMs;
    private final double anomalyThreshold;

    private int frame = 0;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dashboard");
        t.setDaemon(true);
        return t;
    });

    /**
     * Constructs the Dashboard with all required read-only dependencies.
     *
     * @param state            global endpoint state table
     * @param nodeStates       peer node health tracking map
     * @param anomalyScores    live anomaly scores from AnomalyEngine
     * @param recentAlerts     shared list of recent alerts for display
     * @param nodeId           identifier of the local node
     * @param latencyThresholdMs latency ceiling for bar rendering
     * @param anomalyThreshold anomaly score ceiling for color highlighting
     */
    public Dashboard(ConcurrentHashMap<String, EndpointState> state,
                     ConcurrentHashMap<String, NodeState> nodeStates,
                     ConcurrentHashMap<String, Double> anomalyScores,
                     CopyOnWriteArrayList<AlertEvent> recentAlerts,
                     String nodeId,
                     int latencyThresholdMs,
                     double anomalyThreshold) {
        this.state            = Objects.requireNonNull(state, "state must not be null");
        this.nodeStates       = Objects.requireNonNull(nodeStates, "nodeStates must not be null");
        this.anomalyScores    = Objects.requireNonNull(anomalyScores, "anomalyScores must not be null");
        this.recentAlerts     = Objects.requireNonNull(recentAlerts, "recentAlerts must not be null");
        this.nodeId           = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.latencyThresholdMs = latencyThresholdMs;
        this.anomalyThreshold   = anomalyThreshold;
    }

    /**
     * Starts the scheduled render loop, firing every DASHBOARD_REFRESH_MS.
     */
    public void start() {
        scheduler.scheduleAtFixedRate(this::render, 0, DASHBOARD_REFRESH_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Stops the scheduled render loop.
     */
    public void stop() {
        scheduler.shutdownNow();
    }



    private void render() {
        try {
            frame++;
            StringBuilder sb = new StringBuilder(4096);
            sb.append(AnsiCodes.HOME);

            renderHeader(sb);
            renderEndpointTable(sb);
            renderNodeHealth(sb);
            renderRecentAlerts(sb);

            for (int i = 0; i < 8; i++) {
                line(sb, "");
            }

            System.out.print(sb);
            System.out.flush();
        } catch (Exception e) {
            LOGGER.warning("Dashboard render error: " + e.getMessage());
        }
    }



    private void renderHeader(StringBuilder sb) {
        int nodeCount = 1 + nodeStates.size();
        String time = TimeUtils.formatTime(Instant.now());

        String heartColor = (frame % 2 == 0) ? AnsiCodes.RED : DIM_RED;
        String heart = heartColor + "♥" + AnsiCodes.RESET;

        Map<String, List<EndpointState>> endpoints = groupByEndpoint();
        int totalProbes = 0;
        for (EndpointState es : state.values()) {
            if (es.getNodeId().equals(nodeId)) totalProbes += es.getTotalProbes();
        }

        line(sb, "");
        line(sb, "  " + heart + "  " + WHITE + "P U L S E   M E S H" + AnsiCodes.RESET
            + "                                        "
            + DIM + nodeCount + " node" + (nodeCount == 1 ? "" : "s")
            + " · " + nodeId + " · " + time + AnsiCodes.RESET);
        line(sb, "  " + CYAN + "═".repeat(96) + AnsiCodes.RESET);
        line(sb, "  " + DIM + endpoints.size() + " endpoints · "
            + totalProbes + " probes · "
            + recentAlerts.size() + " alert" + (recentAlerts.size() == 1 ? "" : "s")
            + AnsiCodes.RESET);
        line(sb, "");
    }



    private void renderEndpointTable(StringBuilder sb) {
        line(sb, "  " + CYAN + "▸" + AnsiCodes.RESET + WHITE + " ENDPOINTS"
            + AnsiCodes.RESET + " " + DIM + "─".repeat(84) + AnsiCodes.RESET);
        line(sb, "");

        line(sb, DIM + String.format("    %-22s %-9s %-16s %-10s %-7s %-7s %-9s %-5s %-5s %s",
            "ENDPOINT", "STATUS", "LATENCY", "HISTORY", "UPTIME", "SCORE", "ANOMALY", "TREND", "MESH", "QUORUM")
            + AnsiCodes.RESET);
        line(sb, "    " + DIM + "╌".repeat(92) + AnsiCodes.RESET);

        Map<String, List<EndpointState>> byEndpoint = groupByEndpoint();

        if (byEndpoint.isEmpty()) {
            line(sb, "    " + DIM + "Waiting for probe data..." + AnsiCodes.RESET);
        }

        for (var entry : byEndpoint.entrySet()) {
            String endpoint = entry.getKey();
            List<EndpointState> group = entry.getValue();

            EndpointState local = findLocalState(group);
            if (local == null) continue;

            renderEndpointRow(sb, endpoint, local, group);
        }
        line(sb, "");
    }

    private void renderEndpointRow(StringBuilder sb, String endpoint,
                                    EndpointState local, List<EndpointState> group) {
        Status status = local.getCurrentStatus();
        String statusColor = colorForStatus(status);
        String statusText = formatStatus(status);

        String latencyBar = buildLatencyBar(local.getLatencyMs());
        String sparkline = buildSparkline(local);

        String uptime = local.getTotalProbes() > 0
            ? String.format("%.1f%%", (double) local.getSuccessfulProbes() / local.getTotalProbes() * 100)
            : "n/a";

        String scoreGauge = buildScoreGauge(local.getPulseScore());

        String epKey = local.getHost() + ":" + local.getPort();
        Double anomaly = anomalyScores.get(epKey);
        boolean isTrained = anomaly != null && anomaly > 0.0;
        String anomalyText = isTrained ? String.format("%.2f", anomaly) : "training";
        String anomalyColor = (isTrained && anomaly > anomalyThreshold) ? AnsiCodes.MAGENTA : DIM;

        Trend trend = computeTrend(local);
        String trendArrow = trendArrow(trend);

        String meshDots = buildMeshDots(local.getHost(), local.getPort(), group);

        Verdict verdict = computeQuorum(group);
        String verdictColor = colorForVerdict(verdict);

        StringBuilder row = new StringBuilder();
        row.append("    ");
        row.append(pad(endpoint, 22)).append(' ');
        row.append(statusColor).append(pad(statusText, 9)).append(AnsiCodes.RESET).append(' ');
        row.append(latencyBar).append(' ');
        row.append(sparkline).append(' ');
        row.append(pad(uptime, 7)).append(' ');
        row.append(scoreGauge).append("  ");
        row.append(anomalyColor).append(pad(anomalyText, 9)).append(AnsiCodes.RESET).append(' ');
        row.append(trendArrow).append("  ");
        row.append(meshDots).append("  ");
        row.append(verdictColor).append(verdict.name()).append(AnsiCodes.RESET);

        line(sb, row.toString());
    }



    private void renderNodeHealth(StringBuilder sb) {
        line(sb, "  " + CYAN + "▸" + AnsiCodes.RESET + WHITE + " NODE HEALTH"
            + AnsiCodes.RESET + " " + DIM + "─".repeat(82) + AnsiCodes.RESET);
        line(sb, "");

        line(sb, DIM + String.format("    %-14s %-14s %-16s %s",
            "NODE", "STATUS", "HEARTBEAT", "RTT") + AnsiCodes.RESET);
        line(sb, "    " + DIM + "╌".repeat(60) + AnsiCodes.RESET);

        if (nodeStates.isEmpty()) {
            line(sb, "    " + DIM + "Standalone mode — no peers configured." + AnsiCodes.RESET);
        }

        for (NodeState ns : nodeStates.values()) {
            String statusColor = colorForNodeStatus(ns.getStatus());
            String statusText = "● " + ns.getStatus().name();

            long secsAgo = TimeUtils.secondsSince(ns.getLastHeartbeat());
            String beat = secsAgo + "s ago";
            String beatColor = secsAgo <= 5 ? AnsiCodes.GREEN
                             : secsAgo <= 15 ? AnsiCodes.YELLOW
                             : AnsiCodes.RED;

            String rtt = ns.getRttMs() >= 0 ? ns.getRttMs() + "ms" : "—";

            StringBuilder row = new StringBuilder();
            row.append("    ");
            row.append(pad(ns.getNodeId(), 14)).append(' ');
            row.append(statusColor).append(pad(statusText, 14)).append(AnsiCodes.RESET).append(' ');
            row.append(beatColor).append(pad(beat, 16)).append(AnsiCodes.RESET).append(' ');
            row.append(rtt);

            line(sb, row.toString());
        }
        line(sb, "");
    }



    private void renderRecentAlerts(StringBuilder sb) {
        line(sb, "  " + CYAN + "▸" + AnsiCodes.RESET + WHITE + " ALERTS"
            + AnsiCodes.RESET + " " + DIM + "─".repeat(87) + AnsiCodes.RESET);
        line(sb, "");

        List<AlertEvent> alerts = new ArrayList<>(recentAlerts);
        if (alerts.isEmpty()) {
            line(sb, "    " + DIM + "No alerts yet." + AnsiCodes.RESET);
        }

        int start = Math.max(0, alerts.size() - RECENT_ALERTS_SIZE);
        for (int i = alerts.size() - 1; i >= start; i--) {
            AlertEvent a = alerts.get(i);
            String time = TimeUtils.formatTime(a.timestamp());
            String typeColor = colorForAlertType(a.type());

            StringBuilder row = new StringBuilder();
            row.append("    ");
            row.append(DIM).append(time).append(AnsiCodes.RESET).append("  ");
            row.append(typeColor).append("▪ ").append(pad(a.type().name(), 12)).append(AnsiCodes.RESET);
            row.append(pad(a.host(), 24));
            row.append(DIM).append(a.message()).append(AnsiCodes.RESET);

            line(sb, row.toString());
        }
        line(sb, "");
    }



    private String buildLatencyBar(long latencyMs) {
        if (latencyMs < 0) {
            return DIM + "░".repeat(BAR_LENGTH) + "   n/a" + AnsiCodes.RESET;
        }

        int filled = (int) Math.min(BAR_LENGTH, (latencyMs * BAR_LENGTH) / latencyThresholdMs);
        int empty = BAR_LENGTH - filled;

        String barColor = filled <= 6 ? AnsiCodes.GREEN
                        : filled <= 8 ? AnsiCodes.YELLOW
                        : AnsiCodes.RED;

        return barColor + "█".repeat(filled) + AnsiCodes.RESET
             + DIM + "░".repeat(empty) + AnsiCodes.RESET
             + String.format(" %4dms", latencyMs);
    }

    private String buildSparkline(EndpointState es) {
        LinkedList<ProbeResult> history = es.getHistory();
        StringBuilder spark = new StringBuilder();

        int pad = HISTORY_WINDOW_SIZE - history.size();
        for (int i = 0; i < pad; i++) {
            spark.append(' ');
        }

        for (ProbeResult pr : history) {
            if (!pr.reachable()) {
                spark.append(AnsiCodes.RED).append(SPARK[7]).append(AnsiCodes.RESET);
            } else {
                int level = (int) Math.min(7, (pr.latencyMs() * 8) / latencyThresholdMs);
                String color = level <= 4 ? AnsiCodes.GREEN
                             : level <= 6 ? AnsiCodes.YELLOW
                             : AnsiCodes.RED;
                spark.append(color).append(SPARK[level]).append(AnsiCodes.RESET);
            }
        }
        return spark.toString();
    }

    private String buildScoreGauge(int score) {
        int filled = Math.min(GAUGE_LENGTH, score * GAUGE_LENGTH / 100);
        int empty = GAUGE_LENGTH - filled;

        String color = score >= 80 ? AnsiCodes.GREEN
                     : score >= 50 ? AnsiCodes.YELLOW
                     : AnsiCodes.RED;

        return color + "█".repeat(filled) + AnsiCodes.RESET
             + DIM + "░".repeat(empty) + AnsiCodes.RESET;
    }

    private String trendArrow(Trend trend) {
        switch (trend) {
            case IMPROVING: return AnsiCodes.GREEN  + " ↑" + AnsiCodes.RESET;
            case DEGRADING: return AnsiCodes.RED    + " ↓" + AnsiCodes.RESET;
            default:        return AnsiCodes.YELLOW + " →" + AnsiCodes.RESET;
        }
    }

    private String buildMeshDots(String host, int port, List<EndpointState> group) {
        StringBuilder dots = new StringBuilder();
        for (EndpointState es : group) {
            Status s = es.getCurrentStatus();
            String color = colorForStatus(s);
            dots.append(color).append("●").append(AnsiCodes.RESET);
        }

        int remaining = (1 + nodeStates.size()) - group.size();
        for (int i = 0; i < remaining; i++) {
            dots.append(DIM).append("○").append(AnsiCodes.RESET);
        }
        return dots.toString();
    }



    private Verdict computeQuorum(List<EndpointState> group) {
        int upVotes = 0;
        int downVotes = 0;

        for (EndpointState es : group) {
            Status s = es.getCurrentStatus();
            if (s == Status.UP || s == Status.DEGRADED) upVotes++;
            else if (s == Status.DOWN || s == Status.CRITICAL) downVotes++;
        }

        int totalNodes = upVotes + downVotes;
        if (totalNodes == 0) return Verdict.HEALTHY;
        if (upVotes > 0 && downVotes > 0) return Verdict.SPLIT_BRAIN;
        if (downVotes > totalNodes / 2) return Verdict.CRITICAL;
        if (downVotes > 0) return Verdict.DEGRADED;
        return Verdict.HEALTHY;
    }



    private Trend computeTrend(EndpointState es) {
        if (es.getPulseScore() > es.getPrevPulseScore()) return Trend.IMPROVING;
        if (es.getPulseScore() < es.getPrevPulseScore()) return Trend.DEGRADING;
        return Trend.STABLE;
    }

    private Map<String, List<EndpointState>> groupByEndpoint() {
        Map<String, List<EndpointState>> map = new LinkedHashMap<>();
        for (EndpointState es : state.values()) {
            String key = es.getHost() + ":" + es.getPort();
            map.computeIfAbsent(key, k -> new ArrayList<>()).add(es);
        }
        return map;
    }

    private EndpointState findLocalState(List<EndpointState> group) {
        for (EndpointState es : group) {
            if (es.getNodeId().equals(nodeId)) return es;
        }
        return group.isEmpty() ? null : group.get(0);
    }

    private String formatStatus(Status status) {
        switch (status) {
            case UP:       return "● UP";
            case DEGRADED: return "● DEGRD";
            case DOWN:     return "● DOWN";
            case CRITICAL: return "● CRIT";
            default:       return "○ ?";
        }
    }

    private String colorForStatus(Status status) {
        switch (status) {
            case UP:       return AnsiCodes.GREEN;
            case DEGRADED: return AnsiCodes.YELLOW;
            case DOWN:
            case CRITICAL: return AnsiCodes.RED;
            default:       return DIM;
        }
    }

    private String colorForNodeStatus(NodeStatus status) {
        switch (status) {
            case CONNECTED: return AnsiCodes.GREEN;
            case DEGRADED:  return AnsiCodes.YELLOW;
            case LOST:      return AnsiCodes.MAGENTA;
            default:        return DIM;
        }
    }

    private String colorForVerdict(Verdict verdict) {
        switch (verdict) {
            case HEALTHY:     return AnsiCodes.GREEN;
            case DEGRADED:    return AnsiCodes.YELLOW;
            case CRITICAL:    return AnsiCodes.RED;
            case SPLIT_BRAIN: return AnsiCodes.MAGENTA;
            default:          return DIM;
        }
    }

    private String colorForAlertType(AlertType type) {
        switch (type) {
            case UP:
            case RECOVERY:    return AnsiCodes.GREEN;
            case DEGRADED:
            case SCORE_DROP:  return AnsiCodes.YELLOW;
            case DOWN:
            case CRITICAL:    return AnsiCodes.RED;
            case ANOMALY:
            case SPLIT_BRAIN:
            case NODE_WARN:
            case NODE_LOST:   return AnsiCodes.MAGENTA;
            default:          return DIM;
        }
    }

    private String pad(String s, int width) {
        if (s.length() >= width) return s.substring(0, width);
        return s + " ".repeat(width - s.length());
    }

    private void line(StringBuilder sb, String content) {
        sb.append(content).append(CLEAR_EOL).append('\n');
    }
}

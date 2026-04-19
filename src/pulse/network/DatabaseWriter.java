package src.pulse.network;
import src.pulse.model.*;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.*;
import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persists ProbeResults and AlertEvents to SQLite.
 * Sole owner of the JDBC connection. Runs on a single dedicated thread.
 */
public class DatabaseWriter {

    private static final Logger LOGGER = Logger.getLogger(DatabaseWriter.class.getName());

    private final BlockingQueue<Object> dbQueue;
    private final String dbPath;
    private Connection conn;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "database-writer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    /**
     * Constructs a DatabaseWriter that monitors a queue and flushes objects to SQLite.
     * 
     * @param dbQueue the blocking queue containing objects to write
     * @param dbPath the path to the SQLite database file
     */
    public DatabaseWriter(BlockingQueue<Object> dbQueue, String dbPath) {
        this.dbQueue = Objects.requireNonNull(dbQueue, "dbQueue must not be null");
        this.dbPath  = Objects.requireNonNull(dbPath, "dbPath must not be null");
    }

    /**
     * Initializes the SQLite database schema if the tables do not exist.
     * This establishes the sole JDBC connection utilized by this writer.
     */
    public void initSchema() {
        try {
            Class.forName("org.sqlite.JDBC");
            this.conn = DriverManager.getConnection("jdbc:sqlite:" + this.dbPath);
            Statement stmt = this.conn.createStatement();

            stmt.execute("CREATE TABLE IF NOT EXISTS probe_results (" +
                "id         INTEGER PRIMARY KEY AUTOINCREMENT," +
                "node_id    TEXT    NOT NULL," +
                "host       TEXT    NOT NULL," +
                "port       INTEGER NOT NULL," +
                "latency_ms INTEGER NOT NULL," +
                "reachable  INTEGER NOT NULL," +
                "probed_at  TEXT    NOT NULL" +
            ")");

            stmt.execute("CREATE TABLE IF NOT EXISTS alert_events (" +
                "id            INTEGER PRIMARY KEY AUTOINCREMENT," +
                "node_id       TEXT    NOT NULL," +
                "host          TEXT    NOT NULL," +
                "alert_type    TEXT    NOT NULL," +
                "message       TEXT    NOT NULL," +
                "score         INTEGER NOT NULL," +
                "anomaly_score REAL    NOT NULL," +
                "trend         TEXT    NOT NULL," +
                "emitted_at    TEXT    NOT NULL" +
            ")");

            stmt.execute("CREATE TABLE IF NOT EXISTS autoencoder_weights (" +
                "id           INTEGER PRIMARY KEY AUTOINCREMENT," +
                "node_id      TEXT    NOT NULL," +
                "host         TEXT    NOT NULL," +
                "port         INTEGER NOT NULL," +
                "weights_json TEXT    NOT NULL," +
                "trained_at   TEXT    NOT NULL," +
                "sample_count INTEGER NOT NULL," +
                "UNIQUE (node_id, host, port)" +
            ")");

            stmt.execute("CREATE TABLE IF NOT EXISTS node_sessions (" +
                "id           INTEGER PRIMARY KEY AUTOINCREMENT," +
                "node_id      TEXT    NOT NULL UNIQUE," +
                "started_at   TEXT    NOT NULL," +
                "last_seen_at TEXT    NOT NULL" +
            ")");

            stmt.execute("CREATE INDEX IF NOT EXISTS idx_probe_results " +
                "ON probe_results (node_id, host, port, probed_at)");

            stmt.execute("CREATE INDEX IF NOT EXISTS idx_alert_events " +
                "ON alert_events (host, emitted_at)");

            stmt.close();

        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "Fatal: database initialization failed: " + e.getMessage(), e);
            System.exit(1);
        }
    }

    /**
     * Starts the asynchronous polling loop to write to the database.
     */
    public void start() {
        executor.submit(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    Object item = dbQueue.take();
                    if (item instanceof ProbeResult r) {
                        insertProbeResult(r);
                    } else if (item instanceof AlertEvent e) {
                        insertAlertEvent(e);
                    } else {
                        LOGGER.warning("Unknown item type in db queue: " + item.getClass().getName());
                    }
                } catch (InterruptedException e) {
                    LOGGER.log(Level.WARNING, "DatabaseWriter interrupted, stopping...");
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in DatabaseWriter loop", e);
                }
            }
        });
    }

    /**
     * Inserts a ProbeResult to the database.
     * 
     * @param r the ProbeResult to insert
     */
    public void insertProbeResult(ProbeResult r) {
        String sql = "INSERT INTO probe_results " +
                     "(node_id, host, port, latency_ms, reachable, probed_at) " +
                     "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, r.nodeId());
            ps.setString(2, r.host());
            ps.setInt   (3, r.port());
            ps.setLong  (4, r.latencyMs());
            ps.setInt   (5, r.reachable() ? 1 : 0);
            ps.setString(6, r.timestamp().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to insert ProbeResult", e);
        }
    }

    /**
     * Inserts an AlertEvent to the database.
     * 
     * @param e the AlertEvent to insert
     */
    public void insertAlertEvent(AlertEvent e) {
        String sql = "INSERT INTO alert_events " +
                     "(node_id, host, alert_type, message, score, " +
                     "anomaly_score, trend, emitted_at) " +
                     "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, e.nodeId());
            ps.setString(2, e.host());
            ps.setString(3, e.type().name());
            ps.setString(4, e.message());
            ps.setInt   (5, e.score());
            ps.setDouble(6, e.anomalyScore());
            ps.setString(7, e.trend().name());
            ps.setString(8, e.timestamp().toString());
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOGGER.log(Level.SEVERE, "Failed to insert AlertEvent", ex);
        }
    }

    /**
     * Loads the latency history from the probe_results table for training.
     * 
     * @param nodeId the node id
     * @param host the endpoint host
     * @param port the endpoint port
     * @param limit maximum history entries to load
     * @return List of recent latency durations
     */
    public List<Long> loadLatencyHistory(String nodeId, String host, int port, int limit) {
        List<Long> values = new ArrayList<>();
        String sql = "SELECT latency_ms FROM probe_results " +
                     "WHERE node_id=? AND host=? AND port=? AND reachable=1 " +
                     "ORDER BY probed_at DESC LIMIT ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, nodeId);
            ps.setString(2, host);
            ps.setInt   (3, port);
            ps.setInt   (4, limit);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                values.add(rs.getLong("latency_ms"));
            }
            rs.close();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to load latency history", e);
        }
        return values;
    }

    /**
     * Persists trained autoencoder weights to the database.
     *
     * @param nodeId the node that trained this model
     * @param model the trained AnomalyModel to persist
     */
    public void saveWeights(String nodeId, AnomalyModel model) {
        String sql = "INSERT OR REPLACE INTO autoencoder_weights " +
                     "(node_id, host, port, weights_json, trained_at, sample_count) " +
                     "VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, nodeId);
            ps.setString(2, model.getHost());
            ps.setInt   (3, model.getPort());
            ps.setString(4, serializeWeights(model));
            ps.setString(5, Instant.now().toString());
            ps.setInt   (6, model.getSampleCount());
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to save weights", e);
        }
    }

    /**
     * Loads previously saved autoencoder weights from the database.
     *
     * @param nodeId the node that owns the model
     * @param host the endpoint host
     * @param port the endpoint port
     * @return the deserialized AnomalyModel, or empty if none exists
     */
    public Optional<AnomalyModel> loadWeights(String nodeId, String host, int port) {
        String sql = "SELECT weights_json, sample_count FROM autoencoder_weights " +
                     "WHERE node_id=? AND host=? AND port=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, nodeId);
            ps.setString(2, host);
            ps.setInt   (3, port);
            ResultSet rs = ps.executeQuery();
            if (rs.next()) {
                String json        = rs.getString("weights_json");
                int    sampleCount = rs.getInt("sample_count");
                rs.close();
                return Optional.of(deserializeWeights(json, host, port, sampleCount));
            }
            rs.close();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to load weights", e);
        }
        return Optional.empty();
    }

    /**
     * Records the node startup session in the database.
     *
     * @param nodeId the node identifier
     * @param startedAt the timestamp of node startup
     */
    public void saveNodeSession(String nodeId, Instant startedAt) {
        String sql = "INSERT INTO node_sessions (node_id, started_at, last_seen_at) " +
                     "VALUES (?, ?, ?) " +
                     "ON CONFLICT(node_id) DO UPDATE SET " +
                     "last_seen_at = excluded.last_seen_at";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, nodeId);
            ps.setString(2, startedAt.toString());
            ps.setString(3, startedAt.toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to save node session", e);
        }
    }

    /**
     * Updates the last-seen timestamp for a node session.
     *
     * @param nodeId the node identifier
     * @param lastSeen the most recent checkpoint timestamp
     */
    public void updateNodeSession(String nodeId, Instant lastSeen) {
        String sql = "UPDATE node_sessions SET last_seen_at = ? WHERE node_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, lastSeen.toString());
            ps.setString(2, nodeId);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOGGER.log(Level.SEVERE, "Failed to update node session", e);
        }
    }

    private String serializeWeights(AnomalyModel model) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"inputWeights\":" ).append(matrix2d(model.getInputWeights())).append(",");
        sb.append("\"outputWeights\":").append(matrix2d(model.getOutputWeights())).append(",");
        sb.append("\"inputBias\":"    ).append(array1d(model.getInputBias())).append(",");
        sb.append("\"outputBias\":"   ).append(array1d(model.getOutputBias()));
        sb.append("}");
        return sb.toString();
    }

    private String matrix2d(double[][] m) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < m.length; i++) {
            sb.append(array1d(m[i]));
            if (i < m.length - 1) sb.append(",");
        }
        return sb.append("]").toString();
    }

    private String array1d(double[] arr) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < arr.length; i++) {
            sb.append(arr[i]);
            if (i < arr.length - 1) sb.append(",");
        }
        return sb.append("]").toString();
    }

    private AnomalyModel deserializeWeights(String json, String host, int port, int sampleCount) {
        String clean = json.replace("{\"inputWeights\":", "")
                           .replace(",\"outputWeights\":", ",")
                           .replace(",\"inputBias\":", ",")
                           .replace(",\"outputBias\":", "")
                           .replace("}", "")
                           .replace("[", "")
                           .replace("]", "");

        String[] parts = clean.split(",");
        int idx = 0;

        double[][] inputWeights = new double[AnomalyModel.AUTOENCODER_HIDDEN_SIZE]
                                            [AnomalyModel.AUTOENCODER_INPUT_SIZE];
        for (int i = 0; i < AnomalyModel.AUTOENCODER_HIDDEN_SIZE; i++)
            for (int j = 0; j < AnomalyModel.AUTOENCODER_INPUT_SIZE; j++)
                inputWeights[i][j] = Double.parseDouble(parts[idx++].trim());

        double[][] outputWeights = new double[AnomalyModel.AUTOENCODER_INPUT_SIZE]
                                             [AnomalyModel.AUTOENCODER_HIDDEN_SIZE];
        for (int i = 0; i < AnomalyModel.AUTOENCODER_INPUT_SIZE; i++)
            for (int j = 0; j < AnomalyModel.AUTOENCODER_HIDDEN_SIZE; j++)
                outputWeights[i][j] = Double.parseDouble(parts[idx++].trim());

        double[] inputBias = new double[AnomalyModel.AUTOENCODER_HIDDEN_SIZE];
        for (int i = 0; i < AnomalyModel.AUTOENCODER_HIDDEN_SIZE; i++)
            inputBias[i] = Double.parseDouble(parts[idx++].trim());

        double[] outputBias = new double[AnomalyModel.AUTOENCODER_INPUT_SIZE];
        for (int i = 0; i < AnomalyModel.AUTOENCODER_INPUT_SIZE; i++)
            outputBias[i] = Double.parseDouble(parts[idx++].trim());

        AnomalyModel model = new AnomalyModel(host, port);
        model.setInputWeights(inputWeights);
        model.setOutputWeights(outputWeights);
        model.setInputBias(inputBias);
        model.setOutputBias(outputBias);
        model.setSampleCount(sampleCount);
        model.setTrained(true);
        return model;
    }

    public void stop() {
        running = false;
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                LOGGER.warning("Executor failed to terminate gracefully.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
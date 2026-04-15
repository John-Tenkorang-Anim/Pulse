package src.pulse.util;

public final class PulseConstants {

    // Prevent instantiation
    private PulseConstants() {}

    // Network & Timing
    public static final int PROBE_INTERVAL_SECONDS = 5;
    public static final int LATENCY_THRESHOLD_MS = 200;
    public static final int SUBSCRIBER_PORT = 9000;
    public static final int PEER_PORT = 9001;
    public static final int CONNECTION_TIMEOUT_MS = 3000;
    
    // Core Engine
    public static final int HISTORY_WINDOW_SIZE = 10;
    public static final int CRITICAL_THRESHOLD = 3;
    public static final int SCORE_DROP_THRESHOLD = 10;
    
    // Dashboard & Peer
    public static final int RECENT_ALERTS_SIZE = 5;
    public static final int DASHBOARD_REFRESH_MS = 1000;
    public static final int HEARTBEAT_INTERVAL_MS = 2000;
    public static final int NODE_DEGRADED_TIMEOUT_MS = 10000;
    public static final int NODE_LOST_TIMEOUT_MS = 30000;
    public static final int PEER_RECONNECT_INTERVAL_MS = 10000;

    // AI / Anomaly Engine
    public static final int AUTOENCODER_INPUT_SIZE = 10;
    public static final int AUTOENCODER_HIDDEN_SIZE = 4;
    public static final int TRAINING_MIN_SAMPLES = 50;
    public static final int TRAINING_EPOCHS = 50;
    public static final double LEARNING_RATE = 0.01;
    public static final int RETRAIN_INTERVAL = 100;
    public static final double ANOMALY_SCALE = 5.0;
    public static final double ANOMALY_THRESHOLD = 0.7;

}

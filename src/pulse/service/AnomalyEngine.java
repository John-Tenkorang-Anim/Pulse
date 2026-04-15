package src.pulse.service;
import src.pulse.model.*;
import src.pulse.network.DatabaseWriter;

import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

import static src.pulse.util.PulseConstants.*;

public class AnomalyEngine {

    private static final Logger LOGGER = Logger.getLogger(AnomalyEngine.class.getName());
    private static final int    HISTORY_LOAD_LIMIT   = 200;

    private final BlockingQueue<ProbeResult>      anomalyQueue;
    private final ConcurrentHashMap<String, Double> anomalyScores;
    private final DatabaseWriter                  db;
    private final String                          nodeId;
    private final int                             latencyThresholdMs;

    // one AnomalyModel per "host:port" key
    private final Map<String, AnomalyModel> models = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "anomaly-engine");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    public AnomalyEngine(BlockingQueue<ProbeResult> anomalyQueue,
                         ConcurrentHashMap<String, Double> anomalyScores,
                         DatabaseWriter db,
                         String nodeId,
                         int latencyThresholdMs) {
        this.anomalyQueue       = anomalyQueue;
        this.anomalyScores      = anomalyScores;
        this.db                 = db;
        this.nodeId             = nodeId;
        this.latencyThresholdMs = latencyThresholdMs;
    }

    /**
     * Called before start(). Loads saved weights from database for
     * every endpoint so training survives restarts.
     * 
     * @param endpoints a list of "host:port" strings
     */
    public void loadSavedModels(List<String> endpoints) {
        Objects.requireNonNull(endpoints, "Endpoints list must not be null");
        for (String endpoint : endpoints) {
            String[] parts = endpoint.split(":");
            String host = parts[0];
            int    port = Integer.parseInt(parts[1]);
            String key  = key(host, port);

            db.loadWeights(nodeId, host, port).ifPresentOrElse(
                model -> {
                    models.put(key, model);
                    LOGGER.info("Loaded saved model for " + key);
                },
                () -> {
                    models.put(key, new AnomalyModel(host, port));
                    LOGGER.info("Created new model for " + key);
                }
            );
        }
    }

    /**
     * Starts the processing loop on a dedicated thread.
     */
    public void start() {
        executor.submit(() -> {
            LOGGER.info("AnomalyEngine started successfully.");
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    ProbeResult result = anomalyQueue.take();
                    process(result);
                } catch (InterruptedException e) {
                    LOGGER.log(Level.WARNING, "AnomalyEngine interrupted, stopping...", e);
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in AnomalyEngine loop", e);
                }
            }
        });
    }

    /**
     * Processes one ProbeResult: updates the model, runs inference
     * or training, updates the anomaly score.
     * 
     * @param result the ProbeResult to process
     */
    private void process(ProbeResult result) {
        String key   = key(result.host(), result.port());
        AnomalyModel model = models.computeIfAbsent(
            key, k -> new AnomalyModel(result.host(), result.port())
        );

        model.setSampleCount(model.getSampleCount() + 1);
        int count = model.getSampleCount();

        if (count < TRAINING_MIN_SAMPLES) {
            // not enough data yet — score stays 0.0
            anomalyScores.put(key, 0.0);
            return;
        }

        if (count == TRAINING_MIN_SAMPLES) {
            // just crossed the threshold — train for the first time
            trainModel(model);
        } else if (count % RETRAIN_INTERVAL == 0) {
            // periodic retrain on full history
            trainModel(model);
        }

        if (model.isTrained()) {
            double[] input = buildInputWindow(result.host(), result.port());
            if (input != null) {
                double error        = reconstructionError(model, input);
                double anomalyScore = sigmoid(error * ANOMALY_SCALE);
                anomalyScores.put(key, anomalyScore);
            }
        }
    }

    /**
     * Loads the last HISTORY_LOAD_LIMIT latency values from the
     * database, normalizes them, builds sliding windows of size 10,
     * and runs SGD for TRAINING_EPOCHS passes.
     * 
     * @param model the AnomalyModel to train
     */
    private void trainModel(AnomalyModel model) {
        List<Long> history = db.loadLatencyHistory(
            nodeId, model.getHost(), model.getPort(), HISTORY_LOAD_LIMIT
        );

        if (history.size() < AnomalyModel.AUTOENCODER_INPUT_SIZE) {
            return; // not enough data to form even one window
        }

        // normalize
        double[] normalized = new double[history.size()];
        for (int i = 0; i < history.size(); i++) {
            normalized[i] = normalize(history.get(i));
        }

        // build sliding windows
        List<double[]> windows = new ArrayList<>();
        int windowSize = AnomalyModel.AUTOENCODER_INPUT_SIZE;
        for (int i = 0; i <= normalized.length - windowSize; i++) {
            double[] window = new double[windowSize];
            System.arraycopy(normalized, i, window, 0, windowSize);
            windows.add(window);
        }

        // SGD — TRAINING_EPOCHS passes over all windows
        for (int epoch = 0; epoch < TRAINING_EPOCHS; epoch++) {
            for (double[] window : windows) {
                sgdStep(model, window);
            }
        }

        model.setTrained(true);
        db.saveWeights(nodeId, model);
        LOGGER.info(String.format("Trained model for %s on %d windows.",
            key(model.getHost(), model.getPort()),
            windows.size()));
    }

    /**
     * Runs one forward + backward pass and updates weights in place.
     * 
     * @param model the AnomalyModel to update
     * @param input the structural input array
     */
    private void sgdStep(AnomalyModel model, double[] input) {
        int inputSize  = AnomalyModel.AUTOENCODER_INPUT_SIZE;
        int hiddenSize = AnomalyModel.AUTOENCODER_HIDDEN_SIZE;

        double[][] iW = model.getInputWeights();
        double[][] oW = model.getOutputWeights();
        double[]   iB = model.getInputBias();
        double[]   oB = model.getOutputBias();

        // --- forward pass ---

        // hidden layer: hiddenRaw[j] = sum(iW[j][k] * input[k]) + iB[j]
        double[] hiddenRaw = new double[hiddenSize];
        for (int j = 0; j < hiddenSize; j++) {
            hiddenRaw[j] = iB[j];
            for (int k = 0; k < inputSize; k++) {
                hiddenRaw[j] += iW[j][k] * input[k];
            }
        }

        // apply relu
        double[] hidden = new double[hiddenSize];
        for (int j = 0; j < hiddenSize; j++) {
            hidden[j] = relu(hiddenRaw[j]);
        }

        // output layer: output[i] = sum(oW[i][j] * hidden[j]) + oB[i]
        double[] output = new double[inputSize];
        for (int i = 0; i < inputSize; i++) {
            output[i] = oB[i];
            for (int j = 0; j < hiddenSize; j++) {
                output[i] += oW[i][j] * hidden[j];
            }
        }

        // --- backward pass ---

        // gradient of MSE loss w.r.t. output
        double[] dOutput = new double[inputSize];
        for (int i = 0; i < inputSize; i++) {
            dOutput[i] = 2.0 * (output[i] - input[i]) / inputSize;
        }

        // gradient w.r.t. hidden (chain rule through outputWeights)
        double[] dHidden = new double[hiddenSize];
        for (int j = 0; j < hiddenSize; j++) {
            double sum = 0.0;
            for (int i = 0; i < inputSize; i++) {
                sum += dOutput[i] * oW[i][j];
            }
            dHidden[j] = sum * reluDerivative(hiddenRaw[j]);
        }

        // --- weight updates ---

        // output weights and bias
        for (int i = 0; i < inputSize; i++) {
            for (int j = 0; j < hiddenSize; j++) {
                oW[i][j] -= LEARNING_RATE * dOutput[i] * hidden[j];
            }
            oB[i] -= LEARNING_RATE * dOutput[i];
        }

        // input weights and bias
        for (int j = 0; j < hiddenSize; j++) {
            for (int k = 0; k < inputSize; k++) {
                iW[j][k] -= LEARNING_RATE * dHidden[j] * input[k];
            }
            iB[j] -= LEARNING_RATE * dHidden[j];
        }
    }

    /**
     * Runs a forward pass and returns the MSE reconstruction error.
     * Used during inference (not training).
     * 
     * @param model the AnomalyModel to test
     * @param input the data array to check
     * @return the Mean Squared Error (MSE) reconstruction error
     */
    private double reconstructionError(AnomalyModel model, double[] input) {
        int inputSize  = AnomalyModel.AUTOENCODER_INPUT_SIZE;
        int hiddenSize = AnomalyModel.AUTOENCODER_HIDDEN_SIZE;

        double[][] iW = model.getInputWeights();
        double[][] oW = model.getOutputWeights();
        double[]   iB = model.getInputBias();
        double[]   oB = model.getOutputBias();

        // hidden layer
        double[] hidden = new double[hiddenSize];
        for (int j = 0; j < hiddenSize; j++) {
            hidden[j] = iB[j];
            for (int k = 0; k < inputSize; k++) {
                hidden[j] += iW[j][k] * input[k];
            }
            hidden[j] = relu(hidden[j]);
        }

        // output layer
        double[] output = new double[inputSize];
        for (int i = 0; i < inputSize; i++) {
            output[i] = oB[i];
            for (int j = 0; j < hiddenSize; j++) {
                output[i] += oW[i][j] * hidden[j];
            }
        }

        // MSE
        double sum = 0.0;
        for (int i = 0; i < inputSize; i++) {
            double diff = output[i] - input[i];
            sum += diff * diff;
        }
        return sum / inputSize;
    }

    /**
     * Loads the most recent AUTOENCODER_INPUT_SIZE latency values
     * from the database and returns them as a normalized input window.
     * 
     * @param host the host to query
     * @param port the port to query
     * @return a normalized input window array, or null if not enough data exists yet
     */
    private double[] buildInputWindow(String host, int port) {
        int windowSize = AnomalyModel.AUTOENCODER_INPUT_SIZE;
        List<Long> history = db.loadLatencyHistory(nodeId, host, port, windowSize);
        if (history.size() < windowSize) {
            return null;
        }
        double[] input = new double[windowSize];
        for (int i = 0; i < windowSize; i++) {
            input[i] = normalize(history.get(i));
        }
        return input;
    }

    // --- math helpers ---

    private double normalize(long latencyMs) {
        if (latencyMs == -1) return 2.0; // unreachable = max anomaly signal
        return Math.min(2.0, latencyMs / (double) latencyThresholdMs);
    }

    private double relu(double x) {
        return Math.max(0.0, x);
    }

    private double reluDerivative(double x) {
        return x > 0.0 ? 1.0 : 0.0;
    }

    private double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    private String key(String host, int port) {
        return host + ":" + port;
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
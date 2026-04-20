package test.pulse.service;

import src.pulse.model.ProbeResult;
import src.pulse.service.AnomalyEngine;
import src.pulse.network.DatabaseWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Isolation Forest Anomaly Statistical Variance Tests")
public class AnomalyEngineTest {

    private AnomalyEngine anomalyEngine;
    private LinkedBlockingQueue<ProbeResult> probeQueue;
    private ConcurrentHashMap<String, Double> anomalyScores;
    private DatabaseWriter db;

    @BeforeEach
    void setUp() {
        File dbFile = new File("test-anomaly.db");
        if (dbFile.exists()) dbFile.delete();

        probeQueue = new LinkedBlockingQueue<>();
        anomalyScores = new ConcurrentHashMap<>();
        db = new DatabaseWriter(new LinkedBlockingQueue<>(), "test-anomaly.db");
        db.initSchema();
        db.start();
        
        anomalyEngine = new AnomalyEngine(probeQueue, anomalyScores, db, "node-a", 500);
        anomalyEngine.start();
    }

    @AfterEach
    void tearDown() {
        if (anomalyEngine != null) {
            anomalyEngine.stop();
        }
        if (db != null) {
            db.stop();
        }
        File dbFile = new File("test-anomaly.db");
        if (dbFile.exists()) dbFile.delete();
    }

    private void bulkAddProbes(long latency, int count) {
        for (int i = 0; i < count; i++) {
            ProbeResult r = new ProbeResult("node-a", "github.com", 443, latency, true, Instant.now());
            probeQueue.add(r);
            db.insertProbeResult(r); // Must insert to db for AnomalyEngine's SGD history loads
        }
    }

    @Test
    @DisplayName("Should require statistically significant training window before generating anomaly scores > 0")
    void testAnomalyScoreGeneratesAfterSufficientSamples() throws InterruptedException {
        // Feed 50 items to hit the threshold
        bulkAddProbes(50, 50);

        Thread.sleep(600); // Allow thread background training window
        double score = anomalyScores.getOrDefault("github.com:443", 0.0);
        
        assertTrue(score > 0.0 && score < 0.6, "Initial trained scoring should hover neutrally");
    }

    @Test
    @DisplayName("Should detect high statistical variance (300% spikes) accurately")
    void testStatisticalVarianceSpikes() throws InterruptedException {
        // Train model steadily at 40ms latency
        bulkAddProbes(40, 50);
        Thread.sleep(600); 

        // Get standard predictable score
        double baselineScore = anomalyScores.getOrDefault("github.com:443", 0.0);

        // Inject massive anomaly spikes
        bulkAddProbes(2000, 5); 
        Thread.sleep(300); 

        double spikeScore = anomalyScores.getOrDefault("github.com:443", 0.0);
        assertTrue(spikeScore > baselineScore, "Massive latency spikes must statistically raise the anomaly profile");
    }

    @Test
    @DisplayName("Should return exactly 0.0 anomaly score for unseen models waiting on insufficient training windows")
    void testUntrainedModelDefaultsToZero() throws InterruptedException {
        bulkAddProbes(20, 10);
        Thread.sleep(200); 
        
        double score = anomalyScores.getOrDefault("github.com:443", 0.0);
        assertEquals(0.0, score, "Model must strictly return 0.0 before sufficient data is aggregated");
    }
}

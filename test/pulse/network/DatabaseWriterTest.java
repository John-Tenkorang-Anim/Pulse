package test.pulse.network;

import src.pulse.model.ProbeResult;
import src.pulse.network.DatabaseWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Database Writer and Queue Stress Tests")
public class DatabaseWriterTest {

    private DatabaseWriter writer;
    private LinkedBlockingQueue<Object> dbQueue;
    private final String dbPath = "test-pulse.db";

    @BeforeEach
    void setUp() {
        File dbFile = new File(dbPath);
        if (dbFile.exists()) dbFile.delete();

        dbQueue = new LinkedBlockingQueue<>();
        writer = new DatabaseWriter(dbQueue, dbPath);
        writer.initSchema();
        writer.start(); // Start the background consuming thread
    }

    @AfterEach
    void tearDown() {
        if (writer != null) {
            writer.stop();
        }
        File dbFile = new File(dbPath);
        if (dbFile.exists()) dbFile.delete();
    }

    @Test
    @DisplayName("Should successfully insert and reconstruct ProbeResults synchronously")
    void testInsertAndLoadLatencyHistory() {
        ProbeResult result = new ProbeResult("node-a", "github.com", 443, 120, true, Instant.now());
        writer.insertProbeResult(result);

        List<Long> latencies = writer.loadLatencyHistory("node-a", "github.com", 443, 10);
        assertAll(
            () -> assertEquals(1, latencies.size(), "One result should exist"),
            () -> assertEquals(120, latencies.get(0), "Latency value strictly matched")
        );
    }
    
    @Test
    @DisplayName("Unreachable probes must be pruned from latency history data pulls")
    void testInsertUnreachableIgnoredInHistory() {
        ProbeResult result = new ProbeResult("node-a", "github.com", 443, -1, false, Instant.now());
        writer.insertProbeResult(result);

        List<Long> latencies = writer.loadLatencyHistory("node-a", "github.com", 443, 10);
        assertTrue(latencies.isEmpty(), "Unreachable probes should not poison latency training arrays");
    }

    @Test
    @DisplayName("Should successfully handle high throughput parallel enqueues gracefully")
    void testDatabaseWriterHighThroughputStressTest() throws InterruptedException {
        int threadCount = 10;
        int itemsPerThread = 50;
        ExecutorService producers = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);

        for (int i = 0; i < threadCount; i++) {
            producers.submit(() -> {
                for (int j = 0; j < itemsPerThread; j++) {
                    ProbeResult r = new ProbeResult("node-a", "loadtest.com", 443, 10 + j, true, Instant.now());
                    try {
                        dbQueue.put(r);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                latch.countDown();
            });
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Producers failed to resolve in expected time bounds");
        producers.shutdown();

        // Allow some time for consumer to drain the queue into sqlite
        int retries = 50;
        while (!dbQueue.isEmpty() && retries-- > 0) {
            Thread.sleep(100);
        }
        
        List<Long> latencies = writer.loadLatencyHistory("node-a", "loadtest.com", 443, 500); // Need high limit
        assertEquals((threadCount * itemsPerThread), latencies.size(), "Should verify parallel processing integrity guarantees");
    }
}

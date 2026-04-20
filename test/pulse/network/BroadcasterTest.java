package test.pulse.network;

import src.pulse.model.AlertEvent;
import src.pulse.model.AlertType;
import src.pulse.model.Trend;
import src.pulse.network.Broadcaster;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Broadcaster Stream Handlers and Subscriber Pruning")
public class BroadcasterTest {

    private Broadcaster broadcaster;
    private BlockingQueue<AlertEvent> alertQueue;
    private CopyOnWriteArrayList<PrintWriter> subscribers;

    @BeforeEach
    void setUp() {
        alertQueue = new LinkedBlockingQueue<>();
        subscribers = new CopyOnWriteArrayList<>();
        broadcaster = new Broadcaster(alertQueue, subscribers);
        broadcaster.start();
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) {
            broadcaster.stop();
        }
    }

    @Test
    @DisplayName("Should successfully consume and serialize alerts to linked subscribers")
    void testBroadcasterWritesToJson() throws InterruptedException {
        StringWriter stringWriter = new StringWriter();
        PrintWriter pw = new PrintWriter(stringWriter);
        subscribers.add(pw);

        AlertEvent alert = new AlertEvent(
                "node-a", "github.com", AlertType.DOWN,
                "Node is unreachable", 0, 0.9, Trend.DEGRADING, Instant.now()
        );
        alertQueue.add(alert);

        Thread.sleep(200); // Allow thread background execution time

        String output = stringWriter.toString();
        assertTrue(output.contains("github.com"), "Output payload missing critical host definition");
        assertTrue(output.contains("DOWN"), "Output payload missing accurate alert type translation");
        assertTrue(output.contains("DEGRADING"), "Output payload omitting valid trend transitions");
    }

    @Test
    @DisplayName("Should actively prune broken pipes and dropped subscriptions")
    void testDeadConnectionPruning() throws InterruptedException {
        // Create a mocked bad connection
        PrintWriter healthyWriter = new PrintWriter(new StringWriter());
        PrintWriter brokenWriter = new PrintWriter(new StringWriter()) {
            @Override
            public boolean checkError() {
                return true; // Force simulated socket error
            }
        };

        subscribers.add(healthyWriter);
        subscribers.add(brokenWriter);

        assertEquals(2, subscribers.size(), "Mock setup constraints breached");

        // Fire alert to trigger broadcast logic
        alertQueue.add(new AlertEvent("n1", "x.com", AlertType.DEGRADED, "msg", 50, 0.5, Trend.STABLE, Instant.now()));
        Thread.sleep(200);

        assertEquals(1, subscribers.size(), "Broadcaster failed to cull broken connection resources");
        assertTrue(subscribers.contains(healthyWriter), "Broadcaster severed the wrong connection");
    }
}

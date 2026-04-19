package src.pulse.network;

import src.pulse.model.AlertEvent;
import src.pulse.util.JsonFormatter;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Consumes AlertEvents from the alert queue and writes JSON to all
 * connected human subscribers. Runs on a single dedicated thread.
 */
public class Broadcaster {

    private static final Logger LOGGER = Logger.getLogger(Broadcaster.class.getName());

    private final BlockingQueue<AlertEvent> alertQueue;
    private final CopyOnWriteArrayList<PrintWriter> subscribers;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "broadcaster");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    /**
     * Constructs the Broadcaster with required dependencies.
     *
     * @param alertQueue  queue of AlertEvents to consume and broadcast
     * @param subscribers shared list of subscriber writers managed by SubscriberServer
     */
    public Broadcaster(BlockingQueue<AlertEvent> alertQueue,
                       CopyOnWriteArrayList<PrintWriter> subscribers) {
        this.alertQueue  = Objects.requireNonNull(alertQueue, "alertQueue must not be null");
        this.subscribers = Objects.requireNonNull(subscribers, "subscribers must not be null");
    }

    /**
     * Starts the broadcast loop on a dedicated daemon thread.
     */
    public void start() {
        executor.submit(() -> {
            LOGGER.info("Broadcaster started successfully.");
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    AlertEvent alert = alertQueue.take();
                    String json = JsonFormatter.format(alert);
                    broadcast(json);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in Broadcaster loop", e);
                }
            }
        });
    }

    /**
     * Signals the broadcast loop to stop and shuts down the executor.
     */
    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    /**
     * Writes a JSON message to every subscriber. Detects dead connections
     * via {@code checkError()} and removes them in bulk afterward.
     *
     * @param json the serialized alert to send
     */
    private void broadcast(String json) {
        List<PrintWriter> dead = new ArrayList<>();

        for (PrintWriter out : subscribers) {
            out.println(json);
            if (out.checkError()) {
                dead.add(out);
            }
        }

        if (!dead.isEmpty()) {
            subscribers.removeAll(dead);
            LOGGER.info(() -> String.format("Removed %d dead subscriber(s)", dead.size()));
        }
    }
}
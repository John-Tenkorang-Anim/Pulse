package src.pulse.network;

import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Accepts inbound TCP connections from human subscribers and registers
 * their output streams for alert broadcasting. Runs on a single dedicated thread.
 */
public class SubscriberServer {

    private static final Logger LOGGER = Logger.getLogger(SubscriberServer.class.getName());

    private final CopyOnWriteArrayList<PrintWriter> subscribers;
    private final int subscriberPort;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "subscriber-server");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    /**
     * Constructs the SubscriberServer with required dependencies.
     *
     * @param subscribers    shared list of subscriber writers consumed by Broadcaster
     * @param subscriberPort the TCP port to listen on for incoming subscribers
     */
    public SubscriberServer(CopyOnWriteArrayList<PrintWriter> subscribers,
                            int subscriberPort) {
        this.subscribers    = Objects.requireNonNull(subscribers, "subscribers must not be null");
        this.subscriberPort = subscriberPort;
    }

    /**
     * Starts the accept loop on a dedicated daemon thread.
     */
    public void start() {
        executor.submit(() -> {
            try (ServerSocket serverSocket = new ServerSocket(subscriberPort)) {
                serverSocket.setReuseAddress(true);
                LOGGER.info("SubscriberServer listening on port " + subscriberPort);

                while (running && !Thread.currentThread().isInterrupted()) {
                    try {
                        Socket socket = serverSocket.accept();
                        PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
                        subscribers.add(out);
                        LOGGER.info(() -> String.format("Subscriber connected: %s", 
                            socket.getRemoteSocketAddress()));
                    } catch (Exception e) {
                        if (running) {
                            LOGGER.log(Level.WARNING, "Error accepting subscriber connection", e);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "SubscriberServer failed to bind to port " + subscriberPort, e);
                System.exit(1);
            }
        });
    }

    /**
     * Signals the accept loop to stop and shuts down the executor.
     */
    public void stop() {
        running = false;
        executor.shutdownNow();
    }
}
package src.pulse.network;

import src.pulse.model.MessageType;
import src.pulse.model.PeerMessage;
import src.pulse.service.PeerManager;
import src.pulse.util.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Accepts inbound TCP connections from peer Pulse nodes, validates
 * the HELLO handshake, and delegates to PeerManager for message handling.
 * Runs on a single dedicated thread.
 */
public class PeerServer {

    private static final Logger LOGGER = Logger.getLogger(PeerServer.class.getName());

    private final int peerPort;
    private final PeerManager peerManager;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "peer-server");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    /**
     * Constructs the PeerServer with required dependencies.
     *
     * @param peerPort    the TCP port to listen on for incoming peer connections
     * @param peerManager the manager to register accepted peer connections with
     */
    public PeerServer(int peerPort, PeerManager peerManager) {
        this.peerPort    = peerPort;
        this.peerManager = Objects.requireNonNull(peerManager, "peerManager must not be null");
    }

    /**
     * Starts the accept loop on a dedicated daemon thread.
     */
    public void start() {
        executor.submit(() -> {
            try (ServerSocket serverSocket = new ServerSocket(peerPort)) {
                serverSocket.setReuseAddress(true);
                LOGGER.info("PeerServer listening on port " + peerPort);

                while (running && !Thread.currentThread().isInterrupted()) {
                    try {
                        Socket socket = serverSocket.accept();
                        handleInboundConnection(socket);
                    } catch (Exception e) {
                        if (running) {
                            LOGGER.log(Level.WARNING, "Error accepting peer connection", e);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "PeerServer failed to bind to port " + peerPort, e);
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

    /**
     * Reads the first line from an accepted socket, expecting a HELLO message.
     * Extracts the nodeId, rejects duplicates, and registers the peer with PeerManager.
     *
     * @param socket the accepted inbound socket
     */
    private void handleInboundConnection(Socket socket) {
        String address = socket.getRemoteSocketAddress().toString();
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            String firstLine = in.readLine();

            if (firstLine == null) {
                LOGGER.warning("Peer at " + address + " disconnected before HELLO");
                socket.close();
                return;
            }

            PeerMessage msg = JsonParser.parsePeerMessage(firstLine);

            if (msg.type() != MessageType.HELLO) {
                LOGGER.warning("Expected HELLO from " + address + ", got " + msg.type());
                socket.close();
                return;
            }

            String peerId = msg.senderId();
            if (peerId == null || peerId.isEmpty()) {
                LOGGER.warning("HELLO from " + address + " missing senderId");
                socket.close();
                return;
            }

            LOGGER.info("Accepted peer HELLO from " + peerId + " at " + address);
            peerManager.registerInboundPeer(peerId, socket, address);

        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to handle inbound peer from " + address, e);
            try { socket.close(); } catch (Exception ignored) { }
        }
    }
}

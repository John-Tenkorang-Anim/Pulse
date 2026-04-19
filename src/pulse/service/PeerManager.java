package src.pulse.service;

import src.pulse.model.*;
import src.pulse.util.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Maintains outbound TCP mesh connections, synchronizes local alerts 
 * with peers, and ingests remote probe results into the local pipeline.
 */
public class PeerManager {

    private static final Logger LOGGER = Logger.getLogger(PeerManager.class.getName());

    private final BlockingQueue<ProbeResult>             rawQueue;
    private final BlockingQueue<AlertEvent>              alertQueue;
    private final ConcurrentHashMap<String, NodeState>   nodeStates;

    private final String       nodeId;
    private final List<String> peerAddresses;

    private final ConcurrentHashMap<String, PrintWriter> peerWriters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Socket>      peerSockets = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "peer-manager");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = true;

    /**
     * Constructs the PeerManager with all required dependencies.
     *
     * @param rawQueue       queue for injecting remote probe results into the local pipeline
     * @param alertQueue     queue for reading local alerts to forward to peers
     * @param nodeStates     shared map tracking peer node health
     * @param nodeId         identifier of the local node
     * @param peerAddresses  list of peer addresses to connect to (host:port)
     */
    public PeerManager(BlockingQueue<ProbeResult> rawQueue,
                       BlockingQueue<AlertEvent> alertQueue,
                       ConcurrentHashMap<String, NodeState> nodeStates,
                       String nodeId,
                       List<String> peerAddresses) {
        this.rawQueue      = Objects.requireNonNull(rawQueue, "rawQueue must not be null");
        this.alertQueue    = Objects.requireNonNull(alertQueue, "alertQueue must not be null");
        this.nodeStates    = Objects.requireNonNull(nodeStates, "nodeStates must not be null");
        this.nodeId        = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.peerAddresses = peerAddresses;
    }

    public void start() {
        LOGGER.info("PeerManager started successfully.");

        executor.submit(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    sendHeartbeats();
                    Thread.sleep(PulseConstants.HEARTBEAT_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in heartbeat loop", e);
                }
            }
        });

        executor.submit(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    checkWatchdog();
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in watchdog loop", e);
                }
            }
        });

        executor.submit(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                try {
                    AlertEvent alert = alertQueue.take();
                    if (alert.nodeId().equals(this.nodeId)) {
                        String payload = JsonFormatter.format(alert);
                        PeerMessage msg = new PeerMessage(MessageType.ALERT_EVENT, nodeId, payload, Instant.now());
                        sendToAllPeers(msg);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    LOGGER.log(Level.SEVERE, "Unexpected error in alert sender loop", e);
                }
            }
        });

        if (peerAddresses != null) {
            for (String address : peerAddresses) {
                if (!address.trim().isEmpty()) {
                    executor.submit(() -> connectAndReceiveLoop(address.trim()));
                }
            }
        }
    }

    public void stop() {
        running = false;
        executor.shutdownNow();
    }

    private void connectAndReceiveLoop(String address) {
        while (running && !Thread.currentThread().isInterrupted()) {
            String registeredPeerId = null;
            try {
                String[] parts = address.split(":");
                String host = parts[0];
                int port = Integer.parseInt(parts[1]);

                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(host, port), PulseConstants.CONNECTION_TIMEOUT_MS);
                    PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));

                    PeerMessage hello = new PeerMessage(MessageType.HELLO, nodeId, "", Instant.now());
                    out.println(JsonFormatter.format(hello));

                    LOGGER.info("Connected to peer at " + address);

                    String line;
                    while (running && !Thread.currentThread().isInterrupted() && (line = in.readLine()) != null) {
                        PeerMessage msg = JsonParser.parsePeerMessage(line);
                        String incomingNodeId = msg.senderId();
                        
                        if (registeredPeerId == null && incomingNodeId != null && !incomingNodeId.isEmpty()) {
                            registeredPeerId = incomingNodeId;
                            peerWriters.put(registeredPeerId, out);
                            peerSockets.put(registeredPeerId, socket);
                            
                            NodeState state = nodeStates.computeIfAbsent(registeredPeerId, 
                                k -> new NodeState(k, address));
                            state.setStatus(NodeStatus.CONNECTED);
                        }

                        if (registeredPeerId != null) {
                            handleMessage(msg, registeredPeerId);
                        }
                    }
                }
                
                cleanupDisconnectedPeer(registeredPeerId);
                Thread.sleep(PulseConstants.PEER_RECONNECT_INTERVAL_MS);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                cleanupDisconnectedPeer(registeredPeerId);
                try {
                    Thread.sleep(PulseConstants.PEER_RECONNECT_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void handleMessage(PeerMessage msg, String peerNodeId) {
        NodeState state = nodeStates.get(peerNodeId);
        if (state != null) {
            state.setLastHeartbeat(Instant.now());
        }

        switch (msg.type()) {
            case PROBE_RESULT:
                ProbeResult pr = JsonParser.parseProbeResult(msg.payload());
                try {
                    rawQueue.put(pr);
                } catch (InterruptedException e) {
                    LOGGER.warning("Interrupted while forwarding remote ProbeResult");
                    Thread.currentThread().interrupt();
                }
                break;

            case HEARTBEAT:
                if (state != null) {
                    long rtt = Instant.now().toEpochMilli() - msg.timestamp().toEpochMilli();
                    state.setRttMs(rtt);
                    state.setStatus(NodeStatus.CONNECTED);
                }
                break;

            case ALERT_EVENT:
                LOGGER.info(() -> String.format("[PEER_ALERT] from %s: %s", msg.senderId(), msg.payload()));
                break;

            case HELLO:
                break;
        }
    }

    private void sendHeartbeats() {
        PeerMessage hb = new PeerMessage(MessageType.HEARTBEAT, nodeId, "", Instant.now());
        sendToAllPeers(hb);
    }

    private void checkWatchdog() {
        long now = Instant.now().toEpochMilli();
        for (NodeState state : nodeStates.values()) {
            long msSinceHeartbeat = now - state.getLastHeartbeat().toEpochMilli();

            if (msSinceHeartbeat > PulseConstants.NODE_LOST_TIMEOUT_MS && state.getStatus() != NodeStatus.LOST) {
                state.setStatus(NodeStatus.LOST);
                emitNodeAlert(state, AlertType.NODE_LOST, "Peer lost entirely");
            } 
            else if (msSinceHeartbeat > PulseConstants.NODE_DEGRADED_TIMEOUT_MS && state.getStatus() == NodeStatus.CONNECTED) {
                state.setStatus(NodeStatus.DEGRADED);
                emitNodeAlert(state, AlertType.NODE_WARN, "Peer degraded, missed heartbeats");
            }
        }
    }

    private void emitNodeAlert(NodeState state, AlertType type, String message) {
        AlertEvent alert = new AlertEvent(
            nodeId, 
            state.getNodeId(),
            type,
            message,
            0,
            0.0,
            Trend.STABLE,
            Instant.now()
        );
        try {
            alertQueue.put(alert);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sendToAllPeers(PeerMessage msg) {
        String json = JsonFormatter.format(msg);
        for (var entry : peerWriters.entrySet()) {
            String peerNodeId = entry.getKey();
            PrintWriter out = entry.getValue();
            
            out.println(json);
            
            if (out.checkError()) {
                NodeState state = nodeStates.get(peerNodeId);
                if (state != null) {
                    state.setStatus(NodeStatus.DEGRADED);
                }
                Socket socket = peerSockets.remove(peerNodeId);
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (Exception e) {
                        // ignore
                    }
                }
            }
        }
    }

    private void cleanupDisconnectedPeer(String registeredPeerId) {
        if (registeredPeerId != null) {
            peerWriters.remove(registeredPeerId);
            peerSockets.remove(registeredPeerId);
            NodeState state = nodeStates.get(registeredPeerId);
            if (state != null) {
                state.setStatus(NodeStatus.LOST);
            }
        }
    }

    /**
     * Registers an inbound peer connection accepted by PeerServer.
     * Stores the socket/writer and starts a receiver thread for this peer.
     *
     * @param peerId  the nodeId extracted from the peer's HELLO message
     * @param socket  the accepted socket connection
     * @param address the remote address string for logging
     */
    public void registerInboundPeer(String peerId, Socket socket, String address) {
        try {
            PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));

            peerWriters.put(peerId, out);
            peerSockets.put(peerId, socket);

            NodeState state = nodeStates.computeIfAbsent(peerId,
                k -> new NodeState(k, address));
            state.setStatus(NodeStatus.CONNECTED);
            state.setLastHeartbeat(Instant.now());

            LOGGER.info("Registered inbound peer: " + peerId + " from " + address);

            executor.submit(() -> {
                try {
                    String line;
                    while (running && !Thread.currentThread().isInterrupted()
                            && (line = in.readLine()) != null) {
                        PeerMessage msg = JsonParser.parsePeerMessage(line);
                        handleMessage(msg, peerId);
                    }
                } catch (Exception e) {
                    LOGGER.warning("Inbound peer " + peerId + " disconnected");
                } finally {
                    cleanupDisconnectedPeer(peerId);
                }
            });
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to register inbound peer: " + peerId, e);
            try { socket.close(); } catch (Exception ignored) { }
        }
    }
}

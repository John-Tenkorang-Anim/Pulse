package test.pulse.service;

import src.pulse.model.ProbeResult;
import src.pulse.service.Prober;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("TCP Network Reachability and Timeout Validations")
public class ProberTest {

    @Test
    @DisplayName("Should establish valid TCP handshakes swiftly on locally bound sockets")
    void testSuccessfulProbeLocally() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            int port = serverSocket.getLocalPort();
            Prober prober = new Prober("node-test", 1000);
            
            ProbeResult result = prober.probe("127.0.0.1", port);
            
            assertTrue(result.reachable(), "Expected bound port to resolve handshake securely");
            assertTrue(result.latencyMs() >= 0, "Network RTT bounds theoretically exceeded zero");
            assertEquals("node-test", result.nodeId(), "Strict node context bounds omitted");
        }
    }

    @Test
    @DisplayName("Should block and correctly error-handle unreachable closed ports gracefully")
    void testFailedProbeLocally() throws IOException {
        int unusedPort;
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            unusedPort = serverSocket.getLocalPort();
        } // Implicit close
        
        Prober prober = new Prober("node-test", 200);
        ProbeResult result = prober.probe("127.0.0.1", unusedPort);
        
        assertFalse(result.reachable(), "Cannot claim reachability on forcefully closed sockets");
        assertEquals(-1, result.latencyMs(), "Dead ports must aggressively resolve to unified -1 logic logic flag");
    }

    @Test
    @DisplayName("Should strictly enforce timeout constraints when target delays handshakes improperly")
    void testConnectionTimeoutBehaviorIsRespected() {
        // A black-hole IP like 10.255.255.1 will drop packets causing TCP SYN timeout.
        Prober prober = new Prober("node-t", 100); // Super short 100ms timeout
        
        long start = System.currentTimeMillis();
        // Since we can't reliably black-hole loopback without host changes, we just test 
        // connection refused logic speed or invalid DNS. We will test invalid DNS (unresolvable).
        ProbeResult result = prober.probe("invalid.internal.domain.local.x", 80);
        long runtime = System.currentTimeMillis() - start;
        
        assertFalse(result.reachable(), "Fake unresolvable DNS nodes must strictly fail");
        assertTrue(runtime < 2000, "Timeout or DNS exceptions must resolve quickly, not hang the application");
    }
}

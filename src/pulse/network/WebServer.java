package src.pulse.network;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import src.pulse.model.AlertEvent;
import src.pulse.model.EndpointState;
import src.pulse.model.NodeState;
import src.pulse.util.JsonFormatter;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * A lightweight HTTP server using purely Java standard libraries to host 
 * the modern Web UI and provide the backend REST API for mesh state.
 */
public class WebServer {
    private static final Logger LOGGER = Logger.getLogger(WebServer.class.getName());

    private final HttpServer server;
    private final ConcurrentHashMap<String, EndpointState> state;
    private final ConcurrentHashMap<String, NodeState> nodeStates;
    private final CopyOnWriteArrayList<AlertEvent> recentAlerts;

    public WebServer(int port, 
                     ConcurrentHashMap<String, EndpointState> state,
                     ConcurrentHashMap<String, NodeState> nodeStates,
                     CopyOnWriteArrayList<AlertEvent> recentAlerts) throws IOException {
        
        this.state = state;
        this.nodeStates = nodeStates;
        this.recentAlerts = recentAlerts;

        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.setExecutor(Executors.newCachedThreadPool());

        // API Endpoint for frontend to fetch the entire mesh state
        this.server.createContext("/api/state", new ApiHandler());

        // Static file handler for serving HTML, CSS, JS
        this.server.createContext("/", new StaticFileHandler());
    }

    public void start() {
        server.start();
        LOGGER.info("WebServer started successfully on port " + server.getAddress().getPort());
    }

    public void stop() {
        server.stop(0);
    }

    /**
     * Serializes the combined state objects perfectly to JSON without external libraries.
     */
    private class ApiHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");

            StringBuilder sb = new StringBuilder();
            sb.append("{");

            // Serialize internal endpoints
            sb.append("\"endpoints\":[");
            int i = 0;
            for (EndpointState e : state.values()) {
                sb.append(JsonFormatter.format(e));
                if (++i < state.size()) sb.append(",");
            }
            sb.append("],");

            // Serialize connected nodes
            sb.append("\"nodes\":[");
            int j = 0;
            for (NodeState n : nodeStates.values()) {
                sb.append(JsonFormatter.format(n));
                if (++j < nodeStates.size()) sb.append(",");
            }
            sb.append("],");

            // Serialize latest alerts
            sb.append("\"alerts\":[");
            int k = 0;
            for (AlertEvent a : recentAlerts) {
                sb.append(JsonFormatter.format(a));
                if (++k < recentAlerts.size()) sb.append(",");
            }
            sb.append("]");

            sb.append("}");

            byte[] response = sb.toString().getBytes();
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        }
    }

    /**
     * Resolves and serves local files inside the 'web' folder to the browser.
     */
    private class StaticFileHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String qPath = exchange.getRequestURI().getPath();
            if (qPath.equals("/")) qPath = "/index.html";

            // Map paths directly to 'web' root dir.
            Path filePath = Paths.get("web", qPath);
            if (!Files.exists(filePath) || Files.isDirectory(filePath)) {
                String error = "404 Not Found";
                exchange.sendResponseHeaders(404, error.length());
                try (OutputStream os = exchange.getResponseBody()) { os.write(error.getBytes()); }
                return;
            }

            String contentType = "text/plain";
            if (qPath.endsWith(".html")) contentType = "text/html";
            else if (qPath.endsWith(".css")) contentType = "text/css";
            else if (qPath.endsWith(".js")) contentType = "application/javascript";

            exchange.getResponseHeaders().add("Content-Type", contentType);
            byte[] response = Files.readAllBytes(filePath);

            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(response);
            }
        }
    }
}

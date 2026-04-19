package src.pulse.util;
import java.time.Instant;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import src.pulse.model.*;


/**
 * Parses incoming JSON strings to model objects.
 * Static methods only. No instantiation.
 */
public class JsonParser {

    private static String extractString(String json, String key) {
        Matcher m =Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static String extractNumber(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9.\\-]+)").matcher(json);
        return m.find() ? m.group(1) : "0";
    }

    private static boolean extractBoolean(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() && Boolean.parseBoolean(m.group(1));
    }

    private static String extractObject(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\{[^}]+\\})").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    public static PeerMessage parsePeerMessage(String json) {
        
        String typeString = extractString(json, "type");
        String senderId = extractString(json, "senderId");
        String payload = extractObject(json, "payload");
        if (payload == null){
            payload = "";
        }
        String tsString = extractString(json, "ts");

        return new PeerMessage(MessageType.valueOf(typeString),senderId,payload, Instant.parse(tsString));

    }

    public static ProbeResult parseProbeResult(String json) {

        String nodeId = extractString(json, "nodeId");
        String host = extractString(json, "host");
        int port = Integer.parseInt(extractNumber(json, "port"));
        long latencyMs = Long.parseLong(extractNumber(json, "latencyMs"));
        boolean reachable = extractBoolean(json, "reachable");
        String tsString = extractString(json, "ts");
        return new ProbeResult(nodeId, host, port, latencyMs, reachable, Instant.parse(tsString));
    }

    public static AlertEvent parseAlertEvent(String json) {

        String nodeId = extractString(json, "nodeId");
        String host = extractString(json, "host");
        String typeString = extractString(json, "type");
        String message = extractString(json, "message");
        String trendString = extractString(json,"trend");
        String tString = extractString(json, "ts");

        int score = Integer.parseInt(extractNumber(json,"score"));
        double anomalyScore = Double.parseDouble(extractNumber(json, "anomalyScore"));

        return new AlertEvent(nodeId,host, AlertType.valueOf(typeString), message, score,
        anomalyScore, Trend.valueOf(trendString), Instant.parse(tString));
    }

}
    


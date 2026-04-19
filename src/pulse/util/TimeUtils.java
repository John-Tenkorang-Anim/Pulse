package src.pulse.util;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Instant formatting helpers for dashboard display and JSON output.
 * Static methods only. No instantiation.
 */
public class TimeUtils {

    private TimeUtils() {}

    public static String formatTime(Instant instant) {
        return instant.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }

    public static String formatIso(Instant instant) {
        return instant.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"));
    }

    public static long secondsSince(Instant instant) {
        return Duration.between(instant, Instant.now()).getSeconds();
    }
}
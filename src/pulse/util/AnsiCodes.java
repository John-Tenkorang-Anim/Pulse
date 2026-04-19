package src.pulse.util;

/**
 * Terminal escape codes for colored dashboard output.
 */
public final class AnsiCodes {

    private AnsiCodes() {}
    public static final String RESET   = "\033[0m";
    public static final String GREEN   = "\033[1;32m";
    public static final String YELLOW  = "\033[1;33m";
    public static final String RED     = "\033[1;31m";
    public static final String MAGENTA = "\033[1;35m";
    public static final String HOME    = "\033[H";
    public static final String CLEAR   = "\033[2J";

}

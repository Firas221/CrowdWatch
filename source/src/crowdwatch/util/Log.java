package crowdwatch.util;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Problems found while CrowdWatch runs (not the command line's answers, which are printed as they are): one line
 * with the time and the level, then the stack trace if there is one. It goes to standard error, which the servers
 * and the desktop console copy into their daily log files ({@code crowdwatch.gui.LogFiles}).
 */
public final class Log {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    // only static methods
    private Log() {}

    /** Something wrong that CrowdWatch got past, worth a look. */
    public static void warn(String message) {
        write("WARN", message, null);
    }

    /** Something that failed, with its cause and where it happened. */
    public static void error(String message, Throwable cause) {
        write("ERROR", message, cause);
    }

    /** @return the line as written, without the time (for the tests) */
    static String line(String level, String message, Throwable cause) {
        StringBuilder sb = new StringBuilder(level).append(' ').append(message);
        if (cause != null) {
            StringWriter trace = new StringWriter();
            cause.printStackTrace(new PrintWriter(trace));
            sb.append(System.lineSeparator()).append(trace.toString().stripTrailing());
        }
        return sb.toString();
    }

    private static void write(String level, String message, Throwable cause) {
        // one println, so lines from two threads never mix
        System.err.println(LocalDateTime.now().format(TIME) + " " + line(level, message, cause));
    }
}

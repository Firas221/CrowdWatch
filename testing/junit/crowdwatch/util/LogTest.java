package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** A problem is logged with its time, its level and, when there is one, the whole stack trace of its cause. */
class LogTest {

    @Test
    void aLineHasItsLevelAndTheCauseKeepsItsStackTrace() {
        assertEquals("WARN disk nearly full", Log.line("WARN", "disk nearly full", null));
        String withCause = Log.line("ERROR", "listener failed", new IllegalStateException("boom"));
        assertTrue(withCause.startsWith("ERROR listener failed"), withCause);
        assertTrue(withCause.contains("java.lang.IllegalStateException: boom"), withCause);
        assertTrue(withCause.contains("at crowdwatch.util.LogTest."), "the place it happened: " + withCause);
    }

    @Test
    void itGoesToStandardErrorWithTheTime() {
        PrintStream before = System.err;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setErr(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            Log.warn("tree used without its lock");
        } finally {
            System.setErr(before);
        }
        String out = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(out.matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d WARN tree used without its lock\\R"), out);
    }
}

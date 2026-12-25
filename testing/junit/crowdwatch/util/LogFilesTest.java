package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server's daily log files: what goes where, what is deleted, and erasing a person from today's open file. */
class LogFilesTest {
    @TempDir Path dir;
    final PrintStream out = System.out, err = System.err;
    final ByteArrayOutputStream screen = new ByteArrayOutputStream();

    @BeforeEach void capture() {
        System.setOut(new PrintStream(screen, true, StandardCharsets.UTF_8));
        System.setErr(System.out);
    }

    @AfterEach void release() throws Exception {
        LogFiles.rewrite(dir, l -> l); // closes today's file: Windows cannot delete a folder with an open file in it
        System.setOut(out);
        System.setErr(err);
    }

    private Path today(String prefix) {
        return dir.resolve(prefix + "-" + LocalDate.now() + ".log");
    }

    private String shown() {
        return screen.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private String logged() throws Exception {
        return Files.readString(today("airport")).replace("\r\n", "\n");
    }

    @Test void theScreenAndTheFileGetWhatTheyShould() throws Exception {
        LogFiles.tee(dir, "airport");
        System.out.println("CrowdWatch server for the airport - \u0645\u0631\u062d\u0628\u0627");
        System.err.println("a warning");
        LogFiles.console().println("read out: Lina, 6, red coat");
        LogFiles.files().println("read out: (see I1002)");
        assertEquals("CrowdWatch server for the airport - \u0645\u0631\u062d\u0628\u0627\na warning\nread out: Lina, 6, red coat\n", shown());
        assertEquals("CrowdWatch server for the airport - \u0645\u0631\u062d\u0628\u0627\na warning\nread out: (see I1002)\n", logged());
    }

    @Test void aPersonIsErasedFromTodaysFileAndLoggingGoesOn() throws Exception {
        LogFiles.tee(dir, "airport");
        System.out.println("report from Lina at gate B");
        System.out.println("saved");
        assertEquals(1, LogFiles.rewrite(dir, l -> l.replace("Lina", "(erased)")));
        System.out.println("the next line");
        assertEquals("report from (erased) at gate B\nsaved\nthe next line\n", logged());
    }

    @Test void oldFilesGoAndThoseOfAnotherVenueStay() throws Exception {
        LocalDate now = LocalDate.now();
        Path old = Files.writeString(dir.resolve("airport-" + now.minusDays(LogFiles.KEEP_DAYS + 1) + ".log"), "x"),
                kept = Files.writeString(dir.resolve("airport-" + now.minusDays(LogFiles.KEEP_DAYS) + ".log"), "x"),
                other = Files.writeString(dir.resolve("airport-north-2020-01-01.log"), "x");
        LogFiles.tee(dir, "airport");
        System.out.println("a line");
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(kept));
        assertTrue(Files.exists(other), "airport-north is a venue of its own");
    }

    @Test void aFullDiskDoesNotStopTheServer() throws Exception {
        Path blocked = Files.writeString(dir.resolve("a file where the folder should be"), "");
        LogFiles.tee(blocked.resolve("logs"), "airport");
        System.out.println("goes on");
        assertEquals("goes on\n", shown());
    }
}

package crowdwatch.util;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** The helper that keeps the server's computer awake: what is asked of each system, and that it ends with the server. */
class KeepAwakeTest {
    private static final String OS = System.getProperty("os.name");
    private static final boolean WINDOWS = OS.startsWith("Windows");

    @Test
    void everySystemIsAskedInItsOwnWayUntilThisProgramEnds() {
        List<String> windows = KeepAwake.command("Windows 11", 4711);
        assertEquals("powershell.exe", windows.get(0));
        String script = windows.get(windows.size() - 1);
        assertTrue(script.contains("SetThreadExecutionState([uint32]2147483649)") && script.contains("Wait-Process -Id 4711"), script);
        assertFalse(script.contains("\""), "a double quote does not arrive on Windows");
        assertTrue(KeepAwake.command("Mac OS X", 4711).toString().contains("caffeinate -i -s -w 4711"));
        List<String> linux = KeepAwake.command("Linux", 4711);
        assertEquals("systemd-inhibit", linux.get(0));
        assertTrue(linux.toString().contains("--pid=4711"));
    }

    private static List<String> says(String word, int seconds) {
        return WINDOWS
                ? List.of("powershell.exe", "-NoProfile", "-Command", "'" + word + "'; Start-Sleep " + seconds)
                : List.of("sh", "-c", "echo " + word + "; sleep " + seconds);
    }

    @Test
    void onlyAHelperThatSaysItWorksAndStaysCounts() throws Exception {
        Process p = KeepAwake.ask(says("awake", 30));
        assertNotNull(p);
        assertTrue(p.isAlive());
        Path folder = Path.of("/proc", Long.toString(p.pid()), "cwd"); // only Linux tells
        if (Files.exists(folder))
            assertNotEquals(Path.of("").toRealPath(), folder.toRealPath(), "Windows would keep the server's folder in use");
        p.destroyForcibly();
        assertNull(KeepAwake.ask(says("sorry", 30)));
        assertNull(KeepAwake.ask(says("awake", 0)), "it ended at once: nobody is kept awake");
        assertNull(KeepAwake.ask(List.of("no-such-program-here")));
    }

    // Windows itself says who keeps it awake (only to an administrator, as in the automatic tests)
    @Test
    void windowsStaysAwakeUntilTheServerEnds() throws Exception {
        Assumptions.assumeTrue(WINDOWS, "only on Windows");
        Process server = new ProcessBuilder(says("a server", 60)).start();
        Process helper = KeepAwake.ask(KeepAwake.command(OS, server.pid()));
        try {
            assertNotNull(helper, "PowerShell asks Windows");
            Process requests = new ProcessBuilder("powercfg", "/requests").redirectErrorStream(true).start();
            String said = new String(requests.getInputStream().readAllBytes());
            Assumptions.assumeTrue(requests.waitFor() == 0, "not an administrator: " + said);
            assertTrue(said.contains("powershell.exe"), said);
            server.destroyForcibly();
            assertTrue(helper.waitFor(20, TimeUnit.SECONDS), "it ends with the server");
        } finally {
            server.destroyForcibly();
            if (helper != null) helper.destroyForcibly();
        }
    }
}

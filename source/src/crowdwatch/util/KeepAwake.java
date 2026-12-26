package crowdwatch.util;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Keeps the computer from falling asleep for as long as this program runs. A server on an ordinary PC that goes to sleep after
 * half an hour without mouse and keyboard takes no SOS, and nobody notices, because every console and phone only says that the
 * server does not answer. Nothing is changed in the computer's settings: the system is asked, as a video player asks it, by a
 * small helper that ends with this program. Closing the lid of a laptop, or choosing "Sleep", still works.
 */
public final class KeepAwake {
    /** Set to false (as -Dcrowdwatch.keepAwake=false) to let the computer sleep. */
    public static final String PROPERTY = "crowdwatch.keepAwake";

    static final String AWAKE = "awake";
    private static boolean asked;

    private KeepAwake() {}

    /**
     * Asks the system in the background; once, however often it is called.
     *
     * @param failed is told what to do if the system cannot be asked, on systems that fall asleep by themselves
     */
    public static synchronized void start(Consumer<String> failed) {
        if (asked || "false".equalsIgnoreCase(System.getProperty(PROPERTY))) return;
        asked = true;
        String os = System.getProperty("os.name");
        Thread t = new Thread(
                () -> {
                    Process helper = ask(command(os, ProcessHandle.current().pid()));
                    if (helper != null) Runtime.getRuntime().addShutdownHook(new Thread(helper::destroy));
                    // a Linux server without a desktop does not sleep, and often has nothing to ask
                    else if (!linux(os))
                        failed.accept("This computer may fall asleep when nobody uses it: then no SOS comes in. Switch that off in "
                                + "its power settings");
                },
                "keep-awake");
        t.setDaemon(true);
        t.start();
    }

    private static boolean linux(String os) {
        String s = os.toLowerCase(Locale.ROOT);
        return !s.startsWith("windows") && !s.startsWith("mac");
    }

    /** @return a command that says "awake" and keeps the system awake until the program with this process id has ended */
    static List<String> command(String os, long pid) {
        String s = os.toLowerCase(Locale.ROOT);
        if (s.startsWith("windows")) {
            // no double quotes in here: they would not survive the way to the other program
            return List.of(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "$q=[char]34; $d='[DllImport('+$q+'kernel32.dll'+$q+')] public static extern uint SetThreadExecutionState(uint f);';"
                            + " $p=Add-Type -MemberDefinition $d -Name Power -Namespace CrowdWatch -PassThru;"
                            // ES_CONTINUOUS and ES_SYSTEM_REQUIRED: until this helper ends; the screen may go dark
                            + " if ($p::SetThreadExecutionState([uint32]2147483649) -ne 0) { '" + AWAKE + "'; Wait-Process -Id " + pid
                            + " }");
        }
        if (s.startsWith("mac")) return List.of("sh", "-c", "echo " + AWAKE + "; exec caffeinate -i -s -w " + pid);
        return List.of(
                "systemd-inhibit",
                "--what=sleep:idle",
                "--who=CrowdWatch",
                "--why=The server takes SOS calls",
                "sh",
                "-c",
                "echo " + AWAKE + "; exec tail --pid=" + pid + " -f /dev/null");
    }

    /** @return the helper once it has said that the computer stays awake, or null if it does not say so in time */
    static Process ask(List<String> command) {
        // not in the server's folder: Windows lets nobody move or delete a folder that a program has started in
        File elsewhere = new File(System.getProperty("java.io.tmpdir"));
        Process p;
        try {
            p = new ProcessBuilder(command)
                    .directory(elsewhere.isDirectory() ? elsewhere : null)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            p.getOutputStream().close();
        } catch (IOException e) {
            return null; // there is no such program here
        }
        FutureTask<String> said = new FutureTask<>(
                () -> new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)).readLine());
        Thread reader = new Thread(said, "keep-awake answer");
        reader.setDaemon(true);
        reader.start();
        try {
            String line = said.get(60, TimeUnit.SECONDS);
            // and it goes on: one that ends at once keeps nobody awake
            if (line != null && line.trim().equals(AWAKE) && !p.waitFor(1, TimeUnit.SECONDS)) return p;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            Log.warn("the system could not be asked to stay awake: " + e);
        }
        p.destroy();
        return null;
    }
}

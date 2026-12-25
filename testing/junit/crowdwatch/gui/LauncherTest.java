package crowdwatch.gui;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The command line, used the way an administrator uses it: each test starts {@code java crowdwatch.gui.App} with
 * its arguments as a separate program, in its own data folder, and checks what it prints, its exit code and the
 * files it leaves. The servers are real: they answer HTTP, save when stopped, and a standby takes over from a main
 * server that stops, with a witness agreeing.
 *
 * <p>Under {@code run-coverage.sh} the programs started here run with the coverage agent too
 * (property crowdwatch.test.childAgent).
 */
class LauncherTest {
    private static final String KEY = "standby-key-for-the-tests-0123456789";
    private static final String PASSWORD = "Correct-Horse-Battery-42";

    @TempDir
    Path dir;

    private final List<Run> running = new ArrayList<>();

    @AfterEach
    void stopAll() throws Exception {
        for (Run r : running) r.stop();
    }

    // ------------------------------------------------------------------ the tests

    @Test
    void withoutJavaFxItSaysHowToStartEachMode() throws Exception {
        Result r = run(data("a"), Map.of());
        assertEquals(0, r.code);
        assertTrue(r.out.contains("The desktop console needs JavaFX"), r.out);
        for (String mode : new String[] {"--server", "--restore", "--standby", "--handover", "--user", "--site"})
            assertTrue(r.out.contains(mode), "mentions " + mode + ": " + r.out);
    }

    @Test
    void aRoleInLowerCaseIsAcceptedOnAComputerSetToTurkish() throws Exception {
        // in Turkish, "officer".toUpperCase() gives "OFFİCER" (dotted capital I), which is no role
        Path d = data("turkish");
        String opts = System.getenv().getOrDefault("JAVA_TOOL_OPTIONS", "") + " -Duser.language=tr -Duser.country=TR";
        Result add =
                run(d, Map.of("CROWDWATCH_PASSWORD", PASSWORD, "JAVA_TOOL_OPTIONS", opts), "--user", "irem", "officer");
        assertEquals(0, add.code, add.out);
        assertTrue(run(d, Map.of(), "--user", "list").out.contains("irem  OFFICER"));
    }

    @Test
    void usersAreAddedListedSwitchedOffAndRefusedWithoutAPassword() throws Exception {
        Path d = data("users");
        Map<String, String> pw = Map.of("CROWDWATCH_PASSWORD", PASSWORD);
        assertEquals("", run(d, Map.of(), "--user", "list").out.trim());
        Result add = run(d, pw, "--user", "alice", "OPERATOR");
        assertEquals(0, add.code, add.out);
        assertTrue(add.out.startsWith("Saved in "), add.out);
        assertTrue(run(d, Map.of(), "--user", "list").out.contains("alice  OPERATOR"));
        assertFalse(Files.readString(d.resolve("accounts.txt")).contains(PASSWORD), "only a hash is kept");

        assertEquals(0, run(d, Map.of(), "--user", "alice", "off").code);
        assertTrue(run(d, Map.of(), "--user", "list").out.contains("alice  OPERATOR  (off)"));
        assertEquals(0, run(d, Map.of(), "--user", "alice", "on").code);
        assertFalse(run(d, Map.of(), "--user", "list").out.contains("(off)"));

        Result noPassword = run(d, Map.of(), "--user", "bob", "OFFICER");
        assertEquals(1, noPassword.code);
        assertTrue(noPassword.out.contains("No console: set CROWDWATCH_PASSWORD"), noPassword.out);
        Result unknown = run(d, Map.of(), "--user", "nobody", "off");
        assertEquals(1, unknown.code);
        assertTrue(unknown.out.startsWith("Not saved: "), unknown.out);
        assertTrue(run(d, Map.of(), "--user").out.startsWith("Usage:"));
    }

    @Test
    void sitesAreAddedListedWithTheirKeyHiddenAndRemoved() throws Exception {
        Path d = data("sites");
        assertTrue(run(d, Map.of(), "--site", "add", "North", "ftp://x").out.contains("must start with http"));
        Result add = run(d, Map.of(), "--site", "add", "North", "http://north:8080", "secret-key");
        assertTrue(add.out.contains("(1 site(s))"), add.out);
        String list = run(d, Map.of(), "--site", "list").out;
        assertTrue(list.contains("North | http://north:8080 | (key hidden)"), list);
        assertFalse(list.contains("secret-key"));
        assertTrue(Files.readString(d.resolve("sites.txt")).contains("secret-key"), "the key is kept");
        assertTrue(run(d, Map.of(), "--site", "remove", "north").out.contains("(0 site(s))"), "names ignore case");
        assertTrue(run(d, Map.of(), "--site").out.startsWith("Usage:"));
    }

    @Test
    void restoreListsBackupsAndRefusesADayWithout() throws Exception {
        Path d = data("restore");
        assertTrue(run(d, Map.of(), "--restore").out.startsWith("Usage:"));
        assertEquals(
                "No backups of airport yet.",
                run(d, Map.of(), "--restore", "airport").out.trim());
        Result day = run(d, Map.of(), "--restore", "airport", "2020-01-01");
        assertEquals(1, day.code);
        assertTrue(day.out.startsWith("ERROR: "), day.out);
    }

    @Test
    void aServerAnswersSavesWhenStoppedAndLoadsWhatItSaved() throws Exception {
        Path d = data("server");
        int port = freePort();
        Run first = start(d, Map.of(), "--server", "airport", "" + port);
        first.await(l -> l.startsWith("CrowdWatch server for"), "the server starts");
        assertTrue(first.text().contains("New database for"), first.text());
        assertEquals(200, status("http://127.0.0.1:" + port + "/health"));
        assertEquals(0, first.stop(), "a stopped server exits normally after saving");
        assertTrue(Files.isDirectory(d.resolve("airport")), "the venue database is in the data folder");

        Run second = start(d, Map.of(), "--server", "airport", "" + port);
        second.await(l -> l.startsWith("CrowdWatch server for"), "the server starts again");
        assertTrue(second.text().contains("Loaded "), second.text());
        second.stop();

        Result audit = run(d, Map.of(), "--check-audit", "airport");
        assertEquals(0, audit.code, "the audit log is intact: " + audit.out);
    }

    @Test
    void whatKeepsAServerFromStartingIsSaidWithTheWayOut() throws Exception {
        Path d = data("way-out");
        String port = "" + freePort();
        Run first = start(d, Map.of(), "--server", "airport", port);
        first.await(l -> l.startsWith("CrowdWatch server for"), "the server starts");
        Result taken = run(data("way-out-2"), Map.of(), "--server", "stadium", port);
        assertEquals(1, taken.code);
        assertTrue(taken.out.contains("ERROR: port " + port + " cannot be used"), taken.out);
        assertFalse(taken.out.contains("Exception"), taken.out);
        Path https = data("way-out-3");
        crowdwatch.net.Tls.selfSigned(https.resolve("tls").resolve("server.p12").toFile(), "the-right-one".toCharArray(), "localhost");
        Result wrong = run(https, Map.of("CROWDWATCH_KEYSTORE_PASSWORD", "the-wrong-one"), "--server", "stadium", "" + freePort(), "", "", "--https");
        assertEquals(1, wrong.code);
        assertTrue(wrong.out.contains("ERROR: HTTPS cannot be used, look at the certificate and its password: "), wrong.out);
        assertFalse(wrong.out.contains("Exception"), wrong.out);
        String today = java.time.LocalDate.now().toString();
        Path backup = d.resolve("backups").resolve("airport").resolve(today); // has its name only when it is complete
        waitFor(() -> Files.isDirectory(backup), "the daily backup is made");
        // damaged while the server has it open: a restore must not take it away from under the server
        Files.delete(d.resolve("airport").resolve("service.properties"));
        Result open = run(d, Map.of(), "--restore", "airport", today);
        assertEquals(1, open.code);
        assertTrue(open.out.contains("stop the server first"), open.out);
        assertEquals(0, first.stop(), first.text());

        Result damaged = run(d, Map.of(), "--server", "airport", port);
        assertEquals(1, damaged.code);
        assertFalse(damaged.out.contains("see the next exception"), damaged.out);
        java.util.regex.Matcher way = java.util.regex.Pattern.compile(
                        "bring back the newest backup: java -jar CrowdWatch.jar (--restore) (airport) (\\S+)")
                .matcher(damaged.out);
        assertTrue(way.find(), damaged.out);
        Result restored = run(d, Map.of(), way.group(1), way.group(2), way.group(3));
        assertEquals(0, restored.code, restored.out);
        Run again = start(d, Map.of(), "--server", "airport", port);
        again.await(l -> l.startsWith("CrowdWatch server for"), "and it starts again");
        assertTrue(again.text().contains("Loaded "), again.text());
        assertEquals(0, again.stop(), again.text());
    }

    // a slip of the pen in the file, and after the next power cut the venue had no server
    @Test
    void aMistakeInTheVenueFileDoesNotKeepTheServerFromStarting() throws Exception {
        Path d = data("hall"), file = dir.resolve("hall.venue");
        String good = "venue: Hall\ncode: hall\narea: MAIN | Main hall | Ground | HALL | 200\n"
                + "category: MED | Medical | CRITICAL | first-aid\nunit: M1 | Medic | MAIN | first-aid\n";
        String bad = good.replace("unit: M1", "unit M1"), port = "" + freePort();
        Files.writeString(file, bad);
        Result never = run(d, Map.of(), "--server", file.toString(), port);
        assertEquals(1, never.code, "nothing is known about this venue yet");
        assertTrue(never.out.contains("ERROR: The venue file cannot be used (Line 5: expected 'keyword: value')"), never.out);
        assertFalse(never.out.contains("Exception"), never.out);

        Files.writeString(file, good);
        Run first = start(d, Map.of(), "--server", file.toString(), port);
        first.await(l -> l.startsWith("CrowdWatch server for Hall"), "the server starts");
        assertEquals(0, first.stop(), first.text());

        Files.writeString(file, bad);
        Run second = start(d, Map.of(), "--server", file.toString(), port);
        second.await(l -> l.startsWith("CrowdWatch server for Hall"), "the server starts all the same");
        assertTrue(second.text().contains("The venue file cannot be used, so the layout from before stays in use: Line 5: "),
                second.text());
        assertEquals(200, status("http://127.0.0.1:" + port + "/health"));
        assertEquals(0, second.stop(), second.text());
    }

    // it was taken for one left over from before, and the server ran on
    @Test
    void aStopRequestThatComesWhileTheServerStartsIsHeard() throws Exception {
        Path d = data("early-stop"), request = d.resolve("stop-airport");
        Files.createDirectories(d);
        Files.writeString(request, "left over from before\n");
        Run r = start(d, Map.of(), "--server", "airport", "" + freePort());
        waitFor(() -> !Files.exists(request), "the old request is removed");
        assertFalse(r.text().contains("CrowdWatch server for"), "before the server says that it runs: " + r.text());
        Files.writeString(request, "stop\n");
        assertTrue(r.p.waitFor(60, TimeUnit.SECONDS), r.text());
        assertEquals(0, r.p.exitValue(), r.text());
        assertTrue(r.text().contains("Saved and stopped."), r.text());
    }

    @Test
    void aDrillRunsTheSampleDataAndSavesNothing() throws Exception {
        Path d = data("drill");
        int port = freePort();
        Run drill = start(d, Map.of(), "--drill", "stadium", "" + port);
        drill.await(l -> l.startsWith("DRILL:"), "the drill starts");
        drill.await(l -> l.startsWith("CrowdWatch server for"), "the drill server answers");
        assertEquals(200, status("http://127.0.0.1:" + port + "/health"));
        drill.stop();
        assertFalse(Files.exists(d.resolve("stadium")), "a drill is never saved");
    }

    @Test
    void theStandbyModesRefuseToStartWithoutTheirKeys() throws Exception {
        Path d = data("keys");
        Result witness = run(d, Map.of(), "--witness");
        assertEquals(1, witness.code);
        assertTrue(witness.out.contains("CROWDWATCH_STANDBY_KEY"), witness.out);
        Result standby = run(d, Map.of(), "--standby", "airport", "8099", "http://127.0.0.1:1");
        assertEquals(1, standby.code);
        assertTrue(standby.out.startsWith("ERROR: set the same CROWDWATCH_STANDBY_KEY"), standby.out);
        Map<String, String> keyOnly = Map.of("CROWDWATCH_STANDBY_KEY", KEY);
        Result noWitness = run(d, keyOnly, "--standby", "airport", "8099", "http://127.0.0.1:1");
        assertEquals(1, noWitness.code);
        assertTrue(noWitness.out.contains("a standby needs a witness"), noWitness.out);
        assertTrue(run(d, Map.of(), "--standby", "airport").out.startsWith("Usage:"));
        assertTrue(run(d, Map.of(), "--handover").out.startsWith("Usage:"));
        assertEquals(1, run(d, Map.of(), "--handover", "http://127.0.0.1:1").code);
        Result noAnswer = run(d, keyOnly, "--handover", "http://127.0.0.1:" + freePort());
        assertEquals(1, noAnswer.code, noAnswer.out);
    }

    @Test
    void aStandbyTakesOverWhenTheMainServerStops() throws Exception {
        int witnessPort = freePort(), mainPort = freePort(), standbyPort = freePort();
        Map<String, String> env =
                Map.of("CROWDWATCH_STANDBY_KEY", KEY, "CROWDWATCH_WITNESS", "http://127.0.0.1:" + witnessPort);
        Run witness = start(data("witness"), env, "--witness", "" + witnessPort);
        witness.await(l -> l.startsWith("CrowdWatch witness on port"), "the witness starts");

        Path mainData = data("main");
        Run main = start(mainData, env, "--server", "airport", "" + mainPort);
        main.await(l -> l.startsWith("CrowdWatch server for"), "the main server starts");

        Path standbyData = data("standby");
        Files.createDirectories(standbyData);
        Files.copy(mainData.resolve("data.key"), standbyData.resolve("data.key"));
        Run standby = start(standbyData, env, "--standby", "airport", "" + standbyPort, "http://127.0.0.1:" + mainPort);
        standby.await(l -> l.startsWith("STANDBY for"), "the standby starts");
        assertEquals(200, status("http://127.0.0.1:" + mainPort + "/health"));
        Path copy = standbyData.resolve("standby").resolve("airport.zip");
        waitFor(() -> Files.exists(copy), "the standby has a copy of the main server's venue");

        main.stop();
        standby.await(l -> l.startsWith("CrowdWatch server for"), "the standby takes over");
        assertEquals(200, status("http://127.0.0.1:" + standbyPort + "/health"));
        assertTrue(Files.isDirectory(standbyData.resolve("airport")), "the standby has the venue's copy");
    }

    /**
     * The witness answers at once. It used to create its HTTP server before the JDK's settings were made,
     * so every answer waited about 40 ms (TCP_NODELAY off); a failover asks it several times.
     */
    @Test
    void theWitnessAnswersWithinMilliseconds() throws Exception {
        int port = freePort();
        Run witness = start(data("witness-speed"), Map.of("CROWDWATCH_STANDBY_KEY", KEY), "--witness", "" + port);
        witness.await(l -> l.startsWith("CrowdWatch witness on port"), "the witness starts");
        java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
        long[] took = new long[25];
        for (int i = 0; i < took.length; i++) {
            java.net.http.HttpRequest r = java.net.http.HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/witness"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("server=a"))
                    .build();
            long t0 = System.nanoTime();
            http.send(r, java.net.http.HttpResponse.BodyHandlers.discarding());
            took[i] = System.nanoTime() - t0;
        }
        java.util.Arrays.sort(took); // the middle one: a busy computer slows some answers, the fault every one
        long ms = took[took.length / 2] / 1_000_000;
        assertTrue(ms < 20, "the witness usually took " + ms + " ms (about 40 ms means TCP_NODELAY is off)");
    }

    @Test
    void aChangeSurvivesTheServerBeingKilledSecondsLater() throws Exception {
        Path d = data("killed");
        int port = freePort();
        Run first = start(d, Map.of(), "--server", "airport", "" + port);
        first.await(l -> l.startsWith("CrowdWatch server for"), "the server starts");
        // printed just after the line above: read once it is there, not straight after the first line
        first.await(l -> l.contains("and 2 s after each change"), "the server says it saves soon after a change");
        String made = send(
                "POST",
                "http://127.0.0.1:" + port + "/api/incidents?category=MEDICAL&area=GATE-A&details=before+the+crash");
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("I(\\d+)").matcher(made);
        assertTrue(id.find(), made);
        Thread.sleep(5000); // the save 2 s after the change; the regular one is 60 s away
        first.p.destroyForcibly().waitFor(); // SIGKILL: no shutdown hook runs, as when the power fails

        Run second = start(d, Map.of(), "--server", "airport", "" + port);
        second.await(l -> l.startsWith("CrowdWatch server for"), "the server starts again");
        String back = send("GET", "http://127.0.0.1:" + port + "/api/incident?id=" + id.group(1));
        assertTrue(back.contains("before the crash"), back);
    }

    // ------------------------------------------------------------------ running the program

    private Path data(String name) {
        return dir.resolve(name);
    }

    /** The program's command: this JVM, the program's classes and the database driver, no JavaFX. */
    private static List<String> command(Path data, String... args) {
        List<String> c = new ArrayList<>();
        c.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String agent = System.getProperty("crowdwatch.test.childAgent");
        if (agent != null && !agent.isBlank()) c.add(agent);
        c.add("-Dcrowdwatch.data=" + data.toAbsolutePath());
        c.add("-Dcrowdwatch.standbyCheck=1");
        c.add("-Dcrowdwatch.standbyMisses=2");
        c.add("-Dcrowdwatch.standbyCopy=5");
        c.add("-cp");
        c.add(classPath());
        c.add("crowdwatch.gui.App");
        c.addAll(List.of(args));
        return c;
    }

    // where the program's classes were loaded from, and the jars next to the database driver (source/lib)
    private static String classPath() {
        try {
            StringBuilder cp = new StringBuilder(where(App.class).toString());
            File lib = where(Class.forName("org.apache.derby.iapi.jdbc.JDBCBoot"))
                    .toFile()
                    .getParentFile();
            for (File jar : lib.listFiles((f, n) -> n.endsWith(".jar")))
                cp.append(File.pathSeparator).append(jar.getAbsolutePath());
            return cp.toString();
        } catch (Exception e) {
            throw new IllegalStateException("cannot find the program's classes", e);
        }
    }

    private static Path where(Class<?> c) throws Exception {
        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static ProcessBuilder builder(Path data, Map<String, String> env, String... args) {
        ProcessBuilder pb = new ProcessBuilder(command(data, args)).redirectErrorStream(true);
        for (String v : new String[] {
            "CROWDWATCH_PASSWORD",
            "CROWDWATCH_STANDBY_KEY",
            "CROWDWATCH_WITNESS",
            "CROWDWATCH_PEER",
            "CROWDWATCH_DATA_KEY"
        }) pb.environment().remove(v);
        pb.environment().putAll(env);
        return pb;
    }

    private record Result(int code, String out) {}

    /** Runs a command that ends by itself. */
    private static Result run(Path data, Map<String, String> env, String... args) throws Exception {
        Process p = builder(data, env, args).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "ends: " + String.join(" ", args));
        return new Result(p.exitValue(), out.replace("\r", "").replaceAll("(?m)^Picked up .*\n", ""));
    }

    /** Starts a command that runs until stopped (a server, standby or witness); its output is collected. */
    private Run start(Path data, Map<String, String> env, String... args) throws IOException {
        // a server, a drill and a standby that took over all stop on their stop request (see App.stopRequest)
        Path request = null;
        if (args.length > 1 && (args[0].equals("--server") || args[0].equals("--standby")))
            request = data.resolve("stop-" + args[1].toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("^.*[/\\\\](\\w+)\\.venue$", "$1")); // here a file is called as the code in it
        else if (args.length > 1 && args[0].equals("--drill"))
            request = data.resolve("stop-" + args[1].toLowerCase(java.util.Locale.ROOT) + "-drill");
        Run r = new Run(builder(data, env, args).start(), request);
        running.add(r);
        return r;
    }

    private static final class Run {
        final Process p;
        final List<String> lines = new ArrayList<>();

        // the file that asks it to save and stop, or null (a witness has nothing to save)
        final Path request;

        Run(Process p, Path request) {
            this.p = p;
            this.request = request;
            Thread t = new Thread(() -> {
                try (BufferedReader in =
                        new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String l; (l = in.readLine()) != null; )
                        synchronized (lines) {
                            lines.add(l);
                        }
                } catch (IOException e) {
                    // the program ended
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String text() {
            synchronized (lines) {
                return String.join("\n", lines);
            }
        }

        void await(Predicate<String> line, String what) throws InterruptedException {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < end) {
                synchronized (lines) {
                    if (lines.stream().anyMatch(line)) return;
                }
                if (!p.isAlive()) break;
                Thread.sleep(100);
            }
            fail("timed out waiting for: " + what + "; the program printed:\n" + text());
        }

        /** Stops the program as Ctrl+C or a service stop does (its shutdown hook saves). */
        int stop() throws InterruptedException {
            // by its stop request when it has one: it saves and ends normally on every system (ending the process
            // does not on Windows); otherwise, or if it does not answer as long as stop-server.bat waits, as a task
            if (request != null && p.isAlive()) {
                try {
                    Files.writeString(request, "stop\n");
                    if (p.waitFor(60, TimeUnit.SECONDS)) return p.exitValue();
                    Files.deleteIfExists(request);
                } catch (IOException e) {
                    // the folder is gone: end the task below
                }
            }
            if (p.isAlive()) p.destroy();
            if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroyForcibly().waitFor();
            return p.exitValue() == 143 ? 0 : p.exitValue(); // 143: ended by SIGTERM after the hooks ran
        }
    }

    private static void waitFor(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) fail("timed out waiting for: " + what);
            Thread.sleep(100);
        }
    }

    private static int freePort() throws IOException {
        // only asks the system for a free port number; the socket is closed at once and never accepts anything
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static int status(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        try {
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    private static String send(String method, String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        try (var in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }
}

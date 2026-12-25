package crowdwatch.gui;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The scripts of the program folder as they are, on whatever system the tests run: .bat files on Windows, .sh files elsewhere. */
class ScriptsTest {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final Path PROGRAM = Path.of("..", "program").toAbsolutePath().normalize();

    @TempDir
    Path dir;

    private record Ended(int code, String out) {}

    // Windows cut the path at its spaces: neither run-server nor the service started, and no venue with a drawing could be opened
    // from there on any system. stop-server waited a minute for a server called like the file.
    @Test
    void aVenueFileMayLieInAFolderWithSpacesAndBrackets() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("My Venues (x86)"));
        Path venue = folder.resolve("hall 1.venue");
        Files.copy(PROGRAM.resolveSibling("examples").resolve("template.venue"), venue);
        Files.copy(PROGRAM.resolveSibling("examples").resolve("template-map.png"), folder.resolve("template-map.png"));
        Path program = programFolder(folder.resolve("Crowd Watch"));
        int port = freePort();

        for (String value : WINDOWS ? new String[] {venue.toString(), '"' + venue.toString() + '"'} : new String[] {venue.toString()}) {
            Files.writeString(program.resolve("service.conf"), "ROLE=server\nVENUE=" + value + "\nPORT=" + port + "\n");
            Ended check = run(program, "run-service", "--check");
            assertEquals("would start: java -jar CrowdWatch.jar --server " + venue + " " + port, check.out);
            assertEquals(0, check.code);
        }

        Process server = start(program, dir.resolve("server.log"), "run-server", venue.toString(), "" + port);
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!answers(port)) {
                assertTrue(server.isAlive() && System.nanoTime() < end, () -> "the server starts: " + log());
                Thread.sleep(200);
            }
            Ended stop = run(program, "stop-server", venue.toString());
            assertTrue(stop.out.contains("Asked the mall server"), stop.out);
            assertTrue(stop.out.contains("Saved and stopped."), stop.out);
            assertEquals(0, stop.code);
            assertTrue(server.waitFor(30, TimeUnit.SECONDS), log());
        } finally {
            server.descendants().forEach(ProcessHandle::destroyForcibly);
            server.destroyForcibly();
        }
    }

    private String log() {
        try {
            return Files.readString(dir.resolve("server.log"));
        } catch (java.io.IOException e) {
            return e.toString();
        }
    }

    /** The scripts, and a CrowdWatch.jar that only says where the classes under test are. */
    private static Path programFolder(Path parent) throws Exception {
        Path program = Files.createDirectories(parent.resolve("program"));
        try (var files = Files.list(PROGRAM)) {
            for (Path f : (Iterable<Path>) files::iterator)
                if (f.getFileName().toString().matches(".*\\.(bat|sh)")) Files.copy(f, program.resolve(f.getFileName()));
        }
        List<String> classes = new ArrayList<>();
        classes.add(where(App.class).toUri().toString());
        File lib = where(Class.forName("org.apache.derby.iapi.jdbc.JDBCBoot")).toFile().getParentFile();
        for (File jar : lib.listFiles((f, n) -> n.endsWith(".jar"))) classes.add(jar.toURI().toString());
        Manifest says = new Manifest();
        says.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        says.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "crowdwatch.gui.App");
        says.getMainAttributes().put(Attributes.Name.CLASS_PATH, String.join(" ", classes));
        new JarOutputStream(Files.newOutputStream(program.resolve("CrowdWatch.jar")), says).close();
        return program;
    }

    private static Path where(Class<?> c) throws Exception {
        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Process start(Path program, Path out, String script, String... args) throws Exception {
        List<String> command =
                new ArrayList<>(WINDOWS ? List.of("cmd", "/c", ".\\" + script + ".bat") : List.of("sh", script + ".sh"));
        command.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(command).directory(program.toFile()).redirectErrorStream(true);
        pb.redirectOutput(out.toFile());
        // the Java of this test, whatever else is installed
        String java = Path.of(System.getProperty("java.home"), "bin").toString();
        String path = pb.environment().keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst().orElse("PATH");
        pb.environment().merge(path, java, (old, mine) -> mine + File.pathSeparator + old);
        pb.environment().put("JAVA_HOME", System.getProperty("java.home"));
        pb.environment().keySet().removeIf(k -> k.startsWith("CROWDWATCH_"));
        return pb.start();
    }

    private Ended run(Path program, String script, String... args) throws Exception {
        Path out = Files.createTempFile(dir, script, ".log");
        Process p = start(program, out, script, args);
        assertTrue(p.waitFor(90, TimeUnit.SECONDS), script + " ends");
        String said = new String(Files.readAllBytes(out), StandardCharsets.UTF_8);
        return new Ended(p.exitValue(), said.replace("\r", "").replaceAll("(?m)^Picked up .*\n", "").strip());
    }

    private static boolean answers(int port) {
        try {
            HttpURLConnection c =
                    (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/health").toURL().openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(5000);
            return c.getResponseCode() == 200;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static int freePort() throws Exception {
        // only asks the system for a free port number; the socket is closed at once and never accepts anything
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}

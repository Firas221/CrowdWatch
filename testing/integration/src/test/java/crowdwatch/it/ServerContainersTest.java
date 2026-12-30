package crowdwatch.it;

import static org.junit.jupiter.api.Assertions.*;

import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Volume;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

/**
 * The real program (program/CrowdWatch.jar, as built by build.sh) in Docker containers, on a clean
 * Linux with only a Java runtime, driven over HTTP as the web console and the scouts' phones drive it.
 * The main paths (report, see, resolve; data kept across a restart) and the failures (no key, bad
 * input, a body too large, the process killed, the main server lost with a standby taking over).
 */
class ServerContainersTest {
    static final String IMAGE = "eclipse-temurin:21-jre";
    static final String KEY = "integration-control-key-0123456789";
    static final String STANDBY_KEY = "integration-standby-key-0123456789";
    static final Path PROGRAM = Path.of(System.getProperty("crowdwatch.program", "../../program"));

    final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final List<GenericContainer<?>> started = new ArrayList<>();
    final List<String> volumes = new ArrayList<>();
    Network network;
    String autosave = "60";

    @AfterEach
    void cleanUp() {
        for (GenericContainer<?> c : started) c.stop();
        if (network != null) network.close();
        for (String v : volumes)
            try {
                DockerClientFactory.instance().client().removeVolumeCmd(v).exec();
            } catch (RuntimeException e) {
                // already gone
            }
    }

    // ------------------------------------------------------------------ main paths

    @Test
    void aFreshServerAnswersHealthAndServesTheWebConsole() throws Exception {
        GenericContainer<?> s = server(volume(), "--server", "airport", "8080", KEY);
        assertEquals(200, get(s, "/health", null).statusCode());
        HttpResponse<String> page = get(s, "/", null);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("CrowdWatch"), "the web console page");
    }

    @Test
    void anIncidentIsReportedSeenAndResolved() throws Exception {
        GenericContainer<?> s = server(volume(), "--server", "airport", "8080", KEY);
        HttpResponse<String> made =
                post(s, "/api/incidents", KEY, "category=MEDICAL&area=GATE-A&details=fainted+passenger");
        assertEquals(200, made.statusCode(), made.body());
        int id = firstNumberAfter(made.body(), "I");
        assertTrue(get(s, "/api/incidents", KEY).body().contains("\"id\":" + id + ","), "on the open list");
        assertTrue(get(s, "/api/incident?id=" + id, KEY).body().contains("\"details\":\"fainted passenger\""));
        HttpResponse<String> done = post(s, "/api/resolve", KEY, "id=" + id + "&note=treated");
        assertEquals(200, done.statusCode(), done.body());
        assertFalse(get(s, "/api/incidents", KEY).body().contains("\"id\":" + id + ","), "no longer open");
        assertTrue(get(s, "/api/incident?id=" + id, KEY).body().contains("\"status\":\"RESOLVED\""));
    }

    @Test
    void whatWasReportedIsStillThereAfterARestart() throws Exception {
        String data = volume();
        GenericContainer<?> first = server(data, "--server", "airport", "8080", KEY);
        int id = firstNumberAfter(
                post(first, "/api/incidents", KEY, "category=MEDICAL&area=GATE-A&details=before+restart")
                        .body(),
                "I");
        // docker stop: SIGTERM, so the program saves and shuts the database down (Testcontainers' stop() kills)
        first.getDockerClient()
                .stopContainerCmd(first.getContainerId())
                .withTimeout(30)
                .exec();
        first.stop();
        GenericContainer<?> second = server(data, "--server", "airport", "8080", KEY);
        assertTrue(get(second, "/api/incident?id=" + id, KEY).body().contains("\"details\":\"before restart\""));
    }

    // ------------------------------------------------------------------ failures

    @Test
    void changesWithoutTheKeyAreRefused() throws Exception {
        GenericContainer<?> s = server(volume(), "--server", "airport", "8080", KEY);
        assertEquals(
                401,
                post(s, "/api/incidents", null, "category=MEDICAL&area=GATE-A").statusCode());
        assertEquals(
                401,
                post(s, "/api/incidents", "wrong-key", "category=MEDICAL&area=GATE-A")
                        .statusCode());
        assertFalse(get(s, "/api/incidents", KEY).body().contains("\"area\":\"GATE-A\""), "nothing was reported");
    }

    @Test
    void badInputIsRefusedAndTheServerCarriesOn() throws Exception {
        GenericContainer<?> s = server(volume(), "--server", "airport", "8080", KEY);
        int unknownArea =
                post(s, "/api/incidents", KEY, "category=MEDICAL&area=NOWHERE").statusCode();
        assertTrue(unknownArea == 400 || unknownArea == 422, "unknown area: " + unknownArea);
        assertEquals(404, get(s, "/api/no-such-thing", KEY).statusCode());
        String big = "details=" + "x".repeat(70 * 1024);
        assertEquals(413, post(s, "/api/incidents", KEY, big).statusCode(), "a body over 64 KB");
        assertEquals(200, get(s, "/health", null).statusCode(), "still serving");
    }

    @Test
    void aChangeSurvivesTheProcessBeingKilledSecondsLater() throws Exception {
        String data = volume(); // the regular save is every 60 s: only the save after the change can keep it
        GenericContainer<?> first = server(data, "--server", "airport", "8080", KEY);
        int id = firstNumberAfter(
                post(first, "/api/incidents", KEY, "category=MEDICAL&area=GATE-A&details=before+the+crash")
                        .body(),
                "I");
        Thread.sleep(5_000); // the save 2 s after the change
        // SIGKILL: no shutdown hook runs, as when the power fails
        first.getDockerClient()
                .killContainerCmd(first.getContainerId())
                .withSignal("KILL")
                .exec();
        first.stop();
        GenericContainer<?> second = server(data, "--server", "airport", "8080", KEY);
        assertTrue(get(second, "/api/incident?id=" + id, KEY).body().contains("\"details\":\"before the crash\""));
    }

    @Test
    void aStandbyTakesOverWithTheMainServersIncidentsWhenTheMainServerIsLost() throws Exception {
        network = Network.newNetwork();
        GenericContainer<?> witness = container(volume(), "--witness", "9000")
                .withNetworkAliases("witness")
                .withExposedPorts(9000)
                .waitingFor(Wait.forLogMessage(".*CrowdWatch witness on port.*", 1));
        start(witness);
        GenericContainer<?> main = container(volume(), "--server", "airport", "8080", KEY)
                .withNetworkAliases("main")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/health").forPort(8080));
        start(main);
        int id = firstNumberAfter(
                post(main, "/api/incidents", KEY, "category=MEDICAL&area=GATE-A&details=seen+by+the+standby")
                        .body(),
                "I");

        // the standby needs the main server's data key to read the copies it fetches
        byte[] dataKey = main.copyFileFromContainer("/data/data.key", in -> in.readAllBytes());
        GenericContainer<?> standby = container(volume(), "--standby", "airport", "8080", "http://main:8080", KEY)
                .withCopyToContainer(Transferable.of(dataKey), "/data/data.key")
                .withExposedPorts(8080)
                .waitingFor(Wait.forLogMessage(".*STANDBY for.*", 1));
        start(standby);
        waitFor(
                () -> {
                    try {
                        return standby.execInContainer("test", "-f", "/data/standby/airport.zip")
                                        .getExitCode()
                                == 0;
                    } catch (Exception e) {
                        return false;
                    }
                },
                () -> "the standby has a copy of the main server's venue:\n" + standby.getLogs());

        main.getDockerClient()
                .killContainerCmd(main.getContainerId())
                .withSignal("KILL")
                .exec();
        waitFor(
                () -> standby.getLogs().contains("CrowdWatch server for"),
                () -> "the standby takes over:\n" + standby.getLogs() + "\nwitness:\n" + witness.getLogs());
        waitFor(
                () -> {
                    try {
                        return get(standby, "/health", null).statusCode() == 200;
                    } catch (Exception e) {
                        return false;
                    }
                },
                () -> "the standby answers");
        assertTrue(
                get(standby, "/api/incident?id=" + id, KEY).body().contains("\"details\":\"seen by the standby\""),
                standby.getLogs());
    }

    // ------------------------------------------------------------------ containers

    /** A named Docker volume for one server's data folder, removed after the test. */
    private String volume() {
        String v = "crowdwatch-it-" + UUID.randomUUID();
        volumes.add(v);
        return v;
    }

    @SuppressWarnings("resource") // stopped in cleanUp
    private GenericContainer<?> container(String dataVolume, String... args) {
        assertTrue(Files.exists(PROGRAM.resolve("CrowdWatch.jar")), "build the program first (./build.sh)");
        List<String> cmd = new ArrayList<>(List.of(
                "java",
                "-Dcrowdwatch.data=/data",
                "-Dcrowdwatch.standbyCheck=1",
                "-Dcrowdwatch.standbyMisses=2",
                "-Dcrowdwatch.standbyCopy=2",
                "-Dcrowdwatch.autosave=" + autosave,
                "-jar",
                "/app/CrowdWatch.jar"));
        cmd.addAll(List.of(args));
        GenericContainer<?> c = new GenericContainer<>(IMAGE)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(PROGRAM.resolve("CrowdWatch.jar")), "/app/CrowdWatch.jar")
                .withCopyFileToContainer(MountableFile.forHostPath(PROGRAM.resolve("lib")), "/app/lib")
                .withEnv("CROWDWATCH_STANDBY_KEY", STANDBY_KEY)
                .withEnv("CROWDWATCH_WITNESS", "http://witness:9000")
                .withCreateContainerCmdModifier(
                        m -> m.getHostConfig().withBinds(new Bind(dataVolume, new Volume("/data"))))
                .withCommand(cmd.toArray(new String[0]))
                .withStartupTimeout(Duration.ofMinutes(2));
        if (network != null) c.withNetwork(network);
        else c.withEnv("CROWDWATCH_WITNESS", ""); // a lone server runs without a witness
        return c;
    }

    private GenericContainer<?> server(String dataVolume, String... args) {
        GenericContainer<?> c = container(dataVolume, args)
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/health").forPort(8080));
        start(c);
        return c;
    }

    private void start(GenericContainer<?> c) {
        started.add(c);
        c.start();
    }

    // ------------------------------------------------------------------ HTTP

    private String base(GenericContainer<?> c) {
        return "http://" + c.getHost() + ":" + c.getMappedPort(8080);
    }

    private HttpResponse<String> get(GenericContainer<?> c, String path, String key) throws Exception {
        HttpRequest.Builder b =
                HttpRequest.newBuilder(URI.create(base(c) + path)).timeout(Duration.ofSeconds(10));
        if (key != null) b.header("X-Api-Key", key);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(GenericContainer<?> c, String path, String key, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base(c) + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (key != null) b.header("X-Api-Key", key);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int firstNumberAfter(String text, String prefix) {
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile(prefix + "(\\d+)").matcher(text);
        assertTrue(m.find(), "an id in " + text);
        return Integer.parseInt(m.group(1));
    }

    private static void waitFor(BooleanSupplier ok, java.util.function.Supplier<String> what)
            throws InterruptedException {
        for (int k = 0; k < 120; k++) {
            if (ok.getAsBoolean()) return;
            Thread.sleep(500);
        }
        fail("timed out: " + what.get());
    }
}

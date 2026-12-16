package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Autosave;
import crowdwatch.db.Database;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The speed limits of {@code testing/load/README.md}, checked on every build. A real server (the airport venue,
 * a database, saves 2 s after each change) answers real HTTP requests from many threads; the test fails if a limit
 * is broken. It mirrors the JMeter plan {@code testing/load/crowdwatch-load.jmx}, shorter, so it can run in CI.
 */
class SpeedLimitsTest {
    /** Control-room load: every request. */
    static final int CONTROL_P95_MS = 50, CONTROL_P99_MS = 200;
    /** Spare capacity: requests a second with no waits, and the p95 while doing it. */
    static final int CAPACITY_PER_SECOND = 1_000, CAPACITY_P95_MS = 100;
    /** Slowest single request, in any run. */
    static final int SLOWEST_MS = 3_000;

    @TempDir
    static Path dir;

    static CrowdMonitor m;
    static ApiServer server;
    static Database db;
    static Autosave autosave;
    static String base;
    static List<String> areas;
    static final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .executor(java.util.concurrent.Executors.newFixedThreadPool(8))
            .build();

    @BeforeAll
    static void start() throws Exception {
        m = new CrowdMonitor(crowdwatch.core.Clock.SYSTEM);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        db = new Database(dir.resolve("airport").toString());
        db.save(m);
        server = new ApiServer(m, "loadkey");
        server.setDatabase(db);
        autosave = new Autosave(m, () -> db, 60, 2, why -> {});
        autosave.start();
        base = "http://127.0.0.1:" + server.start(0);
        areas = new ArrayList<>();
        for (String line : Files.readAllLines(
                Path.of("../testing/load/airport-areas.csv").toAbsolutePath().normalize()))
            if (!line.isBlank() && !line.equals("area")) areas.add(line.trim());
    }

    @AfterAll
    static void stop() {
        if (autosave != null) autosave.stop(10);
        if (server != null) server.stop();
        if (db != null) db.close();
    }

    /** One run's timings and failures. */
    static final class Run {
        final ConcurrentLinkedQueue<Long> millis = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
        volatile boolean measuring;

        long percentile(double p) {
            List<Long> all = new ArrayList<>(millis);
            Collections.sort(all);
            return all.isEmpty() ? 0 : all.get((int) Math.ceil(p / 100 * all.size()) - 1);
        }

        long max() {
            return millis.stream().mapToLong(Long::longValue).max().orElse(0);
        }

        String report(double seconds) {
            return String.format(
                    "%d requests in %.0f s (%.0f/s), p50 %d ms, p95 %d ms, p99 %d ms, max %d ms, %d errors %s",
                    millis.size(),
                    seconds,
                    millis.size() / seconds,
                    percentile(50),
                    percentile(95),
                    percentile(99),
                    max(),
                    errors.size(),
                    errors.stream().limit(3).toList());
        }
    }

    private static final Pattern RECORDED = Pattern.compile("I(\\d+) recorded");

    /** Sends one request and records its time; @return the body, or null if it failed */
    static String send(Run run, String method, String path) {
        HttpRequest r = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30))
                .header("X-Api-Key", "loadkey")
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        long t0 = System.nanoTime();
        try {
            HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (run.measuring) {
                run.millis.add(ms);
                if (resp.statusCode() / 100 != 2) run.errors.add(method + " " + path + " -> " + resp.statusCode());
            }
            return resp.body();
        } catch (Exception e) {
            if (run.measuring) run.errors.add(method + " " + path + " -> " + e);
            return null;
        }
    }

    static String area() {
        return areas.get(ThreadLocalRandom.current().nextInt(areas.size()));
    }

    static void console(Run run) {
        for (String p : new String[] {"/api/overview", "/api/incidents", "/api/alerts", "/health"}) send(run, "GET", p);
    }

    static void sensor(Run run) {
        send(
                run,
                "POST",
                "/api/occupancy?area=" + area() + "&count="
                        + ThreadLocalRandom.current().nextInt(1501) + "&source=SENSOR");
    }

    static void operator(Run run) {
        String body = send(run, "POST", "/api/incidents?category=INFO&area=" + area() + "&details=load%20test");
        Matcher id = RECORDED.matcher(body == null ? "" : body);
        if (id.find()) send(run, "POST", "/api/resolve?id=" + id.group(1) + "&note=done");
    }

    interface Step {
        void run(Run r);
    }

    /** Runs each group of threads with its wait between loops: warm-up first, then measured. */
    static Run load(int warmupSeconds, int seconds, Object... groups) throws InterruptedException {
        Run run = new Run();
        long end = System.nanoTime() + (warmupSeconds + seconds) * 1_000_000_000L;
        List<Thread> threads = new ArrayList<>();
        AtomicInteger n = new AtomicInteger();
        for (int g = 0; g < groups.length; g += 3) {
            int count = (Integer) groups[g], waitMs = (Integer) groups[g + 2];
            Step step = (Step) groups[g + 1];
            for (int k = 0; k < count; k++) {
                Thread t = new Thread(
                        () -> {
                            while (System.nanoTime() < end) {
                                step.run(run);
                                if (waitMs > 0)
                                    try {
                                        Thread.sleep(waitMs);
                                    } catch (InterruptedException e) {
                                        return;
                                    }
                            }
                        },
                        "load-" + n.incrementAndGet());
                t.setDaemon(true);
                threads.add(t);
                t.start();
            }
        }
        Thread.sleep(warmupSeconds * 1000L);
        run.measuring = true;
        for (Thread t : threads) t.join(seconds * 1000L + 60_000);
        run.measuring = false;
        return run;
    }

    @Test
    void controlRoomLoadIsAnsweredWellWithinTheLimits() throws Exception {
        // the JMeter defaults: 40 consoles polling every 2 s, 20 sensors every 1 s, 5 operators every 3 s
        int seconds = 20;
        Run run = load(
                5,
                seconds,
                40,
                (Step) SpeedLimitsTest::console,
                2000,
                20,
                (Step) SpeedLimitsTest::sensor,
                1000,
                5,
                (Step) SpeedLimitsTest::operator,
                3000);
        String what = "control room: " + run.report(seconds);
        System.out.println(what);
        assertTrue(run.errors.isEmpty(), what);
        assertTrue(run.millis.size() > 500, what);
        assertTrue(run.percentile(95) <= CONTROL_P95_MS, what);
        assertTrue(run.percentile(99) <= CONTROL_P99_MS, what);
        assertTrue(run.max() <= SLOWEST_MS, what);
    }

    @Test
    void thereIsSpareCapacityWithNoWaits() throws Exception {
        // reads and changes as fast as the server answers them: 12 consoles, 6 sensors, 2 operators
        int seconds = 15;
        Run run = load(
                5,
                seconds,
                12,
                (Step) SpeedLimitsTest::console,
                0,
                6,
                (Step) SpeedLimitsTest::sensor,
                0,
                2,
                (Step) SpeedLimitsTest::operator,
                0);
        String what = "capacity: " + run.report(seconds);
        System.out.println(what);
        assertTrue(run.errors.isEmpty(), what);
        assertTrue(run.millis.size() / (double) seconds >= CAPACITY_PER_SECOND, what);
        assertTrue(run.percentile(95) <= CAPACITY_P95_MS, what);
        assertTrue(run.max() <= SLOWEST_MS, what);
    }
}

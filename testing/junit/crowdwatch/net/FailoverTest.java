package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.model.Alert;
import crowdwatch.util.Http;
import crowdwatch.util.WallTime;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Main server, standby and witness when connections break: never two servers that take changes, and no stop that is not
 * necessary. The witness is reached through a door that the tests can shut, as a pulled cable does: nothing is refused,
 * nothing is answered.
 */
class FailoverTest {
    static final String KEY = "standby-key", CONTROL = "a-long-control-key";

    @TempDir Path dir;
    CrowdMonitor m;
    Database db;
    ApiServer api;
    int port;
    Witness witness;
    HttpServer door;
    volatile boolean shut;
    Failover failover;
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(WallTime::now);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        db = new Database(dir.resolve("main/airport").toString());
        db.save(m);
        api = new ApiServer(m, CONTROL, null, 0);
        api.setDatabase(db);
        api.setDataFolder(dir.resolve("main"));
        api.setStandby(KEY, dir.resolve("main/accounts.txt"), 1);
        port = api.start(0);
        witness = new Witness(KEY, dir.resolve("witness.txt"));
        int behind = witness.start(0);
        door = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        door.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "door");
            t.setDaemon(true);
            return t;
        }));
        door.createContext("/", x -> {
            byte[] body = x.getRequestBody().readAllBytes();
            try {
                while (shut) Thread.sleep(10); // the question goes nowhere
                HttpResponse<byte[]> r = http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + behind + x.getRequestURI()))
                                .header(Standby.HEADER, KEY)
                                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                x.sendResponseHeaders(r.statusCode(), r.body().length);
                x.getResponseBody().write(r.body());
            } catch (InterruptedException | IOException e) {
                // the server behind it was stopped
            }
            x.close();
        });
        door.start();
    }

    @AfterEach
    void stop() {
        shut = false;
        if (failover != null) failover.stop();
        api.stop();
        witness.stop();
        door.stop(0);
        db.close();
    }

    private void guard(long check, int misses) {
        failover = new Failover(
                api, KEY, "airport", "http://127.0.0.1:" + door.getAddress().getPort(), "main", null, check, misses, log::add);
        failover.start();
    }

    private String change() throws Exception {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/occupancy?area=GATE-A&count=9&source=STAFF"))
                        .header("X-Api-Key", CONTROL)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return r.statusCode() + " " + r.body();
    }

    private void await(String code, long millis, String what) throws Exception {
        long end = System.nanoTime() + millis * 1_000_000;
        String last = change();
        while (!last.startsWith(code) && System.nanoTime() < end) {
            Thread.sleep(20);
            last = change();
        }
        assertTrue(last.startsWith(code), what + ": " + last + " " + log);
    }

    /** What the standby would be told if it asked the witness now. */
    private boolean another() throws IOException {
        return witness.decide("airport", "standby", 2, 60_000, false)[0].equals("200");
    }

    // a cable was pulled: the main server took changes for up to 24 s with a lease of 15 s, once also after the standby
    // had been given the venue
    @Test
    void theMainServerHasStoppedBeforeAnotherCanBeInCharge() throws Exception {
        guard(400, 3); // a lease of 1.2 s
        await("200", 5000, "in charge");
        for (int round = 0; round < 3; round++) {
            Thread.sleep(150 * round); // at different moments of the renewal
            shut = true;
            boolean granted = false;
            int accepted = 0;
            for (long end = System.nanoTime() + 5_000_000_000L; !granted && System.nanoTime() < end; ) {
                if (change().startsWith("200")) accepted++;
                granted = another();
            }
            assertTrue(granted, "the lease ran out");
            assertTrue(change().startsWith("503"), "and the main server had stopped by itself");
            assertTrue(accepted > 0);
            assertEquals("changes paused: " + StandbyLink.CUT_OFF, m.standingBy() == null ? null : api.link().why());
            assertNotNull(m.standingBy(), "its own checks and messages rest too");
            // the other one never came: the venue is free again with a higher term, so this server steps down only once
            // it hears of it
            shut = false;
            if (round < 2) {
                Files.delete(dir.resolve("witness.txt"));
                failover.stop();
                witness.stop();
                stop();
                start();
                guard(400, 3);
                await("200", 5000, "in charge again");
            }
        }
        await("503", 3000, "the witness says who is in charge");
        for (int k = 0; k < 100 && !api.steppedDown(); k++) Thread.sleep(20);
        assertTrue(api.steppedDown(), log.toString());
    }

    @Test
    void aChangeThatWaitedWhileTheTimeRanOutIsRefused() throws Exception {
        api.link().mayUntil(System.nanoTime() + 600_000_000L);
        int before = m.findArea("GATE-A").occupancy;
        String[] answer = {null};
        Thread t;
        try (var lockHeld = m.write()) { // a long save, for example
            t = new Thread(() -> {
                try {
                    answer[0] = change();
                } catch (Exception e) {
                    answer[0] = e.toString();
                }
            });
            t.start();
            Thread.sleep(1000);
        }
        t.join(5000);
        assertTrue(answer[0].startsWith("503"), answer[0]);
        assertEquals(before, m.findArea("GATE-A").occupancy);
    }

    private Standby standby(long check, int misses) throws Exception {
        Path data = Files.createDirectories(dir.resolve("standby"));
        if (!Files.exists(data.resolve("data.key"))) Files.copy(dir.resolve("main/data.key"), data.resolve("data.key"));
        return new Standby("http://127.0.0.1:" + port, KEY, data, "airport", 60_000, check, misses, log::add)
                .gap(100)
                .witness("http://127.0.0.1:" + door.getAddress().getPort());
    }

    // the failure of the small witness PC stopped the whole venue
    @Test
    void whileTheStandbyIsConnectedTheWitnessMayFail() throws Exception {
        Standby s = standby(1000, 4).serving(18099, false);
        Thread follows = new Thread(() -> {
            try {
                s.watch();
            } catch (Exception e) {
                log.add("standby: " + e);
            }
        });
        follows.start();
        guard(1000, 4); // a lease of 4 s, renewed every second as in earnest: room for a computer that is busy
        await("200", 5000, "in charge");
        for (int k = 0; k < 500 && s.lastCopy() == null; k++) Thread.sleep(20);
        String overview = ""; // the pages offer the other server when this one does not answer
        for (int k = 0; k < 500 && !overview.matches("(?s).*\"standby\":\"http://[^\"]+:18099\".*"); k++, Thread.sleep(20))
            overview = http.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/overview"))
                                    .header("X-Api-Key", CONTROL)
                                    .build(),
                            HttpResponse.BodyHandlers.ofString())
                    .body();
        assertTrue(overview.contains(":18099\""), overview);
        shut = true;
        for (long end = System.nanoTime() + 6_000_000_000L; System.nanoTime() < end; Thread.sleep(50))
            assertTrue(change().startsWith("200"), log.toString());
        s.stop(); // now the standby is gone as well
        follows.join(10_000);
        await("503", 6000, "nobody vouches any more");
        shut = false;
        await("200", 5000, "the witness answers again");
    }

    // a standby without the control key: after the takeover nobody could reach it, and only then would anybody notice
    @Test
    void theControlRoomHearsAtOnceThatTheStandbyWasStartedWithOtherKeys() throws Exception {
        String other = "The standby was not started with the same keys as this server (control key): after a takeover whoever uses "
                + "them would be refused. ",
                again = "Start the standby again with the same keys as this server";
        for (String[] c : new String[][] {
            {null, other + "Without users and a control key nobody could reach the standby from another computer. " + again, ""},
            {"another key", other + again, ""},
            {"another key", other + again, "--open"}, // it asks for a key all the same
            {
                null,
                "The standby was started with --open and without the control key: after a takeover anybody on the network could "
                        + "control it. " + again,
                "--open"
            },
            {CONTROL, null, ""}
        }) {
            Standby s = standby(200, 4).serving(18097, false).keys(c[0], null, !c[2].isEmpty());
            while (!s.step().equals("watching")) Thread.sleep(10);
            assertEquals(c[1], api.link().keysProblem());
            assertEquals(c[1] != null, new Health(m, api, api.link()).check(true).json().contains("the standby was not started with the same keys"));
        }
        List<String> told = new ArrayList<>();
        for (crowdwatch.model.Alert a : m.alerts()) if (a.text.startsWith("The standby was ")) told.add(a.text);
        assertEquals(3, told.size(), "each once: " + told);
        String mark = Standby.keysMark(KEY, CONTROL, "scouts", true);
        assertTrue(mark.matches("[0-9a-f]{16}\\.[0-9a-f]{16}\\.open") && !mark.contains(CONTROL), mark);
        assertNotEquals(mark, Standby.keysMark("another standby key", CONTROL, "scouts", true));
    }

    @Test
    void aStandbyKeepsItsPromiseNotToTakeOver() throws Exception {
        Standby s = standby(500, 2);
        while (!s.step().equals("watching")) Thread.sleep(10);
        s.step(); // tells the main server that it has its answer
        long promised = api.link().promisedUntil();
        assertTrue(promised != 0 && promised - System.nanoTime() > 0);
        api.stop();
        s.step();
        String r = s.step();
        if (System.nanoTime() - promised < 0) assertEquals("the main server may still count on this computer, not taking over", r);
        for (int k = 0; k < 200 && !r.equals("took over"); k++) {
            Thread.sleep(20);
            r = s.step();
        }
        assertEquals("took over", r, log.toString());
        assertTrue(System.nanoTime() - promised >= 0, "not before the promise had ended");
        assertTrue(s.note().startsWith("This server TOOK OVER from http://127.0.0.1:" + port + ", which did not answer any more. It has what was entered until "), s.note());
    }

    @Test
    void anOfficerCanDecideToGoOnWhenBothAreGone() throws Exception {
        guard(200, 3);
        await("200", 5000, "in charge");
        assertTrue(post("/api/goon?officer=Omar").startsWith("422"), "nothing to decide");
        shut = true;
        await("503", 3000, "cut off");
        String o = get("/api/overview");
        assertTrue(o.contains("\"paused\":\"changes paused: " + StandbyLink.CUT_OFF + "\",\"mayGoOn\":true"), o);
        assertTrue(post("/api/goon?officer=Omar").startsWith("200"));
        for (int k = 0; k < 40; k++) {
            assertTrue(change().startsWith("200"), "it stays so: " + log);
            Thread.sleep(25);
        }
        Alert a = m.alerts().getFirst();
        assertTrue(a.text.startsWith("Omar decided to go on although neither"), a.text);
        assertTrue(another(), "meanwhile the standby was given the venue");
        shut = false;
        for (int k = 0; k < 200 && !api.steppedDown(); k++) Thread.sleep(20);
        assertTrue(api.steppedDown(), "and the higher term counts as soon as it is known");
        assertTrue(post("/api/goon?officer=Omar").startsWith("422"));
        assertTrue(change().startsWith("503"));
    }

    private String post(String path) throws Exception {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("X-Api-Key", CONTROL)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return r.statusCode() + " " + r.body();
    }

    private String get(String path) throws Exception {
        return http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                .header("X-Api-Key", CONTROL)
                                .build(),
                        HttpResponse.BodyHandlers.ofString())
                .body();
    }

    // one failed first copy left the venue without a standby for half a minute, or whatever the regular time was
    @Test
    void aFailedFirstCopyIsTriedAgainSoon() throws Exception {
        Standby s = standby(100, 3);
        m.venue(); // the main server is there, but its database is not ready
        api.setDatabase(null);
        assertNotEquals("copied", s.step());
        api.setDatabase(db);
        long start = System.nanoTime();
        while (s.lastCopy() == null && System.nanoTime() - start < 5_000_000_000L) s.step();
        assertNotNull(s.lastCopy(), "with 60 s between the regular copies: " + log);
    }

    @Test
    void theOldUsersOfTheStandbyDoNotComeBack() throws Exception {
        Path data = Files.createDirectories(dir.resolve("standby"));
        Accounts old = new Accounts(data.resolve("accounts.txt"));
        assertNull(old.setUser("formeradmin", Accounts.Role.ADMIN, "Long-Password-1"));
        Standby s = standby(100, 2);
        while (s.lastCopy() == null) s.step();
        api.stop();
        for (int k = 0; k < 200 && !s.step().equals("took over"); k++) Thread.sleep(10);
        assertFalse(Files.exists(data.resolve("accounts.txt.copy")));
        assertFalse(new Accounts(data.resolve("accounts.txt")).hasUsers(), "the main server had none");
        try (var all = Files.walk(data.resolve("standby"))) {
            assertEquals(2, all.filter(p -> p.getFileName().toString().startsWith("accounts.txt")).count(), "kept aside");
        }
    }

    @Test
    void aLeaseOutlivesARestartOfTheWitness() throws Exception {
        assertEquals("200", witness.decide("airport", "main", 1, 700, false)[0]);
        Witness again = new Witness(KEY, dir.resolve("witness.txt"));
        assertEquals("409", again.decide("airport", "standby", 2, 700, false)[0]);
        Thread.sleep(800);
        assertEquals("200", again.decide("airport", "standby", 2, 700, false)[0]);
        assertEquals("409", again.decide("airport", "main", 1, 700, false)[0], "the lower term is over for good");
    }

    // One half-sent request held up everybody for 5 seconds: with one every second anybody in the network could make the main
    // server pause. And a witness that was stopped in the moment in which it answered waited for ever
    @Test
    void halfARequestHoldsUpNeitherTheOthersNorTheEnd() throws Exception {
        Witness w = new Witness(KEY, dir.resolve("busy.txt"));
        int at = w.start(0);
        String head = "POST /witness/lease HTTP/1.1\r\nHost: x\r\n" + Standby.HEADER + ": ";
        List<Socket> half = new ArrayList<>();
        try {
            for (int k = 0; k < 10; k++)
                for (String sent : new String[] {"POST /wit", head + "wrong\r\nContent-Length: 60\r\n\r\nvenue=", head + KEY + "\r\nContent-Length: 60\r\n\r\nvenue="}) {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), at), 2000);
                    s.getOutputStream().write(sent.getBytes(StandardCharsets.UTF_8));
                    half.add(s);
                }
            HttpRequest lease = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + at + "/witness/lease"))
                    .header(Standby.HEADER, KEY)
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofString("venue=airport&holder=main&term=1&millis=700"))
                    .build();
            assertEquals(200, http.send(lease, HttpResponse.BodyHandlers.ofString()).statusCode());
            Thread rest = new Thread(() -> { // the others send the other half while it stops
                sleep(100);
                for (Socket s : half)
                    try {
                        s.getOutputStream().write("airport&holder=x&term=1&millis=700&more=and-more-of-it-----".getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        return; // it is closed
                    }
            });
            rest.start();
            assertTimeoutPreemptively(Duration.ofSeconds(4), w::stop);
            w.stop(); // once more changes nothing
        } finally {
            for (Socket s : half) s.close();
        }
    }

    // ------------------------------------------------------------------ large copies

    @Test
    void aDownloadMayTakeLongButNotStandStill() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        HttpServer slow = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        slow.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        slow.createContext("/slow", x -> {
            x.sendResponseHeaders(200, 0);
            for (int k = 0; k < 5; k++) {
                x.getResponseBody().write("part".getBytes(StandardCharsets.UTF_8));
                x.getResponseBody().flush();
                sleep(700);
            }
            x.close();
        });
        slow.createContext("/stops", x -> {
            x.sendResponseHeaders(200, 0);
            x.getResponseBody().write("part".getBytes(StandardCharsets.UTF_8));
            x.getResponseBody().flush();
            try {
                never.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        slow.start();
        try {
            String base = "http://127.0.0.1:" + slow.getAddress().getPort();
            Path to = dir.resolve("download");
            assertEquals(200, Http.download(http, ask(base + "/slow"), to, Duration.ofSeconds(2), null).statusCode());
            assertEquals("part".repeat(5), Files.readString(to));
            IOException e = assertThrows(IOException.class, () -> Http.download(http, ask(base + "/stops"), to, Duration.ofSeconds(2), null));
            assertEquals("nothing arrived for 2 s", e.getMessage());
            e = assertThrows(IOException.class, () -> Http.download(http, ask(base + "/stops"), to, Duration.ofMinutes(2), () -> true));
            assertEquals("the server is gone", e.getMessage());
        } finally {
            never.countDown();
            slow.stop(0);
        }
    }

    private static HttpRequest ask(String url) {
        return HttpRequest.newBuilder(URI.create(url)).build();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

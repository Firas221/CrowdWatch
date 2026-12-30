package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.model.Enums.Source;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the server answers when something is wrong: with a request, with the program, or with who is asking. */
class ApiFaultsTest {
    static final String KEY = "a-long-control-key";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    volatile boolean broken, interrupts;
    CrowdMonitor m;
    ApiServer api;
    int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(() -> {
            if (broken) throw new IllegalStateException("a mistake in the program");
            if (interrupts) Thread.currentThread().interrupt();
            return time;
        });
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        m.officerCheckIn("Omar");
        api = new ApiServer(m, KEY, null, 0);
        api.setDataFolder(dir);
        port = api.start(0);
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private HttpResponse<String> call(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int k = 0; k < headers.length; k += 2) b.header(headers[k], headers[k + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return call("GET", path, "X-Api-Key", KEY);
    }

    private HttpResponse<String> post(String path) throws Exception {
        return call("POST", path, "X-Api-Key", KEY);
    }

    private HttpResponse<String> form(String path, String... fields) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int k = 0; k < fields.length; k += 2)
            body.append(k == 0 ? "" : "&").append(fields[k]).append('=').append(java.net.URLEncoder.encode(fields[k + 1], StandardCharsets.UTF_8));
        return http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("X-Api-Key", KEY)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // every restart of the server, and every venue opened on the desktop, left up to 512 threads behind
    @Test
    void aStoppedServerLeavesNoThreadsBehind() throws Exception {
        Set<Thread> mine = new HashSet<>();
        for (int k = 0; k < 20; k++) assertEquals(200, get("/api/areas").statusCode());
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("api")) mine.add(t);
        assertTrue(mine.size() >= 20, "a thread for each request until there are enough: " + mine.size());
        api.stop();
        long end = System.nanoTime() + 5_000_000_000L;
        while (mine.stream().anyMatch(Thread::isAlive) && System.nanoTime() < end) Thread.sleep(10);
        assertEquals(0, mine.stream().filter(Thread::isAlive).count());
        port = api.start(0);
        assertEquals(200, get("/api/areas").statusCode(), "and it can be started again");
    }

    // ------------------------------------------------------------------ mistakes

    // Derby interrupts whoever is in it when a database is closed, as after a save that failed. Java closes the connection of an
    // interrupted thread, so an SOS that came while the disk was full was sometimes never answered
    @Test
    void aRequestThatTheDatabaseInterruptedIsAnsweredAllTheSame() throws Exception {
        Accounts a = new Accounts(dir.resolve("accounts.txt"));
        a.addSink(entry -> Thread.currentThread().interrupt()); // the line for the audit log is written meanwhile
        api.setAccounts(a);
        for (int k = 0; k < 5; k++) {
            HttpResponse<String> r = post("/api/sos?area=GATE-A&text=help");
            assertEquals(200, r.statusCode());
            assertTrue(r.body().contains("SOS at GATE-A"), r.body());
        }
        assertEquals(200, get("/api/overview").statusCode(), "nor does a later request on the same thread suffer from it");
        interrupts = true; // now while something is read that is worked out anew each time
        for (int k = 0; k < 5; k++) assertEquals(200, get("/api/unit?id=A01").statusCode());
        interrupts = false;
    }

    // it said: Cannot invoke "String.trim()" because "in" is null
    @Test
    void aMistakeInTheRequestIsNamed() throws Exception {
        HttpResponse<String> r = post("/api/weather?humidity=40");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("missing number: temp"), r.body());
        assertTrue(post("/api/weather?temp=warm&humidity=40").body().contains("temp is not a number: warm"));
        assertEquals(400, post("/api/weather?temp=NaN&humidity=40").statusCode());
        assertEquals(400, get("/api/report?from=yesterday").statusCode());
        assertEquals(0, api.recentFaults(), "none of these is a fault of the program");
    }

    // while the disk was full, whoever sent a photo got no answer at all, and their words were lost with it
    @Test
    void whatSomebodyHasWrittenArrivesAlsoIfThePhotoCannotBeStored() throws Exception {
        Files.writeString(dir.resolve("photos"), "a file where the folder has to be");
        String photo = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(new byte[] {1, 2, 3});
        HttpResponse<String> r = form("/api/message", "from", "unit", "unit", "A01", "text", "smoke near the stairs", "photo", photo);
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(r.body().contains("Message sent to the control room. WITHOUT THE PHOTO: the server could not store it. Describe what it shows."), r.body());
        r = form("/api/message", "from", "unit", "unit", "A01", "text", "", "photo", photo);
        assertEquals(200, r.statusCode(), r.body());
        String all = get("/api/messages?unit=A01").body();
        assertTrue(all.contains("smoke near the stairs [a photo came with it, but the server could not store it]"), all);
        assertTrue(all.contains("\"[a photo came with it, but the server could not store it]\""), all);
        assertFalse(all.contains("\"photo\":true"), all);
        assertEquals(0, api.recentFaults());
    }

    @Test
    void whatCannotBeWrittenIsAnsweredAndCounted() throws Exception {
        Files.writeString(dir.resolve("venues"), "a file where the folder has to be");
        HttpResponse<String> r = form("/api/venuefile", "text", "venue: V\ncode: v\narea: A | A | S | HALL | 100\ncategory: X | X | LOW\n");
        assertEquals(500, r.statusCode());
        assertTrue(r.body().contains("NOT DONE: the server could not store it (fault 1, written to its log)"), r.body());
        assertEquals(1, api.recentFaults());
        assertEquals(200, get("/api/overview").statusCode());
    }

    // every mistake in the program was answered as "bad request" and written nowhere
    @Test
    void aMistakeInTheProgramIsAFaultWithANumberInTheLog() throws Exception {
        java.io.ByteArrayOutputStream log = new java.io.ByteArrayOutputStream();
        java.io.PrintStream err = System.err;
        HttpResponse<String> r;
        broken = true;
        System.setErr(new java.io.PrintStream(log, true, StandardCharsets.UTF_8));
        try {
            r = get("/api/overview");
        } finally {
            System.setErr(err);
            broken = false;
        }
        assertEquals(500, r.statusCode());
        assertTrue(r.body().contains("something went wrong in the server (fault 1, written to its log)"), r.body());
        assertFalse(r.body().contains("a mistake in the program"), "the inside of the program is not shown");
        String written = log.toString(StandardCharsets.UTF_8);
        assertTrue(written.contains("request GET /api/overview failed (fault 1)"), written);
        assertTrue(written.contains("IllegalStateException: a mistake in the program") && written.contains("\tat "), written);
        assertEquals(200, get("/api/overview").statusCode(), "the server goes on");
        assertTrue(get("/health").body().contains("1 request(s) failed in the last hour, see the log"));
    }

    // ------------------------------------------------------------------ a terminal sees its own change

    @Test
    void aReplyBegunBeforeAChangeIsNotKept() {
        ReplyCache c = new ReplyCache();
        long begun = c.generation();
        c.clear(); // somebody else changed something meanwhile
        c.put("/api/areas", "json", "old", begun);
        assertNull(c.get("/api/areas"));
        c.put("/api/areas", "json", "new", c.generation());
        assertEquals("new", c.get("/api/areas")[1]);
    }

    // 35 of 4132 were stale
    @Test
    void whoChangesSomethingAlwaysSeesItWhileOthersAreReading() throws Exception {
        AtomicBoolean on = new AtomicBoolean(true);
        Thread[] readers = new Thread[4];
        for (int k = 0; k < readers.length; k++) {
            readers[k] = new Thread(() -> {
                while (on.get())
                    try {
                        get("/api/areas");
                    } catch (Exception e) {
                        return;
                    }
            });
            readers[k].start();
        }
        int stale = 0;
        try {
            for (int k = 0; k < 400; k++) {
                int people = 100 + k;
                assertEquals(200, post("/api/occupancy?area=GATE-A&count=" + people + "&source=STAFF").statusCode());
                if (!get("/api/areas").body().contains("\"occupancy\":" + people + ",")) stale++;
            }
        } finally {
            on.set(false);
            for (Thread t : readers) t.join(5000);
        }
        assertEquals(0, stale);
    }

    // ------------------------------------------------------------------ other websites

    @Test
    void aPageOfAnotherWebsiteCanNeitherReadNorChangeAnything() throws Exception {
        HttpResponse<String> r = get("/api/overview");
        assertTrue(r.headers().firstValue("Access-Control-Allow-Origin").isEmpty(), "no other site may read the answer");
        int before = m.findArea("GATE-A").occupancy;
        for (String from : new String[] {"cross-site", "same-site"}) {
            r = call("POST", "/api/occupancy?area=GATE-A&count=9&source=STAFF", "X-Api-Key", KEY, "Sec-Fetch-Site", from);
            assertEquals(403, r.statusCode());
            assertTrue(r.body().contains("another website"), r.body());
        }
        assertEquals(before, m.findArea("GATE-A").occupancy);
        for (String from : new String[] {"same-origin", "none"})
            assertEquals(200, call("POST", "/api/occupancy?area=GATE-A&count=9&source=STAFF", "X-Api-Key", KEY, "Sec-Fetch-Site", from).statusCode());
    }

    @Test
    void anOpenServerAnswersOnlyToItsOwnNames() throws Exception {
        for (String own : new String[] {null, "localhost", "LOCALHOST:8080", "127.0.0.1:8080", "10.0.0.5", "[::1]:8080", "[fe80::1%eth0]"})
            assertTrue(ApiServer.ownName(own), own);
        for (String other : new String[] {"evil.example", "evil.example:8080", "localhost.evil.example", "127.0.0.1.evil.example"})
            assertFalse(ApiServer.ownName(other), other);
        ApiServer open = new ApiServer(m, null);
        int p = open.start(0);
        try (Socket s = new Socket(InetAddress.getLoopbackAddress(), p)) {
            s.getOutputStream().write("GET /api/overview HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            String answer = new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(answer.startsWith("HTTP/1.1 403"), answer);
        } finally {
            open.stop();
        }
    }

    // ------------------------------------------------------------------ the health check

    @Test
    void theReasonsAreOnlyForThoseWhoMaySeeThem() throws Exception {
        m.evacuate("GATE-A", "Omar");
        String open = call("GET", "/health").body(), own = get("/health").body();
        assertTrue(open.startsWith("{\"status\":\"degraded\",\"time\""), open);
        assertFalse(open.contains("evacuation"), open);
        assertTrue(own.contains("\"problems\":[\"evacuation in progress\"]"), own);
    }

    @Test
    void itFailsWhenTheAutomaticChecksHaveStopped() throws Exception {
        crowdwatch.core.Watchdog w = new crowdwatch.core.Watchdog(m);
        w.start();
        try {
            assertEquals(200, get("/health").statusCode());
            api.health.noCheckSeconds = -1; // as if the last one were long ago
            HttpResponse<String> r = get("/health");
            assertEquals(503, r.statusCode());
            assertTrue(r.body().contains("the automatic checks have not run for 0 s"), r.body());
        } finally {
            w.stop();
        }
        assertEquals(200, get("/health").statusCode(), "nobody runs them in a program without a watchdog");
    }

    @Test
    void itAnswersAlsoWhenTheMonitorDoesNot() throws Exception {
        api.health.patienceMillis = 200;
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try (var lockHeld = m.write()) {
                held.countDown();
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        try {
            HttpResponse<String> r = get("/health");
            assertEquals(503, r.statusCode());
            assertTrue(r.body().contains("the program does not answer: something holds it up"), r.body());
        } finally {
            release.countDown();
            t.join();
        }
        assertEquals(200, get("/health").statusCode());
    }

    @Test
    void itTellsAboutSavesBackupsAndThePhone() throws Exception {
        m.noteSave(null);
        m.noteSave("the disk is full");
        m.noteBackup(null, "no space left");
        String h = get("/health").body();
        assertTrue(h.contains("the last save failed") && h.contains("backup failed: no space left"), h);
        time = time.plusMinutes(6);
        assertEquals(503, get("/health").statusCode());
    }

    // ------------------------------------------------------------------ the head office

    // three sites that do not answer took 12 seconds, and the answer was outdated when it came
    @Test
    void sitesAreAskedAtTheSameTime() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        // kept: a socket nobody holds is closed by the garbage collector, and then the program asks again
        java.util.List<Socket> held = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try {
                    while (true) {
                        held.add(silent.accept());
                        asked.incrementAndGet();
                    }
                } catch (Exception closed) {
                    // the test is over
                }
            });
            t.setDaemon(true);
            t.start();
            String dead = "http://127.0.0.1:" + silent.getLocalPort();
            Files.writeString(dir.resolve("sites.txt"), "\uFEFF# head office\nOne | " + dead + "\nTwo | " + dead + "\nThree | " + dead
                    + "\nHere | http://127.0.0.1:" + port + " | " + KEY + "\nWrong | not an address\n");
            long start = System.nanoTime();
            String r = get("/api/sites").body();
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertTrue(ms < 11_000, "took " + ms + " ms (one after the other: 12 s)");
            assertEquals(3, asked.get());
            assertTrue(r.contains("\"name\":\"Here\",\"url\":\"http://127.0.0.1:" + port + "\",\"ok\":true"), r);
            assertTrue(r.contains("\"name\":\"Two\",\"url\":\"" + dead + "\",\"ok\":false,\"problem\":\"not answering\""), r);
            assertTrue(r.contains("the address in sites.txt is not valid"), r);
            start = System.nanoTime();
            assertEquals(r, get("/api/sites").body());
            assertTrue(System.nanoTime() - start < 3_000_000_000L, "the answer is used again for a while (asking takes 4 s)");
        }
    }

    // ------------------------------------------------------------------ reports

    @Test
    void aReportSaysWhatIsMissingInIt() throws Exception {
        for (int k = 0; k <= CrowdMonitor.MAX_ALERTS; k++) m.updateOccupancy("SEC-1", k % 2 == 0 ? 440 : 300, Source.SENSOR);
        time = time.plusDays(1);
        m.sos("GATE-A", null, "");
        String r = get("/api/report").body();
        assertTrue(r.contains("\"sos\":1"), r);
        assertTrue(r.contains("Overdue check-ins and units that did not answer are counted from 2026-12-16 10:00 on"), r);
        assertTrue(get("/api/report?format=csv").body().contains("\nNote,"));
        assertTrue(get("/api/report?format=html").body().contains("<p><b>Note:</b> Overdue check-ins"));
        Files.writeString(dir.resolve("blocked"), "a file, no folder");
        api.setDatabase(new Database(dir.resolve("blocked").resolve("airport").toString()));
        r = get("/api/report").body();
        assertTrue(r.contains("The archive could not be read ("), r);
        assertTrue(get("/api/replay").body().contains("\"missing\":[\"The database could not be read"), r);
    }
}

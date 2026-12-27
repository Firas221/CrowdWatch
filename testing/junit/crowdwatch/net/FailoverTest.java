package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Autosave;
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

    private Thread follow(Standby s) {
        Thread t = new Thread(() -> {
            try {
                s.watch();
            } catch (Exception e) {
                log.add("standby: " + e);
            }
        });
        t.start();
        return t;
    }

    private HttpResponse<String> sos(String text) throws Exception {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sos?area=GATE-A&text=" + text))
                        .header("X-Api-Key", CONTROL)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return r;
    }

    // the main server's computer fails for good right after it said OK: its disk is gone with it
    @Test
    void okMeansThatTheStandbyHasItToo() throws Exception {
        Autosave saver = new Autosave(m, () -> db, 3600, 0, log::add).start();
        api.setSaver(saver);
        Standby s = standby(1000, 4);
        Thread follows = follow(s);
        try {
            for (int k = 0; k < 500 && s.lastCopy() == null; k++) Thread.sleep(20);
            sos("first"); // the standby may still be on its way from the copy to its first question
            for (int k = 0; k < 10; k++) {
                sos("help+" + k);
                List<String> there = Files.readAllLines(s.journalFile());
                String[] newest = there.get(there.size() - 1).split("\t");
                assertEquals(db.journal().epoch, newest[0]);
                assertEquals(db.journal().last(), Long.parseLong(newest[1]), "round " + k);
            }
        } finally {
            s.stop();
            follows.join(10_000);
            saver.stop(10);
        }
    }

    // help does not wait for a standby that was switched off, except once
    @Test
    void aStandbyThatIsGoneIsWaitedForOnce() throws Exception {
        Autosave saver = new Autosave(m, () -> db, 3600, 0, log::add).start();
        api.setSaver(saver);
        sos("nobody+follows");
        assertTrue(quick("nobody+follows+still"));
        for (int round = 0; round < 2; round++) {
            asks(db.journal().last() + 1); // it has everything so far, and is never heard of again
            assertFalse(quick("one"), "the first waits for it");
            assertTrue(quick("two") && quick("three"), "the others do not");
        }
        saver.stop(10);
    }

    private boolean quick(String text) throws Exception {
        long t0 = System.nanoTime();
        sos(text);
        return System.nanoTime() - t0 < StandbyLink.nanos(ApiServer.STANDBY_WAIT);
    }

    // one question of a standby that has every entry before this one
    private void asks(long from) throws Exception {
        assertEquals(
                200,
                http.send(
                                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/standby/changes?wait=0&epoch="
                                                + db.journal().epoch + "&from=" + from))
                                        .header(Standby.HEADER, KEY)
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
    }

    private int told(String begins) {
        int n = 0;
        try (var lockHeld = m.read()) {
            for (Alert a : m.alerts()) if (a.text.startsWith(begins)) n++;
        }
        return n;
    }

    private void awaitTold(String begins, int times) throws Exception {
        for (int k = 0; k < 500 && told(begins) < times; k++) Thread.sleep(20);
        assertEquals(times, told(begins), begins);
    }

    // nobody noticed that the standby or the witness was gone before the main server failed and nothing took over
    @Test
    void theControlRoomHearsWhenAComputerForATakeoverIsGone() throws Exception {
        guard(100, 2); // silent for 0.8 s is gone
        await("200", 5000, "in charge");
        awaitTold("NO STANDBY", 1); // there never was one
        assertEquals(0, told("NO WITNESS"));
        Standby s = standby(100, 40);
        Thread follows = follow(s);
        awaitTold("The standby server follows this one again", 1);
        shut = true;
        awaitTold("NO WITNESS", 1);
        shut = false;
        awaitTold("The witness answers again", 1);
        Thread.sleep(1200);
        assertEquals(1, told("NO STANDBY"), "it is there");
        s.stop();
        follows.join(10_000);
        awaitTold("NO STANDBY", 2);
        Thread.sleep(1200);
        assertEquals(2, told("NO STANDBY"), "said once, not every second");
    }

    // after some months of use a copy is hundreds of megabytes: a standby that loaded it into memory ended with an error
    @Test
    void aLargeCopyIsCheckedWithoutLoadingItIntoMemory() throws Exception {
        java.io.ByteArrayOutputStream zip = new java.io.ByteArrayOutputStream();
        int mega = 1 << 20, size = 96;
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(zip)) {
            z.setLevel(1);
            z.putNextEntry(new java.util.zip.ZipEntry(StandbyCopy.KEY_CHECK_ENTRY));
            z.write(db.keyCheck().getBytes(StandardCharsets.UTF_8));
            z.putNextEntry(new java.util.zip.ZipEntry(StandbyCopy.DB_PREFIX + "airport/service.properties"));
            z.write('x');
            z.putNextEntry(new java.util.zip.ZipEntry(StandbyCopy.DB_PREFIX + "airport/seg0/c10.dat"));
            byte[] part = new byte[mega];
            for (int k = 0; k < size; k++) z.write(part);
        }
        HttpServer main = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        main.createContext("/", x -> {
            x.sendResponseHeaders(200, zip.size());
            zip.writeTo(x.getResponseBody());
            x.close();
        });
        main.start();
        try {
            Path data = Files.createDirectories(dir.resolve("standby"));
            Files.copy(dir.resolve("main/data.key"), data.resolve("data.key"));
            Standby s = new Standby(
                    "http://127.0.0.1:" + main.getAddress().getPort(), KEY, data, "airport", 60_000, 1000, 3, log::add);
            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            long before = threads.getThreadAllocatedBytes(Thread.currentThread().getId());
            assertNull(s.fetchCopy());
            long used = threads.getThreadAllocatedBytes(Thread.currentThread().getId()) - before;
            assertTrue(used < size * mega / 4L, used / mega + " MB of memory for a file of " + size + " MB");
        } finally {
            main.stop(0);
        }
    }

    // the standby got the right from the witness first and unpacked its copy then: if that failed nobody was in charge, and
    // the main server was locked out when it came back
    @Test
    void aStandbyThatCannotTakeOverLeavesTheRightWithTheMainServer() throws Exception {
        Standby s = standby(50, 2);
        assertEquals("copied", s.step());
        sos("before+the+end");
        db.save(m);
        assertEquals("streamed", s.step());
        api.stop();
        byte[] copy = Files.readAllBytes(s.copyFile()), broken = copy.clone();
        for (int k = broken.length / 3; k < broken.length / 2; k++) broken[k] = 0; // the disk lost a part of it
        var made = Files.getLastModifiedTime(s.copyFile());
        Files.write(s.copyFile(), broken);
        Thread.sleep(300); // longer than it promised to wait
        String did = "";
        for (int k = 0; k < 6; k++) did = s.step();
        assertTrue(did.contains("the copy cannot be put into place"), did);
        assertEquals("200", witness.decide("airport", "main", 1, 100, false)[0], "the main server could go on");
        assertFalse(Files.exists(dir.resolve("standby/standby/ready")), "nothing is left lying about");
        assertFalse(Files.exists(dir.resolve("standby/airport")));
        assertEquals(1, log.stream().filter(l -> l.contains("cannot be put into place")).count(), "said once: " + log);
        Files.write(s.copyFile(), copy);
        Files.setLastModifiedTime(s.copyFile(), made);
        Thread.sleep(200); // the main server's lease is over
        for (int k = 0; k < 5 && !did.equals("took over"); k++) did = s.step();
        assertEquals("took over", did, log.toString());
        Database there = new Database(dir.resolve("standby/airport").toString());
        CrowdMonitor next = new CrowdMonitor(WallTime::now);
        assertTrue(there.load(next));
        there.close();
        assertTrue(java.util.Arrays.stream(next.incidentTree().inOrder().toArray(new crowdwatch.model.Incident[0]))
                .anyMatch(i -> i.details.contains("before the end")));
        assertFalse(Files.exists(dir.resolve("standby/standby/ready")));
    }

    // the venue was granted and the next step failed, as when a virus scanner holds a file: it must go on, not begin again
    @Test
    void aTakeoverThatWasInterruptedIsFinished() throws Exception {
        java.util.concurrent.atomic.AtomicInteger times = new java.util.concurrent.atomic.AtomicInteger();
        Path data = Files.createDirectories(dir.resolve("standby"));
        Files.copy(dir.resolve("main/data.key"), data.resolve("data.key"));
        Files.writeString(data.resolve("accounts.txt"), "olga the old user\n");
        Files.writeString(dir.resolve("main/accounts.txt"), "nadia of the main server\n");
        Standby s = new Standby("http://127.0.0.1:" + port, KEY, data, "airport", 60_000, 50, 2, line -> {
            log.add(line);
            if (line.contains("TAKING OVER") && times.incrementAndGet() < 3) throw new IllegalStateException("the disk of the log is full");
        });
        assertEquals("copied", s.step());
        sos("the+last+one");
        db.save(m);
        assertEquals("streamed", s.step());
        api.stop();
        Thread follows = follow(s);
        follows.join(30_000);
        s.stop();
        assertEquals(3, times.get(), "it took over at the third try: " + log);
        assertEquals("nadia of the main server\n", Files.readString(data.resolve("accounts.txt")));
        Database there = new Database(data.resolve("airport").toString());
        CrowdMonitor next = new CrowdMonitor(WallTime::now);
        assertTrue(there.load(next));
        there.close();
        assertEquals(m.incidentTree().size(), next.incidentTree().size());
        String[] aside = data.resolve("standby").toFile().list((d, name) -> name.startsWith("before-takeover-"));
        assertEquals(1, aside.length, "the old data was put aside once: " + String.join(", ", aside));
        assertEquals("olga the old user\n", Files.readString(data.resolve("standby").resolve(aside[0]).resolve("accounts.txt")));
    }

    @Test
    void aStandbyWhoseDiskIsTooFullToTakeOverSaysSoInTime() {
        long mb = 1 << 20;
        assertNull(StandbyCopy.room(100 * mb, 121 * mb));
        assertEquals("its disk is too full to take over: it needs about 121 MB", StandbyCopy.room(100 * mb, 120 * mb));
        assertNull(StandbyCopy.room(100 * mb, 0), "not every file system says how much is free");
    }

    // the main server was only gone for a moment: what was made ready is thrown away again
    @Test
    void aMainServerThatComesBackMeanwhileStaysInCharge() throws Exception {
        Standby s = standby(50, 2);
        assertEquals("copied", s.step());
        api.stop();
        assertEquals("missed 1 of 2", s.step());
        shut = true; // the witness does not answer, so everything is ready and it waits
        assertTrue(s.step().endsWith("not taking over"), log.toString());
        assertTrue(Files.isDirectory(dir.resolve("standby/standby/ready/airport")));
        shut = false;
        api.start(port);
        assertNotEquals("took over", s.step());
        assertFalse(Files.exists(dir.resolve("standby/standby/ready")));
    }

    // only the window of the other computer said why it could not take a copy
    @Test
    void theControlRoomHearsWhatIsWrongWithTheStandby() throws Exception {
        Path data = Files.createDirectories(dir.resolve("standby"));
        new Database(data.resolve("airport").toString()).keyCheck(); // makes a key of its own, not the main server's
        Standby s = standby(100, 40);
        Thread follows = follow(s);
        awaitTold("THE STANDBY IS NOT READY: it could not take a copy: the standby's data key is not the main server's", 1);
        assertTrue(api.health.check(true).json().contains("the standby server is not ready: it could not take a copy"));
        Files.copy(dir.resolve("main/data.key"), data.resolve("data.key"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        awaitTold("The standby server is ready again", 1);
        Thread.sleep(500);
        assertEquals(1, told("THE STANDBY IS NOT READY"));
        s.stop();
        follows.join(10_000);
    }

    // one mistake ended the standby program, and nobody was there to take over
    @Test
    void aMistakeDoesNotEndTheStandby() throws Exception {
        java.util.concurrent.atomic.AtomicInteger said = new java.util.concurrent.atomic.AtomicInteger();
        Path data = Files.createDirectories(dir.resolve("standby"));
        Files.copy(dir.resolve("main/data.key"), data.resolve("data.key"));
        api.stop(); // so it has something to say at every step
        Standby s = new Standby("http://127.0.0.1:" + port, KEY, data, "airport", 60_000, 50, 1000, line -> {
            if (said.incrementAndGet() == 2) throw new IllegalStateException("cannot write the log");
            log.add(line);
        });
        Thread follows = follow(s);
        for (int k = 0; k < 500 && said.get() < 8; k++) Thread.sleep(20);
        assertTrue(follows.isAlive());
        assertTrue(said.get() >= 8, log.toString());
        assertTrue(log.stream().anyMatch(l -> l.contains("cannot write the log - trying again")), log.toString());
        s.stop();
        follows.join(10_000);
    }

    // a complete copy every 30 s wrote a thousand gigabytes a day after three months
    @Test
    void aNewCopyIsTakenOnlyAfterManyChanges() throws Exception {
        Standby s = new Standby(
                        "http://127.0.0.1:" + port, KEY, Files.createDirectories(dir.resolve("standby")), "airport", 6000, 50, 1000, log::add)
                .copyAfter(5);
        Files.copy(dir.resolve("main/data.key"), dir.resolve("standby/data.key"));
        assertEquals("copied", s.step());
        String did = "";
        for (int k = 0; k < 4; k++) {
            sos("change+" + k);
            db.save(m);
            did += s.step() + " ";
        }
        assertEquals("streamed streamed streamed streamed ", did);
        Thread.sleep(400); // and not at once again after a copy
        sos("change+5");
        db.save(m);
        assertEquals("streamed", s.step());
        assertEquals("copied", s.step());
        assertEquals("watching", s.step());
        assertTrue(Files.readString(s.journalFile()).isEmpty(), "the copy holds what the journal held");
        assertTrue(Standby.COPY_SECONDS >= 3600, "in earnest, everything is copied every few hours");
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
        assertEquals(1, told("Omar decided to go on although neither"));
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

package crowdwatch.feed;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.Source;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The sensor feeds: what each one applies, what it refuses and logs, and that none applies while standing by. */
class FeedsTest {
    static final String VENUE = """
        venue: Feed test
        code: feeds
        area: HALL | Hall | Ground | HALL | 1000
        area: GATE | Gate | Ground | ENTRANCE | 500
        link: HALL GATE 1
        exit: GATE
        """;

    @TempDir
    Path dir;

    private static CrowdMonitor monitor() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 15, 10, 0);
        CrowdMonitor m = new CrowdMonitor(() -> t);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), false);
        return m;
    }

    private static int people(CrowdMonitor m, String area) {
        return m.findArea(area).occupancy;
    }

    @Test
    void aFolderFeedAppliesEachFileOnceAndKeepsTheBadOnesApart() throws Exception {
        CrowdMonitor m = monitor();
        Path in = dir.resolve("inbox");
        Files.createDirectories(in);
        Files.writeString(in.resolve("a.csv"), "area,count\nHALL,300\nGATE;120\n# a comment\nNOWHERE,5\n");
        Files.writeString(in.resolve("b.txt"), "NOWHERE,1\n");
        Files.writeString(in.resolve("ignored.json"), "{}");
        FolderFeed f = new FolderFeed(in, 10);
        assertTrue(f.name().contains("inbox"), f.name());
        f.scan(m);
        assertEquals(300, people(m, "HALL"));
        assertEquals(120, people(m, "GATE"));
        assertArrayEquals(new int[] {2, 2}, f.counts(), "two files read, two lines applied");
        assertTrue(Files.exists(in.resolve("done/a.csv")), "a file with good lines is done");
        assertTrue(Files.exists(in.resolve("failed/b.txt")), "a file with only bad lines is kept apart");
        assertTrue(Files.exists(in.resolve("ignored.json")), "only .csv and .txt files are read");
        assertEquals(2, f.log().size(), "each bad line is logged: " + f.log());
        String log = f.log().toString();
        assertTrue(log.contains("a.csv line 5: Unknown area: NOWHERE"), "the file and line are named: " + log);

        Files.writeString(in.resolve("c.csv"), "HALL,999\n");
        m.standBy("another server is in charge");
        f.scan(m);
        assertEquals(300, people(m, "HALL"), "a standby leaves the files for the server in charge");
        assertTrue(Files.exists(in.resolve("c.csv")));
    }

    // one file with a wrong byte was read again and again, and no file behind it was ever reached
    @Test
    void aFileThatCannotBeReadDoesNotHoldUpTheOthers() throws Exception {
        CrowdMonitor m = monitor();
        Path in = Files.createDirectories(dir.resolve("mixed"));
        Files.write(in.resolve("a.csv"), new byte[] {'H', 'A', 'L', 'L', ',', '7', '\n', (byte) 0xE9, (byte) 0xE9, '\n'});
        Files.createDirectories(in.resolve("b.csv")); // a folder with a file's name
        Files.writeString(in.resolve("c.csv"), "GATE,77\n");
        FolderFeed f = new FolderFeed(in, 10);
        f.scan(m);
        f.scan(m);
        assertEquals(7, people(m, "HALL"), "the good line of the damaged file");
        assertEquals(77, people(m, "GATE"), "the file after the bad ones");
        assertTrue(Files.exists(in.resolve("done/a.csv")) && Files.exists(in.resolve("done/c.csv")));
        assertTrue(f.log().toString().contains("a.csv line 2: "), f.log().toString());
        assertTrue(f.log().toString().contains("b.csv: "), f.log().toString());
    }

    @Test
    void theMarkThatExcelPutsInFrontIsNotPartOfTheFirstArea() throws Exception {
        CrowdMonitor m = monitor();
        LinkedList<String> problems = new LinkedList<>();
        assertEquals(2, LineFormat.applyAll(m, "\uFEFFHALL,31\nGATE,32\n", Source.SENSOR, problems), problems.toString());
        assertEquals(31, people(m, "HALL"));
        CsvFeed excel = new CsvFeed(Files.writeString(dir.resolve("excel.csv"), "\uFEFFArea ID;Count\r\nHALL;41\r\nGATE;42\r\n"));
        excel.start(m);
        assertEquals(2, excel.applied(), excel.log().toString());
        assertEquals("Marked", VenueProfile.parse("\uFEFFvenue: Marked\narea: A | A | S | HALL | 10\n").name);

        Path latin = Files.write(dir.resolve("latin.csv"), "HALL,51,STAFF\nCaf\u00e9,1\n".getBytes(StandardCharsets.ISO_8859_1));
        CsvFeed wrong = new CsvFeed(latin);
        wrong.start(m);
        assertTrue(wrong.log().getFirst().endsWith("latin.csv is not saved as UTF-8: save it again with that encoding"), wrong.log().toString());
        assertThrows(java.io.IOException.class, () -> VenueProfile.fromFile(latin));
    }

    // every count of an area called AREA-1 was taken for the header line and dropped without a word
    @Test
    void anAreaWhoseNameStartsWithAreaIsNotAHeader() {
        CrowdMonitor m = new CrowdMonitor(crowdwatch.core.Clock.SYSTEM);
        m.loadVenue(VenueProfile.parse("venue: V\narea: AREA-1 | One | S | HALL | 100\narea: AREA2 | Two | S | HALL | 100\n"), true);
        LinkedList<String> problems = new LinkedList<>();
        String text = "Area,Count\nAREA-1,61\nArea2 +5\nAREA-9,3\n";
        assertEquals(2, LineFormat.applyAll(m, text, Source.SENSOR, problems));
        assertEquals(61, people(m, "AREA-1"));
        assertEquals(5, people(m, "AREA2"));
        assertEquals("[line 4: Unknown area: AREA-9]", problems.toString());
        assertEquals(1, new CsvFeed(dir.resolve("none.csv")).apply(m, "area,count\nAREA-1,62\n"));
    }

    @Test
    void aFolderFeedRunsOnItsOwnTimerUntilStopped() throws Exception {
        CrowdMonitor m = monitor();
        Path in = dir.resolve("timed");
        Files.createDirectories(in);
        Files.writeString(in.resolve("a.csv"), "HALL,42\n");
        FolderFeed f = new FolderFeed(in, 1);
        assertFalse(f.running());
        f.start(m);
        f.start(m); // a second start is ignored
        assertTrue(f.running());
        for (int k = 0; k < 100 && people(m, "HALL") != 42; k++) Thread.sleep(50);
        f.stop();
        assertFalse(f.running());
        assertEquals(42, people(m, "HALL"), "the first scan runs at once");
    }

    @Test
    void aPollFeedReadsJsonOrLinesSendsItsTokenAndLogsErrors() throws Exception {
        CrowdMonitor m = monitor();
        AtomicReference<String> reply = new AtomicReference<>(), auth = new AtomicReference<>();
        AtomicReference<Integer> status = new AtomicReference<>(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/counts", x -> {
            auth.set(x.getRequestHeaders().getFirst("Authorization"));
            byte[] b = reply.get().getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status.get(), b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/counts");
            PollFeed f = new PollFeed(url, 15, "secret-token");
            assertTrue(f.name().contains("127.0.0.1"), f.name());

            reply.set("[{\"area\":\"HALL\",\"count\":250,\"source\":\"STAFF\"},{\"area\":\"GATE\",\"occupancy\":80},"
                    + "{\"note\":\"no area\"}]");
            f.pollOnce(m);
            assertEquals(250, people(m, "HALL"));
            assertEquals(80, people(m, "GATE"), "occupancy is read as the count");
            assertEquals("Bearer secret-token", auth.get());
            assertArrayEquals(new int[] {1, 2}, f.counts());

            reply.set("HALL,+5\nGATE,-10\n");
            f.pollOnce(m);
            assertEquals(255, people(m, "HALL"), "plain lines: people in");
            assertEquals(70, people(m, "GATE"), "and out");

            status.set(500);
            f.pollOnce(m);
            assertTrue(f.log().getLast().startsWith("HTTP 500"), f.log().toString());
            assertArrayEquals(new int[] {2, 4}, f.counts(), "an error is not a poll");

            m.standBy("not in charge");
            status.set(200);
            reply.set("HALL,1\n");
            f.pollOnce(m);
            assertEquals(255, people(m, "HALL"), "a standby does not poll");
        } finally {
            server.stop(0);
        }
        PollFeed unreachable = new PollFeed(URI.create("http://127.0.0.1:1/counts"), 15, null);
        unreachable.pollOnce(monitor());
        assertEquals(1, unreachable.log().size(), "a refused connection is logged: " + unreachable.log());
    }

    @Test
    void theSimulationKeepsEveryAreaBetweenEmptyAndTenPercentOver() throws Exception {
        CrowdMonitor m = monitor();
        SimulatedFeed f = new SimulatedFeed(5, 7);
        for (int k = 0; k < 500; k++) f.tick(m);
        for (Area a : m.areaTree().inOrder()) {
            assertTrue(a.occupancy >= 0 && a.occupancy <= a.capacity * 11 / 10, a.id + " " + a.occupancy);
            assertTrue(a.occupancy > 0, a.id + " was moved");
        }
        f.start(m);
        assertTrue(f.running());
        f.stop();
        assertFalse(f.running());

        CrowdMonitor standby = monitor();
        standby.standBy("not in charge");
        f.tick(standby);
        assertEquals(0, people(standby, "HALL"), "a standby is not simulated");
    }

    @Test
    void aCsvImportAppliesTheGoodLinesAndSaysWhatIsWrongWithTheOthers() throws Exception {
        CrowdMonitor m = monitor();
        Path file = dir.resolve("import.csv");
        Files.writeString(file, "area,count,source\nHALL,400,STAFF\nGATE\nGATE,lots\nGATE,10,MARS\nNOWHERE,1\n");
        CsvFeed f = new CsvFeed(file);
        f.start(m);
        assertEquals(1, f.applied());
        assertEquals(400, people(m, "HALL"));
        assertEquals(4, f.log().size(), f.log().toString());
        assertTrue(
                f.log().getFirst().startsWith("Line 3: expected area,count"),
                f.log().getFirst());

        CsvFeed missing = new CsvFeed(dir.resolve("missing.csv"));
        missing.start(m);
        assertTrue(
                missing.log().getFirst().startsWith("Cannot read "),
                missing.log().toString());

        m.standBy("not in charge");
        assertEquals(0, f.apply(m, "HALL,1\n"));
        assertEquals(400, people(m, "HALL"));
    }

    @Test
    void aFeedFolderMayHaveSpacesInItsName() throws Exception {
        java.nio.file.Path counts = java.nio.file.Files.createDirectories(dir.resolve("gate counts 2026 a"));
        assertEquals("Folder " + counts + " every 5 s", Feeds.fromLine("folder " + counts + " 5").name());
        assertEquals("Folder " + counts + " every 10 s", Feeds.fromLine("folder  " + counts).name());
    }

    @Test
    void feedLinesInAVenueFileStartTheirFeedsOrSayWhyNot() throws Exception {
        assertInstanceOf(FolderFeed.class, Feeds.fromLine("folder " + dir.resolve("x") + " 5"));
        assertInstanceOf(PollFeed.class, Feeds.fromLine("poll http://127.0.0.1:1/c 30 NO_SUCH_TOKEN_VARIABLE"));
        assertInstanceOf(TcpFeed.class, Feeds.fromLine("tcp 0 127.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> Feeds.fromLine("pigeon 3"));

        LinkedList<String> lines = new LinkedList<>();
        lines.addLast("folder " + dir.resolve("feed-in"));
        lines.addLast("pigeon 3");
        lines.addLast("tcp notaport");
        LinkedList<String> said = new LinkedList<>();
        CrowdMonitor m = monitor();
        LinkedList<CrowdFeed> running = Feeds.start(m, lines, said::addLast);
        assertEquals(1, running.size());
        assertTrue(running.getFirst().running());
        assertTrue(said.getFirst().startsWith("Sensor feed started: "), said.toString());
        assertTrue(said.get(1).startsWith("Sensor feed not started (pigeon 3): unknown feed pigeon"), said.get(1));
        assertTrue(said.get(2).startsWith("Sensor feed not started (tcp notaport)"), said.get(2));
        String told = m.alerts().toString(); // the control room does not read the log
        assertTrue(told.contains("The sensor connection 'pigeon 3' could not be started (unknown feed pigeon"), told);
        assertTrue(told.contains("The sensor connection 'tcp notaport' could not be started"), told);
        Feeds.stopAll(running);
        assertFalse(running.getFirst().running());
        Feeds.stopAll(null);
    }

    // ---------------------------------------------------------------- drills

    @Test
    void aDrillPlaysEveryKindOfEvent() throws Exception {
        CrowdMonitor m = monitor();
        String area = m.areaTree().keysInOrder().getFirst();
        DrillScript d = DrillScript.parse("test", String.join("\n",
                "# an exercise", "", "00:00 count " + area + " 41", "00:00 weather 41 35", "00:00 say Exercise starts",
                "00:01 sos " + area + " a fight", "99:59 say nobody waits for this one"));
        assertEquals(5, d.size());
        assertEquals("Drill test (5 events)", d.name());
        d.start(m);
        d.start(m); // pressed twice: played once
        for (int k = 0; k < 500 && d.log().size() < 4; k++) Thread.sleep(10);
        assertTrue(d.running(), "one event is still to come");
        d.stop();
        assertFalse(d.running());
        assertEquals(4, d.log().size(), d.log().toString());
        assertEquals(41, m.findArea(area).occupancy);
        assertEquals("count " + area + " 41 -> applied", d.log().getFirst());
        assertTrue(m.incidentTree().inOrder().getLast().details.contains("[DRILL] a fight"), "marked as an exercise");
        assertTrue(d.run(m, "count NOWHERE 5").contains("NOWHERE"), "what cannot be done is said");
        assertTrue(d.run(m, "alarm " + area + " smoke detector").contains(area));
        assertTrue(d.run(m, "incident NONSENSE " + area + " x").toLowerCase().contains("nonsense"));
        assertNotNull(d.run(m, "lost " + area + " Girl, 6, yellow dress"));
        assertEquals("applied", d.run(m, "move OUTSIDE " + area + " 3"));
        assertEquals(44, m.findArea(area).occupancy);
    }

    // "say" counted as the check-in of an officer called "drill": the exercise never missed an officer, and whoever had
    // checked in was no longer the one on watch
    @Test
    void theScriptIsNotTheOfficerOnWatch() throws Exception {
        CrowdMonitor m = monitor();
        DrillScript d = DrillScript.parse("test", "00:00 say Exercise starts");
        assertTrue(d.run(m, "say Exercise starts").startsWith("Message sent to "));
        assertEquals("drill to all units: [DRILL] Exercise starts", m.alerts().getFirst().text);
        assertTrue(m.officerOverdue(), "nobody has checked in yet");
        m.officerCheckIn("Khalid");
        d.run(m, "say The exercise ends in 2 minutes");
        assertTrue(m.officerStatus().startsWith("Khalid, checked in"), m.officerStatus());
    }

    @Test
    void aMistakeInADrillIsFoundBeforeItStarts() {
        for (String[] wrong : new String[][] {
            {"01:00 dance GATE-A", "unknown command dance"},
            {"one minute: say hello", "expected MM:SS command"},
            {"06:00 weather 41", "weather needs a temperature and a humidity"},
            {"06:00 weather hot humid", "weather needs a temperature and a humidity"}
        }) {
            String text = "00:30 say hello\n" + wrong[0];
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> DrillScript.parse("x", text), wrong[0]);
            assertTrue(e.getMessage().startsWith("Drill line 2: " + wrong[1]), e.getMessage());
        }
    }
}

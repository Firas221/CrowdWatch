package crowdwatch.db;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.PersonalText;
import crowdwatch.core.Records;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the database keeps across a restart, and the data-protection searches and erasure. */
class DatabaseTest {
    static final String VENUE = """
        venue: Stored
        code: stored
        archive: 30m
        area: HALL | Hall | Ground | HALL | 200
        area: GATE | Gate | Ground | ENTRANCE | 100
        link: HALL GATE 2
        category: LOST | Lost person | HIGH | lost-person | personal
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | HALL | first-aid,lost-person
        """;

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Database db;

    @BeforeEach
    void open() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        db = new Database(dir.resolve("stored").toString());
    }

    @AfterEach
    void close() {
        db.close();
    }

    /** A fresh monitor loaded from the database, as after a restart. */
    private CrowdMonitor restarted() throws Exception {
        CrowdMonitor again = new CrowdMonitor(() -> time);
        assertTrue(db.load(again));
        return again;
    }

    // a phone sends its SOS again if the server was cut off before the answer: the next server must know that it was made
    @Test
    void whichChangesWereMadeLatelySurvivesARestart() throws Exception {
        m.saved().made("aaaa");
        time = time.plusMinutes(5);
        m.saved().made("bbbb");
        db.save(m);
        m.saved().made("cccc");
        CrowdMonitor again = restarted();
        assertTrue(again.saved().wasMade("aaaa"));
        assertTrue(again.saved().wasMade("bbbb"));
        assertFalse(again.saved().wasMade("cccc"), "not saved, so it is made when it comes again");
        time = time.plusMinutes(26); // 31 min after the first, 26 after the second
        again.saved().made("dddd");
        assertFalse(again.saved().wasMade("aaaa"), "forgotten after half an hour");
        assertTrue(again.saved().wasMade("bbbb"));
        db.save(again);
        CrowdMonitor third = restarted();
        assertFalse(third.saved().wasMade("aaaa"));
        assertTrue(third.saved().wasMade("bbbb") && third.saved().wasMade("dddd"));
        for (int k = 0; k < 2000; k++) third.saved().made("number " + k);
        assertFalse(third.saved().wasMade("dddd"), "only the newest 2,000 are kept");
        assertTrue(third.saved().wasMade("number 0") && third.saved().wasMade("number 1999"));
        assertNull(third.saveProblem());
    }

    // the day's backup and the standby's copy are made while the venue is in use
    @Test
    void aCopyMadeWhileSavesGoOnIsWhole() throws Exception {
        for (int k = 0; k < 300; k++) m.sos("HALL", null, "before " + k);
        db.save(m);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger saved = new java.util.concurrent.atomic.AtomicInteger(300);
        java.util.concurrent.FutureTask<Boolean> saving = new java.util.concurrent.FutureTask<>(() -> {
            while (!stop.get()) {
                m.sos("GATE", null, "meanwhile");
                db.save(m);
                saved.incrementAndGet();
            }
            return true;
        });
        new Thread(saving).start();
        int[][] between = new int[4][];
        try {
            for (int k = 0; k < between.length; k++) {
                int before = saved.get();
                db.copyTo(dir.resolve("copies/" + k).toFile());
                between[k] = new int[] {before, saved.get()};
            }
        } finally {
            stop.set(true);
        }
        assertTrue(saving.get(30, java.util.concurrent.TimeUnit.SECONDS), "no save failed because of a copy");
        assertTrue(between[3][1] > between[0][0], "saves went on: " + java.util.Arrays.deepToString(between));
        java.nio.file.Files.copy(dir.resolve("data.key"), dir.resolve("copies/data.key"));
        for (int k = 0; k < between.length; k++) {
            java.nio.file.Files.copy(dir.resolve("data.key"), dir.resolve("copies/" + k + "/data.key"));
            Database copy = new Database(dir.resolve("copies/" + k + "/stored").toString());
            CrowdMonitor there = new CrowdMonitor(() -> time);
            assertTrue(copy.load(there));
            int n = there.incidentTree().size();
            assertTrue(n >= between[k][0] && n <= between[k][1] + 1, n + " incidents, " + java.util.Arrays.toString(between[k]));
            assertEquals(there.nextIncidentId() - 1000 - 1, n, "each of them, up to one moment");
            for (Incident i : there.incidentTree().inOrder()) assertFalse(i.history.isEmpty(), "with its history");
            copy.close();
        }
    }

    @Test
    void anEmptyDatabaseLoadsNothing() throws Exception {
        assertFalse(db.load(new CrowdMonitor(() -> time)));
    }

    @Test
    void messagesWithUnitsSurviveARestart() throws Exception {
        assertTrue(m.messageUnit("M1", "Go to the gate", "Olga", 0).ok);
        db.save(m);
        LinkedList<Records.Message> kept = restarted().records.allMessages();
        assertEquals(1, kept.size());
        Records.Message x = kept.get(0);
        assertEquals("Go to the gate", x.text);
        assertEquals("M1", x.unit);
        assertEquals("Olga", x.by);
        assertFalse(x.fromUnit);
    }

    // every restart had told every phone: "EVACUATION of null in progress: keep exits ... clear"
    @Test
    void withoutAnEvacuationARestartTellsNobodyOfOne() throws Exception {
        db.save(m);
        CrowdMonitor again = restarted();
        assertNull(again.evacuationZone());
        for (Unit u : again.unitTree().inOrder()) assertEquals(0, u.inbox.size(), u.id);
    }

    @Test
    void messageTextIsNotStoredInTheClear() throws Exception {
        m.messageUnit("M1", "Meet the mother of Sami Haddad at the gate", "Olga", 0);
        db.save(m);
        db.close();
        try (var files = Files.walk(dir.resolve("stored"))) {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator)
                assertFalse(
                        new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.ISO_8859_1)
                                .contains("Sami Haddad"),
                        f.toString());
        }
    }

    @Test
    void gateCountsSurviveARestart() throws Exception {
        m.saved().gateCounts(120, 40, 15, true);
        db.save(m);
        assertArrayEquals(new long[] {120, 40, 15, 1}, restarted().gateCounts());
    }

    @Test
    void gateCountsNotInUseStayOff() throws Exception {
        db.save(m);
        assertEquals(0, restarted().gateCounts()[3]);
    }

    @Test
    void theMinuteFramesAreKeptForReplay() throws Exception {
        for (int k = 0; k < 3; k++) {
            m.updateOccupancy("HALL", 50 + 10 * k, Source.SENSOR);
            m.tick();
            time = time.plusMinutes(1);
        }
        db.save(m);
        LinkedList<Records.Frame> frames = db.archive().frames(time.minusMinutes(10), time);
        assertEquals(3, frames.size());
        Records.Frame last = frames.get(2);
        assertEquals(LocalDateTime.of(2026, 12, 16, 10, 2), last.minute);
        int hall = java.util.Arrays.asList(last.ids).indexOf("HALL");
        assertEquals(70, last.occupancy[hall]);
        assertTrue(db.archive().frames(time.plusHours(1), time.plusHours(2)).isEmpty());
    }

    /** A medical incident, resolved and moved to the archive table. */
    private int archived(String details, String contact) throws Exception {
        return archived("MED", details, contact);
    }

    private int archived(String category, String details, String contact) throws Exception {
        assertTrue(m.reportIncident(category, "HALL", details, contact, null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        m.acknowledge("M1");
        assertTrue(m.resolve(i.id, "reunited").ok);
        time = time.plusMinutes(31);
        assertTrue(m.tick().contains("ARCHIVED"));
        db.save(m);
        return i.id;
    }

    @Test
    void archivedIncidentsKeepTheirTimesForTheReport() throws Exception {
        int id = archived("Boy, 6", "+966 500 000 001");
        LinkedList<Object[]> rows = db.archive().incidentTimes(time.minusHours(1), time);
        assertEquals(1, rows.size());
        assertEquals(id, rows.get(0)[0]);
        assertEquals("MED", rows.get(0)[1]);
        assertNotNull(rows.get(0)[6], "resolved time");
        assertEquals(false, rows.get(0)[7], "reported by a person");
    }

    @Test
    void aDataProtectionSearchFindsArchivedDetailsOrContactsInAnyCase() throws Exception {
        int id = archived("Boy, 6, red shirt", "+966 500 000 001");
        assertEquals(id, db.archive().search("RED SHIRT").get(0)[0]);
        assertEquals(1, db.archive().search("500 000").size());
        assertTrue(db.archive().search("blue coat").isEmpty());
    }

    @Test
    void erasingAnArchivedIncidentRemovesItsPersonalData() throws Exception {
        int id = archived("Boy, 6, red shirt", "+966 500 000 001");
        PersonalText person = new PersonalText(id, PersonalText.ERASED);
        db.archive().addTexts(id, person);
        assertTrue(db.archive().erase(id, person));
        assertTrue(db.archive().search("red shirt").isEmpty());
        assertTrue(db.archive().search("500 000").isEmpty());
        assertEquals(1, db.archive().incidentTimes(time.minusHours(1), time).size(), "the times stay for the report");
    }

    @Test
    void aPersonalCategoryReachesTheArchiveAlreadyErased() throws Exception {
        archived("LOST", "Boy, 6, red shirt", "+966 500 000 001");
        assertTrue(db.archive().search("red shirt").isEmpty());
        assertEquals("[erased on resolve]", db.archive().search("erased").get(0)[4]);
    }

    @Test
    void erasingAnUnknownIncidentChangesNothing() throws Exception {
        archived("Boy, 6", "");
        assertFalse(db.archive().erase(424242, new PersonalText(424242, PersonalText.ERASED)));
    }

    // a standby that takes over, or a restart in the middle of a fire, must know what was going on
    @Test
    void anEvacuationOfSeveralZonesAndOpenProposalsSurviveARestart() throws Exception {
        m.loadVenue(VenueProfile.parse(VENUE + "exit: GATE\narea: YARD | Yard | Outside | PLAZA | 100\nlink: GATE YARD 1\n"), true);
        assertTrue(m.evacuate("HALL", "Ann").ok);
        time = time.plusMinutes(1);
        assertTrue(m.evacuate("GATE", "Bob").ok);
        assertTrue(m.alarm("YARD", "Smoke | by the bins").ok);
        db.save(m);
        CrowdMonitor again = restarted();
        assertEquals("HALL + GATE", again.evacuationZone());
        assertEquals("Ann", again.evacuationBy());
        assertEquals("Bob", again.evacuationZones().get(1)[1]);
        assertTrue(again.findArea("GATE").evacuating);
        assertFalse(again.findArea("YARD").evacuating);
        assertEquals("Outside", again.proposal()[0]);
        assertEquals("Smoke | by the bins at YARD", again.proposal()[1]);
        again.endEvacuation("Ann");
        again.decideProposal(false, "Ann");
        db.save(again);
        assertNull(restarted().evacuationZone());
        assertNull(restarted().proposal());
    }

    // after a restart at night nobody of the day shift came on duty, and held flows were never released
    @Test
    void alarmsBlockedPlacesAndWhomAPersonSentSurviveARestart() throws Exception {
        m.loadVenue(
                VenueProfile.parse(VENUE + "exit: GATE\narea: YARD | Yard | Outside | PLAZA | 100\nlink: GATE YARD 1\n"
                        + "category: ASK | Question | LOW\nunit: S1 | Steward | GATE\n"),
                true);
        m.alarm("YARD", "Fire");
        m.resolve(1001, "seen");
        m.moveUnit("S1", "GATE", null);
        m.block("HALL", "GATE", "door jammed | by Omar\nKhan", false, "Olga");
        m.evacuate("Outside", "Olga");
        m.reportIncident("ASK", "YARD", "", "", null);
        int id = m.nextIncidentId() - 1;
        assertNull(m.findIncident(id).unitId);
        assertTrue(m.reassign(id, "S1", "").ok);
        db.save(m);
        CrowdMonitor again = restarted();
        assertEquals(2, again.dangers().size());
        for (int k = 0; k < 2; k++) assertArrayEquals(m.dangers().get(k), again.dangers().get(k));
        assertEquals("door jammed | by Omar Khan", again.dangers().get(1)[2]);
        assertTrue(again.findArea("YARD").keepOut);
        assertArrayEquals(m.evacuationPlan().toArray(new String[0]), again.evacuationPlan().toArray(new String[0]));
        assertTrue(again.findIncident(id).sentAnyway);
        assertFalse(again.findIncident(id).waitHandled);
        again.block("GATE", null, "smoke", true, "Olga");
        assertEquals("S1", again.findIncident(id).unitId, "nobody overrules the person who sent it");
        again.endEvacuation("Olga");
        again.unblock("GATE", "HALL", "Olga");
        again.unblock("GATE", null, "Olga");
        db.save(again);
        assertTrue(restarted().dangers().isEmpty());
    }

    // nobody was told that the phones had not come back after a restart, and an SOS went to one that was silent
    @Test
    void thatPhonesWereInUseSurvivesARestart() throws Exception {
        m.devicePoll("M1");
        db.save(m);
        time = time.plusMinutes(5);
        CrowdMonitor again = restarted();
        assertEquals(0, again.silentPhones(), "they have a minute to come back");
        time = time.plusSeconds(60);
        assertTrue(again.phoneSilent(again.findUnit("M1")));
        assertTrue(again.sos("HALL", null, "help").message.contains("CALL M1 BY RADIO NOW: it has no phone connected"));
        again.devicePoll("M1");
        assertFalse(again.phoneSilent(again.findUnit("M1")));
        db.save(again);
        time = time.plusHours(12);
        again = restarted();
        time = time.plusSeconds(60);
        assertEquals(0, again.silentPhones(), "half a day later they are not expected any more");
    }

    @Test
    void whatTheRulesRememberSurvivesARestart() throws Exception {
        String venue = VENUE.replace("unit: M1", "unit: D1 | Day | HALL | crowd | 06:00-14:00\nunit: M1") + "exit: GATE\n";
        time = LocalDateTime.of(2026, 12, 16, 13, 50);
        m.loadVenue(VenueProfile.parse(venue), true);
        time = time.plusMinutes(11);
        m.tick();
        assertEquals(UnitStatus.OFF_DUTY, m.findUnit("D1").status);
        Unit away = m.findUnit("M1");
        away.reinforcing = "HALL";
        away.home = "GATE";
        Area hall = m.findArea("HALL");
        hall.criticalSince = time.minusMinutes(4);
        hall.belowHighSince = time.minusMinutes(3);
        hall.suspect = "count jumped from 5 to 900; really = no";
        hall.lastSensor = time;
        m.evacuate("GATE", "Ann"); // drafts a public message
        hall.flowHeld = true; // the evacuation of an area next to it would have ended that
        db.save(m);

        CrowdMonitor again = restarted();
        assertEquals("GATE", again.findUnit("M1").home);
        assertEquals("HALL", again.findUnit("M1").reinforcing);
        Area h = again.findArea("HALL");
        assertTrue(h.flowHeld);
        assertEquals(hall.criticalSince, h.criticalSince);
        assertEquals(hall.belowHighSince, h.belowHighSince);
        assertEquals(hall.suspect, h.suspect);
        assertEquals(hall.lastSensor, h.lastSensor);
        assertEquals(1, again.pendingAnnouncements().length);
        assertEquals(m.pendingAnnouncements()[0].text, again.pendingAnnouncements()[0].text);
        assertTrue(again.findUnit("M1").inbox.last().text.startsWith("EVACUATION of GATE in progress"), "on the phone again");
        time = LocalDateTime.of(2026, 12, 17, 6, 1);
        again.tick();
        assertEquals(UnitStatus.AVAILABLE, again.findUnit("D1").status, "the day shift comes on duty");
        db.save(again);
        assertNull(restarted().findUnit("D1").rules(), "nothing left to remember");
    }

    @Test
    void theOfficersPhoneGetsAfterARestartWhatItDidNotGetBefore() throws Exception {
        for (int k = 0; k < 30; k++) m.updateOccupancy("HALL", k % 2 == 0 ? 95 : 5, Source.SENSOR); // many other alerts
        m.sos("HALL", null, "the first");
        db.save(m);
        m = restarted(); // alerts have other numbers from here on
        crowdwatch.core.Notifier n = new crowdwatch.core.Notifier(m, "http://127.0.0.1:1/", 1);
        n.start();
        assertTrue(m.awaitListeners(5000));
        int open = n.waiting();
        assertTrue(open >= 1);
        n.check(time); // too early to send, but now it is known which are open
        n.stop();
        db.save(m);
        crowdwatch.core.Notifier next = new crowdwatch.core.Notifier(restarted(), "http://127.0.0.1:1/", 1);
        next.start();
        assertEquals(open, next.waiting());
        next.stop();
    }

    @Test
    void theArchivedCountSurvivesARestart() throws Exception {
        archived("Boy, 6", "");
        assertEquals(1, restarted().archivedCount());
    }

    private crowdwatch.net.Accounts.Entry entry(long seq, String action) {
        return new crowdwatch.net.Accounts.Entry(seq, time, "olga", "ADMIN", action, "test", true, null, null);
    }

    /** A save holds the database lock for its whole write; audit rows (every change request) must not wait for it. */
    @Test
    void anAuditRowDoesNotWaitForASaveInProgress() throws Exception {
        crowdwatch.net.Accounts.Sink sink = db.audit().sink();
        sink.write(entry(1, "first")); // makes the tables
        Thread writer = new Thread(() -> sink.write(entry(2, "during save")));
        synchronized (db) { // what save(m) holds while it writes
            writer.start();
            writer.join(10_000);
            assertFalse(writer.isAlive(), "the audit row waited for the save");
        }
        String[] rows = db.audit().read(10);
        assertEquals(2, rows.length);
    }

    /** The very first audit row may create the tables, so it does wait for a save rather than race it. */
    @Test
    void theFirstAuditRowWaitsForASaveInProgress() throws Exception {
        crowdwatch.net.Accounts.Sink sink = db.audit().sink();
        Thread writer = new Thread(() -> sink.write(entry(1, "first")));
        synchronized (db) {
            writer.start();
            writer.join(300);
            assertTrue(writer.isAlive());
        }
        writer.join(10_000);
        assertFalse(writer.isAlive());
        assertEquals(1, db.audit().read(10).length);
    }
}

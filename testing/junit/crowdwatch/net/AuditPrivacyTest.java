package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.SafeFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The audit log says who did what, and never a password or a person's data; erasing leaves nothing on the disk. */
class AuditPrivacyTest {
    private static final String PW = "Long-Password-1";
    @TempDir Path dir;
    private LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    private final HttpClient http = HttpClient.newHttpClient();
    private CrowdMonitor m;
    private Database db;
    private Accounts acc;
    private ApiServer api;
    private int port;
    private String token;

    @BeforeEach
    void start() throws Exception {
        System.setProperty(Accounts.TWO_STEP_ROLES, "none");
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        m.setReportFolder(dir.resolve("reports").resolve("airport"));
        db = new Database(dir.resolve("airport").toString());
        acc = new Accounts(dir.resolve("accounts.txt"));
        acc.setUser("boss", Accounts.Role.ADMIN, PW);
        acc.continueChain(db.audit().key(), -1, null);
        acc.addSink(db.audit().sink());
        acc.addSink(Accounts.dailyFile(dir.resolve("audit")));
        api = new ApiServer(m, null, null, 0);
        api.setAccounts(acc);
        api.setDatabase(db);
        api.setDataFolder(dir);
        port = api.start(0);
        signIn();
    }

    private void signIn() throws Exception {
        token = null;
        token = post("/api/login", "user=boss&password=" + PW).body().replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    }

    @AfterEach
    void stop() {
        System.clearProperty(Accounts.TWO_STEP_ROLES);
        api.stop();
        db.close();
    }

    private HttpResponse<String> post(String path, String form) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)));
    }

    private HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
        if (token != null) b.header("Authorization", "Bearer " + token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String newest() {
        return acc.recentAudit(1)[0].summary;
    }

    // officers read the log: a refused change of password left the password still in use there
    @Test
    void aPasswordIsNeverInTheLogEvenWhenItsChangeIsRefused() throws Exception {
        assertEquals(422, post("/api/password", "current=" + PW + "&password=short").statusCode());
        assertEquals("officer=boss -> password must have at least 8 characters", newest());
        assertEquals(200, post("/api/password", "current=" + PW + "&password=Another-Long-1").statusCode());
        assertFalse(wholeLog().contains(PW));
        assertFalse(wholeLog().contains("Another-Long-1"));
    }

    @Test
    void whatPeopleTypeIsCountedNotCopied() throws Exception {
        post("/api/incidents", "category=MEDICAL&area=GATE-A&details=Layla+Hassan&contact=0501234567&language=Arabic");
        assertTrue(
                newest().startsWith("area=GATE-A category=MEDICAL contact=(10 characters) details=(12 characters) language=Arabic"),
                newest());
        post("/api/message", "unit=A01&text=Layla+is+here");
        assertTrue(newest().startsWith("officer=boss text=(13 characters) unit=A01"), newest());
        post("/api/announce", "text=Layla+please+come");
        assertFalse(wholeLog().contains("Layla"), wholeLog());
        // a parameter nobody thought of is not copied either
        post("/api/ack", "unit=A01&surprise=Layla+Hassan");
        assertTrue(newest().contains("surprise=(12 characters)"), newest());
    }

    @Test
    void anAnswerThatRepeatsAnotherPersonsDescriptionIsNotCopied() throws Exception {
        post("/api/incidents", "category=LOST_PERSON&area=GATE-A&details=Layla+Hassan,+5,+yellow+coat");
        String r = post("/api/foundperson", "area=GATE-B&details=Girl,+5,+yellow+coat").body();
        assertTrue(r.contains("Layla Hassan"), "the operator sees whom to compare with: " + r);
        assertTrue(newest().contains("Compare with: I"), newest());
        assertFalse(wholeLog().contains("Layla"), wholeLog());
    }

    @Test
    void aSearchForAPersonIsOnRecordWithoutTheName() throws Exception {
        post("/api/incidents", "category=MEDICAL&area=GATE-A&details=Layla+Hassan");
        assertEquals(200, get("/api/privacy?find=Layla").statusCode());
        assertEquals("privacy", acc.recentAudit(1)[0].action);
        // the incident and the phone of whoever was sent
        assertEquals("find=(5 characters) officer=boss -> 2 place(s) found", newest());
    }

    @Test
    void auditFilesAreForTheirOwnerOnly() throws Exception {
        Path f = dir.resolve("audit").resolve("audit-2026-12-16.log");
        assertTrue(Files.exists(f));
        if (Files.getFileStore(f).supportsFileAttributeView("posix"))
            assertEquals("[OWNER_READ, OWNER_WRITE]", new java.util.TreeSet<>(Files.getPosixFilePermissions(f)).toString());
    }

    @Test
    void afterErasingNoFileHoldsThePersonAnyMore() throws Exception {
        String about = "Layla Hassan, 5, yellow coat", phone = "+966501234567";
        post("/api/incidents", "category=LOST_PERSON&area=GATE-A&details=Layla+Hassan,+5,+yellow+coat&contact=%2B966501234567");
        int id = m.nextIncidentId() - 1;
        post("/api/foundperson", "area=GATE-B&details=Girl,+5");
        post("/api/message", "unit=A01&incident=" + id + "&text=Look+for+Layla+Hassan");
        time = time.plusMinutes(31);
        m.tick();
        m.tick();
        db.save(m);
        signIn();
        // files an earlier version wrote
        SafeFile.write(dir.resolve("logs").resolve("airport-2026-12-16.log"), "RADIO >> A01: Details: " + about + ".\nother\n");
        SafeFile.write(dir.resolve("reports").resolve("airport").resolve("handover-1.txt"), "#3 " + about + "\n");

        String r = post("/api/privacy/erase", "ids=" + id).body();
        assertTrue(r.contains("Personal data erased from 1 incident(s)"), r);
        assertTrue(r.contains("The daily backups still hold it"), r);
        assertTrue(get("/api/privacy?find=Hassan").body().contains("\"incidents\":[],\"messages\":[],\"elsewhere\":[]"));
        db.close();
        try (var all = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) all.filter(Files::isRegularFile)::iterator) {
                String bytes = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                for (String s : new String[] {"Layla", "yellow coat", phone})
                    assertFalse(
                            bytes.contains(s)
                                    || bytes.contains(new String(s.getBytes(StandardCharsets.UTF_16BE), StandardCharsets.ISO_8859_1)),
                            s + " in " + dir.relativize(p));
            }
        }
        assertEquals("other", Files.readAllLines(dir.resolve("logs").resolve("airport-2026-12-16.log")).get(1));
    }

    @Test
    void anErasureThatDidNotReachTheArchiveIsNotCalledDone() throws Exception {
        post("/api/incidents", "category=MEDICAL&area=GATE-A&details=Layla+Hassan");
        int id = m.nextIncidentId() - 1;
        db.close();
        Files.writeString(dir.resolve("blocked"), "not a folder");
        api.setDatabase(new Database(dir.resolve("blocked").resolve("airport").toString()));
        String r = post("/api/privacy/erase", "ids=" + id).body();
        assertTrue(r.contains("\"ok\":false") && r.contains("NOT everything was erased"), r);
        String found = get("/api/privacy?find=Layla").body();
        assertTrue(found.contains("\"incomplete\":\"the archive could not be searched"), found);
    }

    // ---------------------------------------------------------------- entries of earlier versions

    private static final byte[] KEY = {1, 2, 3};

    private LinkedList<Accounts.Entry> oldLog(String... summaries) {
        LinkedList<Accounts.Entry> out = new LinkedList<>();
        String prev = AuditChain.START;
        for (int k = 0; k < summaries.length; k++) {
            String[] s = summaries[k].split("\\|");
            String h = AuditChain.hash(KEY, prev, k, time, s[0], "OPERATOR", s[1], s[2], true);
            out.addLast(new Accounts.Entry(k, time, s[0], "OPERATOR", s[1], s[2], true, prev, h));
            prev = h;
        }
        return out;
    }

    @Test
    void oldEntriesAreCleanedAndTheChainStillHolds() {
        LinkedList<Accounts.Entry> log = oldLog(
                "oscar|incidents|area=GATE-A category=X contact=+966 50 details=Layla Hassan, aged 7 officer=oscar -> I1005 recorded",
                "oscar|password|current=" + PW + " officer=oscar -> password must have at least 8 characters",
                "oscar|occupancy|area=GATE-A count=5 -> Recorded",
                "oscar|foundperson|area=B details=girl officer=oscar -> I7 recorded Compare with: I1005 (Layla Hassan, aged 7, last seen A).");
        LinkedList<Accounts.Entry> clean = new LinkedList<>();
        for (Accounts.Entry e : log) {
            Accounts.Entry c = AuditCleaner.clean(KEY, e);
            clean.addLast(c == null ? e : c);
        }
        assertEquals("area=GATE-A category=X contact=(removed) details=(removed) officer=oscar -> I1005 recorded", clean.get(0).summary);
        assertEquals("current=(removed) officer=oscar -> password must have at least 8 characters", clean.get(1).summary);
        assertNull(clean.get(2).seal, "nothing to clean: left as it was");
        assertEquals("area=B details=(removed) officer=oscar -> I7 recorded", clean.get(3).summary);
        AuditChain.Result r = AuditChain.check(KEY, clean, null, 3);
        assertTrue(r.intact(), r.toString());
        for (Accounts.Entry e : clean) {
            Accounts.Entry again = AuditChain.parse(AuditChain.line(e));
            assertEquals(e.seal, again.seal);
            assertEquals(e.summary, again.summary);
            assertNull(AuditCleaner.clean(KEY, e), "cleaned once");
        }
    }

    @Test
    void whoeverChangesACleanedEntryIsFoundOut() {
        LinkedList<Accounts.Entry> log = oldLog("oscar|password|current=" + PW + " -> refused", "oscar|ack|unit=A -> done");
        Accounts.Entry c = AuditCleaner.clean(KEY, log.get(0));
        Accounts.Entry forged = new Accounts.Entry(
                c.seq, c.at, "somebody else", c.role, c.action, c.summary, c.ok, c.prev, c.hash, c.seal);
        LinkedList<Accounts.Entry> changed = new LinkedList<>();
        changed.addLast(forged);
        changed.addLast(log.get(1));
        AuditChain.Result r = AuditChain.check(KEY, changed, null, 1);
        assertEquals(1, r.problems.size(), r.toString());
        assertTrue(r.problems.get(0).contains("entry 0"), r.toString());
    }

    @Test
    void usersWhosePasswordOfTodayCouldBeReadAreNamed() {
        LinkedList<Accounts.Entry> log = oldLog(
                "boss|password|current=" + PW + " officer=boss -> password must have at least 8 characters",
                "boss|password|current=an-older-one officer=boss -> Password changed.",
                "gone|password|current=whatever -> no user gone");
        assertEquals("[boss]", AuditCleaner.exposed(log, acc).toString());
        acc.setUser("boss", Accounts.Role.ADMIN, "A-New-Password-1");
        assertTrue(AuditCleaner.exposed(log, acc).isEmpty());
    }

    // a new venue, one incident, and the next start said that passwords had stood in the log of an earlier version
    @Test
    void whatThisVersionWroteIsNoFindOfTheCleaner() throws Exception {
        for (String s : new String[] {"details=(15 characters) contact=(0 characters) area=A -> I1001", "note=(removed) id=1 -> ok"}) {
            assertEquals(s, AuditCleaner.clean(s));
        }
        assertEquals("details=(removed) area=A", AuditCleaner.clean("details=(15 characters) and a name area=A"));
        Path fresh = dir.resolve("new venue");
        assertEquals(0, AuditCleaner.files(fresh, KEY));
        java.nio.file.Files.writeString(fresh.resolve("audit-2026-12-30.log"), "text=something this version would write one day\n");
        assertEquals(0, AuditCleaner.files(fresh, KEY), "nothing in it is from an earlier version");
        assertTrue(java.nio.file.Files.readString(fresh.resolve("audit-2026-12-30.log")).contains("something"));
    }

    @Test
    void theDatabaseAndTheDailyFilesAreCleanedOnceEach() throws Exception {
        for (Accounts.Entry e : oldLog("oscar|password|current=" + PW + " officer=oscar -> no", "oscar|ack|unit=A01 -> yes")) {
            acc.record(e.at, e.user, e.role, e.action, e.summary, e.ok);
        }
        assertTrue(wholeLog().contains(PW));
        byte[] key = db.audit().key();
        assertFalse(db.audit().toClean(), "a new database holds nothing of an earlier version");
        try (var c = java.sql.DriverManager.getConnection("jdbc:derby:" + dir.resolve("airport"));
                var st = c.createStatement()) {
            st.executeUpdate("DELETE FROM done_once"); // as in a database made by an earlier version
        }
        assertTrue(db.audit().toClean());
        assertEquals(1, db.audit().clean(e -> AuditCleaner.clean(key, e)));
        assertFalse(db.audit().toClean());
        assertEquals(1, AuditCleaner.files(dir.resolve("audit"), key));
        assertEquals(0, AuditCleaner.files(dir.resolve("audit"), key));
        assertFalse(wholeLog().contains(PW), wholeLog());
        AuditChain.Result r =
                AuditChain.check(key, db.audit().chain(), AuditChain.readFiles(dir.resolve("audit")), acc.chainHead());
        assertTrue(r.intact(), r.toString());
        assertNotNull(AuditChain.newest(dir.resolve("audit")));
        assertEquals(acc.chainHead(), AuditChain.newest(dir.resolve("audit")).seq);
    }

    // the log in the database and in the daily files
    private String wholeLog() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String l : db.audit().read(1000)) sb.append(l).append('\n');
        try (var files = Files.list(dir.resolve("audit"))) {
            for (Path p : (Iterable<Path>) files::iterator) sb.append(Files.readString(p));
        }
        return sb.toString();
    }
}

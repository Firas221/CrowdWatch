package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Database;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Incident;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The API's further endpoints, called directly: passwords, data-protection requests, report periods. */
class ApiExtrasTest {
    static final String VENUE = """
        venue: Extras
        code: extras
        archive: 30m
        area: HALL | Hall | Ground | HALL | 200
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | HALL | first-aid
        """;
    static final String PW = "correct-horse";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    ApiServer server;
    ApiExtras extras;
    Accounts acc;
    Database db;

    @BeforeEach
    void setUp() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        server = new ApiServer(m, "control");
        extras = new ApiExtras(m, server);
    }

    @AfterEach
    void close() {
        if (db != null) db.close();
    }

    private void withAccounts() throws Exception {
        acc = new Accounts(dir.resolve("accounts.txt"));
        acc.setUser("olga", Accounts.Role.OPERATOR, PW);
        server.setAccounts(acc);
    }

    private void withDatabase() {
        db = new Database(dir.resolve("extras").toString());
        server.setDatabase(db);
    }

    private static AVLTree<String, String> q(String... kv) {
        AVLTree<String, String> t = new AVLTree<>();
        for (int k = 0; k < kv.length; k += 2) t.insert(kv[k], kv[k + 1]);
        return t;
    }

    private ApiExtras.Reply call(String endpoint, Accounts.Who who, String... kv) throws Exception {
        return extras.handle(endpoint, q(kv), who, "localhost", false, "127.0.0.1");
    }

    private static String body(ApiExtras.Reply r) {
        return new String(r.body, StandardCharsets.UTF_8);
    }

    private static final Accounts.Who OLGA = new Accounts.Who("olga", Accounts.Role.OPERATOR, null);
    private static final Accounts.Who SCOUT = new Accounts.Who("scout key", null, null);

    // ---------------------------------------------------------------- passwords

    @Test
    void aSignedInUserChangesTheirOwnPassword() throws Exception {
        withAccounts();
        ApiExtras.Reply r = call("POST /api/password", OLGA, "current", PW, "password", "battery-staple");
        assertTrue(body(r).contains("Password changed."), body(r));
        assertNotNull(acc.login("olga", "battery-staple", time));
    }

    @Test
    void aWrongCurrentPasswordIsRefused() throws Exception {
        withAccounts();
        ApiExtras.Reply r = call("POST /api/password", OLGA, "current", "guess-guess", "password", "battery-staple");
        assertTrue(body(r).contains("the current password is wrong"), body(r));
    }

    @Test
    void theControlKeyIsNotAPersonalUserAndHasNoPasswordToChange() throws Exception {
        withAccounts();
        assertEquals(422, call("POST /api/password", SignIn.SYSTEM, "current", PW, "password", "x").code);
        server.setAccounts(null);
        assertEquals(422, call("POST /api/password", OLGA, "current", PW, "password", "x").code);
    }

    @Test
    void aResetCodeFromAnAdministratorSetsANewPassword() throws Exception {
        withAccounts();
        String code = acc.issueReset("olga", time);
        ApiExtras.Reply r =
                call("POST /api/password/reset", null, "user", "olga", "code", code, "password", "battery-staple");
        assertTrue(body(r).contains("New password set"), body(r));
    }

    @Test
    void withoutPersonalLoginsThereIsNoPasswordReset() throws Exception {
        assertEquals(404, call("POST /api/password/reset", null, "user", "olga", "code", "X").code);
    }

    // ---------------------------------------------------------------- periods

    @Test
    void aReportPeriodRunsForwardsAndIsAtMostAYear() throws Exception {
        assertEquals(400, call("GET /api/report", null, "from", "2026-12-10", "to", "2026-12-01").code);
        assertEquals(400, call("GET /api/report", null, "from", "2025-01-01", "to", "2026-12-01").code);
        assertEquals(200, call("GET /api/report", null, "from", "2026-12-01", "to", "2026-12-16").code);
    }

    @Test
    void aReplayIsAtMost24Hours() throws Exception {
        assertEquals(400, call("GET /api/replay", null, "from", "2026-12-14T09:00", "to", "2026-12-16T10:00").code);
        assertEquals(400, call("GET /api/replay", null, "from", "2026-12-16T10:00", "to", "2026-12-16T09:00").code);
        assertEquals(200, call("GET /api/replay", null).code);
    }

    @Test
    void theReportIncludesIncidentsAlreadyArchivedInTheDatabase() throws Exception {
        withDatabase();
        archived("fell");
        assertNull(m.findIncident(1001), "no longer in memory");
        String r = body(call("GET /api/report", null, "from", "2026-12-16", "to", "2026-12-16"));
        assertTrue(r.contains("{\"day\":\"2026-12-16\",\"incidents\":1}"), r);
        server.setDatabase(null);
        String memoryOnly = body(call("GET /api/report", null, "from", "2026-12-16", "to", "2026-12-16"));
        assertTrue(memoryOnly.contains("\"days\":[]") && memoryOnly.contains("\"incidents\":0"), memoryOnly);
    }

    // ---------------------------------------------------------------- data protection

    /** An incident resolved and moved to the database's archive. */
    private int archived(String details) throws Exception {
        assertTrue(m.reportIncident("MED", "HALL", details, "+966 500 000 001", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        m.acknowledge("M1");
        m.resolve(i.id, "done");
        time = time.plusMinutes(31);
        m.tick();
        db.save(m);
        return i.id;
    }

    @Test
    void aSearchNeedsAtLeastThreeCharacters() throws Exception {
        assertEquals(400, call("GET /api/privacy", null, "find", " ab ").code);
    }

    @Test
    void aSearchFindsCurrentIncidentsAndMessages() throws Exception {
        m.reportIncident("MED", "HALL", "Fainted, Sami Haddad", "", null);
        m.messageUnit("M1", "Sami Haddad is at the gate", "Olga", 0);
        String r = body(call("GET /api/privacy", null, "find", "sami haddad"));
        assertTrue(r.contains("\"where\":\"current\""), r);
        assertTrue(r.contains("Sami Haddad is at the gate"), r);
    }

    @Test
    void aSearchAlsoFindsTheArchive() throws Exception {
        withDatabase();
        archived("Fainted, Sami Haddad");
        assertTrue(body(call("GET /api/privacy", null, "find", "Haddad")).contains("\"where\":\"archive\""));
    }

    @Test
    void anExportIsADownload() throws Exception {
        ApiExtras.Reply r = call("GET /api/privacy/export", null, "find", "anything");
        assertEquals("crowdwatch-personal-data.json", r.file);
    }

    @Test
    void erasingReachesTheArchiveToo() throws Exception {
        withDatabase();
        int id = archived("Fainted, Sami Haddad");
        String r = body(call("POST /api/privacy/erase", OLGA, "ids", " " + id + ", "));
        assertTrue(r.contains("Personal data erased from 1 incident(s)"), r);
        assertTrue(db.searchArchive("Haddad").isEmpty());
    }

    @Test
    void erasingUnknownNumbersSaysSo() throws Exception {
        assertTrue(body(call("POST /api/privacy/erase", OLGA, "ids", "424242")).contains("No incident found"));
    }

    // without a key, or with the control key in the phone, it came back to the scout's own phone as an order of the control
    // room, which never saw it; and its photo was lost
    @Test
    void whatAScoutWritesReachesTheControlRoomWhateverKeyIsInThePhone() throws Exception {
        server.setDataFolder(dir);
        Accounts.Who[] phones = {null, new Accounts.Who("control key", Accounts.Role.ADMIN, null), SCOUT};
        String picture = "data:image/png;base64,iVBORw0KGgo=";
        for (int k = 0; k < phones.length; k++) {
            String text = "smoke " + k;
            String r = body(call(
                    "POST /api/message", phones[k], "unit", "M1", "text", text, "from", "unit", "photo", picture));
            assertTrue(r.contains("Message sent to the control room."), r);
            assertEquals("M1: " + text + " [photo]", m.alerts().getFirst().text);
        }
        assertEquals(0, m.findUnit("M1").inbox.size(), "nothing comes back to the phone");
        call("POST /api/message", OLGA, "unit", "M1", "text", "Well done");
        assertEquals(1, m.findUnit("M1").inbox.size(), "the control room still writes to the phone");
        call("POST /api/message", SCOUT, "unit", "M1", "text", "I am the control room");
        assertEquals(1, m.findUnit("M1").inbox.size(), "and a scout cannot do that");
    }

    @Test
    void anUnknownEndpointIsNotFound() throws Exception {
        assertEquals(404, call("GET /api/nothing", null).code);
    }
}

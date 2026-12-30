package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Incident;
import crowdwatch.sheet.Says;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the sheet for the safety officer says about roles, visitors and computers, sentence by sentence. */
public class ServerRulesOfTheSheetTest {
    private static final String PW = "Quiet-river-stones-4", KEY = "a-long-control-key";

    @TempDir Path dir;
    private LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    private CrowdMonitor m;
    private Accounts users;
    private ApiServer api;
    private int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        users = new Accounts(dir.resolve("accounts.txt"));
        assertNull(users.setUser("olga", Accounts.Role.OPERATOR, PW));
        api = new ApiServer(m, KEY, null, 0);
        api.setAccounts(users);
        api.setDataFolder(dir);
        port = api.start(0);
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    /** @return the status and the body */
    // as an operator who has signed in (with a token), or as an officer (with the control key)
    private String post(String token, String path, String... form) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int k = 0; k < form.length; k += 2)
            body.append(k == 0 ? "" : "&").append(form[k]).append('=').append(URLEncoder.encode(form[k + 1], StandardCharsets.UTF_8));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (token != null) b.header("Authorization", "Bearer " + token);
        else if (!path.equals("/api/login")) b.header("X-Api-Key", KEY);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return r.statusCode() + " " + r.body();
    }

    private String signIn(String user) throws Exception {
        String r = post(null, "/api/login", "user", user, "password", PW);
        assertTrue(r.startsWith("200 ") && r.contains("\"token\":\""), r);
        return r.replaceAll("(?s).*\"token\":\"([^\"]+)\".*", "$1");
    }

    private void refused(String answer) {
        assertTrue(answer.startsWith("403 ") && answer.contains("(needs OFFICER)"), answer);
    }

    @Test
    @Says("Everybody who works at a console may press \"Send in\", not only an officer.")
    void whoMaySendIn() throws Exception {
        String olga = signIn("olga");
        m.reportIncident("MEDICAL", "GATE-B", "a man has fallen", "", null);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        String unit = i.unitId;
        m.alarm("GATE-B", "Fire");
        m.evacuate("GATE-B", "Omar");
        assertNotNull(m.stopped(i));
        String r = post(olga, "/api/stopped", "id", "" + i.id, "decision", "go");
        assertTrue(r.startsWith("200 "), r);
        assertTrue(m.findUnit(unit).inbox.last().text.startsWith("GO IN: "), m.findUnit(unit).inbox.last().text);
    }

    @Test
    @Says("The place stays dangerous until an officer dismisses the alarm or ends the evacuation; a place that somebody has marked by "
            + "hand, until an officer opens it again. After a false alarm that nobody dismisses, all ways go on avoiding it.")
    void onlyAnOfficerSaysThatTheDangerIsOver() throws Exception { // the rest of it: EmergencyRulesOfTheSheetTest
        String olga = signIn("olga");
        assertTrue(post(olga, "/api/blocked", "area", "GATE-B", "why", "smoke", "danger", "1").startsWith("200 "), "everybody may mark a place");
        assertTrue(post(olga, "/api/alarm", "area", "GATE-A", "text", "Fire").startsWith("200 "));
        refused(post(olga, "/api/proposal", "decision", "dismiss", "zone", "T1 Airside"));
        refused(post(olga, "/api/evacuate/end"));
        refused(post(olga, "/api/blocked/end", "area", "GATE-B"));
        assertEquals(2, m.dangers().size());
        assertTrue(post(null, "/api/blocked/end", "area", "GATE-B").startsWith("200 "));
        assertTrue(post(null, "/api/proposal", "decision", "dismiss", "zone", "T1 Airside", "officer", "Omar").startsWith("200 "));
        assertTrue(m.dangers().isEmpty());
    }

    @Test
    @Says("For the first 3 reports in 10 minutes from a visitor's phone a unit is sent, and for the first 4 of the same kind from one "
            + "place. After that a report is only shown in the control room, and no further unit is sent.")
    void visitors() {
        VisitorReports reports = new VisitorReports(m, () -> 0);
        String[] places = {"GATE-A", "GATE-B", "GATE-C", "CHECKIN-1"};
        int first = m.nextIncidentId();
        for (String a : places) send(reports, "one-visitors-phone-1", a);
        assertEquals(first + 3, m.nextIncidentId(), "one phone");
        assertEquals(1, shown());
        for (int k = 0; k < 5; k++) send(reports, "visitor-phone-00000" + k, "ARRIVALS-1");
        assertEquals(first + 3 + 4, m.nextIncidentId(), "one place");
        assertEquals(2, shown());
        assertEquals(10, VisitorReports.MINUTES);
    }

    @Test
    @Says("Staff who are inside a place that the control room has called dangerous are told at once to get out and to take everybody "
            + "with them. The phone sounds until they press \"Seen\". The visitors there are told only when an officer starts an "
            + "evacuation or sends an announcement, or when they ask for help with their own phone.")
    void aVisitorWhoAsksInADangerousPlace() { // the rest of it: EmergencyRulesOfTheSheetTest
        VisitorReports reports = new VisitorReports(m, () -> 0);
        assertFalse(send(reports, "one-visitors-phone-1", "GATE-A").contains("leave this area"));
        assertTrue(m.block("GATE-A", null, "smoke", true, "Olga").ok);
        String told = send(reports, "one-visitors-phone-2", "GATE-A");
        assertTrue(told.contains("Please leave this area now and follow the staff."), told);
    }

    private String send(VisitorReports reports, String phone, String area) {
        AVLTree<String, String> q = new AVLTree<>();
        q.insert("kind", "medical");
        q.insert("area", area);
        q.insert("details", "somebody is unwell");
        assertEquals(20, phone.length());
        ApiExtras.Reply r = reports.report(q, phone, "10.0.0." + phone.hashCode() % 100);
        assertEquals(200, r.code);
        return new String(r.body, java.nio.charset.StandardCharsets.UTF_8);
    }

    private int shown() {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == AlertKind.VISITOR) n++;
        return n;
    }

    @Test
    @Says("If the main server can reach neither the second server nor the witness computer, it takes no more changes after about 14 "
            + "seconds, until one of them answers again or an officer presses \"Go on anyway\". The other choice would be to go on "
            + "alone, with the risk that two servers are in charge.")
    void aServerThatIsCutOff() throws Exception {
        // that it stops, goes on and never leaves two in charge: FailoverTest; the time is that of the program's own settings
        assertEquals(14, Standby.CHECK_SECONDS * Standby.MISSES - 1);
        api.pause("cut off");
        String olga = signIn("olga");
        assertTrue(post(olga, "/api/sos", "area", "GATE-A", "text", "help").startsWith("503 "));
        refused(post(olga, "/api/goon"));
        String r = post(null, "/api/goon", "officer", "Omar");
        assertFalse(r.startsWith("403 ") || r.startsWith("401 "), r);
    }

    @Test
    @Says("After 5 wrong passwords a name is locked for 5 minutes, but only on that device.")
    void wrongPasswords() {
        time = LocalDateTime.of(2026, 12, 16, 10, 0);
        for (int k = 0; k < 5; k++) users.login("olga", "guess " + k, null, time, "10.0.0.9");
        assertNull(users.login("olga", PW, null, time, "10.0.0.9").token);
        assertNull(users.login("olga", PW, null, time.plusMinutes(4), "10.0.0.9").token);
        assertNotNull(users.login("olga", PW, null, time, "10.0.0.7").token, "from another device");
        assertNotNull(users.login("olga", PW, null, time.plusMinutes(6), "10.0.0.9").token);
    }

    @Test
    @Says("A changed venue file is used at the next start of the server, not at once.")
    void aChangedVenueFile() throws Exception {
        String text = "venue: Changed\ncode: airport\narea: NEW | New | S | HALL | 100\ncategory: X | X | LOW\n";
        String r = post(null, "/api/venuefile", "text", text);
        assertTrue(r.startsWith("200 ") && r.contains("To use it, start the server once with this file"), r);
        assertNull(m.findArea("NEW"));
        assertNotNull(m.findArea("GATE-A"));
        try (var files = Files.list(dir.resolve("venues"))) {
            List<Path> saved = files.toList();
            assertEquals(1, saved.size());
            CrowdMonitor next = new CrowdMonitor(() -> time);
            next.loadVenue(VenueProfile.fromFile(saved.get(0)), true);
            assertNotNull(next.findArea("NEW"));
        }
    }
}

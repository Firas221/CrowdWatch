package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.ds.AVLTree;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Incident;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Help for visitors when many need it at once: who becomes an incident, who is shown to the control room, who is refused. */
class VisitorReportsTest {
    static final String WIFI = "10.0.0.1";
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    long clock;
    CrowdMonitor m;
    VisitorReports reports;

    @BeforeEach
    void venue() {
        load(VenueProfile.builtIn("airport"));
    }

    private void load(VenueProfile p) {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(p, true);
        reports = new VisitorReports(m, () -> clock);
    }

    private static String phone(int k) {
        return String.format("visitor-phone-%06d", k);
    }

    private String send(String phone, String address, String kind, String area, String details) {
        AVLTree<String, String> q = new AVLTree<>();
        q.insert("kind", kind);
        if (area != null) q.insert("area", area);
        if (details != null) q.insert("details", details);
        ApiExtras.Reply r = reports.report(q, phone, address);
        return r.code + " " + new String(r.body, StandardCharsets.UTF_8);
    }

    private int visitorAlerts() {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == AlertKind.VISITOR) n++;
        return n;
    }

    // the fourth visitor on the venue's Wi-Fi was turned away
    @Test
    void visitorsWhoShareTheVenuesWifiAreAllHeard() {
        String[] areas = {"GATE-A", "GATE-B", "GATE-C", "CHECKIN-1", "CHECKIN-2", "ARRIVALS-1"};
        int first = m.nextIncidentId();
        for (int k = 0; k < 18; k++) {
            String r = send(phone(k), WIFI, "medical", areas[k % areas.length], "visitor " + k + " is unwell");
            assertTrue(r.startsWith("200 "), r);
        }
        assertEquals(first + 18, m.nextIncidentId(), "each is an incident");
        assertEquals(0, visitorAlerts());
    }

    @Test
    void onePhoneCannotSendUnitsAroundButIsStillHeard() {
        int first = m.nextIncidentId();
        for (int k = 0; k < VisitorReports.PER_PHONE; k++)
            assertTrue(send(phone(1), WIFI, "help", "GATE-" + (char) ('A' + k), "please").startsWith("200 "));
        String r = send(phone(1), WIFI, "medical", "TRAIN", "my father has collapsed");
        assertTrue(r.contains("Thank you. The control room has been told. Please stay where you are."), r);
        assertEquals(first + VisitorReports.PER_PHONE, m.nextIncidentId());
        Alert a = m.alerts().getFirst();
        assertEquals(AlertKind.VISITOR, a.kind);
        assertEquals("TRAIN", a.ref);
        assertTrue(a.text.endsWith("Report it as an incident if it is another case: my father has collapsed"), a.text);
        for (int k = 1; k < VisitorReports.SHOWN_PER_PHONE; k++) assertTrue(send(phone(1), WIFI, "help", "TRAIN", "x").startsWith("200 "));
        assertTrue(send(phone(1), WIFI, "help", "TRAIN", "x").startsWith("429 "), "only a flood is refused");
        assertTrue(send(phone(2), WIFI, "medical", "GATE-A", "fainted").startsWith("200 "), "others are not affected");
        clock += VisitorReports.MINUTES * 60_000L;
        assertTrue(send(phone(1), WIFI, "help", "GATE-A", "again").startsWith("200 "));
        assertEquals(first + VisitorReports.PER_PHONE + 2, m.nextIncidentId(), "after ten minutes it counts from the start");
    }

    // ten people who see the same collapse sent ten units
    @Test
    void manyReportsOfOneEventDoNotTakeEveryUnit() {
        int first = m.nextIncidentId();
        for (int k = 0; k < 10; k++) send(phone(k), "203.0.113." + k, "medical", "GATE-B", "somebody fell");
        assertEquals(first + VisitorReports.PER_PLACE, m.nextIncidentId());
        assertEquals(10 - VisitorReports.PER_PLACE, visitorAlerts(), "the control room sees the others");
        assertTrue(m.alerts().getFirst().text.contains(VisitorReports.PER_PLACE + " incident(s) open there"), m.alerts().getFirst().text);
        send(phone(20), WIFI, "lost", "GATE-B", "boy, 6, red cap");
        assertEquals(first + VisitorReports.PER_PLACE + 1, m.nextIncidentId(), "another kind of report is another case");
    }

    @Test
    void aSenderWithoutACookieIsLimitedByAddress() {
        int first = m.nextIncidentId(), refused = 0;
        String[] areas = m.areaTree().keysInOrder().toArray(new String[0]);
        for (int k = 0; k < 300; k++)
            if (send(k % 2 == 0 ? null : "<script>", "203.0.113.9", "help", areas[k % areas.length], "x").startsWith("429 ")) refused++;
        assertEquals(first + VisitorReports.NO_COOKIE, m.nextIncidentId());
        assertTrue(refused > 100, "refused " + refused);
        assertEquals(VisitorReports.SHOWN, visitorAlerts());
    }

    // a report with a mistake in it used up one of the three
    @Test
    void aReportThatIsNotCompleteDoesNotCount() {
        for (int k = 0; k < 20; k++) {
            assertTrue(send(phone(1), WIFI, "help", "GATE-A", "  ").startsWith("400 "));
            assertTrue(send(phone(1), WIFI, "help", null, "where am I").startsWith("400 "));
            assertTrue(send(phone(1), WIFI, "help", "OPS", "a staff area").startsWith("400 "));
        }
        int first = m.nextIncidentId();
        assertTrue(send(phone(1), WIFI, "help", "GATE-A", "now it is").startsWith("200 "));
        assertEquals(first + 1, m.nextIncidentId());
    }

    @Test
    void aLongDescriptionIsCutNotRefused() {
        int id = m.nextIncidentId();
        assertTrue(send(phone(1), WIFI, "help", "GATE-A", "y".repeat(2000)).startsWith("200 "));
        assertEquals(400, m.findIncident(id).details.length());
    }

    // without a first-aid category somebody who is unwell got the least urgent one
    @Test
    void somebodyUnwellIsNeverTheLeastUrgent() {
        load(VenueProfile.parse("venue: V\ncode: v\narea: HALL | Hall | S | HALL | 100\ncategory: BIN | Bin full | LOW\n"
                + "category: SEC | Security | HIGH\ncategory: ASK | Question | NORMAL\nunit: U1 | One | HALL\n"));
        int id = m.nextIncidentId();
        send(phone(1), WIFI, "medical", "HALL", "chest pain");
        send(phone(1), WIFI, "help", "HALL", "where is the exit");
        assertEquals(Priority.HIGH, m.findIncident(id).priority);
        assertEquals("BIN", m.findIncident(id + 1).category.code);
    }

    @Test
    void theAnswerSaysThatSomebodyIsComingOnlyIfSomebodyWasSent() {
        String sent = send(phone(1), WIFI, "medical", "GATE-A", "fainted");
        assertTrue(sent.contains("are on their way"), sent);
        for (var u : m.unitTree().inOrder()) u.status = crowdwatch.model.Enums.UnitStatus.OFF_DUTY;
        String waits = send(phone(1), WIFI, "medical", "GATE-B", "fainted");
        assertTrue(waits.contains("The control room has been told"), waits);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertNull(i.unitId);
    }

    // "Please stay where you are" was the answer to everybody, also in the burning area
    @Test
    void whoeverWritesFromAnEvacuatedAreaIsToldToLeaveIt() {
        assertTrue(send(phone(1), WIFI, "help", "GATE-A", "x").endsWith(" Please stay where you are.\"}"));
        m.alarm("DUTYFREE-1", "Fire");
        String near = send(phone(2), WIFI, "help", "DUTYFREE-1", "where is the exit");
        assertTrue(
                near.endsWith("The control room has been told. Please leave this area now and follow the staff. If you cannot leave,"
                        + " call the emergency number.\"}"),
                near);
        m.decideProposal(true, "Omar", null);
        String zone = send(phone(3), WIFI, "help", "PASS-1", "where is the exit");
        assertTrue(
                zone.endsWith("The control room has been told. This area is being evacuated: please leave it now towards Terminal 1"
                        + " Kerbside and follow the staff. Do not use lifts. If you cannot leave, call the emergency number.\"}"),
                zone);
        String hurt = send(phone(4), WIFI, "medical", "GATE-A", "broken leg");
        assertTrue(hurt.contains("Staff have been told and are on their way. This area is being evacuated:"), hurt);
        assertTrue(hurt.endsWith("If you cannot leave, wait for them.\"}"), hurt);
        assertTrue(send(phone(5), WIFI, "help", "TRAIN", "x").endsWith(" Please stay where you are.\"}"), "far away");
    }

    @Test
    void theHelpPageChoosesNothingByItselfAndSaysWhenToLeave() throws Exception {
        String[][] areas = {{"HALL", "Main hall"}, {"GATE", "Gate"}};
        String page = HelpPage.page(areas, null, "Venue", null);
        assertTrue(page.contains("<select id='area'><option value=''>Choose where you are</option><option value='HALL'>Main hall"), page);
        assertFalse(page.contains(" selected") || page.contains("class='on'") || page.contains("class='leave"), page);
        page = HelpPage.page(areas, "gate", "Venue", "Leave <now>");
        assertTrue(page.contains("<option value='GATE' selected>Gate</option>"), "the area of the code");
        assertTrue(page.contains("<p class='leave srv' role='alert'>Leave &lt;now&gt;</p>"), page);
        assertNull(VisitorReports.leave(m, m.findArea("GATE-A")));
        assertNull(VisitorReports.leave(m, null));
        m.evacuate("TRAIN", "Omar");
        assertEquals(
                "This area is being evacuated: please leave it now towards Terminal 2 Kerbside and follow the staff. Do not use"
                        + " lifts.",
                VisitorReports.leave(m, m.findArea("TRAIN")));
        assertNull(VisitorReports.leave(m, m.findArea("CURB-2")));
    }

    @Test
    void theHelpPageGivesAPhoneItsCookieOnce() throws Exception {
        ApiServer api = new ApiServer(m, "control-key-123", null, 0);
        int port = api.start(0);
        try {
            HttpClient http = HttpClient.newHttpClient();
            URI help = URI.create("http://127.0.0.1:" + port + "/help");
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(help).build(), HttpResponse.BodyHandlers.ofString());
            String cookie = r.headers().firstValue("Set-Cookie").orElse("");
            assertTrue(cookie.matches("cw_visitor=[A-Za-z0-9_-]{20}; Path=/; Max-Age=86400; HttpOnly; SameSite=Strict"), cookie);
            String own = cookie.substring(0, cookie.indexOf(';'));
            r = http.send(HttpRequest.newBuilder(help).header("Cookie", own).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(r.headers().firstValue("Set-Cookie").isEmpty());
            int first = m.nextIncidentId(), shown = 0;
            for (int k = 0; k < 5; k++)
                shown += http.send(
                                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/public/report"))
                                                .header("Cookie", own)
                                                .header("Content-Type", "application/x-www-form-urlencoded")
                                                .POST(HttpRequest.BodyPublishers.ofString("kind=help&area=GATE-A&details=x"))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .body()
                                .contains("The control room has been told")
                        ? 1
                        : 0;
            assertEquals(first + VisitorReports.PER_PHONE, m.nextIncidentId());
            assertTrue(shown >= 5 - VisitorReports.PER_PHONE);
        } finally {
            api.stop();
        }
    }
}

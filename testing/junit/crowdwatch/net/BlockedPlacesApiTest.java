package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Incident;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Marking a door or a corridor as blocked over HTTP: who may, what every page learns of it, and opening it again. */
class BlockedPlacesApiTest {
    static final String PW = "correct-horse-battery";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    ApiServer api;
    int port;
    String token;

    @BeforeEach
    void start() throws Exception {
        System.setProperty(Accounts.TWO_STEP_ROLES, "none");
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        Accounts acc = new Accounts(dir.resolve("accounts.txt"));
        System.clearProperty(Accounts.TWO_STEP_ROLES);
        assertNull(acc.setUser("olga", Accounts.Role.OPERATOR, PW));
        assertNull(acc.setUser("omar", Accounts.Role.OFFICER, PW));
        assertNull(acc.setUser("amal", Accounts.Role.ADMIN, PW));
        api = new ApiServer(m, "control", "scout", 0);
        api.setAccounts(acc);
        port = api.start(0);
        signIn("olga");
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private String call(String method, String path, String... params) throws Exception {
        StringBuilder q = new StringBuilder(path);
        for (int k = 0; k < params.length; k += 2)
            q.append(k == 0 ? '?' : '&')
                    .append(params[k])
                    .append('=')
                    .append(URLEncoder.encode(params[k + 1], StandardCharsets.UTF_8));
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + q))
                .header("Authorization", "Bearer " + token)
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString()).body();
    }

    private void signIn(String user) throws Exception {
        token = "";
        token = call("POST", "/api/login", "user", user, "password", PW).replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void aScoutWalkingTowardsAFireReadsStopAndAnOperatorDecides() throws Exception {
        call("POST", "/api/incidents", "category", "LOST_PERSON", "area", "GATE-B", "details", "girl, 7");
        Incident i = m.findIncident(1001);
        String unit = i.unitId;
        assertNotNull(unit);
        assertTrue(call("GET", "/api/unit", "id", unit).contains("\"stop\":null,\"warning\":\"\""));
        assertTrue(call("GET", "/api/incident", "id", "1001").contains("\"stopped\":null"));
        m.alarm("GATE-B", "Fire");
        assertTrue(m.evacuate(m.fireZoneOf("GATE-B"), "Omar").ok);
        String phone = call("GET", "/api/unit", "id", unit);
        assertTrue(
                phone.contains("\"acknowledged\":false,\"route\":\"\",\"stop\":\"GATE-B is being evacuated (Fire)\","
                        + "\"warning\":\"WARNING, Fire at GATE-B: do not put yourself at risk.\""),
                "no way in is shown: " + phone);
        for (String path : new String[] {"/api/incidents", "/api/incident?id=1001"})
            assertTrue(call("GET", path).contains("\"stopped\":\"GATE-B is being evacuated (Fire)\""), path);
        String mine = token;
        token = "scout"; // the key of the phones
        String no = call("POST", "/api/stopped", "id", "1001", "decision", "go");
        assertTrue(no.contains("\"ok\":false"), "a scout does not decide it alone: " + no);
        assertNotNull(m.stopped(i));
        token = mine;
        assertEquals(
                "{\"ok\":true,\"message\":\"" + unit + " goes in for I1001.\"}",
                call("POST", "/api/stopped", "id", "1001", "decision", "go"));
        phone = call("GET", "/api/unit", "id", unit);
        assertTrue(phone.contains("\"stop\":null,\"warning\":\"WARNING, Fire at GATE-B"), phone);
        assertFalse(phone.contains("\"route\":\"\""), phone);
        assertTrue(call("POST", "/api/stopped", "id", "1001").contains("No unit waits before the area of I1001."));
    }

    @Test
    void whoeverSeesItMarksItAndAnOfficerOpensItAgain() throws Exception {
        assertEquals(
                "{\"ok\":true,\"message\":\"ARRIVALS-1 - TRAIN (door jammed) is marked as blocked: every route leads around it.\"}",
                call("POST", "/api/blocked", "area", "TRAIN", "to", "ARRIVALS-1", "why", "door jammed"));
        assertEquals("olga", m.dangers().getFirst()[4], "in the name of who is signed in");
        String no = call("POST", "/api/blocked/end", "area", "TRAIN", "to", "ARRIVALS-1");
        assertTrue(no.contains("your role OPERATOR cannot use POST /api/blocked/end (needs OFFICER)"), no);
        assertEquals(1, m.dangers().size());
        signIn("omar");
        assertEquals(
                "{\"ok\":true,\"message\":\"ARRIVALS-1 - TRAIN is open again: routes may lead through it.\"}",
                call("POST", "/api/blocked/end", "area", "TRAIN", "to", "ARRIVALS-1"));
        assertTrue(m.dangers().isEmpty());
        signIn("amal");
        String log = call("GET", "/api/audit");
        assertTrue(log.contains("area=TRAIN") && log.contains("to=ARRIVALS-1") && log.contains("why=(11 characters)"), log);
    }

    @Test
    void aScoutsPhoneCannotMarkPlaces() throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/blocked?area=TRAIN"))
                .header("X-Api-Key", "scout")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        assertEquals(403, HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void everyPageLearnsOfIt() throws Exception {
        call("POST", "/api/blocked", "area", "TRAIN", "to", "ARRIVALS-1", "why", "door jammed");
        call("POST", "/api/blocked", "area", "SEC-2", "why", "smoke", "danger", "1");
        String both = "\"dangers\":[{\"area\":\"SEC-2\",\"to\":\"\",\"why\":\"smoke\",\"danger\":true,\"by\":\"olga\",\"since\":\"16/12 10:00\"},"
                + "{\"area\":\"ARRIVALS-1\",\"to\":\"TRAIN\",\"why\":\"door jammed\",\"danger\":false,\"by\":\"olga\",\"since\":\"16/12 10:00\"}]";
        for (String page : new String[] {"/api/overview", "/api/status", "/api/unit?id=A01"}) {
            String p = call("GET", page);
            assertTrue(p.contains(both), page + ": " + p);
        }
        String areas = call("GET", "/api/areas");
        assertTrue(areas.contains("\"danger\":\"smoke\",\"keepOut\":true"), areas);
        assertTrue(areas.contains("\"danger\":null,\"keepOut\":false"), areas);
        String layout = call("GET", "/api/layout");
        assertTrue(layout.contains("{\"a\":\"ARRIVALS-1\",\"b\":\"TRAIN\",\"capacity\":300,\"lift\":false,\"blocked\":true}"), layout);
        assertTrue(layout.contains("{\"a\":\"TRAIN\",\"b\":\"CURB-2\",\"capacity\":0,\"lift\":false,\"blocked\":false}"), layout);
    }

    @Test
    void aRouteLeadsAroundItOrSaysWhatIsInTheWay() throws Exception {
        assertTrue(call("GET", "/api/route", "from", "ARRIVALS-1", "to", "CURB-2").contains("[\"ARRIVALS-1\",\"TRAIN\",\"CURB-2\"]"));
        call("POST", "/api/blocked", "area", "TRAIN", "to", "ARRIVALS-1", "why", "door jammed");
        String around = call("GET", "/api/route", "from", "ARRIVALS-1", "to", "CURB-2");
        assertTrue(around.contains("\"found\":true") && around.contains("\"GATE-C\""), around);
        call("POST", "/api/blocked", "area", "GATE-B", "why", "smoke", "danger", "1");
        String none = call("GET", "/api/route", "from", "ARRIVALS-1", "to", "CURB-2");
        assertEquals(
                "{\"found\":false,\"walkMinutes\":-1,\"why\":\"ARRIVALS-1 - TRAIN (door jammed)\",\"path\":[]}", none);
    }

    @Test
    void whoIsFreeIsOfferedWithTheNearestFirstAndTheWayAroundTheFire() throws Exception {
        m.moveUnit("A03", "CURB-1", null); // the medic stands in it otherwise
        call("POST", "/api/alarm", "area", "DUTYFREE-1", "text", "Fire");
        signIn("omar");
        call("POST", "/api/proposal", "decision", "start");
        call("POST", "/api/incidents", "category", "INFO", "area", "DUTYFREE-1", "details", "water");
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertNull(i.unitId);
        String d = call("GET", "/api/incident", "id", String.valueOf(i.id));
        assertTrue(d.contains("\"free\":[{\"id\":\"A05\",\"name\":\"Gate Host A\",\"area\":\"GATE-A\",\"min\":4},"), d);
        call("POST", "/api/blocked", "area", "GATE-A", "to", "DUTYFREE-1", "why", "x");
        call("POST", "/api/blocked", "area", "GATE-A", "to", "GATE-B", "why", "x");
        d = call("GET", "/api/incident", "id", String.valueOf(i.id));
        assertTrue(d.contains("{\"id\":\"A05\",\"name\":\"Gate Host A\",\"area\":\"GATE-A\",\"min\":-1}]"), "no way there, so it is the last: " + d);
    }

    @Test
    void theSimpleConsoleChoosesNothingByItself() throws Exception {
        String page = call("GET", "/classic");
        for (String list : new String[] {"name='area' required", "id='sosArea'", "id='blArea'"})
            assertTrue(page.contains("<select " + list + "><option value=''>Choose the place</option>"), list);
        assertTrue(page.contains("<select name='category' required><option value=''>Choose what it is</option>"));
        assertTrue(page.contains("<select id='zone'><option value=''>Choose the area or sector</option>"));
    }
}

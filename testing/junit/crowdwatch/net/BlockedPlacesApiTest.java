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
        assertTrue(call("GET", "/api/unit", "id", unit).contains("\"stop\":null,\"go\":\"\",\"warning\":\"\""));
        assertTrue(call("GET", "/api/incident", "id", "1001").contains("\"stopped\":null"));
        m.alarm("GATE-B", "Fire");
        assertTrue(m.evacuate(m.fireZoneOf("GATE-B"), "Omar").ok);
        String phone = call("GET", "/api/unit", "id", unit);
        assertTrue(
                phone.replaceAll("\"sign\":\"[^\"]+\",", "").contains("\"acknowledged\":false,\"route\":\"\",\"stop\":\"GATE-B is being evacuated (Fire)\","
                        + "\"go\":\"\",\"warning\":\"WARNING, Fire at GATE-B: do not put yourself at risk.\""),
                "no way in is shown: " + phone);
        for (String path : new String[] {"/api/incidents", "/api/incident?id=1001"})
            assertTrue(call("GET", path).contains("\"stopped\":\"GATE-B is being evacuated (Fire)\""), path);
        String late = call("POST", "/api/ack", "unit", unit, "read", "1a2b3c");
        assertTrue(late.contains("\"ok\":false") && late.contains("NOT ACKNOWLEDGED: there is a newer order."), late);
        assertNull(i.acknowledged);
        String sign = phone.replaceAll("(?s).*\"sign\":\"([^\"]+)\".*", "$1");
        assertTrue(call("POST", "/api/ack", "unit", unit, "read", sign).contains(unit + " acknowledged I1001."), sign);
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
        assertTrue(phone.contains("\"stop\":null,\"go\":\"GO IN:\",\"warning\":\"WARNING, Fire at GATE-B"), phone);
        assertFalse(phone.contains("\"route\":\"\""), phone);
        assertTrue(call("POST", "/api/stopped", "id", "1001").contains("No unit waits before the area of I1001."));
    }

    @Test
    void whoeverStandsInADangerousPlaceReadsItAndWhoCallsByRadioIsNotSentToThemselves() throws Exception {
        String at = m.findUnit("A05").area.id;
        assertTrue(call("GET", "/api/unit", "id", "A05").contains("\"order\":null,\"leave\":null,"));
        String marked = call("POST", "/api/blocked", "area", at, "why", "smoke", "danger", "1");
        assertTrue(marked.matches("(?s).*A05[^.]* told to get out and to take everybody along\\..*"), marked);
        String phone = call("GET", "/api/unit", "id", "A05");
        assertTrue(phone.contains("\"leave\":\"GET OUT of " + at + " and take everybody with you: "), phone);
        String overview = call("GET", "/api/overview");
        assertTrue(overview.matches("(?s).*\"inside\":\"[^\"]*A05.*"), overview);
        assertTrue(m.unblock(at, null, "Omar").ok); // over this way only an officer can do it
        // the officer types in what A05 has said by radio, and then only says who it was
        String sos = call("POST", "/api/sos", "unit", "A05", "radio", "1", "text", "stuck in the lift");
        assertTrue(sos.contains("I1001 SOS at " + at + ": assigned to ") && !sos.contains("assigned to A05"), sos);
        String i = call("GET", "/api/incident", "id", "1001");
        assertTrue(i.contains("\"askCaller\":false,\"caller\":\"A05\""), i);
        call("POST", "/api/resolve", "id", "1001", "note", "over");
        sos = call("POST", "/api/sos", "area", at, "text", "help");
        String nearest = m.findIncident(1002).unitId;
        assertEquals(at, m.findUnit(nearest).area.id);
        assertTrue(sos.contains(nearest + " is there already: if it called for help itself, say so in I1002."), sos);
        assertTrue(call("GET", "/api/incident", "id", "1002").contains("\"askCaller\":true,\"caller\":null"));
        String mine = token;
        token = "scout"; // the key of the phones
        assertTrue(call("POST", "/api/sos/caller", "id", "1002", "unit", nearest).contains("\"ok\":false"), "that is for the control room");
        token = mine;
        String said = call("POST", "/api/sos/caller", "id", "1002", "unit", nearest);
        assertTrue(said.contains(nearest + " itself called for I1002: assigned to "), said);
        assertNotEquals(nearest, m.findIncident(1002).unitId);
        // what somebody waits for in front of the fire is not "on scene"
        call("POST", "/api/incidents", "category", "LOST_PERSON", "area", "GATE-B", "details", "girl, 7");
        String unit = m.findIncident(1003).unitId;
        m.block("GATE-B", null, "smoke", true, "Omar");
        assertTrue(call("POST", "/api/onscene", "id", "1003").contains("NOT DONE: " + unit + " was told to stop before GATE-B."));
        assertTrue(call("POST", "/api/onscene", "id", "1003", "inside", "1").contains("\"ok\":true"));
    }

    /** A second fire is reported while an officer reads the question whether the first is over. */
    @Test
    void anAnswerCountsOnlyForWhatWasOnThePage() throws Exception {
        call("POST", "/api/incidents", "category", "LOST_PERSON", "area", "GATE-B", "details", "girl, 7");
        m.alarm("GATE-B", "Fire");
        assertTrue(m.evacuate("GATE-B", "Omar").ok);
        signIn("omar");
        String page = call("GET", "/api/overview"), seen = page.replaceAll("(?s).*\"dangerState\":\"([^\"]+)\".*", "$1");
        assertTrue(seen.matches("[0-9a-f]{1,8}"), page);
        assertTrue(call("GET", "/api/status").contains("\"dangerState\":\"" + seen + "\""));
        String unit = m.findIncident(1001).unitId, goesIn = unit + " goes on into GATE-B at once.";
        assertTrue(page.matches("(?s).*\"ifOpened\":\"[^\"]*" + goesIn + ".*"), page);
        assertTrue(page.matches("(?s).*\"ifDismissed\":\"From then on [^\"]*" + goesIn + ".*"), page);
        m.alarm("TRAIN", "Smoke");
        String no = "{\"ok\":false,\"message\":\"NOT DONE: something has changed since you were asked. Look at it, then decide again.\"}";
        String zone = m.proposals().getFirst()[0];
        assertEquals(no, call("POST", "/api/evacuate/end", "seen", seen));
        assertEquals(no, call("POST", "/api/proposal", "decision", "dismiss", "zone", zone, "seen", seen));
        assertEquals(no, call("POST", "/api/blocked/end", "area", "GATE-B", "seen", seen));
        assertEquals(no, call("POST", "/api/stopped", "id", "1001", "decision", "go", "seen", "GATE-B is not safe (Dust)"));
        assertEquals(no, call("POST", "/api/stopped", "id", "4711", "decision", "go", "seen", "GATE-B is not safe (Dust)"));
        assertEquals("GATE-B", m.evacuationZone());
        assertEquals(2, m.dangers().size());
        assertNotNull(m.stopped(m.findIncident(1001)));
        // whoever has seen it decides
        String why = m.stopped(m.findIncident(1001));
        assertTrue(call("POST", "/api/stopped", "id", "1001", "decision", "go", "seen", why).contains("\"ok\":true"));
        for (String[] what : new String[][] {
            {"/api/proposal", "decision", "dismiss", "zone", zone}, {"/api/blocked/end", "area", "TRAIN"}, {"/api/evacuate/end"}
        }) {
            String[] with = java.util.Arrays.copyOf(what, what.length + 2);
            with[what.length] = "seen";
            with[what.length + 1] = m.dangerState();
            String answer = call("POST", what[0], java.util.Arrays.copyOfRange(with, 1, with.length));
            assertTrue(answer.contains("\"ok\":true"), what[0] + ": " + answer);
        }
        assertNull(m.evacuationZone());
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
            // only a console can open them again, and sees who is still there
            String mine = page.contains("unit")
                    ? both
                    : both.replace("\"16/12 10:00\"},", "\"16/12 10:00\",\"ifOpened\":\"\",\"inside\":\"A07\"},")
                            .replace("\"16/12 10:00\"}]", "\"16/12 10:00\",\"ifOpened\":\"\",\"inside\":\"\"}]");
            assertTrue(p.contains(mine), page + ": " + p);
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

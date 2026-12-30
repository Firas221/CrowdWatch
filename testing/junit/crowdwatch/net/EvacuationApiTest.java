package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Several alarms, several zones: what the consoles send and get over HTTP. */
class EvacuationApiTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    ApiServer api;
    int port;

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        api = new ApiServer(m, "control");
        port = api.start(0);
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private String call(String method, String pathAndQuery) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Api-Key", "control")
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return HttpClient.newHttpClient().send(r, HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test
    void everyProposalIsListedAndDecidedByItsZone() throws Exception {
        call("POST", "/api/alarm?area=GATE-A&text=Smoke");
        call("POST", "/api/alarm?area=CHECKIN-1&text=Smoke");
        String first = m.proposals().getFirst()[0], second = m.proposals().get(1)[0];
        for (String page : new String[] {"/api/overview", "/api/status"}) {
            String o = call("GET", page);
            assertTrue(o.contains("\"proposals\":[{\"zone\":\"" + first + "\",\"reason\":\"Smoke at GATE-A\""), o);
            assertTrue(o.contains("{\"zone\":\"" + second + "\",\"reason\":\"Smoke at CHECKIN-1\""), o);
        }
        assertTrue(call("GET", "/api/overview").contains("\"proposal\":{\"zone\":\"" + first + "\""), "the oldest");
        String which = call("POST", "/api/proposal?decision=start&officer=Omar");
        assertTrue(which.contains("say which zone"), which);
        assertNull(m.evacuationZone(), "nothing is started by guessing");
        call("POST", "/api/proposal?decision=start&officer=Omar&zone=" + url(second));
        assertEquals(second, m.evacuationZone());
        call("POST", "/api/proposal?decision=dismiss&officer=Omar&zone=" + url(first));
        assertTrue(m.proposals().isEmpty());
    }

    @Test
    void whoeverStartsItCanSayWhereTheDangerIs() throws Exception {
        assertTrue(call("POST", "/api/evacuate?zone=GATE-A&officer=Omar").contains("NOBODY HAS SAID WHERE THE DANGER IS"));
        call("POST", "/api/evacuate/end?officer=Omar");
        String said = call("POST", "/api/evacuate?zone=GATE-A&danger=DUTYFREE-1&officer=Omar");
        assertTrue(said.contains("Evacuation of GATE-A started") && !said.contains("NOBODY HAS SAID"), said);
        assertTrue(call("GET", "/api/overview").contains("\"dangers\":[{\"area\":\"DUTYFREE-1\""));
    }

    // the order stood among old messages at the end of the page on the unit's phone
    @Test
    void aPhoneKeepsShowingWhatItsUnitHasToDoInTheEvacuation() throws Exception {
        m.findUnit("A03").area = m.findArea("GATE-A");
        m.setUnitStatus("A05", crowdwatch.model.Enums.UnitStatus.OFF_DUTY);
        assertTrue(call("GET", "/api/unit?id=A03").contains("\"order\":null"));
        call("POST", "/api/evacuate?zone=GATE-A&officer=Omar");
        String inside = call("GET", "/api/unit?id=A03"), outside = call("GET", "/api/unit?id=A06");
        assertTrue(inside.contains("\"order\":\"EVACUATE GATE-A: guide everyone from GATE-A to exit "), inside);
        assertTrue(outside.contains("\"order\":\"EVACUATION of GATE-A in progress: keep exits "), outside);
        assertTrue(call("GET", "/api/unit?id=A05").contains("\"order\":null"), "off duty");
        call("POST", "/api/evacuate/end?officer=Omar");
        assertTrue(call("GET", "/api/unit?id=A03").contains("\"order\":null"));
    }

    // a phone keeps the page, to open it without a connection: every file it wants must be there, without a key
    @Test
    void theFilesOfThePhonePageCanBeKeptOnThePhone() throws Exception {
        String worker = open("/scout-offline.js");
        java.util.regex.Matcher files = java.util.regex.Pattern.compile("'(/[^']*)'")
                .matcher(worker.substring(worker.indexOf("FILES = ["), worker.indexOf("];")));
        int n = 0;
        while (files.find()) {
            n++;
            assertFalse(open(files.group(1)).isBlank(), files.group(1));
        }
        java.util.regex.Matcher used = java.util.regex.Pattern.compile("src='(/[^']*)'").matcher(open("/scout"));
        while (used.find()) assertTrue(worker.contains("'" + used.group(1) + "'"), used.group(1) + " is not kept");
        assertEquals(5, n);
    }

    private String open(String path) throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), path);
        return r.body();
    }

    @Test
    void anEvacuationIsPreviewedExtendedAndEndedZoneByZone() throws Exception {
        call("POST", "/api/evacuate?zone=GATE-A&officer=Omar");
        String live = call("GET", "/api/evacuation"), preview = call("GET", "/api/evacuation?zone=GATE-C");
        assertTrue(live.contains("\"preview\":false") && live.contains("\"zone\":\"GATE-A\""), live);
        assertTrue(preview.contains("\"preview\":true") && preview.contains("\"zone\":\"GATE-C\""), preview);
        assertTrue(preview.contains("\"active\":\"GATE-A\""), preview);
        assertEquals(live, call("GET", "/api/evacuation"), "a preview changes nothing");

        assertTrue(call("POST", "/api/evacuate?zone=GATE-C&officer=Omar").contains("Evacuation extended to GATE-C"));
        String o = call("GET", "/api/overview");
        assertTrue(o.contains("\"evacuation\":\"GATE-A + GATE-C\""), o);
        assertTrue(o.contains("\"evacuations\":[{\"zone\":\"GATE-A\",\"by\":\"Omar\""), o);
        assertTrue(call("POST", "/api/evacuate/end?zone=GATE-A&officer=Omar").contains("The evacuation of GATE-C goes on."));
        assertEquals("GATE-C", m.evacuationZone());
        assertTrue(call("POST", "/api/evacuate/end?officer=Omar").contains("Evacuation of GATE-C ended."));
        assertNull(m.evacuationZone());
    }

    private static String url(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }
}

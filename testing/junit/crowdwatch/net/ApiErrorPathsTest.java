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

/**
 * The API over HTTP on its rarer paths: bad input on the less used endpoints, refusals, the health check's
 * failure, and the classic page's redirect. Every bad request gets a clear answer and changes nothing.
 */
class ApiErrorPathsTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    ApiServer api;
    int port;
    final HttpClient http = HttpClient.newHttpClient(); // follows no redirects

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

    private HttpResponse<String> call(String method, String pathAndQuery) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
                .header("X-Api-Key", "control")
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return http.send(r, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String pathAndQuery) throws Exception {
        return call("POST", pathAndQuery);
    }

    private static void refused(int code, String says, HttpResponse<String> r) {
        assertEquals(code, r.statusCode(), r.body());
        assertTrue(r.body().contains(says), r.body());
    }

    // ---------------------------------------------------------------- bad numbers and names

    @Test
    void aCountThatIsNotANumberIsABadRequestAndChangesNothing() throws Exception {
        int before = m.findArea("GATE-A").occupancy;
        refused(400, "not a number: lots", post("/api/occupancy?area=GATE-A&count=lots"));
        refused(400, "not a number: 1.5", post("/api/occupancy?area=GATE-A&delta=1.5"));
        assertEquals(before, m.findArea("GATE-A").occupancy);
    }

    @Test
    void anUnknownSourceIsABadRequest() throws Exception {
        refused(
                400,
                "unknown source GUESS (one of [SENSOR, STAFF, OFFICIAL, SIMULATION, IMPORT])",
                post("/api/occupancy?area=GATE-A&count=10&source=GUESS"));
    }

    @Test
    void aDeltaMovesTheCountUpOrDown() throws Exception {
        int before = m.findArea("GATE-A").occupancy;
        assertEquals(200, post("/api/occupancy?area=GATE-A&delta=12").statusCode());
        assertEquals(before + 12, m.findArea("GATE-A").occupancy);
    }

    @Test
    void movingPeopleNeedsKnownAreasAndANumber() throws Exception {
        refused(422, "message", post("/api/move?from=GATE-A&to=NOWHERE&count=5"));
        refused(400, "not a number: five", post("/api/move?from=GATE-A&to=GATE-B&count=five"));
        refused(400, "missing number", post("/api/move?from=GATE-A&to=GATE-B"));
    }

    @Test
    void theRarelyUsedDecisionsRefuseWhatDoesNotExist() throws Exception {
        refused(422, "message", post("/api/resolve?id=99999"));
        refused(422, "message", post("/api/review?id=99999&officer=Omar"));
        refused(422, "message", post("/api/found?id=99999&area=GATE-A"));
        refused(422, "message", post("/api/announcement?id=99999&decision=approve&officer=Omar"));
        refused(400, "not a number: first", post("/api/announcement?id=first&decision=approve"));
        refused(422, "message", post("/api/proposal?decision=start&officer=Omar"));
        refused(422, "message", post("/api/alarm?area=NOWHERE&text=smoke"));
        refused(422, "message", post("/api/foundperson?area=NOWHERE&details=child"));
    }

    @Test
    void messagesToEveryoneNeedText() throws Exception {
        refused(422, "message", post("/api/broadcast?officer=Omar"));
        refused(422, "message", post("/api/announce?officer=Omar"));
    }

    @Test
    void theCountCheckResetNeedsAnOfficer() throws Exception {
        refused(422, "message", post("/api/countcheck/reset"));
    }

    @Test
    void automaticDispatchIsSwitchedOnlyByAnOfficerWhoChecksIn() throws Exception {
        refused(422, "message", post("/api/automation?on=1"));
        assertFalse(m.automation());
        HttpResponse<String> on = post("/api/automation?on=1&officer=Omar%20Haddad");
        assertEquals(200, on.statusCode(), on.body());
        assertTrue(on.body().contains("switched ON by Omar Haddad"), on.body());
        assertTrue(m.automation());
        assertEquals(200, post("/api/automation?on=0&officer=Omar%20Haddad").statusCode());
        assertFalse(m.automation());
    }

    // ---------------------------------------------------------------- unknown and missing things

    @Test
    void anUnknownEndpointIsNotFound() throws Exception {
        refused(404, "unknown endpoint GET /api/nothing-here", call("GET", "/api/nothing-here"));
        refused(404, "unknown endpoint", call("DELETE", "/api/areas"));
    }

    @Test
    void withoutPersonalLoginsTheAccountEndpointsAreNotThere() throws Exception {
        refused(404, "personal logins are not switched on", call("GET", "/api/users"));
        refused(404, "personal logins are not switched on", call("GET", "/api/audit"));
        refused(404, "personal logins are not switched on", post("/api/devices?unit=A01"));
    }

    @Test
    void signingOutWithoutPersonalLoginsIsHarmless() throws Exception {
        HttpResponse<String> r = post("/api/logout");
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("signed out"));
    }

    @Test
    void aVenueWithoutAMapDrawingSaysSo() throws Exception {
        m.loadVenue(VenueProfile.parse("""
                venue: Plain
                code: plain
                area: HALL | Hall | Ground | HALL | 200
                area: SAFE | Cash office | Ground | HALL | 5 | restricted
                category: MED | Medical | CRITICAL | first-aid
                """), false);
        refused(404, "this venue has no map drawing", call("GET", "/api/map"));
        assertEquals(
                "{\"map\":false,\"places\":[\"HALL\"],\"staffOnly\":[\"SAFE\"],\"links\":[]}",
                call("GET", "/api/layout").body(),
                "a phone asks where its scout is, also without a drawing");
    }

    // ---------------------------------------------------------------- the classic page and the health check

    @Test
    void aClassicFormIsSentBackWithTheResultInTheAddress() throws Exception {
        HttpResponse<String> r = post("/api/resolve?id=99999&back=1");
        assertEquals(303, r.statusCode());
        String to = r.headers().firstValue("Location").orElseThrow();
        assertTrue(to.startsWith("/classic?msg=REFUSED%3A+"), to);

        r = post("/api/checkin?officer=Omar&back=1");
        assertEquals(303, r.statusCode());
        assertTrue(r.headers().firstValue("Location").orElseThrow().startsWith("/classic?msg=OK%3A+"));
    }

    @Test
    void theHealthCheckFailsWhenSavingHasStoppedForFiveMinutes() throws Exception {
        m.noteSave(null);
        assertEquals(200, call("GET", "/health").statusCode());
        time = time.plusMinutes(7);
        HttpResponse<String> r = call("GET", "/health");
        assertEquals(503, r.statusCode(), r.body());
        assertTrue(r.body().contains("not saved for 7 min"), r.body());
    }
}

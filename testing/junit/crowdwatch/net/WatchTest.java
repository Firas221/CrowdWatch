package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A console that nobody has touched for half an hour is signed out, but it still learns that there is an SOS, and where; not
 * what was typed, and nothing else.
 */
class WatchTest {
    static final String PW = "correct-horse-battery";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Accounts acc;
    ApiServer api;
    int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        acc = new Accounts(dir.resolve("accounts.txt"));
        assertNull(acc.setUser("olga", Accounts.Role.OPERATOR, PW));
        assertNull(acc.setUser("nora", Accounts.Role.OPERATOR, PW));
        api = new ApiServer(m, "control", "scout", 0);
        api.setAccounts(acc);
        port = api.start(0);
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private HttpResponse<String> call(String method, String path, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        for (int k = 0; k < headers.length; k += 2) b.header(headers[k], headers[k + 1]);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> with(String token, String method, String path) throws Exception {
        return call(method, path, "Authorization", "Bearer " + token);
    }

    private String signIn(String user) throws Exception {
        String r = call("POST", "/api/login?user=" + user + "&password=" + PW).body();
        return r.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void aConsoleNobodyTouchedStillHearsOfAnSosButOpensNothingElse() throws Exception {
        String token = signIn("olga");
        time = time.plusMinutes(Accounts.IDLE_MINUTES);
        m.sos("GATE-B", null, "Omar Khan has a knife");
        assertEquals(401, with(token, "GET", "/api/overview").statusCode(), "signed out");
        HttpResponse<String> r = with(token, "GET", "/api/watch");
        assertEquals(200, r.statusCode());
        assertTrue(
                r.body().contains("\"open\":[{\"kind\":\"SOS\",\"where\":\"GATE-B - Gates B1-B6\",\"since\":\"16/12 10:30\"}]"),
                r.body());
        assertTrue(r.body().contains("\"alerts\":[{\"time\":\"2026-12-16T10:30\",\"kind\":\"SOS\",\"ref\":\"I1001\"}"), r.body());
        assertFalse(r.body().contains("Omar") || r.body().contains("knife"), r.body());
        for (String path : new String[] {"/api/alerts", "/api/incidents", "/api/units", "/api/audit", "/api/incident?id=1001"})
            assertEquals(401, with(token, "GET", path).statusCode(), path);
        assertEquals(401, with(token, "POST", "/api/resolve?id=1001").statusCode());
        assertFalse(call("GET", "/api/me", "Authorization", "Bearer " + token).body().contains("\"signedIn\":true"));
    }

    @Test
    void alarmsAndEvacuationsAreNamedWithoutWhatWasTyped() throws Exception {
        String token = signIn("olga");
        time = time.plusMinutes(Accounts.IDLE_MINUTES);
        assertEquals(401, with(token, "GET", "/api/areas").statusCode());
        m.alarm("DUTYFREE-1", "fire, says Mr Haddad");
        String w = with(token, "GET", "/api/watch").body();
        assertTrue(w.contains("{\"kind\":\"PROPOSAL\",\"where\":\"T1 Airside\",\"since\":\"16/12 10:30\"}"), w);
        assertTrue(w.contains("\"kind\":\"ALARM\""), w);
        m.decideProposal(true, "Officer Amal", null);
        w = with(token, "GET", "/api/watch").body();
        assertTrue(w.contains("{\"kind\":\"EVACUATION\",\"where\":\"T1 Airside\",\"since\":\"16/12 10:30\"}"), w);
        assertFalse(w.contains("Haddad") || w.contains("Amal"), w);
    }

    @Test
    void lookingDoesNotOpenTheSessionAgainAndItEndsAtLast() throws Exception {
        String token = signIn("olga");
        for (int k = 0; k < 4; k++) {
            time = time.plusMinutes(20);
            assertEquals(200, with(token, "GET", "/api/watch").statusCode());
        }
        assertEquals(401, with(token, "GET", "/api/areas").statusCode(), "to look is not to use it");
        assertEquals(200, with(token, "GET", "/api/watch").statusCode());
        time = time.plusHours(Accounts.SESSION_HOURS);
        assertEquals(401, with(token, "GET", "/api/watch").statusCode());
    }

    @Test
    void signingOutOrBeingSwitchedOffEndsItAtOnce() throws Exception {
        String one = signIn("olga"), two = signIn("olga");
        with(one, "POST", "/api/logout");
        assertEquals(401, with(one, "GET", "/api/watch").statusCode());
        time = time.plusMinutes(Accounts.IDLE_MINUTES);
        assertEquals(401, with(two, "GET", "/api/areas").statusCode());
        assertEquals(200, with(two, "GET", "/api/watch").statusCode());
        assertNull(acc.setActive("olga", false));
        assertEquals(401, with(two, "GET", "/api/watch").statusCode());
    }

    @Test
    void aRestartOfTheServerDoesNotOpenALockedSession() throws Exception {
        String token = signIn("olga"), used = signIn("nora");
        time = time.plusMinutes(Accounts.IDLE_MINUTES - 1);
        assertEquals(200, with(used, "GET", "/api/areas").statusCode());
        time = time.plusMinutes(1);
        assertEquals(401, with(token, "GET", "/api/areas").statusCode());
        assertTrue(Files.readString(dir.resolve("accounts.txt")).contains("\nlocked|"));
        Accounts again = new Accounts(dir.resolve("accounts.txt"));
        assertNull(again.session(token, time), "it was signed out before");
        assertEquals("olga", again.watcher(token, time));
        assertEquals("nora", again.session(used, time).name);
        assertNull(again.watcher("something else", time));
        assertNull(again.watcher(null, time));
    }

    @Test
    void theSimpleConsoleWatchesWithItsCookie() throws Exception {
        HttpResponse<String> in = call("POST", "/classic/login?user=olga&password=" + PW);
        String cookie = in.headers().firstValue("Set-Cookie").orElse("").split(";")[0];
        assertTrue(cookie.startsWith("cw_session="), in.toString());
        time = time.plusMinutes(Accounts.IDLE_MINUTES);
        m.sos("GATE-A", null, "");
        assertEquals(401, call("GET", "/api/areas", "Cookie", cookie).statusCode());
        assertTrue(call("GET", "/api/watch", "Cookie", cookie).body().contains("GATE-A"));
    }

    @Test
    void nobodyElseMayLook() throws Exception {
        assertEquals(401, call("GET", "/api/watch").statusCode());
        assertEquals(401, call("GET", "/api/watch", "Authorization", "Bearer nonsense").statusCode());
        assertEquals(403, call("GET", "/api/watch", "X-Api-Key", "scout").statusCode(), "a scout's phone has its own page");
        assertEquals(200, call("GET", "/api/watch", "X-Api-Key", "control").statusCode());
    }
}

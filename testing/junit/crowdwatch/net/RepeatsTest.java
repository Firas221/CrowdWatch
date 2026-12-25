package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Incident;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A phone with a bad connection sends an SOS again until it has an answer; it is raised once all the same. */
class RepeatsTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final CrowdMonitor m = new CrowdMonitor(() -> LocalDateTime.of(2026, 12, 16, 10, 0));
    private ApiServer api;
    private int port;

    @BeforeEach
    void start() throws Exception {
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        api = new ApiServer(m, null, null, 0);
        port = api.start(0);
    }

    @AfterEach
    void stop() {
        api.stop();
    }

    private HttpRequest request(String path, String form) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
    }

    private HttpResponse<String> post(String path, String form) throws Exception {
        return http.send(request(path, form), HttpResponse.BodyHandlers.ofString());
    }

    private int calls() {
        int n = 0;
        for (Incident i : m.incidentTree().inOrder()) if (i.category.code.equals("SOS")) n++;
        return n;
    }

    @Test
    void theSameChangeSentAgainGetsTheSameAnswerAndIsMadeOnce() throws Exception {
        HttpResponse<String> first = post("/api/sos", "area=GATE-A&text=fight&once=0123456789abcdef");
        assertEquals(200, first.statusCode(), first.body());
        HttpResponse<String> again = post("/api/sos", "area=GATE-A&text=fight&once=0123456789abcdef");
        assertEquals(first.body(), again.body());
        assertEquals(1, calls());
        post("/api/sos", "area=GATE-A&text=fight&once=0123456789abcdee");
        post("/api/sos", "area=GATE-A&text=fight");
        post("/api/sos", "area=GATE-A&text=fight");
        assertEquals(4, calls(), "another number, or none, is another call");

        // extras (a message) and a refusal as well
        for (int k = 0; k < 3; k++) assertEquals(200, post("/api/message", "unit=A01&text=hello&once=abcdefgh-1").statusCode());
        assertEquals(1, m.records.allMessages().size());
        for (int k = 0; k < 2; k++) assertEquals(422, post("/api/sos", "area=NOWHERE&once=abcdefgh-2").statusCode());
    }

    @Test
    void manyAtTheSameMomentAreOne() throws Exception {
        List<CompletableFuture<HttpResponse<String>>> all = new ArrayList<>();
        for (int k = 0; k < 20; k++)
            all.add(http.sendAsync(request("/api/sos", "area=GATE-A&once=at-the-same-moment"), HttpResponse.BodyHandlers.ofString()));
        String answer = all.get(0).get(20, TimeUnit.SECONDS).body();
        for (CompletableFuture<HttpResponse<String>> r : all) assertEquals(answer, r.get(20, TimeUnit.SECONDS).body());
        assertEquals(1, calls());
    }

    @Test
    void aMistakeIsNotRemembered() throws Exception {
        assertEquals(400, post("/api/occupancy", "area=GATE-A&count=many&once=with-a-mistake").statusCode());
        assertEquals(200, post("/api/occupancy", "area=GATE-A&count=12&once=with-a-mistake").statusCode());
        assertEquals(12, m.findArea("GATE-A").occupancy);
    }

    @Test
    void whoComesSecondWaitsForTheFirst() throws Exception {
        Repeats r = new Repeats();
        assertNull(r.begin("a"));
        CompletableFuture<Repeats.Reply> second = CompletableFuture.supplyAsync(() -> r.begin("a"));
        Thread.sleep(100);
        assertFalse(second.isDone());
        Repeats.Reply done = new Repeats.Reply(200, "text/plain", new byte[] {'x'});
        r.end("a", done);
        assertSame(done, second.get(5, TimeUnit.SECONDS));
        r.end("a", null);
        assertSame(done, r.begin("a"), "answered is answered");

        assertNull(r.begin("b"));
        CompletableFuture<Repeats.Reply> next = CompletableFuture.supplyAsync(() -> r.begin("b"));
        r.end("b", null); // a fault: the second one makes the change
        assertNull(next.get(5, TimeUnit.SECONDS));

        for (int k = 0; k < Repeats.KEPT; k++) r.end("many " + k, r.begin("many " + k));
        assertNull(r.begin("a"), "forgotten after many others");
    }
}

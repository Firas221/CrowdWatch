package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * If one of a page's own files never came, the page looked as always, and nothing that was pressed did anything. A script in the
 * page itself notices that. It is the only one that may stand there.
 */
class WatchedPageTest {
    private ApiServer api;
    private String url;

    @BeforeEach
    void open() throws Exception {
        CrowdMonitor m = new CrowdMonitor(java.time.LocalDateTime::now);
        m.loadVenue(VenueProfile.parse("venue: X\ncode: x\narea: A | A | S | HALL | 100\ncategory: Q | Question | LOW"), true);
        api = new ApiServer(m, null);
        url = "http://localhost:" + api.start(0);
    }

    @AfterEach
    void close() {
        api.stop();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(URI.create(url + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @ParameterizedTest
    @CsvSource({"/, console.js", "/console, console.js", "/scout, scout.js", "/classic, classic.js", "/help, help.js"})
    void aPageWatchesOverItsLoading(String path, String script) throws Exception {
        HttpResponse<String> r = get(path);
        String page = r.body(), policy = r.headers().firstValue("Content-Security-Policy").orElse("");
        int from = page.indexOf("<script>"), to = page.indexOf("</script>", from);
        assertTrue(from > 0 && from < 300, "before anything that could keep it waiting: " + from);
        String own = page.substring(from + 8, to);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(own.getBytes(StandardCharsets.UTF_8));
        assertTrue(policy.contains("script-src 'self' 'sha256-" + Base64.getEncoder().encodeToString(hash) + "';"), policy);
        String rest = page.substring(0, from) + page.substring(to + 9);
        // the only one in the page itself; and what is read stands before every file
        Matcher files = Pattern.compile("<script[^>]*>").matcher(rest);
        int first = -1;
        String last = "";
        while (files.find()) {
            assertTrue(files.group().contains("src="), files.group());
            if (first < 0) first = files.start();
            last = files.group();
        }
        assertTrue(first > rest.indexOf("<body"), "a file in the head that hangs leaves the page white");
        assertTrue(rest.substring(rest.indexOf("<body"), first).length() > 500);
        // and the last one says that the page has begun
        assertTrue(last.contains("/" + script), last);
        assertTrue(own.contains("window.cwReady"));
        String end = get("/" + script).body().strip();
        assertTrue(end.lastIndexOf("window.cwReady") > end.length() - 160, end.substring(end.length() - 160));
    }
}

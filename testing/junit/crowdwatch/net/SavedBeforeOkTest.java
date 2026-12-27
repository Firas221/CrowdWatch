package crowdwatch.net;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.VenueProfile;
import crowdwatch.db.Autosave;
import crowdwatch.db.Database;
import crowdwatch.model.Incident;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * "OK" means that it is saved: a server that was cut off right after its answer, as in a power cut, knows everything it
 * said OK to, and a phone that never got the answer and sends its SOS again does not raise a second one.
 */
class SavedBeforeOkTest {
    static final String CONTROL = "a-long-control-key";

    @TempDir Path dir;
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    Database db;
    Autosave saver;
    ApiServer api;
    int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        db = new Database(dir.resolve("airport").toString());
        db.save(m);
        serve();
    }

    // nothing is saved by the clock here: only what a request waits for
    private void serve() throws Exception {
        saver = new Autosave(m, () -> db, 3600, 0, why -> {}).start();
        api = new ApiServer(m, CONTROL, "the-scouts-key", 0);
        api.setDatabase(db);
        api.setSaver(saver);
        api.setDataFolder(dir);
        port = api.start(0);
    }

    /** The server is cut off: nothing is saved any more, and the next one has only what is in the database. */
    private void cutOffAndStartAgain() throws Exception {
        api.stop();
        saver.stop(10);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        serve();
    }

    @AfterEach
    void stop() {
        api.stop();
        saver.stop(10);
        db.close();
    }

    private HttpResponse<String> post(String path, String key, String form) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        if (key != null) b.header("X-Api-Key", key);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int open(String details) {
        int n = 0;
        for (Incident i : m.incidentTree().inOrder()) if (i.details.contains(details)) n++;
        return n;
    }

    @Test
    void whatWasAnsweredIsThereAfterThePowerWentOff() throws Exception {
        assertEquals(200, post("/api/sos", "the-scouts-key", "unit=A03&area=GATE-A&text=a+man+fell").statusCode());
        assertEquals(200, post("/api/message", "the-scouts-key", "unit=A03&text=the+lift+is+stuck").statusCode());
        assertEquals(200, post("/api/public/report", null, "kind=medical&area=GATE-A&details=my+father+fainted").statusCode());
        assertEquals(200, post("/api/checkin", CONTROL, "officer=Khalid").statusCode());
        assertEquals(200, post("/api/evacuate", CONTROL, "zone=GATE-B&officer=Khalid").statusCode());
        cutOffAndStartAgain();
        assertEquals(1, open("a man fell"));
        assertEquals(1, open("my father fainted"));
        assertEquals("the lift is stuck", m.records.allMessages().getFirst().text);
        assertEquals("Khalid", m.officer());
        assertEquals("GATE-B", m.evacuationZone());
    }

    @Test
    void aPhoneThatNeverGotTheAnswerDoesNotCallTwice() throws Exception {
        String sos = "unit=A03&area=GATE-A&text=a+man+fell&once=0123456789abcdef",
                report = "kind=medical&area=GATE-A&details=my+father+fainted&once=0123456789abcdef",
                message = "unit=A03&text=the+lift+is+stuck&once=0123456789abcdef";
        post("/api/sos", "the-scouts-key", sos);
        post("/api/public/report", null, report);
        post("/api/message", "the-scouts-key", message);
        cutOffAndStartAgain();
        for (int k = 0; k < 2; k++) {
            HttpResponse<String> again = post("/api/sos", "the-scouts-key", sos);
            assertEquals(200, again.statusCode());
            assertEquals("{\"ok\":true,\"message\":\"" + ApiServer.MADE_BEFORE + "\"}", again.body());
            assertEquals(200, post("/api/public/report", null, report).statusCode());
            assertEquals(200, post("/api/message", "the-scouts-key", message).statusCode());
        }
        assertEquals(1, open("a man fell"));
        assertEquals(1, open("my father fainted"));
        assertEquals(1, m.records.allMessages().size());
        // another press is another call, and a refusal is not "done"
        assertEquals(200, post("/api/sos", "the-scouts-key", sos.replace("cdef", "cdee")).statusCode());
        assertEquals(2, open("a man fell"));
        assertEquals(422, post("/api/sos", CONTROL, "area=NOWHERE&once=not-a-place-1").statusCode());
        cutOffAndStartAgain();
        assertEquals(422, post("/api/sos", CONTROL, "area=NOWHERE&once=not-a-place-1").statusCode());
    }

    // help must not wait for a disk that hangs, and a sensor never waits
    @Test
    void aDiskThatHangsHoldsUpNobodyForLong() throws Exception {
        CountDownLatch hangs = new CountDownLatch(1), held = new CountDownLatch(1);
        Thread disk = new Thread(() -> {
            synchronized (db) { // every save needs this lock
                held.countDown();
                try {
                    hangs.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        disk.start();
        held.await();
        try {
            long t0 = System.nanoTime();
            for (int k = 0; k < 20; k++)
                assertEquals(200, post("/api/occupancy", CONTROL, "area=GATE-A&count=" + (100 + k)).statusCode());
            long sensor = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(sensor < ApiServer.SAVE_WAIT, "20 counts took " + sensor + " ms");
            t0 = System.nanoTime();
            assertEquals(200, post("/api/sos", CONTROL, "area=GATE-A&text=one").statusCode());
            long first = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(first >= ApiServer.SAVE_WAIT && first < ApiServer.SAVE_WAIT + 3000, "the first waited " + first + " ms");
            t0 = System.nanoTime();
            for (int k = 0; k < 10; k++) assertEquals(200, post("/api/sos", CONTROL, "area=GATE-A&text=more").statusCode());
            long others = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(others < ApiServer.SAVE_WAIT, "ten others waited " + others + " ms together");
        } finally {
            hangs.countDown();
            disk.join();
        }
        for (int k = 0; k < 400 && !saver.upToDate(); k++) Thread.sleep(25);
        assertTrue(saver.upToDate(), "what nobody waited for is saved as soon as the disk goes on");
        assertEquals(200, post("/api/sos", CONTROL, "area=GATE-A&text=last").statusCode());
        cutOffAndStartAgain();
        assertEquals(1, open("last"));
        assertEquals(10, open("more"), "and those before it are saved as well");
    }
}

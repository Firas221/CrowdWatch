package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Getting messages out: unit messages and announcements to the delivery channels, the event thread they run on,
 * the console radio relay, urgent alerts to the duty officer's phone, and the 15-second watchdog.
 */
class DeliveryTest {
    static final String VENUE = """
        venue: Delivery
        code: delivery
        area: HALL | Hall | Ground | HALL | 500
        area: GATE | Gate | Ground | ENTRANCE | 500
        link: HALL GATE 2
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic | GATE | first-aid
        unit: M2 | Medic two | GATE | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    /** A channel that records what it is given, and can be made to fail. */
    static final class Recorder implements UnitChannel {
        final List<String> got = Collections.synchronizedList(new ArrayList<>());
        final String name;
        boolean fail;

        Recorder(String name) {
            this.name = name;
        }

        public String name() {
            return name;
        }

        public void deliver(Unit unit, UnitMessage message) throws Exception {
            if (fail) throw new Exception("boom");
            got.add(unit.id + " " + message.kind + " " + message.incidentId);
        }

        @Override
        public void announce(String text) throws Exception {
            if (fail) throw new Exception("boom");
            got.add("PA " + text);
        }
    }

    private List<String> delivered(Recorder r) {
        assertTrue(m.awaitListeners(5000));
        return new ArrayList<>(r.got);
    }

    private Alert lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a;
        return null;
    }

    // ------------------------------------------------------------------ channels

    @Test
    void aChannelGetsEveryUnitMessage() {
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        m.reportIncident("MED", "HALL", "", "", null);
        assertEquals(List.of("M1 TASK 1001"), delivered(r));
        m.resolve(1001, "");
        assertEquals(List.of("M1 TASK 1001", "M1 RELEASED 1001"), delivered(r));
    }

    @Test
    void aNewChannelGetsTheTasksNotYetAcknowledged() {
        m.reportIncident("MED", "HALL", "", "", null); // M1, not acknowledged
        m.reportIncident("MED", "GATE", "", "", null); // M2
        m.findIncident(1002).acknowledged = time;
        m.reportIncident("MED", "HALL", "", "", null); // waits: no unit
        m.sos("HALL", null, ""); // waits too
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        assertEquals(List.of("M1 TASK 1001"), delivered(r));
    }

    @Test
    void anSosTaskIsResentAsAnSos() {
        m.sos("HALL", null, "");
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        assertEquals(List.of("M1 SOS 1001"), delivered(r));
    }

    @Test
    void aTaskOnSceneIsNotResent() {
        m.reportIncident("MED", "HALL", "", "", null);
        m.confirmOnScene(1001);
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        assertEquals(List.of(), delivered(r));
    }

    @Test
    void aRemovedChannelGetsNothingMore() {
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        m.removeChannel(r);
        m.reportIncident("MED", "HALL", "", "", null);
        assertEquals(List.of(), delivered(r));
    }

    @Test
    void whileStandingByNothingGoesOutAndTakingChargeSendsTheOpenTasks() {
        Recorder r = new Recorder("radio");
        m.standBy(null);
        assertEquals("standing by", m.standingBy());
        m.addChannel(r);
        m.reportIncident("MED", "HALL", "", "", null);
        m.announce("Use gate 2", "Ann");
        assertEquals(List.of(), delivered(r), "another server may be in charge");
        m.takeCharge();
        assertNull(m.standingBy());
        assertEquals(List.of("M1 TASK 1001"), delivered(r));
        m.takeCharge();
        assertEquals(List.of("M1 TASK 1001"), delivered(r), "already in charge: nothing sent again");
    }

    @Test
    void takingChargeWithoutChannelsSendsNothing() {
        m.standBy("main server is up");
        assertEquals("main server is up", m.standingBy());
        m.reportIncident("MED", "HALL", "", "", null);
        m.takeCharge();
        assertNull(m.standingBy());
        Recorder r = new Recorder("radio");
        m.addChannel(r);
        assertEquals(List.of("M1 TASK 1001"), delivered(r), "the channel added later still gets it");
    }

    @Test
    void aChannelThatFailsTellsTheControlRoom() {
        Recorder bad = new Recorder("bad radio");
        bad.fail = true;
        Recorder good = new Recorder("good");
        m.addChannel(bad);
        m.addChannel(good);
        m.reportIncident("MED", "HALL", "", "", null);
        assertEquals(List.of("M1 TASK 1001"), delivered(good), "the other channel still gets it");
        Alert a = lastAlert(AlertKind.DELIVERY);
        assertEquals("M1", a.ref);
        assertEquals("TASK for M1 not delivered via bad radio (boom): reach the unit another way", a.text);
    }

    @Test
    void announcementsGoToEveryChannel() {
        Recorder r = new Recorder("pa");
        m.addChannel(r);
        assertTrue(m.announce("Use gate 2", "Ann").ok);
        assertEquals(List.of("PA Use gate 2"), delivered(r));
    }

    @Test
    void anAnnouncementThatFailsTellsTheControlRoom() {
        Recorder r = new Recorder("pa");
        r.fail = true;
        m.addChannel(r);
        m.announce("Use gate 2", "Ann");
        delivered(r);
        Alert a = lastAlert(AlertKind.DELIVERY);
        assertEquals("signs", a.ref);
        assertEquals("Public message not delivered via pa (boom)", a.text);
    }

    @Test
    void withoutChannelsAnnouncementsAreOnlyRecorded() {
        assertTrue(m.announce("Use gate 2", "Ann").ok);
        assertTrue(m.awaitListeners(5000));
        assertNull(lastAlert(AlertKind.DELIVERY));
    }

    // ------------------------------------------------------------------ the event thread

    @Test
    void eventsRunInOrderAndAFailingOneDoesNotStopTheRest() throws Exception {
        EventDispatcher e = new EventDispatcher();
        List<Integer> ran = Collections.synchronizedList(new ArrayList<>());
        e.post(() -> ran.add(1));
        e.post(() -> {
            throw new IllegalStateException("listener bug");
        });
        e.post(() -> ran.add(3));
        assertTrue(e.awaitIdle(5000));
        assertEquals(List.of(1, 3), ran);
        assertTrue(e.awaitIdle(0), "nothing pending: no wait");
    }

    @Test
    void waitingForEventsGivesUpAfterTheTimeout() throws Exception {
        EventDispatcher e = new EventDispatcher();
        CountDownLatch release = new CountDownLatch(1);
        e.post(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException x) {
                Thread.currentThread().interrupt();
            }
        });
        long t0 = System.nanoTime();
        assertFalse(e.awaitIdle(200));
        assertTrue(System.nanoTime() - t0 >= 150_000_000L, "it waited");
        release.countDown();
        assertTrue(e.awaitIdle(5000));
    }

    // ------------------------------------------------------------------ console radio relay

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    private ConsoleRelay relay() {
        return new ConsoleRelay(new PrintStream(printed, true, StandardCharsets.UTF_8), () -> time);
    }

    private String printed() {
        return printed.toString(StandardCharsets.UTF_8).replace("\r", "");
    }

    @Test
    void theRelayPrintsMessagesForUnitsWithoutAnOnlineDevice() {
        ConsoleRelay c = relay();
        assertEquals("Console radio relay", c.name());
        Unit u = m.findUnit("M1");
        c.deliver(u, new UnitMessage(time, MessageKind.TASK, 1001, "go to HALL"));
        u.lastContact = time.minusSeconds(30);
        c.deliver(u, new UnitMessage(time, MessageKind.TASK, 1001, "still offline"));
        u.lastContact = time.minusSeconds(29);
        c.deliver(u, new UnitMessage(time, MessageKind.TASK, 1001, "device shows it"));
        assertEquals("RADIO >> M1 (Medic): go to HALL\nRADIO >> M1 (Medic): still offline\n", printed());
        assertEquals(1, c.skipped());
    }

    @Test
    void theRelayLeavesOutTaskClosedNotes() {
        ConsoleRelay c = relay();
        c.deliver(m.findUnit("M1"), new UnitMessage(time, MessageKind.RELEASED, 1001, "closed"));
        assertEquals("", printed());
        assertEquals(1, c.skipped());
    }

    @Test
    void aLookoutIsReadOutOnceToAllUnits() {
        ConsoleRelay c = relay();
        String text = "LOOKOUT I1001: boy, 6, red cap. YOU ARE 2 min away. Report if seen.";
        c.deliver(m.findUnit("M1"), new UnitMessage(time, MessageKind.LOOKOUT, 1001, text));
        c.deliver(m.findUnit("M2"), new UnitMessage(time, MessageKind.LOOKOUT, 1001, text));
        c.deliver(m.findUnit("M2"), new UnitMessage(time, MessageKind.LOOKOUT, 1002, "LOOKOUT I1002: girl"));
        assertEquals(
                "RADIO >> ALL UNITS: LOOKOUT I1001: boy, 6, red cap. Report if seen.\n"
                        + "RADIO >> ALL UNITS: LOOKOUT I1002: girl\n",
                printed());
        assertEquals(1, c.skipped());
    }

    @Test
    void theRelayPrintsPublicMessagesForThePaOperator() throws Exception {
        relay().announce("Use gate 2");
        assertEquals("SIGNS/PA >> Use gate 2\n", printed());
    }

    // ------------------------------------------------------------------ the duty officer's phone

    HttpServer gateway;
    final List<String> posted = Collections.synchronizedList(new ArrayList<>());
    volatile int status = 200;

    @AfterEach
    void stopGateway() {
        if (gateway != null) gateway.stop(0);
    }

    private String gateway() throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/notify", x -> {
            posted.add(x.getRequestMethod() + " " + x.getRequestHeaders().getFirst("Content-Type") + " "
                    + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            x.sendResponseHeaders(status, -1);
            x.close();
        });
        gateway.start();
        return "http://127.0.0.1:" + gateway.getAddress().getPort() + "/notify";
    }

    private Alert alert(AlertKind kind) {
        m.alert(kind, "HALL", "something urgent");
        return lastAlert(kind);
    }

    @Test
    void onlyUrgentAlertsWaitForTheOfficer() throws Exception {
        Notifier n = new Notifier(m, gateway(), 2);
        n.start();
        n.start();
        m.sos("HALL", null, "");
        m.alert(AlertKind.CROWD, "HALL", "busy");
        assertTrue(m.awaitListeners(5000));
        assertEquals(1, n.waiting());
        n.stop();
        n.stop();
        m.sos("HALL", null, "");
        assertTrue(m.awaitListeners(5000));
        assertEquals(1, n.waiting(), "stopped: no longer listening");
    }

    @Test
    void anUrgentAlertNobodyDealtWithIsSentToThePhone() throws Exception {
        Notifier n = new Notifier(m, gateway(), 2);
        n.onAlert(alert(AlertKind.ALARM));
        assertEquals(0, n.check(time.plusMinutes(1)));
        assertEquals(1, n.waiting());
        assertEquals(1, n.check(time.plusMinutes(2)));
        assertEquals(0, n.waiting());
        assertArrayEquals(new int[] {1, 0}, n.counts());
        assertEquals(
                List.of("POST application/json {\"venue\":\"Delivery\",\"kind\":\"ALARM\",\"ref\":\"HALL\",\"text\":"
                        + "\"something urgent\",\"time\":\"2026-12-16T10:00\",\"minutes\":2}"),
                posted);
        Alert told = lastAlert(AlertKind.NOTIFY);
        assertEquals("officer", told.ref);
        assertTrue(told.text.startsWith("1 urgent alert(s) sent to the duty officer's phone"), told.text);
        assertEquals(0, n.check(time.plusMinutes(10)), "each alert is sent once");
    }

    @Test
    void anAlertAnOfficerDealtWithIsNotSent() throws Exception {
        Notifier n = new Notifier(m, gateway(), 2);
        n.onAlert(alert(AlertKind.SOS));
        time = time.plusMinutes(1);
        m.officerCheckIn("Ann");
        assertEquals(0, n.check(time.plusMinutes(5)));
        assertEquals(0, n.waiting(), "dropped");
        assertTrue(posted.isEmpty());
    }

    @Test
    void aCheckInBeforeTheAlertDoesNotCount() throws Exception {
        m.officerCheckIn("Ann");
        time = time.plusMinutes(1);
        Notifier n = new Notifier(m, gateway(), 2);
        n.onAlert(alert(AlertKind.HEAT));
        assertEquals(1, n.check(time.plusMinutes(2)));
    }

    @Test
    void aCheckInAtTheSameMomentAsTheAlertDoesNotCount() throws Exception {
        Notifier n = new Notifier(m, gateway(), 2);
        m.officerCheckIn("Ann");
        n.onAlert(alert(AlertKind.LOST));
        assertEquals(1, n.check(time.plusMinutes(2)));
    }

    @Test
    void aGatewayThatRefusesIsCountedAsFailed() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        status = 500;
        n.onAlert(alert(AlertKind.EVACUATION));
        assertEquals(0, n.check(time.plusMinutes(1)));
        assertArrayEquals(new int[] {0, 1}, n.counts());
        assertNull(lastAlert(AlertKind.NOTIFY));
        status = 299;
        n.onAlert(alert(AlertKind.NO_ACK));
        assertEquals(1, n.check(time.plusMinutes(1)));
        status = 300;
        n.onAlert(alert(AlertKind.SUPERVISION));
        assertEquals(0, n.check(time.plusMinutes(1)));
        assertArrayEquals(new int[] {1, 2}, n.counts());
    }

    @Test
    void aGatewayThatCannotBeReachedIsCountedAsFailed() throws Exception {
        String url = gateway();
        gateway.stop(0);
        gateway = null;
        Notifier n = new Notifier(m, url, 1);
        n.onAlert(alert(AlertKind.PROPOSAL));
        assertEquals(0, n.check(time.plusMinutes(1)));
        assertArrayEquals(new int[] {0, 1}, n.counts());
    }

    @Test
    void aStandbyServerSendsNothing() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        n.onAlert(alert(AlertKind.SOS));
        m.standBy("main server is up");
        assertEquals(0, n.check(time.plusMinutes(5)));
        assertEquals(1, n.waiting(), "kept for when it takes charge");
    }

    @Test
    void theWaitIsAtLeastOneMinute() throws Exception {
        Notifier n = new Notifier(m, gateway(), 0);
        n.onAlert(alert(AlertKind.SOS));
        assertEquals(0, n.check(time));
        assertEquals(1, n.check(time.plusMinutes(1)));
    }

    // ------------------------------------------------------------------ watchdog

    private static int watchdogs() {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("watchdog") && t.isAlive()) n++;
        return n;
    }

    @Test
    void theWatchdogRunsUntilStoppedAndStartsOnlyOnce() throws Exception {
        assertEquals(15, Watchdog.PERIOD_SECONDS);
        int before = watchdogs(); // other tests' monitors may have one running
        Watchdog w = new Watchdog(m);
        w.stop(); // stopping one that never started is harmless
        w.start();
        w.start();
        assertEquals(before + 1, watchdogs());
        w.stop();
        for (int k = 0; k < 50 && watchdogs() > before; k++) Thread.sleep(20);
        assertEquals(before, watchdogs());
    }
}

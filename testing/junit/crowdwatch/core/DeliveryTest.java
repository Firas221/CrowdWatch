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
        assertEquals(
                "TASK for M1 not delivered via bad radio (boom): reach the unit another way. It is tried again", a.text);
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
        assertEquals("Public message not delivered via pa (boom). It is tried again", a.text);
    }

    @Test
    void withoutChannelsAnnouncementsAreOnlyRecorded() {
        assertTrue(m.announce("Use gate 2", "Ann").ok);
        assertTrue(m.awaitListeners(5000));
        assertNull(lastAlert(AlertKind.DELIVERY));
    }

    // ------------------------------------------------------------------ slow, failing and hanging channels

    /** A radio that does as the test says, one answer per unit. */
    private final class Radio implements UnitChannel {
        final List<String> got = Collections.synchronizedList(new ArrayList<>());
        final int lines;
        final java.util.concurrent.ConcurrentHashMap<String, CountDownLatch> hangs =
                new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger underWay = new java.util.concurrent.atomic.AtomicInteger();
        volatile int failures; // the next so many deliveries fail

        Radio(int lines) {
            this.lines = lines;
        }

        public String name() {
            return "radio";
        }

        @Override
        public int parallel() {
            return lines;
        }

        public void deliver(Unit unit, UnitMessage message) throws Exception {
            CountDownLatch l = hangs.get(unit.id);
            if (l == null) l = hangs.get("*");
            underWay.incrementAndGet();
            try {
                if (l != null && !l.await(20, TimeUnit.SECONDS)) throw new Exception("hung");
            } finally {
                underWay.decrementAndGet();
            }
            synchronized (this) {
                if (failures > 0) {
                    failures--;
                    throw new Exception("no carrier");
                }
            }
            got.add(unit.id + " " + message.kind);
        }
    }

    private void waitFor(java.util.function.BooleanSupplier ok, String what) throws Exception {
        for (int k = 0; k < 400 && !ok.getAsBoolean(); k++) Thread.sleep(20);
        assertTrue(ok.getAsBoolean(), what);
    }

    // a hung gateway held up the orders on the working radio and the alarm sound by up to 45 seconds
    @Test
    void aChannelThatHangsDelaysNeitherTheOthersNorTheListeners() throws Exception {
        Radio hung = new Radio(1);
        CountDownLatch release = new CountDownLatch(1);
        hung.hangs.put("*", release);
        Recorder good = new Recorder("good");
        List<String> heard = Collections.synchronizedList(new ArrayList<>());
        m.addChannel(hung);
        m.addChannel(good);
        m.addListener(new MonitorListener() {
            @Override
            public void onAlert(Alert a) {
                heard.add(a.kind.name());
            }
        });
        m.sos("HALL", null, "");
        waitFor(() -> good.got.contains("M1 SOS 1001"), "the working radio has the order");
        waitFor(() -> heard.contains("SOS"), "the alarm sounds");
        assertTrue(hung.got.isEmpty());
        release.countDown();
        assertTrue(m.awaitListeners(5000));
        assertTrue(hung.got.contains("M1 SOS"));
    }

    @Test
    void aListenerThatHangsDelaysOnlyItself() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<String> heard = Collections.synchronizedList(new ArrayList<>());
        m.addListener(new MonitorListener() {
            @Override
            public void onAlert(Alert a) {
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        m.addListener(new MonitorListener() {
            @Override
            public void onAlert(Alert a) {
                heard.add(a.text);
            }
        });
        for (int k = 0; k < 300; k++) m.alert(AlertKind.CROWD, "HALL", "" + k);
        waitFor(() -> heard.size() == 300, "the other listener hears everything");
        release.countDown();
        assertTrue(m.awaitListeners(5000));
    }

    @Test
    void aListenerThatIsStuckDoesNotFillTheMemory() throws Exception {
        EventDispatcher e = new EventDispatcher("test", 5);
        CountDownLatch release = new CountDownLatch(1);
        List<Integer> ran = Collections.synchronizedList(new ArrayList<>());
        e.post(() -> {
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException x) {
                Thread.currentThread().interrupt();
            }
        });
        for (int k = 1; k <= 100; k++) {
            int n = k;
            e.post(() -> ran.add(n));
        }
        release.countDown();
        assertTrue(e.awaitIdle(5000));
        assertEquals(List.of(1, 2, 3, 4), ran, "the ones after that were left out");
        e.post(() -> ran.add(101));
        assertTrue(e.awaitIdle(5000));
        assertEquals(5, ran.size(), "and it goes on once it has caught up");
    }

    @Test
    void aClosedListenerIsNotCalledAnyMore() throws Exception {
        List<String> heard = Collections.synchronizedList(new ArrayList<>());
        MonitorListener l = new MonitorListener() {
            @Override
            public void onAlert(Alert a) {
                heard.add(a.text);
            }
        };
        m.addListener(l);
        m.alert(AlertKind.CROWD, "HALL", "one");
        assertTrue(m.awaitListeners(5000));
        m.removeListener(l);
        m.alert(AlertKind.CROWD, "HALL", "two");
        assertTrue(m.awaitListeners(5000));
        assertEquals(List.of("one"), heard);
    }

    @Test
    void anSosGoesOutAlthoughNewsForEverybodyHangs() throws Exception {
        CrowdMonitor c = crew(12);
        Radio r = new Radio(4);
        CountDownLatch release = new CountDownLatch(1);
        for (int k = 1; k <= 12; k++) if (k != 9) r.hangs.put("M" + k, release);
        c.addChannel(r);
        c.broadcast("Gate 3 is closed", "Ann");
        waitFor(() -> r.underWay.get() >= 2, "news go out over two lines");
        Thread.sleep(300); // long enough for more, if the others were not kept free
        assertEquals(2, r.underWay.get(), "of four lines, news take half");
        c.findUnit("M9").inbox.clear();
        c.delivery.tell(c.findUnit("M9"), MessageKind.SOS, null, "SOS at HALL");
        waitFor(() -> r.got.contains("M9 SOS"), "lines are kept free for an SOS: " + r.got);
        release.countDown();
        assertTrue(c.awaitListeners(5000));
        assertEquals(12, r.got.stream().filter(x -> x.endsWith("BROADCAST")).count());
    }

    @Test
    void oneUnitGetsItsOrdersInOrderAlsoOverAChannelWithSeveralLines() throws Exception {
        CrowdMonitor c = crew(3);
        List<String> texts = Collections.synchronizedList(new ArrayList<>());
        java.util.Random random = new java.util.Random(7);
        c.addChannel(new UnitChannel() {
            public String name() {
                return "radio";
            }

            @Override
            public int parallel() {
                return 4;
            }

            public void deliver(Unit unit, UnitMessage message) throws Exception {
                Thread.sleep(random.nextInt(4));
                texts.add(unit.id + message.text);
            }
        });
        for (int k = 10; k < 50; k++)
            for (String u : new String[] {"M1", "M2", "M3"})
                c.delivery.tell(c.findUnit(u), k % 3 == 0 ? MessageKind.TASK : MessageKind.RELEASED, null, " " + k);
        assertTrue(c.awaitListeners(10000));
        for (String u : new String[] {"M1", "M2", "M3"}) {
            List<String> own = texts.stream().filter(t -> t.startsWith(u)).toList();
            assertEquals(40, own.size());
            assertEquals(own.stream().sorted().toList(), own, u);
        }
    }

    /** A venue with so many units, and a radio that waits milliseconds where it would wait seconds. */
    private CrowdMonitor crew(int units) {
        StringBuilder v = new StringBuilder(VENUE.substring(0, VENUE.indexOf("unit:")));
        for (int k = 1; k <= units; k++) v.append("unit: M").append(k).append(" | Medic | GATE | first-aid\n");
        CrowdMonitor c = new CrowdMonitor(() -> time);
        c.loadVenue(VenueProfile.parse(v.append("exit: GATE\n").toString()), true);
        c.delivery.second = 10;
        return c;
    }

    @Test
    void whatCouldNotBeDeliveredIsTriedAgainAndTheControlRoomHearsBoth() throws Exception {
        CrowdMonitor c = crew(1);
        Radio r = new Radio(4);
        r.failures = 2;
        c.addChannel(r);
        c.sos("HALL", null, "");
        waitFor(() -> r.got.contains("M1 SOS"), "delivered at the third try");
        assertTrue(c.awaitListeners(5000));
        List<String> said = new ArrayList<>();
        for (Alert a : c.alerts()) if (a.kind == AlertKind.DELIVERY) said.add(0, a.text);
        assertEquals(2, said.size(), said.toString());
        assertEquals("SOS for M1 not delivered via radio (no carrier): reach the unit another way. It is tried again", said.get(0));
        assertTrue(said.get(1).startsWith("SOS for M1: delivered via radio after all, up to "), said.get(1));
    }

    @Test
    void manyFailuresAreOneAlertThatNamesTheUnits() throws Exception {
        CrowdMonitor c = crew(20);
        c.delivery.second = 100;
        Radio r = new Radio(4);
        r.failures = 10_000;
        c.addChannel(r);
        c.evacuate("HALL", "Ann");
        waitFor(() -> deliveryAlerts(c) >= 1, "told");
        Alert first = null;
        for (Alert a : c.alerts()) if (a.kind == AlertKind.DELIVERY) first = a;
        assertEquals("units", first.ref);
        assertTrue(first.text.startsWith("20 messages not delivered via radio (no carrier): reach the units another way: "
                + "EVACUATE for M"), first.text);
        assertTrue(first.text.contains(" and 8 more. They are tried again"), first.text);
        c.removeChannel(r);
    }

    private static int deliveryAlerts(CrowdMonitor c) {
        int n = 0;
        try (var lockHeld = c.read()) {
            for (Alert a : c.alerts()) if (a.kind == AlertKind.DELIVERY) n++;
        }
        return n;
    }

    @Test
    void anOrderThatNoLongerHoldsIsNotTriedAgain() throws Exception {
        CrowdMonitor c = crew(1);
        Radio r = new Radio(4);
        r.failures = 1;
        c.addChannel(r);
        c.evacuate("HALL", "Ann");
        waitFor(() -> r.failures == 0, "the evacuation order failed");
        c.endEvacuation("Ann");
        assertTrue(c.awaitListeners(5000));
        Thread.sleep(300); // well past the next try
        assertEquals(List.of("M1 BROADCAST"), r.got, "\"resume normal duties\" is not followed by \"evacuate\"");

        r.got.clear();
        r.failures = 1;
        c.reportIncident("MED", "HALL", "", "", null);
        waitFor(() -> r.failures == 0, "the task failed");
        c.resolve(1001, "");
        assertTrue(c.awaitListeners(5000));
        Thread.sleep(300);
        assertEquals(List.of("M1 RELEASED"), r.got);
    }

    @Test
    void aMessageNobodyTakesIsGivenUpAfterTenMinutes() throws Exception {
        CrowdMonitor c = crew(1);
        c.delivery.second = 1;
        Radio r = new Radio(1);
        r.failures = 1_000_000;
        c.addChannel(r);
        c.sos("HALL", null, "");
        waitFor(() -> lastText(c).startsWith("GIVEN UP"), "given up");
        assertEquals(
                "GIVEN UP after 10 min via radio (no carrier): SOS for M1. They never got it: reach them another way", lastText(c));
        int left = r.failures;
        Thread.sleep(200);
        assertEquals(left, r.failures, "not tried any more");
    }

    private static String lastText(CrowdMonitor c) {
        try (var lockHeld = c.read()) {
            for (Alert a : c.alerts()) if (a.kind == AlertKind.DELIVERY) return a.text;
        }
        return "";
    }

    @Test
    void aChannelThatNeitherDeliversNorFailsIsNoticed() throws Exception {
        CrowdMonitor c = crew(3);
        c.delivery.second = 2; // a minute is 120 ms
        Radio r = new Radio(1);
        CountDownLatch release = new CountDownLatch(1);
        r.hangs.put("*", release);
        c.addChannel(r);
        c.delivery.tell(c.findUnit("M1"), MessageKind.SOS, null, "SOS");
        c.delivery.tell(c.findUnit("M2"), MessageKind.TASK, null, "TASK");
        c.tick();
        assertEquals("", lastText(c), "not at once");
        Thread.sleep(200);
        c.tick();
        assertTrue(lastText(c).startsWith("radio hangs: SOS for M1 has been under way for "), lastText(c));
        assertTrue(lastText(c).endsWith("and 1 more are waiting. Reach the units another way"), lastText(c));
        release.countDown();
    }

    // an error in a channel's own code ended the only delivery thread
    @Test
    void anErrorInAChannelDoesNotEndTheDelivery() {
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        m.addChannel(new UnitChannel() {
            public String name() {
                return "radio";
            }

            public void deliver(Unit unit, UnitMessage message) {
                if (got.isEmpty()) {
                    got.add("failed");
                    throw new NoClassDefFoundError("driver");
                }
                got.add(unit.id + " " + message.kind);
            }
        });
        m.reportIncident("MED", "HALL", "", "", null);
        assertTrue(m.awaitListeners(5000));
        m.reportIncident("MED", "GATE", "", "", null);
        assertTrue(m.awaitListeners(5000));
        assertTrue(got.contains("M2 TASK"), got.toString());
    }

    @Test
    void aChannelConnectedDuringAnEvacuationGetsTheOrdersToo() {
        CrowdMonitor c = crew(2);
        c.evacuate("HALL", "Ann");
        c.findUnit("M2").status = crowdwatch.model.Enums.UnitStatus.OFF_DUTY;
        Radio r = new Radio(1);
        c.addChannel(r);
        assertTrue(c.awaitListeners(5000));
        assertEquals(List.of("M1 EVACUATE"), r.got);
    }

    // ------------------------------------------------------------------ the event thread

    @Test
    void eventsRunInOrderAndAFailingOneDoesNotStopTheRest() throws Exception {
        EventDispatcher e = new EventDispatcher("test");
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
        EventDispatcher e = new EventDispatcher("test");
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

    @Test
    void theLogOfTheRadioHoldsNoMessagesAndNoDetails() throws Exception {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        m.addChannel(new ConsoleRelay(
                new PrintStream(printed, true, StandardCharsets.UTF_8),
                new PrintStream(log, true, StandardCharsets.UTF_8),
                m::hidePersonal,
                () -> time));
        m.messageUnit("M1", "Meet the mother of Layla Marzouk", "Olga", 0);
        m.broadcast("Look for Layla Marzouk", "Olga");
        assertTrue(m.awaitListeners(5000));
        String read = printed.toString(StandardCharsets.UTF_8), kept = log.toString(StandardCharsets.UTF_8);
        assertTrue(read.contains("Meet the mother of Layla Marzouk") && read.contains("Look for Layla Marzouk"), read);
        assertTrue(kept.contains("RADIO >> M1 ") && kept.contains("FROM CONTROL (Olga): (message)"), kept);
        assertFalse(kept.contains("Layla"), kept);
    }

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
        u.phoneSeen = time.minusSeconds(30);
        c.deliver(u, new UnitMessage(time, MessageKind.TASK, 1001, "still offline"));
        u.phoneSeen = time.minusSeconds(29);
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

    // it was tried once and then forgotten, and nobody was told
    @Test
    void anAlertThePhoneServiceRefusesIsSentAgainAndTheConsolesAreTold() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        status = 500;
        n.onAlert(alert(AlertKind.EVACUATION));
        time = time.plusMinutes(1);
        assertEquals(0, n.check(time));
        assertEquals(1, n.waiting());
        assertArrayEquals(new int[] {0, 1}, n.counts());
        assertNull(lastAlert(AlertKind.NOTIFY));
        Alert told = lastAlert(AlertKind.DELIVERY);
        assertEquals(
                "1 urgent alert(s) could NOT be sent to the duty officer's phone (the phone service answered 500): "
                        + "call the officer yourself. They are sent again until it works or an officer checks in",
                told.text);
        assertTrue(m.phoneProblem().contains("answered 500"), m.phoneProblem());
        time = time.plusSeconds(15);
        assertEquals(0, n.check(time));
        assertSame(told, lastAlert(AlertKind.DELIVERY), "said once, not at every try");
        status = 299;
        time = time.plusSeconds(30);
        assertEquals(1, n.check(time));
        assertEquals(0, n.waiting());
        assertNull(m.phoneProblem());
        assertEquals(3, posted.size());
        assertEquals(0, n.check(time.plusMinutes(10)), "delivered: not sent again");
    }

    @Test
    void anAlertAnOfficerDealsWithIsNotTriedAgain() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        status = 300;
        n.onAlert(alert(AlertKind.SOS));
        assertEquals(0, n.check(time.plusMinutes(1)));
        time = time.plusMinutes(2);
        m.officerCheckIn("Ann");
        assertEquals(0, n.check(time.plusMinutes(5)));
        assertEquals(0, n.waiting());
        assertNull(m.phoneProblem());
        assertEquals(1, posted.size());
    }

    @Test
    void refusedAlertsAreTriedMoreSlowlyWithTime() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        status = 503;
        n.onAlert(alert(AlertKind.SOS));
        for (int s = 60; s <= 60 + 1800; s += 15) n.check(time.plusSeconds(s));
        assertTrue(posted.size() >= 8 && posted.size() <= 12, "in half an hour: " + posted.size());
        m.standBy("main server is up");
        n.check(time.plusHours(2));
        assertTrue(posted.size() <= 12);
    }

    // 20 alerts at 10 s each kept the last one waiting for minutes
    @Test
    void aServiceThatHangsCostsOneTimeLimitNotOnePerAlert() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        java.util.concurrent.atomic.AtomicInteger at = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch six = new CountDownLatch(6);
        gateway.createContext("/notify", x -> {
            at.incrementAndGet();
            six.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            x.sendResponseHeaders(200, -1);
            x.close();
        });
        gateway.start();
        Notifier n = new Notifier(m, "http://127.0.0.1:" + gateway.getAddress().getPort() + "/notify", 1);
        for (int k = 0; k < 6; k++) n.onAlert(alert(AlertKind.SOS));
        Thread check = new Thread(() -> n.check(time.plusMinutes(1)));
        check.start();
        assertTrue(six.await(8, TimeUnit.SECONDS), "all six are asked for at the same time: " + at.get());
        release.countDown();
        check.join(8000);
        assertArrayEquals(new int[] {6, 0}, n.counts());
    }

    @Test
    void afterARestartOnlyTheAlertsStillOpenAreSent() throws Exception {
        Notifier n = new Notifier(m, gateway(), 1);
        n.start();
        alert(AlertKind.SOS);
        assertTrue(m.awaitListeners(5000));
        assertEquals(1, n.check(time.plusMinutes(1)));
        status = 500;
        alert(AlertKind.ALARM);
        assertTrue(m.awaitListeners(5000));
        assertEquals(0, n.check(time.plusMinutes(1)));
        n.stop();

        CrowdMonitor again = new CrowdMonitor(() -> time);
        again.loadVenue(VenueProfile.parse(VENUE), true);
        for (Alert a : m.alerts()) again.saved().alert(a);
        for (Object[] row : m.saved().rows())
            if (row[0].equals("phone")) again.saved().phoneOpen(Long.parseLong((String) row[1]));
        posted.clear();
        status = 200;
        Notifier next = new Notifier(again, "http://127.0.0.1:" + gateway.getAddress().getPort() + "/notify", 1);
        next.start();
        assertEquals(1, next.waiting());
        assertEquals(1, next.check(time.plusMinutes(20)));
        next.stop();
        assertEquals(1, posted.size());
        assertTrue(posted.get(0).contains("\"kind\":\"ALARM\""), posted.get(0));
    }

    @Test
    void withoutASavedMarkOnlyRecentAlertsAreTakenUp() throws Exception {
        alert(AlertKind.SOS); // from the night before
        time = time.plusHours(9);
        alert(AlertKind.HEAT);
        Notifier n = new Notifier(m, gateway(), 1);
        n.start();
        assertEquals(1, n.waiting());
        n.stop();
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

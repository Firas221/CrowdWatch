package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Phones that sleep, have no battery or no network ({@link Phones}): the control room is told at once instead of after two
 * minutes, somebody who hears is sent where that costs little, and no order that nobody heard goes unnoticed.
 */
class PhonesTest {
    // a corridor: P0 - P1 - P2 - P3 - P4 - P5, three minutes from one to the next
    static final String VENUE = """
        venue: Phones
        code: phones
        thresholds: 40 70 90
        exit: P0
        ack: 2
        area: P0 | Place 0 | S | HALL | 100
        area: P1 | Place 1 | S | HALL | 100
        area: P2 | Place 2 | S | HALL | 100
        area: P3 | Place 3 | S | HALL | 100
        area: P4 | Place 4 | S | HALL | 100
        area: P5 | Place 5 | S | HALL | 100
        link: P0 P1 3
        link: P1 P2 3
        link: P2 P3 3
        link: P3 P4 3
        link: P4 P5 3
        category: MED | Medical | CRITICAL | first-aid
        category: INFO | Question | LOW
        unit: A | Ann | P0 | first-aid
        unit: B | Bob | P1 | first-aid
        unit: C | Cat | P4
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    String[] awake = {};

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    private CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    /** Time passes; the phones that are awake ask every three seconds, the program checks every fifteen. */
    private void seconds(int n) {
        for (int s = 1; s <= n; s++) {
            time = time.plusSeconds(1);
            if (s % 3 == 0) for (String u : awake) m.devicePoll(u);
            if (s % 15 == 0) m.tick();
        }
    }

    private void awake(String... units) {
        awake = units;
        for (String u : units) m.devicePoll(u);
    }

    private Alert alert(AlertKind kind, String text) {
        for (Alert a : m.alerts()) if (a.kind == kind && a.text.contains(text)) return a;
        return null;
    }

    private int count(AlertKind kind) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == kind) n++;
        return n;
    }

    private String last(String unit) {
        UnitMessage x = m.findUnit(unit).inbox.last();
        return x == null ? "" : x.text;
    }

    /** Everybody's phone is on for some minutes, then those of all but the given units fall silent for ten. */
    private void onlyAwake(String... units) {
        awake("A", "B", "C");
        seconds(120);
        awake = units;
        seconds(600);
        assertEquals(3 - units.length, m.silentPhones());
    }

    // ------------------------------------------------------------------ who is sent

    private static final String MAYBE_A = ". A is there already: if it called for help itself, say so in I1001.";

    @Test
    void whereNoPhoneIsInUseTheNearestUnitIsSentAndNobodyIsWarned() {
        seconds(300);
        Result r = m.sos("P0", null, "help");
        assertEquals("I1001 SOS at P0: assigned to A. 1 nearby unit(s) alerted" + MAYBE_A, r.message);
        seconds(60);
        assertEquals(0, count(AlertKind.DELIVERY));
        assertEquals(0, m.silentPhones());
        assertFalse(m.phoneSilent(m.findUnit("A")));
    }

    @Test
    void aUnitThatHearsIsPreferredToOneThatIsALittleNearer() {
        onlyAwake("B", "C");
        Result r = m.sos("P0", null, "help");
        assertEquals("I1001 SOS at P0: assigned to B. 1 nearby unit(s) alerted.", r.message, "3 min away, but it hears");
    }

    @Test
    void ifTheSilentOneIsMuchNearerItIsSentCalledByRadioAndAnotherOneGoesAsWell() {
        onlyAwake("C");
        Result r = m.sos("P0", null, "help");
        assertEquals(
                "I1001 SOS at P0: assigned to A. CALL A BY RADIO NOW: its phone has been silent for 10 min; C sent as backup."
                        + " 1 nearby unit(s) alerted" + MAYBE_A,
                r.message);
        assertNotNull(alert(AlertKind.SOS, "CALL A BY RADIO NOW: its phone has been silent for 10 min; C sent as backup"));
        assertEquals(
                "BACKUP for I1001 SOS - person in danger at P0: A may not have heard it: its phone is silent. Route:"
                        + " [P4 -> P3 -> P2 -> P1 -> P0] (12 min). Tell the control room when you are there.",
                last("C"));
        assertEquals(MessageKind.BACKUP, m.findUnit("C").inbox.last().kind);
        assertEquals(0, count(AlertKind.DELIVERY), "the alert of the SOS says it: not twice");
        assertEquals("phone silent: call A by radio", m.device(m.findIncident(1001)));
        seconds(40);
        assertNotNull(
                alert(AlertKind.DELIVERY, "1 order(s) not heard, because the phone is silent: SOS_NEARBY for B. Call them by radio"),
                "B is near as well, and nobody was told yet that it does not hear");
    }

    @Test
    void aTaskForASilentPhoneIsAlsoAnAlertForWhoeverDidNotReportIt() {
        onlyAwake();
        Result r = m.reportIncident("MED", "P1", "fell", "", null);
        assertEquals(
                "I1001 recorded and assigned to B at P1. CALL B BY RADIO NOW: its phone has been silent for 10 min. B is there"
                        + " already: if it called for help itself, say so in I1001.",
                r.message);
        assertNotNull(alert(AlertKind.DELIVERY, "I1001 Medical at P1: CALL B BY RADIO NOW: its phone has been silent for 10 min"));
        boolean noted = false;
        for (var h : m.findIncident(1001).history) noted |= h.text.startsWith("CALL B BY RADIO NOW");
        assertTrue(noted);
    }

    @Test
    void aUnitWithoutAPhoneAmongUnitsWithPhonesIsCalledByRadio() {
        awake("A", "C");
        seconds(120);
        Result r = m.reportIncident("INFO", "P2", "where is the exit", "", null);
        assertEquals("I1001 recorded and assigned to A at P0.", r.message, "6 min away, B would be 3 + 4");
        r = m.reportIncident("INFO", "P2", "and the toilets", "", null);
        assertTrue(r.message.endsWith("assigned to C at P4."), r.message);
        r = m.reportIncident("INFO", "P2", "and the shop", "", null);
        assertTrue(r.message.endsWith("assigned to B at P1. CALL B BY RADIO NOW: it has no phone connected."), r.message);
    }

    // ------------------------------------------------------------------ afterwards

    @Test
    void aSilentPhoneGetsNoReminderTheTaskGoesOnAfterTwoMinutes() {
        onlyAwake();
        m.reportIncident("MED", "P0", "fell", "", null);
        Incident i = m.findIncident(1001);
        assertEquals("A", i.unitId);
        seconds(135);
        assertEquals("B", i.unitId);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status);
        assertNotNull(
                alert(
                        AlertKind.NO_ACK,
                        "A did not answer I1001 and its phone is silent: marked UNREACHABLE, reassigned to B. CALL B BY RADIO NOW:"));
        for (int k = 0; k < m.findUnit("A").inbox.size(); k++)
            assertNotEquals(MessageKind.REMINDER, m.findUnit("A").inbox.get(k).kind);
    }

    @Test
    void aTaskAcknowledgedByRadioStaysAndThePhoneIsStillSilent() {
        onlyAwake();
        m.reportIncident("MED", "P0", "fell", "", null);
        assertTrue(m.acknowledge("A").ok);
        seconds(300);
        Incident i = m.findIncident(1001);
        assertEquals("A", i.unitId);
        assertEquals("acknowledged", m.device(i));
        assertTrue(m.phoneSilent(m.findUnit("A")), "a call by radio is no phone");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ConsoleRelay(new PrintStream(out), () -> time)
                .deliver(m.findUnit("A"), new UnitMessage(time, MessageKind.MOVE, 0, "MOVE TO P2"));
        assertEquals("RADIO >> A (Ann): MOVE TO P2", out.toString().trim(), "the radio operator still reads it out");
    }

    @Test
    void aPhoneThatAnswersNormallyIsRemindedAsBefore() {
        awake("A", "B", "C");
        seconds(120);
        m.reportIncident("MED", "P0", "fell", "", null);
        seconds(135);
        assertNotNull(alert(AlertKind.NO_ACK, "A has not acknowledged I1001 at P0 - reminder sent"));
        assertEquals("not acknowledged - reminder sent", m.device(m.findIncident(1001)));
        seconds(135);
        assertNotNull(alert(AlertKind.NO_ACK, "A did not answer I1001 twice: marked UNREACHABLE, reassigned to B"));
        assertEquals(0, count(AlertKind.DELIVERY));
    }

    // ------------------------------------------------------------------ orders nobody fetched

    @Test
    void whatAPhoneDidNotFetchIsReportedOnceForAllOfThem() {
        awake("A", "B", "C");
        seconds(120);
        awake = new String[] {"C"}; // the others fall asleep this very moment: nobody can know that yet
        assertEquals(0, m.silentPhones());
        m.reportIncident("INFO", "P0", "a question", "", null);
        for (String u : new String[] {"A", "B", "C"}) m.delivery.tell(m.findUnit(u), MessageKind.MOVE, null, "MOVE TO P2");
        m.delivery.tell(m.findUnit("A"), MessageKind.RELEASED, null, "closed");
        seconds(15);
        assertEquals(0, count(AlertKind.DELIVERY), "a phone on a bad connection gets some seconds");
        seconds(15);
        assertNotNull(
                alert(
                        AlertKind.DELIVERY,
                        "3 order(s) not heard, because the phone is silent: TASK for A; MOVE for A, B. Call them by radio"));
        seconds(300);
        int reported = 0;
        for (Alert x : m.alerts()) if (x.text.contains("order(s) not heard") && x.text.contains("MOVE")) reported++;
        assertEquals(1, reported, "once");
    }

    @Test
    void anEvacuationSaysWhomToCallByRadio() {
        onlyAwake("C");
        Result r = m.evacuate("P1", "Olga");
        assertEquals(
                "Evacuation of P1 started: 1 area(s), plan sent to 3 unit(s). " + Evacuation.WHERE
                        + " CALL BY RADIO, their phones are silent: A, B.",
                r.message);
        assertNotNull(alert(AlertKind.DELIVERY, "EVACUATION of P1, orders not heard. CALL BY RADIO, their phones are silent: A, B"));
        seconds(60);
        assertEquals(1, count(AlertKind.DELIVERY));
        assertTrue(m.block("P3", null, "smoke", true, "Olga").message.endsWith(" CALL BY RADIO, their phones are silent: A, B."));
    }

    @Test
    void aMessageToAllSaysWhoDidNotHearIt() {
        onlyAwake("A", "B");
        assertEquals(
                "Message sent to 3 unit(s). CALL BY RADIO, their phones are silent: C.", m.broadcast("The show is over", "Olga").message);
        seconds(60);
        assertEquals(0, count(AlertKind.DELIVERY));
    }

    // ------------------------------------------------------------------ silence itself

    @Test
    void phonesThatStaySilentAreMentionedTogetherAndNotTooOften() {
        awake("A", "B", "C");
        seconds(120);
        awake = new String[] {"A"};
        seconds(4 * 60);
        assertNull(alert(AlertKind.SYSTEM, "Phone silent"));
        seconds(90);
        assertNotNull(alert(
                AlertKind.SYSTEM, "Phone silent for more than 5 min: B, C. Orders reach them only if you call them by radio"));
        awake = new String[] {};
        seconds(6 * 60);
        assertNull(alert(AlertKind.SYSTEM, "Phone silent for more than 5 min: A"), "not every few minutes");
        seconds(5 * 60);
        assertNotNull(alert(AlertKind.SYSTEM, "Phone silent for more than 5 min: A. Orders"));
        awake = new String[] {"B"};
        seconds(60);
        assertFalse(m.phoneSilent(m.findUnit("B")));
        assertEquals(2, m.silentPhones());
    }

    @Test
    void afterAStartThePhonesGetAMinuteToComeBack() {
        awake("A");
        seconds(45);
        assertEquals(0, m.silentPhones());
        m.sos("P1", null, "help");
        assertEquals("B", m.findIncident(1001).unitId);
        seconds(30);
        assertEquals(2, m.silentPhones());
        assertNotNull(
                alert(AlertKind.DELIVERY, "1 order(s) not heard, because the phone is silent: SOS for B."),
                "what was sent in that minute counts as well");
    }

    @Test
    void whoIsOffDutyIsNotMissed() {
        onlyAwake();
        assertEquals(3, m.silentPhones());
        m.duty("A", false);
        assertEquals(2, m.silentPhones());
        m.findUnit("B").status = UnitStatus.UNREACHABLE;
        assertEquals(1, m.silentPhones());
    }

    @Test
    void withARadioGatewayEveryoneIsReachedInAnotherWay() {
        m = load(VENUE + "gateway: http://127.0.0.1:1/\n");
        awake("A", "B", "C");
        seconds(120);
        awake = new String[] {};
        seconds(600);
        assertEquals(0, m.silentPhones());
        assertEquals("I1001 SOS at P0: assigned to A. 1 nearby unit(s) alerted" + MAYBE_A, m.sos("P0", null, "help").message);
        assertNull(alert(AlertKind.DELIVERY, "not heard"));
    }

    @Test
    void whenNoPhoneWasUsedForHalfADayTheyAreNotExpectedAnyMore() {
        awake("A");
        seconds(120);
        awake = new String[] {};
        time = time.plusHours(11);
        assertTrue(m.phoneSilent(m.findUnit("A")));
        time = time.plusHours(1);
        assertFalse(m.phoneSilent(m.findUnit("A")));
    }

    @Test
    void anotherVenueStartsAnew() {
        onlyAwake();
        m.loadVenue(VenueProfile.parse(VENUE), true);
        for (Unit u : m.unitTree().inOrder()) assertFalse(m.phoneSilent(u));
        m.updateOccupancy("P0", 10, Source.STAFF);
        m.tick();
        assertEquals(0, count(AlertKind.DELIVERY));
        assertEquals(IncidentStatus.ASSIGNED, sosAt("P0").status);
    }

    private Incident sosAt(String area) {
        m.sos(area, null, "");
        Incident last = null;
        for (Incident i : m.incidentTree().inOrder()) last = i;
        return last;
    }
}

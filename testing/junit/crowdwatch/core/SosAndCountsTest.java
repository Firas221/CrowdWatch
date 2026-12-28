package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** An SOS (who is sent, who is told, who is pulled off a task) and the gate count check. */
class SosAndCountsTest {
    // HALL -2- GATE -3- FAR in a line; ISLE cannot be walked to
    static final String VENUE = """
        venue: Sos
        code: sos
        area: HALL | Hall | Ground | HALL | 5000
        area: GATE | Gate | Ground | ENTRANCE | 5000
        area: FAR | Far | Upper | HALL | 5000
        area: ISLE | Island | Off | HALL | 5000
        exit: GATE
        link: HALL GATE 2
        link: GATE FAR 3
        category: NOISE | Noise | NORMAL | crowd-control
        category: MED | Medical | HIGH | first-aid
        unit: A1 | Alpha | HALL | crowd-control
        unit: B1 | Bravo | GATE | first-aid
        unit: C1 | Charlie | FAR | crowd-control
        unit: D1 | Delta | ISLE | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    private Unit unit(String id) {
        return m.findUnit(id);
    }

    private UnitMessage last(String id) {
        return unit(id).inbox.last();
    }

    private Alert lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a;
        return null;
    }

    // the last alert about the count check (stale-sensor alerts are SENSOR alerts too)
    private Alert countAlert() {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.SENSOR && a.ref.equals("count")) return a;
        return null;
    }

    private int incident(String cat, String area) {
        Result r = m.reportIncident(cat, area, "", "", null);
        assertTrue(r.ok, r.message);
        return m.nextIncidentId() - 1;
    }

    // ------------------------------------------------------------------ SOS

    @Test
    void aUnitsSosIsAnsweredByTheNearestOtherUnitAndUnitsCloseByAreTold() {
        time = time.plusMinutes(1);
        Result r = m.sos(" ", "A1", "  help ");
        assertEquals("I1001 SOS at HALL: assigned to B1. 1 nearby unit(s) alerted.", r.message);
        Incident i = m.findIncident(1001);
        assertSame(m.sos, i.category);
        assertEquals(Priority.CRITICAL, i.priority);
        assertEquals("SOS from unit A1: help", i.details);
        assertEquals("B1", i.unitId);
        assertEquals(time, unit("A1").lastContact, "the SOS counts as contact from A1");
        assertEquals(MessageKind.SOS, last("B1").kind);
        assertTrue(last("B1").text.startsWith("SOS I1001 CRITICAL: SOS - person in danger at HALL (Hall)."));
        UnitMessage near = last("C1"); // 5 minutes away: just close enough
        assertEquals(MessageKind.SOS_NEARBY, near.kind);
        assertEquals(1001, near.incidentId);
        assertEquals(
                "SOS NEARBY at HALL (Hall), 5 min from you: SOS from unit A1: help. Assist if you can and tell the"
                        + " control room.",
                near.text);
        assertNull(unit("D1").inbox.last(), "too far: not told");
        assertEquals(MessageKind.SOS, last("B1").kind, "the unit sent gets the task, not the nearby call");
        Alert a = lastAlert(AlertKind.SOS);
        assertEquals("I1001", a.ref);
        assertEquals("SOS from unit A1: help at Hall: assigned to B1; 1 nearby unit(s) alerted", a.text);
    }

    @Test
    void anSosFromTheControlRoomNamesTheArea() {
        Result r = m.sos("far", null, null);
        assertEquals(
                "I1001 SOS at FAR: assigned to C1. 2 nearby unit(s) alerted. C1 is there already: if it called for help itself, say"
                        + " so in I1001.",
                r.message);
        assertEquals("SOS", m.findIncident(1001).details);
        assertTrue(last("A1").text.contains(", 5 min from you: SOS. "), last("A1").text);
        assertTrue(last("B1").text.contains(", 3 min from you: SOS. "), last("B1").text);
    }

    @Test
    void aUnitOffDutyIsNotToldAndTheReporterIsNotToldItsOwnSos() {
        m.duty("C1", false);
        int before = unit("C1").inbox.size();
        Result r = m.sos("HALL", "A1", "");
        assertTrue(r.message.endsWith(" 0 nearby unit(s) alerted."), r.message);
        assertEquals(before, unit("C1").inbox.size());
        assertNull(last("A1"));
    }

    @Test
    void anSosIsRefusedWithoutAPlaceOrFromAnUnknownUnit() {
        assertEquals("No unit Z9.", m.sos("HALL", "Z9", "").message);
        assertEquals("The SOS location is required.", m.sos(" ", null, "").message);
        assertEquals("The SOS location is required.", m.sos("NOWHERE", "A1", "").message);
        assertFalse(m.sos("HALL", null, "x".repeat(301)).ok);
        assertTrue(m.sos("HALL", null, "x".repeat(300)).ok);
    }

    @Test
    void withEveryUnitBusyTheNearestOnALowerPriorityTaskIsPulledAway() {
        int noise = incident("NOISE", "HALL"); // A1
        incident("MED", "GATE"); // B1, HIGH: not taken
        incident("NOISE", "FAR"); // C1
        Result r = m.sos("GATE", null, "");
        int sos = m.nextIncidentId() - 1;
        assertTrue(
                r.message.startsWith("I" + sos + " SOS at GATE: assigned to A1 (taken from a lower-priority task)."),
                r.message);
        Incident pulled = m.findIncident(noise);
        assertEquals(IncidentStatus.WAITING, pulled.status);
        assertNull(pulled.unitId);
        assertNull(pulled.onScene);
        assertEquals(1, m.queue(Priority.NORMAL).size());
        assertEquals("A1 was pulled away for SOS I" + sos + "; waiting again", pulled.history.getLast().text);
        assertEquals("A1", m.findIncident(sos).unitId);
        boolean told = false;
        for (int k = 0; k < unit("A1").inbox.size(); k++)
            told |= unit("A1")
                    .inbox
                    .get(k)
                    .text
                    .equals("STAND DOWN from I" + noise + ": Pulled away for SOS I" + sos
                            + ". Wait for your next task.");
        assertTrue(told);
    }

    @Test
    void theReporterIsNeverPulledAwayForItsOwnSos() {
        incident("NOISE", "HALL"); // A1
        incident("MED", "GATE"); // B1
        incident("NOISE", "FAR"); // C1
        Result r = m.sos("HALL", "A1", "");
        assertTrue(r.message.contains(": assigned to C1 (taken from a lower-priority task)."), r.message);
    }

    @Test
    void anOnSceneTaskCanBePulledAwayToo() {
        int noise = incident("NOISE", "HALL");
        m.confirmOnScene(noise);
        incident("MED", "GATE");
        incident("NOISE", "FAR");
        m.sos("HALL", null, "");
        assertNull(m.findIncident(noise).onScene);
    }

    @Test
    void withNoUnitToSendTheSosWaitsInTheCriticalQueue() {
        CrowdMonitor x = load(VENUE.replace("unit: A1 | Alpha | HALL | crowd-control\n", "")
                .replace("unit: C1 | Charlie | FAR | crowd-control\n", ""));
        x.reportIncident("MED", "GATE", "", "", null); // B1 busy on a HIGH task, but still told: it is close by
        Result r = x.sos("HALL", null, "");
        assertEquals(
                "I1002 SOS at HALL: NO UNIT AVAILABLE - waiting in the CRITICAL queue. 1 nearby unit(s) alerted.",
                r.message);
        Incident i = x.findIncident(1002);
        assertEquals(1, x.queue(Priority.CRITICAL).size());
        assertEquals("No unit could be sent: waiting in the CRITICAL queue", i.history.getLast().text);
        assertTrue(r.ok);
    }

    @Test
    void aBusyUnitWithoutATaskIsNotPulledAway() {
        incident("MED", "GATE"); // B1 on a HIGH task
        unit("A1").status = UnitStatus.BUSY;
        unit("C1").status = UnitStatus.BUSY;
        Result r = m.sos("HALL", null, "");
        assertTrue(r.message.contains("NO UNIT AVAILABLE"), r.message);
    }

    // ------------------------------------------------------------------ gate counts

    private void in(int n) {
        assertTrue(m.movePeople("OUTSIDE", "GATE", n, Source.SENSOR).ok);
    }

    @Test
    void theCountCheckStartsWithTheFirstPersonThroughAGate() {
        assertNull(m.countCheck());
        assertFalse(m.tick().contains("COUNT"));
        m.updateOccupancy("HALL", 300, Source.SENSOR);
        in(100);
        assertArrayEquals(new long[] {400, 400, 0}, m.countCheck());
        m.movePeople("GATE", "OUTSIDE", 30, Source.SENSOR);
        assertArrayEquals(new long[] {300, 100, 30, 1}, m.gateCounts());
        in(5);
        assertArrayEquals(new long[] {300, 105, 30, 1}, m.gateCounts(), "the starting point is kept");
    }

    @Test
    void countsThatDoNotAddUpForFiveMinutesRaiseOneAlert() {
        in(100);
        m.updateOccupancy("HALL", 200, Source.SENSOR); // 200 more than the gates let in
        assertFalse(m.tick().contains("COUNT_MISMATCH"));
        time = time.plusMinutes(4);
        assertFalse(m.tick().contains("COUNT_MISMATCH"), "a short spike is normal");
        time = time.plusMinutes(1);
        assertTrue(m.tick().contains("COUNT_MISMATCH"));
        Alert a = countAlert();
        assertEquals("count", a.ref);
        assertEquals(
                "Counts do not add up: 300 people in the areas, but the gates say 100 are inside (200 too many:"
                        + " someone is counted twice, for example overlapping cameras or a counter that only adds)."
                        + " Recount, then reset the count check.",
                a.text);
        time = time.plusMinutes(1);
        assertFalse(m.tick().contains("COUNT_MISMATCH"), "once");
        m.updateOccupancy("HALL", 0, Source.SENSOR);
        m.tick();
        assertEquals("Counts agree again: 100 in the areas, gates say 100", countAlert().text);
    }

    @Test
    void missingPeopleAreReportedAsMissing() {
        in(400);
        m.updateOccupancy("GATE", 300, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(5);
        m.tick();
        assertTrue(
                countAlert().text.contains("(100 missing: an area is not counted or a counter is lost)"),
                countAlert().text);
    }

    @Test
    void aSmallDifferenceIsAllowed() {
        in(2000);
        m.updateOccupancy("GATE", 1900, Source.SENSOR); // 100 short: 5% of 2000
        m.tick();
        time = time.plusMinutes(10);
        assertFalse(m.tick().contains("COUNT_MISMATCH"));
        m.updateOccupancy("GATE", 1899, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(5);
        assertTrue(m.tick().contains("COUNT_MISMATCH"));
    }

    @Test
    void atLeastFiftyPeopleAreAllowed() {
        in(100);
        m.updateOccupancy("GATE", 50, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(10);
        assertFalse(m.tick().contains("COUNT_MISMATCH"));
        assertNull(countAlert(), "nothing to say: they never disagreed");
        m.updateOccupancy("GATE", 49, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(5);
        assertTrue(m.tick().contains("COUNT_MISMATCH"));
    }

    @Test
    void theCheckIsOffWhenTheVenueSaysSo() {
        CrowdMonitor off = load(VENUE + "reconcile: off\n");
        off.movePeople("OUTSIDE", "GATE", 100, Source.SENSOR);
        off.updateOccupancy("HALL", 900, Source.SENSOR);
        off.tick();
        time = time.plusMinutes(10);
        assertFalse(off.tick().contains("COUNT_MISMATCH"));
    }

    @Test
    void agreeingBrieflyStartsTheFiveMinutesAgain() {
        in(100);
        m.updateOccupancy("HALL", 200, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(3);
        m.updateOccupancy("HALL", 0, Source.SENSOR);
        m.tick();
        m.updateOccupancy("HALL", 200, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(3);
        assertFalse(m.tick().contains("COUNT_MISMATCH"));
        assertNull(countAlert(), "no 'agree again' without an alert first");
    }

    @Test
    void aRecountByHandIsTheNewStartingPoint() {
        in(100);
        m.updateOccupancy("HALL", 200, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(5);
        m.tick();
        assertEquals("Officer name is required.", m.resetCountCheck(" ").message);
        Result r = m.resetCountCheck("Ann");
        assertEquals("Count check reset: 300 people on site is the new starting point.", r.message);
        assertEquals("Count check reset by Ann at 300 people on site", countAlert().text);
        assertArrayEquals(new long[] {300, 0, 0, 1}, m.gateCounts());
        assertArrayEquals(new long[] {300, 300, 0}, m.countCheck());
        m.updateOccupancy("HALL", 500, Source.SENSOR);
        m.tick();
        time = time.plusMinutes(4);
        assertFalse(m.tick().contains("COUNT_MISMATCH"), "the five minutes start again");
    }

    @Test
    void savedGateCountsArePutBackAndANewVenueForgetsThem() {
        m.saved().gateCounts(10, 20, 5, true);
        assertArrayEquals(new long[] {10, 20, 5, 1}, m.gateCounts());
        assertArrayEquals(new long[] {25, 0, -25}, m.countCheck());
        m.loadVenue(VenueProfile.parse(VENUE), true);
        assertArrayEquals(new long[] {0, 0, 0, 0}, m.gateCounts());
        assertNull(m.countCheck());
    }
}

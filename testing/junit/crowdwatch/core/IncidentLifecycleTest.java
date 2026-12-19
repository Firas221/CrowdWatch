package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An incident from report to close: the unit it goes to or the queue it waits in, the task the unit is sent, on
 * scene, hand-over, escalation, resolving, and the waiting queues served CRITICAL first.
 */
class IncidentLifecycleTest {
    static final String VENUE = """
        venue: Life
        code: life
        area: HALL | Hall | Ground | HALL | 500
        area: GATE | Gate | Ground | ENTRANCE | 500
        area: FAR | Far | Upper | HALL | 500
        area: ISLE | Island | Off | HALL | 500
        link: HALL GATE 2
        link: GATE FAR 3
        category: MED | Medical | CRITICAL | first-aid
        category: LOST | Lost child | HIGH | crowd-control | personal
        category: SPILL | Spill | LOW | cleaning
        category: NOISE | Noise | NORMAL | crowd-control
        unit: M1 | Medic | GATE | first-aid
        unit: S1 | Steward | HALL | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private Incident report(String cat, String area, String details) {
        Result r = m.reportIncident(cat, area, details, "", null);
        assertTrue(r.ok, r.message);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private Unit unit(String id) {
        return m.findUnit(id);
    }

    private UnitMessage last(String unit) {
        return unit(unit).inbox.last();
    }

    private Alert lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a;
        return null;
    }

    // ------------------------------------------------------------------ report and assign

    @Test
    void aReportGoesToTheNearestUnitWithTheSkill() {
        Result r = m.reportIncident("MED", "HALL", "  fell  ", " 0700 ", null);
        assertEquals("I1001 recorded and assigned to M1 at GATE.", r.message);
        Incident i = m.findIncident(1001);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertEquals("M1", i.unitId);
        assertEquals("fell", i.details);
        assertEquals("0700", i.contact);
        assertEquals(Priority.CRITICAL, i.priority);
        assertEquals(time, i.notified);
        assertNull(i.acknowledged);
        assertEquals(0, i.reminders);
        assertEquals(UnitStatus.BUSY, unit("M1").status);
        assertEquals("Medical reported at HALL (CRITICAL)", i.history.get(0).text);
        assertEquals("Assigned to M1", i.history.get(1).text);
        assertEquals("Task sent to M1's device", i.history.get(2).text);
        assertEquals("Assigned I1001 Medical at HALL", unit("M1").history.getLast().text);
        assertEquals(1002, m.nextIncidentId());
    }

    @Test
    void theTaskSaysWhatWhereTheWayAndTheDetails() {
        report("MED", "HALL", "fell");
        UnitMessage t = last("M1");
        assertEquals(MessageKind.TASK, t.kind);
        assertEquals(1001, t.incidentId);
        assertEquals(
                "TASK I1001 CRITICAL: Medical at HALL (Hall). Route: [GATE -> HALL] (2 min). Details: fell."
                        + " Acknowledge on your device or by radio.",
                t.text);
    }

    @Test
    void aUnitAlreadyThereIsToldSoAndEmptyDetailsAreLeftOut() {
        report("NOISE", "HALL", null);
        assertEquals(
                "TASK I1001 NORMAL: Noise at HALL (Hall). Route: you are there. Acknowledge on your device or by radio.",
                last("S1").text);
        assertEquals("", m.findIncident(1001).details);
    }

    @Test
    void theTaskMentionsTheRadioWhenOneIsConnected() {
        m.addChannel(new UnitChannel() {
            public String name() {
                return "radio";
            }

            public void deliver(Unit unit, UnitMessage message) {}
        });
        Incident i = report("MED", "HALL", "fell");
        assertEquals("Task sent to M1's device and radio", i.history.get(2).text);
    }

    @Test
    void withNoSuitableUnitTheIncidentWaitsInItsPriorityQueue() {
        Result r = m.reportIncident("SPILL", "HALL", "", "", null);
        assertEquals("I1001 recorded. No suitable unit is free, so it waits in the LOW queue (position 1).", r.message);
        r = m.reportIncident("SPILL", "GATE", "", "", null);
        assertTrue(r.message.endsWith("waits in the LOW queue (position 2)."), r.message);
        Incident i = m.findIncident(1001);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNull(i.unitId);
        assertEquals("No suitable unit free: queued at LOW", i.history.getLast().text);
        assertEquals("I1002 Spill at GATE waiting (LOW queue, position 2)", lastAlert(AlertKind.NO_UNIT).text);
        assertEquals("I1002", lastAlert(AlertKind.NO_UNIT).ref);
        assertEquals(2, m.waitingCount());
        assertEquals(2, m.queue(Priority.LOW).size());
        assertEquals(0, m.queue(Priority.CRITICAL).size());
    }

    @Test
    void aBusyOrUnreachableUnitIsNotSent() {
        report("MED", "HALL", "one");
        Incident second = report("MED", "HALL", "two");
        assertEquals(IncidentStatus.WAITING, second.status, "M1 is busy");
        CrowdMonitor isl = new CrowdMonitor(() -> time);
        isl.loadVenue(VenueProfile.parse(VENUE.replace("unit: M1 | Medic | GATE", "unit: M1 | Medic | ISLE")), true);
        isl.reportIncident("MED", "HALL", "", "", null);
        assertEquals(IncidentStatus.WAITING, isl.findIncident(1001).status, "M1 cannot walk to the hall");
    }

    @Test
    void sendingAUnitEndsItsStagingAndAReinforcementElsewhere() {
        Unit s = unit("S1");
        s.stagedFor = "GATE";
        s.reinforcing = "GATE";
        s.home = "HALL";
        report("NOISE", "HALL", "");
        assertNull(s.stagedFor);
        assertNull(s.reinforcing);
        assertNull(s.home);
    }

    @Test
    void aReinforcementSentToAnIncidentWhereItIsHelpingStaysOne() {
        Unit s = unit("S1");
        s.reinforcing = "HALL";
        s.home = "GATE";
        report("NOISE", "HALL", "");
        assertEquals("HALL", s.reinforcing);
        assertEquals("GATE", s.home);
    }

    // ------------------------------------------------------------------ on scene

    @Test
    void theUnitOnSceneIsNowAtTheIncident() {
        Incident i = report("MED", "HALL", "fell");
        time = time.plusMinutes(3);
        Result r = m.confirmOnScene(1001);
        assertEquals("M1 is on scene at I1001.", r.message);
        assertEquals(IncidentStatus.ON_SCENE, i.status);
        assertEquals(time, i.onScene);
        assertEquals(time, i.acknowledged, "on scene counts as acknowledged");
        assertEquals("M1 on scene", i.history.getLast().text);
        assertEquals("HALL", unit("M1").area.id);
        assertEquals("Arrived at HALL from GATE for I1001", unit("M1").history.getLast().text);
        assertEquals(time, unit("M1").lastContact);
    }

    @Test
    void anEarlierAcknowledgementIsKept() {
        Incident i = report("MED", "HALL", "fell");
        LocalDateTime ack = time;
        i.acknowledged = ack;
        time = time.plusMinutes(3);
        m.confirmOnScene(1001);
        assertEquals(ack, i.acknowledged);
    }

    @Test
    void onlyAnAssignedIncidentCanBeOnScene() {
        assertEquals("No incident I999.", m.confirmOnScene(999).message);
        report("SPILL", "HALL", "");
        assertEquals(
                "I1001 is WAITING; only an ASSIGNED incident can be marked on scene.", m.confirmOnScene(1001).message);
        report("MED", "HALL", "");
        m.confirmOnScene(1002);
        assertEquals(
                "I1002 is ON_SCENE; only an ASSIGNED incident can be marked on scene.", m.confirmOnScene(1002).message);
    }

    // ------------------------------------------------------------------ resolve

    @Test
    void resolvingFreesTheUnitAtTheIncidentAndSaysHowLongItTook() {
        Incident i = report("MED", "HALL", "fell");
        time = time.plusMinutes(5);
        Result r = m.resolve(1001, "  bandaged ");
        assertEquals("I1001 resolved after 5 min.", r.message);
        assertEquals(IncidentStatus.RESOLVED, i.status);
        assertEquals(time, i.resolved);
        assertEquals("Resolved after 5 min: bandaged", i.history.getLast().text);
        Unit u = unit("M1");
        assertEquals(UnitStatus.AVAILABLE, u.status);
        assertEquals("HALL", u.area.id);
        assertEquals("Resolved (I1001)", u.history.getLast().text);
        UnitMessage msg = last("M1");
        assertEquals(MessageKind.RELEASED, msg.kind);
        assertEquals("I1001 closed. You are free for the next task.", msg.text);
        assertEquals("fell", i.details, "kept: not a personal-data category");
    }

    @Test
    void aResolveWithoutANoteSaysJustHowLong() {
        Incident i = report("MED", "HALL", "fell");
        m.resolve(1001, " ");
        assertEquals("Resolved after 0 min", i.history.getLast().text);
    }

    @Test
    void resolvingAPersonalDataIncidentErasesTheDetailsAndContact() {
        Result missing = m.reportIncident("LOST", "HALL", " ", "", null);
        assertEquals("Lost child needs a description.", missing.message);
        m.reportIncident("LOST", "HALL", "boy, 6, red cap", "mother 0700", null);
        Incident i = m.findIncident(1001);
        Result r = m.resolve(1001, "found");
        assertTrue(r.message.startsWith("I1001 resolved after 0 min. Personal data erased."), r.message);
        assertEquals(Incident.ERASED, i.details);
        assertEquals(Incident.ERASED, i.contact);
        assertEquals("Resolved after 0 min: found; personal data erased", i.history.getLast().text);
    }

    @Test
    void resolvingAWaitingIncidentTakesItOutOfItsQueue() {
        report("SPILL", "HALL", "");
        m.resolve(1001, "");
        assertEquals(0, m.waitingCount());
    }

    @Test
    void aResolveIsRefusedForAnUnknownClosedOrOverlongOne() {
        assertEquals("No incident I999.", m.resolve(999, "").message);
        report("MED", "HALL", "");
        assertFalse(m.resolve(1001, "x".repeat(CrowdMonitor.MAX_NOTE + 1)).ok);
        assertTrue(m.resolve(1001, "x".repeat(CrowdMonitor.MAX_NOTE)).ok);
        assertEquals("I1001 is already resolved.", m.resolve(1001, "").message);
    }

    @Test
    void aUnitWhoseShiftEndedDuringTheTaskGoesOffDuty() {
        report("MED", "HALL", "");
        Unit u = unit("M1");
        u.offAfterTask = true;
        m.resolve(1001, "");
        assertEquals(UnitStatus.OFF_DUTY, u.status);
        assertTrue(u.shiftOff);
        assertFalse(u.offAfterTask);
        assertEquals("Shift over: OFF_DUTY after I1001", u.history.get(u.history.size() - 2).text);
    }

    @Test
    void theFreedUnitTakesTheNextWaitingIncident() {
        report("MED", "HALL", "one");
        report("MED", "FAR", "two");
        Result r = m.resolve(1001, "");
        assertEquals("I1001 resolved after 0 min. Next from queue: I1002 -> M1.", r.message);
        assertEquals("M1", m.findIncident(1002).unitId);
        assertEquals(0, m.waitingCount());
    }

    @Test
    void theHighestPriorityWaitingIncidentIsServedFirst() {
        report("NOISE", "HALL", "first"); // S1 busy
        report("NOISE", "GATE", "waits, NORMAL");
        report("LOST", "GATE", "waits, HIGH");
        Result r = m.resolve(1001, "");
        assertTrue(r.message.endsWith(" Next from queue: I1003 -> S1."), r.message);
        assertEquals(IncidentStatus.WAITING, m.findIncident(1002).status);
    }

    @Test
    void anIncidentNoUnitCanReachDoesNotBlockTheOnesBehindIt() {
        report("NOISE", "HALL", "first");
        report("LOST", "ISLE", "nobody can walk there");
        report("LOST", "GATE", "behind it");
        Result r = m.resolve(1001, "");
        assertTrue(r.message.endsWith(" Next from queue: I1003 -> S1."), r.message);
        assertEquals(IncidentStatus.WAITING, m.findIncident(1002).status);
    }

    @Test
    void severalUnitsFreedAtOnceEachTakeAWaitingIncident() {
        CrowdMonitor two = new CrowdMonitor(() -> time);
        two.loadVenue(VenueProfile.parse(VENUE + "unit: S2 | Steward two | FAR | cleaning\n"), true);
        two.setUnitStatus("S2", UnitStatus.OFF_DUTY);
        two.reportIncident("NOISE", "HALL", "", "", null);
        two.reportIncident("NOISE", "GATE", "", "", null);
        two.reportIncident("NOISE", "FAR", "", "", null);
        assertEquals(2, two.waitingCount());
        two.findUnit("S2").skills.addLast("crowd-control");
        Result r = two.setUnitStatus("S2", UnitStatus.AVAILABLE);
        assertTrue(r.ok, r.message);
        Result res = two.resolve(1001, "");
        assertEquals(0, two.waitingCount(), res.message);
    }

    // ------------------------------------------------------------------ reassign

    @Test
    void anIncidentIsHandedToAnotherUnitAndTheFirstStandsDown() {
        CrowdMonitor two = new CrowdMonitor(() -> time);
        two.loadVenue(VenueProfile.parse(VENUE + "unit: M2 | Medic two | FAR | first-aid\n"), true);
        two.reportIncident("MED", "HALL", "", "", null);
        two.confirmOnScene(1001);
        Result r = two.reassign(1001, "M2", "  M1 needed at the gate ");
        assertEquals("I1001 reassigned from M1 to M2.", r.message);
        Incident i = two.findIncident(1001);
        assertEquals("M2", i.unitId);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertNull(i.onScene);
        assertEquals("Reassigned M1 -> M2: M1 needed at the gate", i.history.getLast().text);
        Unit m1 = two.findUnit("M1");
        assertEquals(UnitStatus.AVAILABLE, m1.status);
        assertEquals(MessageKind.CANCELLED, m1.inbox.last().kind);
        assertEquals("STAND DOWN from I1001: Handed over. Wait for your next task.", m1.inbox.last().text);
        assertEquals(UnitStatus.BUSY, two.findUnit("M2").status);
    }

    @Test
    void aWaitingIncidentCanBeGivenToAUnitDirectly() {
        report("NOISE", "HALL", "");
        report("NOISE", "GATE", "");
        m.resolve(1001, ""); // S1 takes I1002; now make I1003 wait
        report("NOISE", "FAR", "");
        m.setUnitStatus("M1", UnitStatus.AVAILABLE);
        unit("M1").skills.addLast("crowd-control");
        Result r = m.reassign(1003, "M1", " ");
        assertEquals("I1003 reassigned from the queue to M1.", r.message);
        assertEquals(
                "Reassigned from queue -> M1: no reason given",
                m.findIncident(1003).history.getLast().text);
        assertEquals(0, m.waitingCount());
    }

    @Test
    void aReassignIsRefusedWhenItCannotBeDone() {
        assertEquals("No incident I999.", m.reassign(999, "M1", "").message);
        report("MED", "HALL", "");
        assertEquals("No unit NOPE.", m.reassign(1001, "NOPE", "").message);
        assertFalse(m.reassign(1001, "S1", "x".repeat(CrowdMonitor.MAX_NOTE + 1)).ok);
        assertEquals("Unit M1 is not available.", m.reassign(1001, "M1", "").message);
        assertEquals("Unit S1 lacks the skill 'first-aid'.", m.reassign(1001, "S1", "").message);
        m.resolve(1001, "");
        assertEquals("I1001 is resolved.", m.reassign(1001, "M1", "").message);
        assertEquals("M1", m.findIncident(1001).unitId);
    }

    // ------------------------------------------------------------------ escalate

    @Test
    void escalatingRaisesOneLevelAndMovesAWaitingIncidentToTheHigherQueue() {
        report("SPILL", "HALL", "");
        Result r = m.escalate(1001);
        assertEquals("I1001 escalated from LOW to NORMAL.", r.message);
        Incident i = m.findIncident(1001);
        assertEquals(Priority.NORMAL, i.priority);
        assertEquals(0, m.queue(Priority.LOW).size());
        assertEquals(1, m.queue(Priority.NORMAL).size());
        assertEquals("Escalated LOW -> NORMAL", i.history.getLast().text);
        assertEquals("I1001 escalated to NORMAL", lastAlert(AlertKind.ESCALATED).text);
        assertEquals("I1001", lastAlert(AlertKind.ESCALATED).ref);
        m.escalate(1001);
        assertEquals("I1001 escalated from HIGH to CRITICAL.", m.escalate(1001).message);
        assertEquals(1, m.queue(Priority.CRITICAL).size());
        assertEquals(1, m.waitingCount());
    }

    @Test
    void theAssignedUnitIsToldThePriorityWasRaised() {
        report("NOISE", "GATE", "");
        m.escalate(1001);
        UnitMessage msg = last("S1");
        assertEquals(MessageKind.TASK, msg.kind);
        assertEquals("PRIORITY RAISED to HIGH for I1001 at GATE.", msg.text);
    }

    @Test
    void anEscalationIsRefusedForAnUnknownClosedOrCriticalOne() {
        assertEquals("No incident I999.", m.escalate(999).message);
        report("MED", "HALL", "");
        assertEquals("I1001 is already CRITICAL.", m.escalate(1001).message);
        report("NOISE", "HALL", "");
        m.resolve(1002, "");
        assertEquals("I1002 is resolved.", m.escalate(1002).message);
    }

    // ------------------------------------------------------------------ a new venue

    @Test
    void aNewVenueStartsNumberingAgainWithEmptyQueues() {
        report("SPILL", "HALL", "");
        m.loadVenue(VenueProfile.parse(VENUE), true);
        assertEquals(0, m.waitingCount());
        assertEquals(1001, m.nextIncidentId());
    }
}

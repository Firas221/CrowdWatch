package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The words of follow-through: what the late unit, the backup and the officer are told, and what the incident's
 * history keeps. {@link FollowThroughTest} covers when each step happens.
 */
class FollowThroughMessagesTest {
    static final String VENUE = FollowThroughTest.VENUE + "category: FIRE | Fire | CRITICAL | fire\n";

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private String lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a.text;
        return null;
    }

    private Incident report(String category) {
        assertTrue(m.reportIncident(category, "ENT", "oil", "", null).ok);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private String lastHistory(Incident i) {
        return i.history.getLast().text;
    }

    @Test
    void theLateUnitIsRemindedAndTheOfficerIsTold() {
        Incident i = report("SPILL");
        m.acknowledge("M1");
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                "Not on scene yet for " + i + " at ENT: tell the control room where you are, or press On scene when"
                        + " you arrive.",
                m.findUnit("M1").inbox.last().text);
        assertEquals("M1 not on scene 10 min after acknowledging: reminder sent", lastHistory(i));
        assertEquals(
                "M1 acknowledged " + i + " but is not on scene after 10 min - reminder sent",
                lastAlert(AlertKind.FOLLOW_UP));
    }

    @Test
    void theBackupIsGivenTheRouteAndTheOfficerIsToldItWasEscalated() {
        Incident i = report("SPILL");
        m.acknowledge("M1");
        time = time.plusMinutes(10);
        m.tick();
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                "BACKUP for " + i + " Spill at ENT: M1 has not arrived. Route: [HALL -> ENT] (2 min). Tell the control"
                        + " room when you are there.",
                m.findUnit("G1").inbox.last().text);
        assertEquals("Sent as backup for " + i, m.findUnit("G1").history.getLast().text);
        assertEquals("M1 still not on scene: escalated; G1 sent as backup", lastHistory(i));
        assertEquals(
                "M1 still not on scene at " + i + " after 20 min: escalated; G1 sent as backup",
                lastAlert(AlertKind.FOLLOW_UP));
    }

    @Test
    void aBackupAlreadyThereIsToldSo() {
        Incident i = report("SPILL");
        m.acknowledge("M1");
        m.findUnit("G1").area = m.findArea("ENT");
        time = time.plusMinutes(20);
        m.tick();
        time = time.plusMinutes(10);
        m.tick();
        assertTrue(
                m.findUnit("G1").inbox.last().text.contains("Route: you are there."),
                m.findUnit("G1").inbox.last().text);
        assertEquals(Priority.HIGH, i.priority);
    }

    @Test
    void aCriticalIncidentIsNotRaisedFurtherButStillGetsBackup() {
        m.findUnit("G1").skills.addLast("fire");
        Incident i = report("FIRE");
        assertEquals("G1", i.unitId);
        m.acknowledge("G1");
        time = time.plusMinutes(20);
        m.tick();
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(Priority.CRITICAL, i.priority);
        assertEquals("G1 still not on scene: escalated; M1 sent as backup", lastHistory(i));
    }

    @Test
    void aStandInIsExplainedInTheHistoryAndTheAlert() {
        m.findUnit("M1").status = UnitStatus.OFF_DUTY;
        Incident i = report("SPILL");
        time = time.plusMinutes(10);
        m.tick();
        assertTrue(
                i.history
                        .toString()
                        .contains("Waited 10 min with no unit with 'first-aid' free: G1 sent as a stand-in"),
                i.history.toString());
        assertEquals(
                i + " waited 10 min: G1 sent as a stand-in (no 'first-aid' unit free)", lastAlert(AlertKind.NO_UNIT));
        for (Incident q : m.queue(Priority.NORMAL)) assertNotSame(i, q, "taken out of the waiting queue");
    }

    @Test
    void aLongWaitWithNobodyFreeAsksForUnitsBackOnDuty() {
        m.findUnit("M1").status = UnitStatus.OFF_DUTY;
        m.findUnit("G1").status = UnitStatus.OFF_DUTY;
        Incident i = report("SPILL");
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                i + " has waited 10 min and no unit at all is free: call units back on duty",
                lastAlert(AlertKind.NO_UNIT));
    }

    @Test
    void aCriticalLongWaitStaysCritical() {
        m.findUnit("M1").status = UnitStatus.OFF_DUTY;
        m.findUnit("G1").status = UnitStatus.OFF_DUTY;
        Incident i = report("FIRE");
        time = time.plusMinutes(10);
        assertTrue(m.tick().contains("LONGWAIT " + i));
        assertEquals(Priority.CRITICAL, i.priority);
    }

    @Test
    void anAutomaticCloseSaysHowLongItWasCalmAndWhetherAnOfficerLooked() {
        m.updateOccupancy("HALL", 150, Source.SENSOR);
        Incident i = m.findIncident(m.findArea("HALL").autoIncident);
        i.reviewedBy = "sara";
        time = time.plusMinutes(1);
        m.updateOccupancy("HALL", 100, Source.SENSOR);
        time = time.plusMinutes(12);
        m.tick();
        assertFalse(i.open());
        assertTrue(i.history.toString().contains("Closed automatically: HALL below HIGH for 12 min"));
        assertFalse(i.history.toString().contains("no officer review"), "an officer had reviewed it");
        assertEquals(i + " closed automatically: HALL has been below HIGH for 12 min", lastAlert(AlertKind.CLEARED));
        assertEquals(0, m.findArea("HALL").autoIncident);
    }
}

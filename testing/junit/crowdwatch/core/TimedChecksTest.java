package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The monitor's own timed checks: supervision, chasing acknowledgements, archiving. One behaviour a test. */
class TimedChecksTest {
    static final String VENUE = """
        venue: Timed
        code: timed
        thresholds: 40 70 90
        supervision: 15
        ack: 2
        archive: 30m
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 200
        link: ENT HALL 2
        category: MED | Medical | CRITICAL | first-aid
        unit: M1 | Medic one | ENT | first-aid
        unit: M2 | Medic two | HALL | first-aid
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.setAutomation(false);
        m.loadVenue(VenueProfile.parse(VENUE), true);
        m.officerCheckIn("Olga");
    }

    private Incident report() {
        assertTrue(m.reportIncident("MED", "ENT", "fell", "", null).ok);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private void minutes(int n) {
        time = time.plusMinutes(n);
    }

    private int alerts(AlertKind kind) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == kind) n++;
        return n;
    }

    @Test
    void aTaskAcknowledgedInTimeIsNotChased() {
        Incident i = report();
        m.acknowledge(i.unitId);
        minutes(5);
        assertEquals("", m.tick().replaceAll("SUPERVISION", "").trim());
        assertEquals(0, i.reminders);
    }

    @Test
    void justBeforeTheAckTimeNothingHappens() {
        Incident i = report();
        time = time.plusSeconds(119);
        assertFalse(m.tick().contains("REMINDER"));
    }

    @Test
    void aFirstMissSendsAReminderAndANoAckAlert() {
        Incident i = report();
        minutes(2);
        assertTrue(m.tick().contains("REMINDER " + i));
        assertEquals(1, i.reminders);
        assertEquals(IncidentStatus.ASSIGNED, i.status, "still with the same unit");
        assertEquals(1, alerts(AlertKind.NO_ACK));
    }

    @Test
    void aSecondMissMarksTheUnitUnreachableAndGivesTheTaskToTheNextUnit() {
        Incident i = report();
        String first = i.unitId;
        minutes(2);
        m.tick();
        minutes(2);
        assertTrue(m.tick().contains("REASSIGNED " + i));
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit(first).status);
        assertNotEquals(first, i.unitId);
        assertNotNull(i.unitId);
    }

    @Test
    void withNoOtherUnitFreeAnUnansweredTaskGoesBackToItsQueue() {
        m.findUnit("M2").status = UnitStatus.OFF_DUTY;
        Incident i = report();
        minutes(2);
        m.tick();
        minutes(2);
        m.tick();
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNull(i.unitId);
        assertEquals(i, m.queue(i.priority).peek());
    }

    @Test
    void anUnreachableUnitThatAnswersIsAvailableAgain() {
        Incident i = report();
        String first = i.unitId;
        minutes(2);
        m.tick();
        minutes(2);
        m.tick();
        m.phones.contact(m.findUnit(first));
        assertEquals(UnitStatus.AVAILABLE, m.findUnit(first).status);
    }

    @Test
    void noSupervisionAlertWhileTheOfficerIsWithinTheirTime() {
        minutes(14);
        assertFalse(m.tick().contains("SUPERVISION"));
    }

    @Test
    void aSupervisionAlertWhenTheOfficerIsOverdueAndOnlyOncePerPeriod() {
        minutes(16);
        assertTrue(m.tick().contains("SUPERVISION"));
        minutes(1);
        assertFalse(m.tick().contains("SUPERVISION"), "not again within the same period");
        assertEquals(1, alerts(AlertKind.SUPERVISION));
    }

    @Test
    void aResolvedIncidentLeavesMemoryAfterTheArchiveTime() {
        Incident i = report();
        m.acknowledge(i.unitId);
        assertTrue(m.resolve(i.id, "done").ok);
        minutes(29);
        m.tick();
        assertNotNull(m.findIncident(i.id), "kept until the archive time");
        minutes(1);
        assertTrue(m.tick().contains("ARCHIVED 1"));
        assertNull(m.findIncident(i.id));
        assertEquals(1, m.takeArchive().size());
        assertEquals(1, m.archivedCount());
    }

    @Test
    void anOpenIncidentIsNeverArchived() {
        Incident i = report();
        minutes(120);
        m.tick();
        assertNotNull(m.findIncident(i.id));
    }
}

package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Area;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Follow-through: units that do not arrive, crowd incidents that calm down, incidents that wait too long. */
class FollowThroughTest {
    static final String VENUE = """
        venue: Follow
        code: follow
        thresholds: 40 70 90
        onscene: 10
        autoclose: 10
        maxwait: 10
        cover: off
        preposition: off
        auto: CROWD HIGH
        area: ENT | Entrance | Ground | ENTRANCE | 100
        area: HALL | Hall | Ground | HALL | 200
        link: ENT HALL 2
        category: SPILL | Spill | NORMAL | first-aid
        category: CROWD | Crowd build-up | HIGH | crowd-control
        unit: M1 | Medic | ENT | first-aid
        unit: G1 | Guard | HALL | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private void minutes(int n) {
        time = time.plusMinutes(n);
    }

    /** A NORMAL incident that M1 takes and acknowledges at once. */
    private Incident acknowledged() {
        assertTrue(m.reportIncident("SPILL", "ENT", "oil", "", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals("M1", i.unitId);
        assertTrue(m.acknowledge("M1").ok);
        return i;
    }

    @Test
    void aUnitNotOnSceneAfterTheOnSceneTimeIsReminded() {
        Incident i = acknowledged();
        minutes(9);
        assertFalse(m.tick().contains("NOT_ARRIVED"));
        minutes(1);
        assertTrue(m.tick().contains("NOT_ARRIVED " + i));
        assertEquals(Priority.NORMAL, i.priority, "a reminder only");
    }

    @Test
    void stillNotThereAfterTwiceTheTimeRaisesThePriorityAndSendsBackup() {
        Incident i = acknowledged();
        minutes(10);
        m.tick();
        minutes(10);
        assertTrue(m.tick().contains("BACKUP " + i));
        assertEquals(Priority.HIGH, i.priority);
        assertTrue(i.history.toString().contains("G1 sent as backup"), "the guard stands in without first-aid");
        minutes(30);
        assertFalse(m.tick().contains("BACKUP"), "two follow-ups at most");
    }

    @Test
    void withNoOneFreeTheEscalationSaysSo() {
        m.findUnit("G1").status = UnitStatus.OFF_DUTY;
        Incident i = acknowledged();
        minutes(20);
        m.tick();
        minutes(1);
        m.tick();
        assertTrue(i.history.toString().contains("no unit free for backup"), i.history.toString());
    }

    @Test
    void aUnitOnSceneIsNotChased() {
        Incident i = acknowledged();
        assertTrue(m.confirmOnScene(i.id).ok);
        minutes(30);
        assertFalse(m.tick().contains("NOT_ARRIVED"));
    }

    @Test
    void withAutomationOffNothingIsChased() {
        acknowledged();
        m.setAutomation(false);
        minutes(30);
        assertFalse(m.tick().contains("NOT_ARRIVED"));
    }

    @Test
    void anIncidentWaitingTooLongForItsSkillGetsAStandIn() {
        m.findUnit("M1").status = UnitStatus.OFF_DUTY;
        assertTrue(m.reportIncident("SPILL", "ENT", "oil", "", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        assertEquals(IncidentStatus.WAITING, i.status);
        minutes(9);
        assertFalse(m.tick().contains("STANDIN"));
        minutes(1);
        assertTrue(m.tick().contains("STANDIN " + i));
        assertEquals("G1", i.unitId);
    }

    @Test
    void anIncidentWaitingWithNoUnitAtAllFreeIsRaisedOnce() {
        m.findUnit("M1").status = UnitStatus.OFF_DUTY;
        m.findUnit("G1").status = UnitStatus.OFF_DUTY;
        assertTrue(m.reportIncident("SPILL", "ENT", "oil", "", null).ok);
        Incident i = m.findIncident(m.nextIncidentId() - 1);
        minutes(10);
        assertTrue(m.tick().contains("LONGWAIT " + i));
        assertEquals(Priority.HIGH, i.priority);
        minutes(10);
        assertFalse(m.tick().contains("LONGWAIT"), "handled once");
    }

    @Test
    void anAutomaticCrowdIncidentClosesItselfOnceTheAreaHasBeenCalmLongEnough() {
        assertTrue(m.updateOccupancy("HALL", 150, Source.SENSOR).ok); // 75 %: HIGH
        Area hall = m.findArea("HALL");
        Incident i = m.findIncident(hall.autoIncident);
        assertNotNull(i, "the HIGH level opened an automatic incident");
        minutes(1);
        m.updateOccupancy("HALL", 100, Source.SENSOR); // 50 %
        minutes(9);
        assertFalse(m.tick().contains("AUTOCLOSED"));
        minutes(1);
        assertTrue(m.tick().contains("AUTOCLOSED " + i));
        assertFalse(i.open());
        assertTrue(i.history.toString().contains("no officer review"));
    }

    @Test
    void aCrowdIncidentStaysOpenWhileTheAreaIsStillHigh() {
        m.updateOccupancy("HALL", 150, Source.SENSOR);
        Incident i = m.findIncident(m.findArea("HALL").autoIncident);
        minutes(30);
        m.tick();
        assertTrue(i.open());
    }
}

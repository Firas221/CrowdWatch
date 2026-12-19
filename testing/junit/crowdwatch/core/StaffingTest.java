package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** Reinforcement of crowded areas and its release, and sector cover. One behaviour a test. */
class StaffingTest {
    // HALL is 3 min from SIDE (other sector), 5 from PLAZA and 15 from FAR
    static final String VENUE = """
        venue: Staffing
        code: staffing
        thresholds: 40 70 90
        cover: off
        preposition: off
        holdflow: off
        area: HALL | Hall | North | HALL | 100
        area: PLAZA | Plaza | North | HALL | 100
        area: FAR | Far end | North | HALL | 100
        area: SIDE | Side hall | South | HALL | 100
        area: STORE | Store | North | STORE | 20 | restricted
        link: HALL PLAZA 5
        link: PLAZA FAR 10
        link: HALL SIDE 3
        link: HALL STORE 1
        category: MED | Medical | CRITICAL | first-aid
        unit: C1 | Crowd one | PLAZA | crowd-control
        unit: C2 | Crowd two | FAR | crowd-control
        unit: M1 | Medic | PLAZA | first-aid
        unit: S1 | Security | SIDE | security
        unit: G1 | General | SIDE |
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String extra) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE + extra), true);
    }

    private Unit u(String id) {
        return m.findUnit(id);
    }

    private boolean alerted(String text) {
        for (Alert a : m.alerts()) if (a.text.contains(text)) return true;
        return false;
    }

    @Test
    void anAreaWantsUnitsOnlyAtHighOrCriticalAndNeverWhenRestricted() {
        load("reinforce: 2 4\n");
        m.setAutomation(false);
        assertEquals(0, AutoRulesProbe.target(m, "HALL"));
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        assertEquals(2, AutoRulesProbe.target(m, "HALL"));
        m.updateOccupancy("HALL", 95, Source.SENSOR);
        assertEquals(4, AutoRulesProbe.target(m, "HALL"));
        m.updateOccupancy("STORE", 19, Source.SENSOR);
        assertEquals(0, AutoRulesProbe.target(m, "STORE"));
    }

    @Test
    void atHighTheNearestSkilledUnitsAreSentAndRememberTheirPost() {
        load("");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        assertEquals("HALL", u("S1").reinforcing);
        assertEquals("SIDE", u("S1").home);
        assertEquals("HALL", u("S1").area.id);
        assertEquals("HALL", u("C1").reinforcing);
        assertNull(u("C2").reinforcing);
        assertEquals(2, AutoRulesProbe.unitsAt(m, "HALL"));
    }

    @Test
    void atHighAUnitFurtherThanTheLimitIsNotSentAndTheOfficerIsTold() {
        load("reinforce: 3 4\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        assertNull(u("C2").reinforcing, "15 min away, the limit is 10");
        assertTrue(alerted("no other suitable unit within 10 min walk"));
    }

    @Test
    void atHighASectorsLastFreeUnitStaysThere() {
        load("");
        u("G1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        assertNull(u("S1").reinforcing, "the only free unit of the South sector");
        assertEquals("HALL", u("C1").reinforcing);
    }

    @Test
    void atCriticalAnyDistanceAndUnskilledUnitsButNeverTheMedic() {
        load("reinforce: 2 5\n");
        m.updateOccupancy("HALL", 95, Source.SENSOR);
        for (String id : new String[] {"S1", "C1", "C2", "G1"}) assertEquals("HALL", u(id).reinforcing, id);
        assertNull(u("M1").reinforcing, "medical units stay free for injuries");
        assertTrue(alerted("no more free units"));
    }

    @Test
    void atCriticalASkilledUnitIsPreferredToANearerUnskilledOne() {
        load("reinforce: 1 1\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("HALL", 95, Source.SENSOR);
        assertEquals("HALL", u("C1").reinforcing, "5 min away, crowd-control");
        assertNull(u("G1").reinforcing, "3 min away, no crowd skill");
    }

    @Test
    void withAutomationOffNobodyIsSent() {
        load("");
        m.setAutomation(false);
        m.updateOccupancy("HALL", 95, Source.SENSOR);
        for (Unit x : m.unitTree().inOrder()) assertNull(x.reinforcing, x.id);
    }

    @Test
    void reinforcementsGoBackToTheirPostsOnceTheAreaHasBeenCalmForTheHoldTime() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        time = time.plusMinutes(1);
        m.updateOccupancy("HALL", 30, Source.SENSOR);
        time = time.plusMinutes(9);
        assertFalse(m.tick().contains("RELEASED"));
        time = time.plusMinutes(1);
        String done = m.tick();
        assertTrue(done.contains("RELEASED S1") && done.contains("RELEASED C1"), done);
        assertEquals("SIDE", u("S1").area.id);
        assertNull(u("S1").reinforcing);
        assertNull(u("S1").home);
    }

    @Test
    void reinforcementsStayWhileTheAreaIsStillHigh() {
        load("");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        time = time.plusMinutes(60);
        assertFalse(m.tick().contains("RELEASED"));
    }

    /** The free unit now in the South sector, if any. */
    private Unit freeInSouth() {
        for (Unit x : m.unitTree().inOrder())
            if (x.status == UnitStatus.AVAILABLE && x.area.sector.equals("South")) return x;
        return null;
    }

    @Test
    void aSectorWithNoFreeUnitGetsOneMovedIn() {
        load("cover: on\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        assertTrue(m.tick().contains("COVER South"));
        assertNotNull(freeInSouth());
    }

    @Test
    void aSectorIsCoveredAtMostOncePerCooldown() {
        load("cover: on\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        m.tick();
        freeInSouth().status = UnitStatus.OFF_DUTY; // the covering unit goes too
        time = time.plusMinutes(AutoRules.COVER_COOLDOWN_MINUTES - 1);
        assertFalse(m.tick().contains("COVER"));
        time = time.plusMinutes(1);
        assertTrue(m.tick().contains("COVER South"));
    }

    @Test
    void withCoverOffNoUnitIsMoved() {
        load("");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        assertFalse(m.tick().contains("COVER"));
    }
}

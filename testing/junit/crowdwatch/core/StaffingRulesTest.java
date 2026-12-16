package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/**
 * The edges of the staffing rules: which units may be taken, exact limits, ties, and the cases where nobody is
 * sent. Uses {@link StaffingTest#VENUE} (HALL is 3 min from SIDE, 5 from PLAZA and 15 from FAR).
 */
class StaffingRulesTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String extra) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(StaffingTest.VENUE + extra), true);
    }

    private Unit u(String id) {
        return m.findUnit(id);
    }

    private int repositions() {
        int n = 0;
        for (Alert a : m.alerts()) if (a.kind == AlertKind.REPOSITION) n++;
        return n;
    }

    private String lastReposition() {
        for (Alert a : m.alerts()) if (a.kind == AlertKind.REPOSITION) return a.text;
        return null;
    }

    // ------------------------------------------------------------------ who may reinforce

    @Test
    void theVenueCanNameItsOwnReinforcementSkills() {
        load("reinforceskills: security\n");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("HALL", u("S1").reinforcing);
        assertNull(u("C1").reinforcing, "crowd-control is not one of this venue's skills");
    }

    @Test
    void aUnitAlreadyReinforcingOrSentAheadElsewhereIsNotTaken() {
        load("reinforce: 1 4\n");
        u("S1").reinforcing = "FAR";
        u("G1").status = UnitStatus.OFF_DUTY;
        u("C1").stagedFor = "PLAZA";
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("FAR", u("S1").reinforcing);
        assertNull(u("C1").reinforcing);
        assertEquals("PLAZA", u("C1").stagedFor);
    }

    @Test
    void aUnitStandingInTheAreaCountsAndIsNotSentAgain() {
        load("");
        u("C1").area = m.findArea("HALL");
        String result = m.updateOccupancy("HALL", 75, Source.OFFICIAL).message;
        assertTrue(result.contains(" REINFORCE: S1 sent to HALL (2 of 2)."), result);
        assertNull(u("C1").reinforcing);
    }

    @Test
    void aUnitInAnAreaBeingEvacuatedIsNotTaken() {
        load("reinforce: 2 2\n");
        m.findArea("SIDE").evacuating = true;
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertNull(u("S1").reinforcing);
        assertNull(u("G1").reinforcing);
        assertEquals("HALL", u("C1").reinforcing);
    }

    @Test
    void anAreaBeingEvacuatedWantsNoReinforcement() {
        load("");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        m.findArea("PLAZA").evacuating = true;
        m.updateOccupancy("PLAZA", 95, Source.OFFICIAL);
        assertEquals(0, AutoRulesProbe.target(m, "PLAZA"));
    }

    @Test
    void aUnitWithNoWayThereIsNotTaken() {
        load("area: ISLE | Island | North | HALL | 100\nunit: X1 | Islander | ISLE | crowd-control\n");
        m.updateOccupancy("HALL", 95, Source.OFFICIAL); // CRITICAL: any distance
        assertNull(u("X1").reinforcing);
    }

    @Test
    void aUnitExactlyAtTheWalkLimitIsSent() {
        load("reinforcemax: 5\nreinforce: 2 4\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("HALL", u("C1").reinforcing, "5 min away, the limit is 5");
        assertNull(u("C2").reinforcing, "15 min away");
    }

    @Test
    void withNoWalkLimitAtHighAnyDistanceWillDo() {
        load("reinforcemax: off\nreinforce: 3 4\n");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("HALL", u("C2").reinforcing, "15 min away");
    }

    @Test
    void ofTwoUnitsEquallyFarTheFirstByIdIsSent() {
        load("reinforce: 1 4\nunit: B0 | Second crowd | PLAZA | crowd-control\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("HALL", u("B0").reinforcing);
        assertNull(u("C1").reinforcing);
    }

    @Test
    void anAreaWithJustEnoughUnitsGetsNothingAndNoAlert() {
        load("");
        u("C1").area = m.findArea("HALL");
        u("C2").area = m.findArea("HALL");
        int before = repositions();
        String result = m.updateOccupancy("HALL", 75, Source.OFFICIAL).message;
        assertFalse(result.contains("REINFORCE"), result);
        assertEquals(before, repositions());
    }

    @Test
    void theCheckEveryFifteenSecondsTopsUpAnAreaThatLostAUnit() {
        load("reinforcemax: off\n");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertFalse(m.tick().contains("REINFORCED"), "enough already");
        u("S1").status = UnitStatus.OFF_DUTY;
        String done = m.tick();
        assertTrue(done.contains("REINFORCED HALL"), done);
        assertEquals("HALL", u("C2").reinforcing, "G1 is the South's last free unit");
    }

    @Test
    void aBusyReinforcementIsReleasedOnlyOnceItIsFree() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        m.updateOccupancy("HALL", 30, Source.OFFICIAL);
        u("S1").status = UnitStatus.BUSY;
        time = time.plusMinutes(10);
        assertFalse(m.tick().contains("RELEASED S1"));
        assertEquals("HALL", u("S1").reinforcing);
        u("S1").status = UnitStatus.AVAILABLE;
        assertTrue(m.tick().contains("RELEASED S1"));
    }

    @Test
    void aReinforcementWithNoPostOfItsOwnStaysWhereItIs() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        m.updateOccupancy("HALL", 30, Source.OFFICIAL);
        u("S1").home = null;
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                "STAND DOWN reinforcement at HALL: it has been calm for 10 min. Stay where you are.",
                u("S1").inbox.last().text);
        assertEquals("Reinforcement at HALL over", u("S1").history.getLast().text);
        assertEquals("HALL", u("S1").area.id);
    }

    // ------------------------------------------------------------------ sending ahead

    /** HALL rising 2 people a minute from 60: CRITICAL (90) expected in 15 min. */
    private void hallRising() {
        m.updateOccupancy("HALL", 50, Source.OFFICIAL);
        time = time.plusMinutes(5);
        m.updateOccupancy("HALL", 60, Source.OFFICIAL);
    }

    @Test
    void withSendingAheadOffNobodyIsSent() {
        load("preposition: off\nreinforce: 0 0\n");
        hallRising();
        assertFalse(m.tick().contains("STAGED"));
    }

    @Test
    void anAreaAlreadyCriticalIsLeftToReinforcement() {
        load("preposition: 15\nreinforce: 0 0\n");
        m.updateOccupancy("HALL", 80, Source.OFFICIAL);
        time = time.plusMinutes(5);
        m.updateOccupancy("HALL", 95, Source.OFFICIAL);
        assertFalse(m.tick().contains("STAGED"));
    }

    @Test
    void anAreaWithAUnitOnItsWayWithATaskGetsNobodyAhead() {
        load("preposition: 15\nreinforce: 0 0\n");
        m.reportIncident("MED", "HALL", "fainted", null, null); // the medic is sent with a task
        hallRising();
        assertFalse(m.tick().contains("STAGED"));
    }

    @Test
    void anOffDutyUnitStandingThereDoesNotCountAsCover() {
        load("preposition: 15\nreinforce: 0 0\n");
        u("G1").area = m.findArea("HALL");
        u("G1").status = UnitStatus.OFF_DUTY;
        hallRising();
        assertTrue(m.tick().contains("STAGED"));
    }

    @Test
    void withNoFreeUnitNobodyIsSentAhead() {
        load("preposition: 15\nreinforce: 0 0\n");
        for (Unit x : m.unitTree().inOrder()) x.status = UnitStatus.OFF_DUTY;
        hallRising();
        assertFalse(m.tick().contains("STAGED"));
    }

    @Test
    void aSectorsLastFreeUnitIsNotSentAheadIntoAnotherSector() {
        load("preposition: 15\nreinforce: 0 0\n");
        for (String id : new String[] {"C1", "C2", "M1", "G1"}) u(id).status = UnitStatus.OFF_DUTY;
        hallRising();
        assertFalse(m.tick().contains("STAGED"), "S1 is the South's only free unit");
    }

    // ------------------------------------------------------------------ sector cover

    @Test
    void coverGoesToTheBusiestPublicAreaOfTheEmptySectorAndSaysFromWhere() {
        load("cover: on\nreinforce: 0 0\narea: SIDE2 | Side two | South | HALL | 100\nlink: SIDE SIDE2 1\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("SIDE2", 30, Source.OFFICIAL);
        m.updateOccupancy("SIDE", 10, Source.OFFICIAL);
        String done = m.tick();
        assertTrue(done.contains("COVER South"), done);
        Unit mover = null;
        for (Unit x : m.unitTree().inOrder()) if ("SIDE2".equals(x.stagedFor)) mover = x;
        assertNotNull(mover, "sent to the busier SIDE2");
        assertEquals(
                "MOVE TO SIDE2 (Side two): South has no free unit. Cover it until told otherwise.",
                mover.inbox.last().text);
        assertEquals(mover.id + " moved from North to cover South (no free unit there)", lastReposition());
    }

    @Test
    void noUnitIsTakenFromASectorThatWouldThenBeEmpty() {
        load("cover: on\nreinforce: 0 0\n");
        u("S1").status = UnitStatus.OFF_DUTY;
        u("G1").status = UnitStatus.OFF_DUTY;
        for (String id : new String[] {"C2", "M1"}) u(id).status = UnitStatus.OFF_DUTY;
        assertFalse(m.tick().contains("COVER"), "C1 is the North's only free unit");
    }

    @Test
    void aSectorWithOnlyRestrictedAreasNeedsNoCover() {
        load("cover: on\nreinforce: 0 0\narea: VAULT | Vault | Back | STORE | 10 | restricted\nlink: HALL VAULT 1\n");
        String done = m.tick();
        assertFalse(done.contains("COVER Back"), done);
    }
}

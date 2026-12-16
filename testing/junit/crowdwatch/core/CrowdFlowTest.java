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
 * Crowd flow: when an area reaches HIGH, units in the areas next to it are told to hold people back, and a public
 * sign is drafted (naming a quiet alternative gate if there is one); when it calms down, they are told to let people
 * through again.
 */
class CrowdFlowTest {
    // G1 and G2 are gates of the North sector 4 min apart; HALL is next to G1; G3 is a gate in the South
    static final String VENUE = """
        venue: Flow
        code: flow
        thresholds: 40 70 90
        cover: off
        preposition: off
        reinforce: 0 0
        signs: on
        area: G1 | Gate one | North | GATE | 100
        area: G2 | Gate two | North | GATE | 100
        area: G3 | Gate three | South | GATE | 100
        area: HALL | Hall | North | HALL | 100
        area: PLAZA | Plaza | North | HALL | 100
        area: STORE | Store | North | STORE | 10 | restricted
        link: G1 HALL 2
        link: G1 G2 4
        link: HALL PLAZA 3
        link: HALL G3 20
        link: HALL STORE 1
        unit: A | Steward A | HALL | crowd-control
        unit: B | Steward B | G2 | crowd-control
        unit: C | Steward C | PLAZA | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String extra) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE + extra), true);
    }

    private String lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a.text;
        return null;
    }

    private String lastSign() {
        AutoRules.Announcement[] p = m.pendingAnnouncements();
        return p.length == 0 ? null : p[p.length - 1].text;
    }

    @Test
    void reachingHighTellsTheUnitsNextDoorToHoldPeopleBack() {
        load("");
        String result = m.updateOccupancy("G1", 75, Source.OFFICIAL).message;
        assertTrue(result.contains(" FLOW: 2 unit(s) told to hold people back."), result);
        assertEquals(
                "HOLD FLOW into G1 (Gate one, 75% HIGH): slow people going from HALL towards G1 - queue them or offer"
                        + " another way. You will be told when it is normal again.",
                m.findUnit("A").inbox.last().text);
        assertTrue(m.findUnit("B").inbox.last().text.startsWith("HOLD FLOW into G1"));
        assertTrue(m.findUnit("C").inbox.size() == 0, "the plaza is not next to the gate");
        assertEquals("Flow into G1 held: A, B told to slow people coming in", lastAlert(AlertKind.FLOW));
        assertTrue(m.findArea("G1").flowHeld);
    }

    @Test
    void theSignForABusyGateNamesAQuietGateNearbyInTheSameSector() {
        load("");
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        assertEquals(
                "Gate one is very busy. Please wait here or follow staff directions, or use Gate two.", lastSign());
    }

    @Test
    void noAlternativeIsNamedWhenTheOtherGateIsBusyToo() {
        load("");
        m.updateOccupancy("G2", 50, Source.OFFICIAL); // MODERATE: not a real alternative
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        assertEquals("Gate one is very busy. Please wait here or follow staff directions.", lastSign());
    }

    @Test
    void aHallGetsNoAlternativeEvenWithAQuietHallNextToIt() {
        load("");
        m.updateOccupancy("HALL", 75, Source.OFFICIAL);
        assertEquals("Hall is very busy. Please wait here or follow staff directions.", lastSign());
    }

    @Test
    void withSignsOffNoSignIsDrafted() {
        load("signs: off\n");
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        assertNull(lastSign());
    }

    @Test
    void goingFromHighToCriticalDoesNotTellThemAgain() {
        load("");
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        int before = m.findUnit("A").inbox.size();
        String result = m.updateOccupancy("G1", 95, Source.OFFICIAL).message;
        assertFalse(result.contains("FLOW"), result);
        assertEquals(before, m.findUnit("A").inbox.size());
    }

    @Test
    void calmingDownLetsPeopleThroughAgain() {
        load("");
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        m.updateOccupancy("G1", 30, Source.OFFICIAL);
        assertEquals(
                "FLOW NORMAL into G1: it is back to LOW. Let people through as usual.",
                m.findUnit("A").inbox.last().text);
        assertEquals("Flow into G1 back to normal (LOW)", lastAlert(AlertKind.FLOW));
        assertFalse(m.findArea("G1").flowHeld);
        assertNull(lastSign(), "the sign about the busy gate is withdrawn");
    }

    @Test
    void withNobodyNextDoorNothingIsSaidButTheFlowIsStillMarkedHeld() {
        load("");
        for (Unit u : m.unitTree().inOrder()) u.status = UnitStatus.OFF_DUTY;
        String result = m.updateOccupancy("G1", 75, Source.OFFICIAL).message;
        assertFalse(result.contains("FLOW"), result);
        assertNull(lastAlert(AlertKind.FLOW));
        assertTrue(m.findArea("G1").flowHeld);
    }

    @Test
    void aBusyUnitNextDoorIsToldToo() {
        load("");
        m.findUnit("A").status = UnitStatus.BUSY;
        m.updateOccupancy("G1", 75, Source.OFFICIAL);
        assertTrue(m.findUnit("A").inbox.last().text.startsWith("HOLD FLOW into G1"));
    }

    @Test
    void holdFlowOffAutomationOffAndRestrictedAreasHoldNothing() {
        load("holdflow: off\n");
        assertFalse(m.updateOccupancy("G1", 75, Source.OFFICIAL).message.contains("FLOW"));
        assertFalse(m.findArea("G1").flowHeld);
        load("");
        m.setAutomation(false);
        assertFalse(m.updateOccupancy("G1", 75, Source.OFFICIAL).message.contains("FLOW"));
        load("");
        assertFalse(m.updateOccupancy("STORE", 9, Source.OFFICIAL).message.contains("FLOW"));
        assertFalse(m.findArea("STORE").flowHeld);
    }
}

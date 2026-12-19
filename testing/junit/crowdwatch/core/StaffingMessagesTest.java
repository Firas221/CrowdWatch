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
 * What reinforcement, its release and sending ahead tell people: the unit's order, the officer's alert, the
 * result line, and how units are counted. {@link StaffingTest} covers who is chosen; this covers the words and the
 * counting, which a wrong number or a dropped clause would quietly break.
 */
class StaffingMessagesTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    private void load(String extra) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(StaffingTest.VENUE + extra), true);
    }

    private Unit u(String id) {
        return m.findUnit(id);
    }

    /** Texts of the REPOSITION alerts, newest first. */
    private java.util.List<String> repositions() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Alert a : m.alerts()) if (a.kind == AlertKind.REPOSITION) out.add(a.text);
        return out;
    }

    @Test
    void aReinforcementSaysWhoWasSentWhereAndHowManyAreThere() {
        load("");
        String result = m.updateOccupancy("HALL", 75, Source.SENSOR).message;
        assertTrue(result.contains(" REINFORCE: S1, C1 sent to HALL (2 of 2)."), result);
        assertEquals(
                java.util.List.of("Reinforcement for HALL (HIGH, 75%): S1, C1 sent - 2 of 2 units there"),
                repositions());
        assertEquals(
                "REINFORCE HALL (Hall, 75% HIGH): go there now via [SIDE -> HALL] (3 min). Help keep people moving and"
                        + " safe; report to the unit in charge there. You will be told when to return to SIDE.",
                u("S1").inbox.last().text);
        assertEquals(
                "Sent as reinforcement SIDE -> HALL (HIGH)", u("S1").history.getLast().text);
    }

    @Test
    void aShortAreaSaysWhyAndSaysItOncePerLevel() {
        load("reinforce: 3 4\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        assertEquals(
                "Reinforcement for HALL (HIGH, 75%): S1, C1 sent - 2 of 3 units there; no other suitable unit within"
                        + " 10 min walk - send one from further away if needed, or call units back on duty",
                repositions().getFirst());
        int before = repositions().size();
        m.updateOccupancy("HALL", 78, Source.SENSOR); // still HIGH, still short: already said
        assertEquals(before, repositions().size());
        m.updateOccupancy("HALL", 95, Source.SENSOR); // CRITICAL: any distance, the unskilled G1 too
        assertEquals(
                "Reinforcement for HALL (CRITICAL, 95%): C2, G1 sent - 4 of 4 units there",
                repositions().getFirst());
    }

    @Test
    void withNobodyFreeTheOfficerIsToldOncePerLevel() {
        load("");
        for (Unit x : m.unitTree().inOrder()) x.status = UnitStatus.OFF_DUTY;
        String result = m.updateOccupancy("HALL", 75, Source.SENSOR).message;
        assertFalse(result.contains("REINFORCE"), result);
        assertEquals(
                java.util.List.of("HALL (HIGH) has 0 of 2 units; no more free units: call units back on duty"),
                repositions());
        m.updateOccupancy("HALL", 80, Source.SENSOR);
        time = time.plusMinutes(1);
        m.tick();
        assertEquals(1, repositions().size(), "said once at HIGH");
        m.updateOccupancy("HALL", 95, Source.SENSOR);
        assertEquals(
                "HALL (CRITICAL) has 0 of 4 units; no more free units: call units back on duty",
                repositions().getFirst());
    }

    @Test
    void aBusyUnitCountsWhereItsTaskIsNotWhereItStands() {
        load("");
        m.reportIncident("MED", "HALL", "fainted", null, null); // the medic goes to HALL with a task
        Unit medic = u("M1");
        assertEquals(UnitStatus.BUSY, medic.status);
        assertEquals(1, AutoRulesProbe.unitsAt(m, "HALL"));
        assertEquals("PLAZA", medic.area.id, "still walking there");
        assertEquals(1, AutoRulesProbe.unitsAt(m, "PLAZA"), "C1 only: the medic counts at HALL");
        String result = m.updateOccupancy("HALL", 75, Source.SENSOR).message;
        assertTrue(result.contains(" REINFORCE: S1 sent to HALL (2 of 2)."), result);
    }

    @Test
    void offDutyAndUnreachableUnitsDoNotCount() {
        load("");
        u("C1").area = m.findArea("HALL");
        assertEquals(1, AutoRulesProbe.unitsAt(m, "HALL"));
        u("C1").status = UnitStatus.OFF_DUTY;
        assertEquals(0, AutoRulesProbe.unitsAt(m, "HALL"));
        u("C1").status = UnitStatus.UNREACHABLE;
        assertEquals(0, AutoRulesProbe.unitsAt(m, "HALL"));
    }

    @Test
    void aReleasedUnitIsToldToGoBackAndTheOfficerIsToldToo() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        m.updateOccupancy("HALL", 30, Source.SENSOR);
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                "STAND DOWN reinforcement at HALL: it has been calm for 10 min. Return to your post at SIDE.",
                u("S1").inbox.last().text);
        assertEquals("Reinforcement at HALL over: back to SIDE", u("S1").history.getLast().text);
        assertTrue(
                repositions().contains("S1 released from reinforcement at HALL, back to SIDE"),
                repositions().toString());
        assertTrue(repositions().contains("C1 released from reinforcement at HALL, back to PLAZA"));
    }

    @Test
    void aUnitWhosePostIsWhereItReinforcedIsToldToStay() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        u("S1").home = "HALL"; // as if its post had been here all along
        m.updateOccupancy("HALL", 30, Source.SENSOR);
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(
                "STAND DOWN reinforcement at HALL: it has been calm for 10 min. Stay where you are.",
                u("S1").inbox.last().text);
        assertEquals("HALL", u("S1").area.id);
    }

    @Test
    void aBusyReinforcementWaitsAndAnOffDutyOneIsReleasedQuietly() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        u("S1").status = UnitStatus.OFF_DUTY;
        m.updateOccupancy("HALL", 30, Source.SENSOR);
        int messages = u("S1").inbox.size();
        time = time.plusMinutes(10);
        String done = m.tick();
        assertNull(u("S1").reinforcing);
        assertNull(u("S1").home);
        assertEquals(messages, u("S1").inbox.size(), "off duty: not told");
        assertFalse(done.contains("RELEASED S1"), done);
        assertTrue(done.contains("RELEASED C1"), done);
    }

    @Test
    void aReinforcementOfAnAreaThatNoLongerExistsIsReleased() {
        load("reinforcehold: 10\n");
        m.updateOccupancy("HALL", 75, Source.SENSOR);
        m.updateOccupancy("HALL", 30, Source.SENSOR); // calm, but not yet for the hold time
        u("S1").reinforcing = "GONE";
        String done = m.tick();
        assertFalse(done.contains("RELEASED C1"), done);
        assertTrue(done.contains("RELEASED S1"), done);
        assertEquals(
                "STAND DOWN reinforcement at ?: it has been calm for 10 min. Return to your post at SIDE.",
                u("S1").inbox.last().text);
        assertTrue(repositions().contains("S1 released from reinforcement at ?, back to SIDE"));
    }

    @Test
    void anAreaFillingTowardsCriticalGetsAUnitAheadWithItsReason() {
        load("preposition: 15\nreinforce: 0 0\n");
        m.updateOccupancy("HALL", 50, Source.SENSOR);
        time = time.plusMinutes(5);
        m.updateOccupancy("HALL", 60, Source.SENSOR); // 2 a minute: 90 in 15 min
        String done = m.tick();
        assertTrue(done.contains("STAGED "), done);
        Unit sent = null;
        for (Unit x : m.unitTree().inOrder()) if ("HALL".equals(x.stagedFor)) sent = x;
        assertNotNull(sent, done);
        assertEquals(
                "MOVE TO HALL (Hall): crowd expected to reach CRITICAL in about 15 min. Be there before it does; no task yet.",
                sent.inbox.last().text);
        assertTrue(repositions().contains(sent.id + " sent ahead to HALL: CRITICAL expected in about 15 min"));
        time = time.plusMinutes(1);
        assertFalse(m.tick().contains("STAGED"), "already has a unit on its way");
    }

    @Test
    void anAreaFillingSlowerThanTheHorizonGetsNobody() {
        load("preposition: 10\nreinforce: 0 0\n");
        m.updateOccupancy("HALL", 50, Source.SENSOR);
        time = time.plusMinutes(5);
        m.updateOccupancy("HALL", 60, Source.SENSOR); // 15 min away: beyond 10
        assertFalse(m.tick().contains("STAGED"));
    }

    @Test
    void aUnitSentAheadIsFreeAgainAfterTheStagingTime() {
        load("preposition: 15\nreinforce: 0 0\n");
        u("C1").stagedFor = "HALL";
        u("C1").stagedAt = time;
        time = time.plusMinutes(AutoRules.STAGE_MINUTES - 1);
        m.tick();
        assertEquals("HALL", u("C1").stagedFor);
        time = time.plusMinutes(1);
        m.tick();
        assertNull(u("C1").stagedFor);
    }
}

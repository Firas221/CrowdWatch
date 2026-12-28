package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The control room knows that a place is dangerous, and somebody of the staff stands in it. Whoever was around the place was told
 * to let nobody in; whoever was inside read nothing.
 */
class InTheDangerousPlaceTest {
    private static final String SMOKE = "BAR is not safe (smoke)",
            GET_OUT = "GET OUT of BAR and take everybody with you: " + SMOKE + ". Go to HALL by [BAR -> HALL] (1 min). Tell the "
                    + "control room when you are out.",
            LET_NOBODY_IN = "LET NOBODY INTO BAR any more, because " + SMOKE + ". Let everybody out.";

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void s1StandsInBar() {
        m = load(NobodyIntoDangerTest.VENUE);
        assertTrue(m.moveUnit("S1", "BAR", null).ok);
    }

    private CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    private Unit unit(String id) {
        return m.findUnit(id);
    }

    private String last(String unit) {
        UnitMessage x = unit(unit).inbox.last();
        return x == null ? "" : x.text;
    }

    private int orders(String unit, String start) {
        int n = 0;
        var in = unit(unit).inbox;
        for (int k = 0; k < in.size(); k++) if (in.get(k).text.startsWith(start)) n++;
        return n;
    }

    private Alert alert(String text) {
        for (Alert a : m.alerts()) if (a.text.contains(text)) return a;
        return null;
    }

    private void minutes(int n) {
        for (int k = 0; k < 4 * n; k++) {
            time = time.plusSeconds(15);
            m.tick();
        }
    }

    private Result smoke() {
        Result r = m.block("BAR", null, "smoke", true, "Ann");
        assertTrue(r.ok, r.message);
        return r;
    }

    // ------------------------------------------------------------------ the order

    @Test
    void whoeverStandsInsideIsToldToGetOutAndTheControlRoomHearsWhoItIs() {
        Result r = smoke();
        assertEquals(GET_OUT, last("S1"));
        assertEquals(MessageKind.HOLD, unit("S1").inbox.last().kind, "an order, so it is heard");
        assertEquals(GET_OUT, m.getOut(unit("S1")));
        assertTrue(r.message.contains("unless you choose the unit yourself. S1 told to get out and to take everybody along."), r.message);
        assertNotNull(alert("In BAR, which is not safe (smoke): S1 told to get out"));
        assertEquals("S1", m.dangers().getFirst()[6], "the lists of the consoles say who is still there");
        assertNull(m.getOut(unit("M1")), "at GATE");
        minutes(5);
        assertEquals(1, orders("S1", "GET OUT"), "once: the phone goes on sounding until somebody has pressed Seen");
    }

    @Test
    void whoIsOutLetsNobodyInAndWhoGoesBackHearsItAgain() {
        smoke();
        Result r = m.reportPosition("S1", "HALL");
        assertEquals("S1 is now at HALL.", r.message);
        assertEquals(LET_NOBODY_IN, last("S1"));
        assertNull(m.getOut(unit("S1")));
        assertEquals("", m.dangers().getFirst()[6]);
        r = m.reportPosition("S1", "BAR");
        assertEquals("S1 is now at BAR. " + GET_OUT, r.message);
        assertEquals(GET_OUT, last("S1"));
        m.reportPosition("S1", "GATE"); // further away than the next area
        assertEquals("Unit S1 moved from GATE to BAR. It was told: " + GET_OUT, m.moveUnit("S1", "BAR", null).message);
        assertEquals(3, orders("S1", "GET OUT"));
        assertTrue(m.unblock("BAR", null, "Ann").ok);
        assertEquals("OPEN AGAIN: BAR is back to LOW. Let people through as usual.", last("S1"));
        assertNull(m.getOut(unit("S1")));
    }

    @Test
    void aBlockedDoorIsNoReasonToLeaveAndWhatIsOnlyBlockedAnyMoreIsNotCalledOpen() {
        m.block("BAR", null, "door jammed", false, "Ann");
        assertEquals("", last("S1"));
        m.moveUnit("P1", "HALL", null);
        smoke();
        assertEquals(GET_OUT, last("S1"));
        assertEquals(LET_NOBODY_IN, last("P1"));
        m.block("BAR", null, "door jammed", false, "Ann");
        String blocked = "STILL BLOCKED: BAR (door jammed). Lead nobody through it, but you need not hold people back any more.";
        assertEquals(blocked, last("S1"));
        assertEquals(blocked, last("P1"));
    }

    @Test
    void whoIsAboutToLeaveAnywayGoesOnAfterwards() {
        m.reportIncident("CROWD", "GATE", "", "", null);
        assertEquals("S1", m.findIncident(1001).unitId);
        smoke();
        assertEquals(
                "GET OUT of BAR if you are still there, and take everybody with you: " + SMOKE + ". Then go on to I1001 at GATE.",
                last("S1"));
        // the same for somebody who is on the way without a task
        m.moveUnit("P1", "BAR", null);
        m.unblock("BAR", null, "Ann");
        m.onTheWay.sent(unit("P1"), m.findArea("GATE"));
        unit("P1").area = m.findArea("GATE");
        smoke();
        assertEquals("GET OUT of BAR if you are still there, and take everybody with you: " + SMOKE + ". Then go on to GATE.", last("P1"));
    }

    @Test
    void whomAPersonHasSentInIsToldWhenTheTaskIsDone() {
        m.moveUnit("S1", "GATE", null);
        smoke();
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        assertNull(m.findIncident(1001).unitId, "nobody is sent there");
        assertTrue(m.reassign(1001, "M1", "it has masks").ok);
        assertTrue(m.confirmOnScene(1001).ok);
        minutes(1);
        assertEquals("BAR", unit("M1").area.id);
        assertEquals(0, orders("M1", "GET OUT"), "the control room has decided that it goes in");
        assertNull(m.getOut(unit("M1")));
        m.resolve(1001, "carried out");
        assertEquals(GET_OUT, last("M1"));
        assertEquals(0, orders("P1", "GET OUT"));
    }

    @Test
    void anAlarmAloneMayBeFalseUntilAnOfficerNamesItsPlace() {
        m.alarm("BAR", "Smoke");
        assertEquals(0, orders("S1", "GET OUT"), last("S1"));
        assertEquals("S1", m.findIncident(1001).unitId, "it looks what is there");
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        Incident i = m.findIncident(1002);
        assertEquals("M1", i.unitId, "as long as it may be false somebody is sent to him");
        // the officer evacuates another part, because of the smoke in BAR
        Result r = m.evacuate("Lanes", "Ann", "BAR");
        assertTrue(r.ok, r.message);
        assertNotNull(alert("BAR (Smoke): confirmed by Ann, nobody is sent there any more"));
        assertTrue(last("M1").startsWith("STOP before BAR") || orders("M1", "STOP before BAR") == 1, last("M1"));
        assertTrue(r.message.contains(" S1 told to get out and to take everybody along."), r.message);
        assertTrue(
                last("S1").startsWith("GET OUT of BAR and take everybody with you: BAR is not safe (Smoke). Go to HALL by [BAR -> HALL]"
                        + " (1 min). Tell the control room when you are out. EVACUATION of Lanes in progress: "),
                last("S1"));
        m.sos("BAR", null, "help");
        assertNull(m.findIncident(1003).unitId, "nor for an SOS");
        // a door that is jammed there as well does not make it less certain
        m.block("BAR", null, "door jammed", false, "Ann");
        assertNotNull(m.getOut(unit("S1")));
        m.unblock("BAR", null, "Ann");
        assertNull(m.getOut(unit("S1")));
    }

    @Test
    void theOfficersWordCountsUntilTheAlarmIsOver() {
        m.alarm("BAR", "Smoke");
        m.evacuate("Lanes", "Ann", "BAR");
        m.endEvacuation("Ann");
        assertNotNull(m.getOut(unit("S1")), "it burns outside the zone that was evacuated");
        assertTrue(m.decideProposal(false, "Ann", "Inside").ok);
        assertNull(m.getOut(unit("S1")));
        m.alarm("BAR", "Smoke");
        assertNull(m.getOut(unit("S1")), "another alarm, which may be false");
    }

    // ------------------------------------------------------------------ with an evacuation

    @Test
    void anEvacuationSomewhereElseDoesNotKeepAnybodyInTheSmoke() {
        smoke();
        m.evacuate("Lanes", "Ann");
        assertTrue(last("S1").startsWith(GET_OUT + " EVACUATION of Lanes in progress: "), last("S1"));
        m.endEvacuation("Ann");
        assertEquals(GET_OUT, last("S1"), "not \"resume normal duties\"");
    }

    @Test
    void whoeverIsInTheZoneIsToldTheWayOfThePlan() {
        m.updateOccupancy("BAR", 40, Source.STAFF);
        smoke();
        Result r = m.evacuate("Inside", "Ann");
        assertTrue(last("S1").startsWith("EVACUATE Inside: guide everyone from BAR to exit GATE"), last("S1"));
        assertNull(m.getOut(unit("S1")));
        assertFalse(r.message.contains("told to get out"), r.message);
        m.endEvacuation("Ann");
        assertEquals(GET_OUT, last("S1"), "the mark stays: only the evacuation is over");
    }

    // ------------------------------------------------------------------ the way out

    @Test
    void theWayOutLeadsToASafePlaceAndRatherNotIntoACrush() {
        m.setAutomation(false); // or P1 is sent to HALL
        m.moveUnit("P1", "BAR", null);
        m.updateOccupancy("HALL", 95, Source.STAFF);
        smoke();
        assertTrue(m.getOut(unit("P1")).contains("Go to STAGE by [BAR -> STAGE] (1 min)."), m.getOut(unit("P1")));
        m.block("STAGE", null, "smoke", true, "Ann");
        assertTrue(m.getOut(unit("P1")).contains("Go to HALL by [BAR -> HALL] (1 min)."), "still better than to stay");
        m.block("HALL", null, "smoke", true, "Ann");
        assertTrue(m.getOut(unit("P1")).contains("The map shows no safe way out: ask the control room."), m.getOut(unit("P1")));
        m.unblock("HALL", null, "Ann");
        m.block("GATE", null, "smoke", true, "Ann");
        assertTrue(m.getOut(unit("M1")).contains("Go outside, or to HALL by [GATE -> HALL] (1 min)."), m.getOut(unit("M1")));
        m.block("HALL", null, "smoke", true, "Ann");
        assertTrue(m.getOut(unit("M1")).contains("(smoke). Go outside. Tell the control room"), m.getOut(unit("M1")));
    }

    @Test
    void whoeverMarksItHearsThatNobodyIsThereForThePeople() {
        m.moveUnit("S1", "GATE", null);
        assertFalse(smoke().message.contains("NO UNIT"), "nobody is there at all");
        m.updateOccupancy("BAR", 40, Source.STAFF);
        assertTrue(smoke().message.contains(" NO UNIT is there to bring 40 people out: use the loudspeakers, or evacuate BAR."));
        assertFalse(m.block("BAR", null, "door jammed", false, "Ann").message.contains("NO UNIT"));
    }

    @Test
    void aSilentPhoneIsNamed() {
        for (int k = 0; k < 40; k++) {
            time = time.plusSeconds(3);
            m.devicePoll("M1");
        }
        String r = smoke().message;
        assertTrue(r.contains("S1 told to get out and to take everybody along. CALL S1 BY RADIO NOW: it has no phone connected."), r);
        assertNotNull(alert("S1 told to get out. CALL S1 BY RADIO NOW"));
    }

    // ------------------------------------------------------------------ shifts, restarts

    @Test
    void whoComesOnDutyIsNotSentIntoTheSmokeAndWhoIsInsideIsNotSignedOff() {
        m = load(NobodyIntoDangerTest.VENUE.replace("unit: S1 | Steward | GATE | crowd-control", "unit: S1 | Steward | BAR | crowd-control | 10:00-10:10"));
        m.tick();
        smoke();
        minutes(12);
        assertEquals(UnitStatus.AVAILABLE, unit("S1").status, "nobody has heard yet that it is out");
        m.reportPosition("S1", "GATE");
        minutes(1);
        assertEquals(UnitStatus.OFF_DUTY, unit("S1").status);
        m.moveUnit("S1", "BAR", null);
        assertNull(m.getOut(unit("S1")), "off duty: it is at home");
        time = time.toLocalDate().plusDays(1).atTime(10, 0, 5);
        m.tick();
        assertEquals(1, orders("S1", "Your shift (10:00-10:10) has started. DO NOT GO INTO BAR if you are not there yet: " + SMOKE
                + ". Tell the control room where you are."));
        assertEquals(GET_OUT, last("S1"), "and if it is there");
    }

    @Test
    void afterARestartItIsStillKnown(@TempDir Path dir) throws Exception {
        m.alarm("STAGE", "Fire");
        m.evacuate("Lanes", "Ann", "STAGE");
        m.endEvacuation("Ann");
        smoke();
        m.moveUnit("P1", "STAGE", null);
        Database db = new Database(dir.resolve("into").toString());
        db.save(m);
        m = new CrowdMonitor(() -> time);
        assertTrue(db.load(m));
        db.close();
        assertEquals(1, orders("S1", "GET OUT of BAR"), "it stands on the phone again");
        assertNotNull(m.getOut(unit("P1")), "the officer's word about the alarm is known as well");
        m.tick();
        assertEquals(1, orders("S1", "GET OUT of BAR"));
        assertEquals(1, orders("P1", "GET OUT of STAGE"));
    }

    // ------------------------------------------------------------------ who only waits in front of it

    /** M1 is on the way to somebody in BAR when the smoke is seen, and waits before it. */
    private Incident m1WaitsBefore() {
        m.moveUnit("S1", "GATE", null);
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        smoke();
        Incident i = m.findIncident(1001);
        assertEquals(SMOKE, m.stopped(i));
        return i;
    }

    // the control room read that M1 was with him, and was not asked any more whether somebody goes in
    @Test
    void onSceneInFrontOfTheFireIsNotOnScene() {
        Incident i = m1WaitsBefore();
        Result r = m.confirmOnScene(1001);
        assertFalse(r.ok);
        assertEquals("NOT DONE: M1 was told to stop before BAR. If it is inside, or goes in, press \"Send in\" first.", r.message);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertEquals(SMOKE, m.stopped(i), "somebody still has to decide");
        assertTrue(m.decideStopped(1001, true).ok);
        assertTrue(m.confirmOnScene(1001).ok);
        assertEquals(0, orders("M1", "GET OUT"));
    }

    @Test
    void whoSaysThatItIsInsideIsInsideAndIsToldToComeOut() {
        Incident i = m1WaitsBefore();
        assertTrue(m.confirmOnScene(1001, true).ok);
        assertEquals(IncidentStatus.ON_SCENE, i.status);
        Alert a = alert("M1 IS INSIDE BAR for I1001, although it was told to stop before it: " + SMOKE);
        assertNotNull(a);
        assertEquals(AlertKind.EVACUATION, a.kind, "it sounds");
        minutes(1);
        assertEquals(GET_OUT, last("M1"));
    }

    // it was opened again while they were far away, and they are sent back to their post there: "GET OUT" was the last they had heard
    @Test
    void whoWasFarAwayWhenItWasSafeAgainHearsItWhenTheyAreBack() {
        smoke();
        m.reportPosition("S1", "GATE");
        assertTrue(m.unblock("BAR", null, "Ann").ok);
        assertEquals(0, orders("S1", "OPEN AGAIN"), "from there nobody goes in");
        m.reportPosition("S1", "BAR");
        assertEquals("OPEN AGAIN: BAR is back to LOW. Let people through as usual.", last("S1"));
        assertEquals(1, orders("S1", "GET OUT"));
    }

    // they had got out, as they were told, and the task on the phone led them back in
    @Test
    void whoHasGotOutIsNotLedBackInByTheTaskThere() {
        m.moveUnit("M1", "BAR", null);
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        Incident i = m.findIncident(1001);
        assertEquals("M1", i.unitId);
        assertTrue(m.acknowledge("M1").ok);
        smoke();
        assertNull(m.stopped(i), "it is there already");
        assertEquals(GET_OUT, last("M1"));
        m.reportPosition("M1", "HALL");
        assertEquals(SMOKE, m.stopped(i));
        assertTrue(m.undecided(i), "the control room is asked whether it goes in again");
        assertEquals(1, orders("M1", "STOP before BAR: " + SMOKE));
        assertNull(i.acknowledged, "that it has read this");
        // and whoever goes in again by itself is not told to go on, as if it were safe
        m.acknowledge("M1");
        m.reportPosition("M1", "BAR");
        assertNull(m.stopped(i));
        assertNotNull(alert("M1 IS INSIDE BAR for I1001, although it was told to stop before it: " + SMOKE));
        assertEquals(0, orders("M1", "GO ON"));
        assertEquals("", m.goesOn(i));
        assertEquals(GET_OUT, last("M1"));
        assertNotNull(i.acknowledged);
    }

    // it counted as standing in the fire from then on, and got the next SOS there
    @Test
    void whoWaitedOutsideWhenTheTaskEndedDoesNotCountAsInside() {
        m1WaitsBefore();
        assertTrue(m.resolve(1001, "he came out by himself").ok);
        assertEquals("GATE", unit("M1").area.id);
        assertNull(m.getOut(unit("M1")));
        m.sos("BAR", null, "help");
        assertNull(m.findIncident(1002).unitId, "nobody is there");
    }
}

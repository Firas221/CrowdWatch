package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A fire breaks out where a unit is going. It is told to stop, and from then on nothing it reads leads it in, no reminder and
 * no later order, until a person decides or the danger is over. The same for units that go there without a task.
 */
class StopBeforeTheFireTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    // M1 is on the way to somebody unwell in BAR
    Incident i;
    // how many messages M1 had when it was told to stop
    int before;

    @BeforeEach
    void load() {
        m = load(NobodyIntoDangerTest.VENUE);
    }

    private CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    private void fireWhileM1IsOnTheWay() {
        assertTrue(m.reportIncident("MED", "BAR", "a man, 40", "", null).ok);
        i = m.findIncident(1001);
        assertEquals("M1", i.unitId);
        assertTrue(m.acknowledge("M1").ok);
        time = time.plusSeconds(20);
        before = m.findUnit("M1").inbox.size();
        m.alarm("BAR", "Fire");
        assertTrue(m.evacuate("Inside", "Ann").ok);
        assertEquals("BAR is being evacuated (Fire)", m.stopped(i));
        assertTrue(m.undecided(i));
    }

    private static final String STOP = "STOP before BAR: BAR is being evacuated (Fire). Do not put yourself at risk; tell the"
            + " control room what you see. It decides whether you go in for I1001.";

    private void minutes(int n) {
        for (int k = 0; k < 4 * n; k++) {
            time = time.plusSeconds(15);
            m.tick();
        }
    }

    private List<String> told(String unit) {
        List<String> l = new ArrayList<>();
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) l.add(in.get(k).text);
        return l;
    }

    private String last(String unit) {
        UnitMessage x = m.findUnit(unit).inbox.last();
        return x == null ? "" : x.text;
    }

    private Alert alert(AlertKind kind, String text) {
        for (Alert a : m.alerts()) if (a.kind == kind && a.text.contains(text)) return a;
        return null;
    }

    private int count(String text) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.text.contains(text)) n++;
        return n;
    }

    private boolean history(String text) {
        for (HistoryEntry h : i.history) if (h.text.equals(text)) return true;
        return false;
    }

    // ------------------------------------------------------------------ the unit with the task

    @Test
    void theStopIsAcknowledgedByItselfAndNoReminderLeadsIntoTheFire() {
        fireWhileM1IsOnTheWay();
        assertNull(i.acknowledged, "that the task was acknowledged before says nothing about the order to stop");
        assertTrue(told("M1").contains(STOP));
        minutes(2);
        assertTrue(told("M1").contains("REMINDER - not acknowledged: " + STOP), told("M1").toString());
        for (String t : told("M1").subList(before, told("M1").size()))
            assertFalse(t.startsWith("TASK") || t.contains("Route:") || t.contains("On scene"), t);
    }

    // pressed where there is no network, for the task; it arrived after the order to stop, and counted for that
    @Test
    void aLatePressSaysNothingAboutANewerOrder() {
        assertTrue(m.reportIncident("MED", "BAR", "a man, 40", "", null).ok);
        i = m.findIncident(1001);
        String task = m.orderSign(i);
        m.updateOccupancy("HALL", 60, Source.STAFF); // the way takes longer now, but nobody was told another one
        assertEquals(task, m.orderSign(i));
        m.alarm("BAR", "Fire");
        m.evacuate("Inside", "Ann");
        String stop = m.orderSign(i);
        assertEquals("NOT ACKNOWLEDGED: there is a newer order. Read it, then press again.", m.acknowledge("M1", task).message);
        assertNull(i.acknowledged);
        minutes(2);
        assertTrue(told("M1").contains("REMINDER - not acknowledged: " + STOP), told("M1").toString());
        assertEquals("M1 acknowledged I1001.", m.acknowledge("M1", stop).message);
        assertTrue(m.acknowledge("M1", task).ok, "once it is acknowledged a late press changes nothing");
        // by radio, or from a program that does not say what the unit has read
        m.decideStopped(1001, true);
        assertNull(i.acknowledged);
        assertFalse(m.acknowledge("M1", stop).ok);
        assertTrue(m.acknowledge("M1", "").ok);
        // another task: the press was for the one before
        m.resolve(1001, "");
        m.reportIncident("MED", "GATE", "", "", null);
        assertEquals("M1", m.findIncident(m.activeIncident("M1").id).unitId);
        assertFalse(m.acknowledge("M1", stop).ok);
        assertTrue(m.acknowledge("M1").ok);
        // and another unit: what one has understood says nothing about the next
        String his = m.orderSign(m.activeIncident("M1"));
        m.resolve(m.activeIncident("P1").id, ""); // it had looked what the alarm is about
        m.findUnit("P1").area = m.findUnit("M1").area;
        m.findUnit("P1").skills.addLast("first-aid");
        Result r = m.reassign(m.activeIncident("M1").id, "P1", "");
        assertTrue(r.ok, r.message);
        assertNotEquals(his, m.orderSign(m.activeIncident("P1")));
    }

    @Test
    void whoDoesNotAnswerMayBeInsideAndNobodyElseIsSent() {
        fireWhileM1IsOnTheWay();
        minutes(4);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("M1").status);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNull(m.stopped(i));
        assertNotNull(
                alert(
                        AlertKind.EVACUATION,
                        "M1 did not answer I1001 twice: marked UNREACHABLE, nobody else is sent: BAR is being evacuated (Fire). TELL"
                                + " THE EMERGENCY SERVICES: this person may not get out alone. If one of your units must go, choose it"
                                + " yourself. M1 MAY BE IN BAR: call it by radio, and tell the emergency services if it does not answer"),
                "of a kind that sounds at the consoles");
        assertTrue(history("M1 did not answer twice: marked UNREACHABLE, the task waits again"));
    }

    // one press on the wrong button told every unit that the danger was over, and M1 to go into the fire
    @Test
    void theQuestionBeforeTheEndSaysWhoGoesInThen() {
        fireWhileM1IsOnTheWay();
        String units = "M1 goes on into BAR at once. P1 goes on into BAR at once."; // to him, and to look what the alarm is about
        String all = "From then on routes and units lead through BAR (Fire) again. " + units;
        assertEquals(all, m.ifEvacuationEnded(null));
        assertEquals(all, m.ifEvacuationEnded(m.evacuationZone()));
        m.evacuate("GATE", "Ann");
        assertEquals("", m.ifEvacuationEnded("GATE"), "the fire is not there");
        m.block("BAR", null, "smoke", true, "Bob");
        assertEquals("", m.ifEvacuationEnded(null), "what a person has marked as dangerous stays so, and they wait");
        m.endEvacuation("Ann");
        assertEquals("", m.ifEvacuationEnded(null));
        assertEquals("BAR is not safe (smoke)", m.stopped(m.activeIncident("M1")));
        assertFalse(told("M1").stream().anyMatch(t -> t.startsWith("GO ON: ")), told("M1").toString());
        assertEquals(units, m.ifOpened("BAR"));
        m.unblock("BAR", null, "Bob");
        assertTrue(told("M1").stream().anyMatch(t -> t.startsWith("GO ON: ")), told("M1").toString());
    }

    // the fire zone is proposed while a smaller one is evacuated already: the dismissal lets M1 in, and did not say so
    @Test
    void theQuestionBeforeADismissalAndAnOpeningSaysItToo() {
        assertTrue(m.reportIncident("MED", "BAR", "a man, 40", "", null).ok);
        m.alarm("BAR", "Fire");
        m.evacuate("BAR", "Ann");
        assertTrue(told("M1").contains(STOP));
        String goIn = "M1 goes on into BAR at once. P1 goes on into BAR at once.";
        assertEquals("From then on routes and units lead through BAR (Fire) again. " + goIn, m.proposals().getFirst()[3]);
        assertEquals(goIn, m.ifOpened("BAR"));
        assertEquals("", m.ifOpened("HALL"));
        assertEquals("", m.ifOpened("NOWHERE"));
        m.block("BAR", null, "smoke", true, "Bob");
        assertEquals("", m.proposals().getFirst()[3], "what a person has marked as dangerous stays so, and M1 waits");
        m.block("BAR", null, "smoke", false, "Bob");
        assertEquals(goIn, m.proposals().getFirst()[3], "no way leads through it then, but it is not dangerous any more");
        m.decideProposal(false, "Ann", null);
        assertTrue(told("M1").stream().anyMatch(t -> t.startsWith("GO ON: ")), told("M1").toString());
    }

    // a second fire is reported while an officer reads the question whether the first is over
    @Test
    void thatTheDangerIsOverIsSaidOnlyOfWhatThePersonHasSeen() {
        fireWhileM1IsOnTheWay();
        String seen = m.dangerState();
        m.updateOccupancy("GATE", 60, Source.STAFF);
        m.reportIncident("INFO", "GATE", "Where is the exit?", "", null);
        minutes(1);
        assertEquals(seen, m.dangerState(), "what has nothing to do with a danger does not get in the way");
        m.alarm("DOCK", "Smoke");
        Result r = m.ifStill(seen, m::dangerState, () -> m.endEvacuation("Ann"));
        assertEquals("NOT DONE: something has changed since you were asked. Look at it, then decide again.", r.message);
        assertFalse(r.ok);
        assertEquals("Inside", m.evacuationZone());
        assertEquals(2, m.dangers().size());
        assertNotNull(m.stopped(i));
        assertTrue(m.ifStill(m.dangerState(), m::dangerState, () -> m.endEvacuation("Ann")).ok, "whoever has seen both");
        assertNull(m.evacuationZone());
        // programs that ask nobody do not say what they have seen
        for (String none : new String[] {null, "", " "})
            assertEquals("done", m.ifStill(none, m::dangerState, () -> Result.ok("done")).message);
    }

    @Test
    void everythingThatIsNewInADangerIsAReasonToLookAgain() {
        assertTrue(m.reportIncident("MED", "BAR", "a man, 40", "", null).ok);
        Runnable[] news = {
            () -> m.alarm("BAR", "Fire"),
            () -> m.alarm("BAR", "Fire"), // a second detector: it is no false alarm
            () -> m.evacuate("BAR", "Ann"),
            () -> m.evacuate("Lanes", "Ann"),
            () -> m.decideStopped(1001, false),
            () -> m.block("BAR", null, "smoke", false, "Bob"),
            () -> m.block("BAR", null, "smoke", true, "Bob"),
            () -> m.block("HALL", "GATE", "door jammed", false, "Bob"),
            () -> m.unblock("BAR", null, "Bob"),
            () -> m.endEvacuation("Ann", "Lanes"),
            () -> m.endEvacuation("Ann")
        };
        for (int k = 0; k < news.length; k++) {
            String before = m.dangerState();
            news[k].run();
            assertNotEquals(before, m.dangerState(), "news " + k);
        }
    }

    @Test
    void whileItWaitsTheControlRoomIsAskedAgainAndTheUnitIsNotPushed() {
        fireWhileM1IsOnTheWay();
        m.acknowledge("M1");
        assertEquals("waits before BAR - decide", m.device(i));
        int had = told("M1").size();
        minutes(2);
        assertNotNull(
                alert(
                        AlertKind.EVACUATION,
                        "M1 has been waiting before BAR for 2 min (I1001 Medical): BAR is being evacuated (Fire). Decide whether"
                                + " somebody goes in"));
        minutes(40);
        assertEquals(5, count("M1 has been waiting before BAR"), "every two minutes, but not for ever");
        assertEquals(had, told("M1").size(), "not \"press On scene when you arrive\": " + told("M1"));
        assertEquals(0, count("sent as backup"));
        assertEquals("M1", i.unitId);
    }

    @Test
    void whoOnlyLooksAfterTheAlarmStopsAsWellButNobodyIsAskedToDecide() {
        m.alarm("BAR", "Fire");
        i = m.findIncident(1001);
        String unit = i.unitId;
        m.evacuate("Inside", "Ann");
        assertEquals("BAR is being evacuated (Fire)", m.stopped(i));
        assertTrue(told(unit).stream().anyMatch(t -> t.startsWith("STOP before BAR")));
        m.acknowledge(unit);
        assertEquals("waits before BAR", m.device(i));
        assertFalse(m.undecided(i));
        minutes(20);
        assertNotNull(alert(
                AlertKind.FOLLOW_UP,
                unit + " is on the way to I1001 (SOS - person in danger) at BAR and was told to stop before it: BAR is being"
                        + " evacuated (Fire). Ask it what it sees"));
        assertEquals(0, count("ecide whether somebody goes in"), "in every fire alarm; soon nobody would read it any more");
        assertTrue(m.decideStopped(1001, true).ok, "a person can still send it in");
    }

    @Test
    void aPersonSendsItIn() {
        fireWhileM1IsOnTheWay();
        m.acknowledge("M1");
        assertEquals("M1 goes in for I1001.", m.decideStopped(1001, true).message);
        assertTrue(last("M1").startsWith("GO IN: TASK I1001 CRITICAL: Medical at BAR (Bar). Route: [GATE -> HALL -> BAR] (2 min)."
                + " WARNING, Fire at BAR: do not put yourself at risk."), last("M1"));
        assertEquals(MessageKind.TASK, m.findUnit("M1").inbox.last().kind);
        assertNull(m.stopped(i));
        assertNull(i.acknowledged, "this order is acknowledged as well");
        assertTrue(history("Sent by the control room although BAR is being evacuated (Fire)"));
        m.block("LANE", null, "smoke", true, "Bob");
        assertNull(m.stopped(i), "nobody overrules the person");
        assertEquals("No unit waits before the area of I1001.", m.decideStopped(1001, true).message);
        assertEquals("No incident I7.", m.decideStopped(7, true).message);
    }

    @Test
    void orCallsItBackAndTheTaskWaitsUntilItIsSafe() {
        fireWhileM1IsOnTheWay();
        Result r = m.decideStopped(1001, false);
        assertEquals(
                "M1 called back. NOBODY IS SENT: BAR is being evacuated (Fire). TELL THE EMERGENCY SERVICES: this person may not"
                        + " get out alone. If one of your units must go, choose it yourself.",
                r.message);
        for (Alert a : m.alerts()) assertFalse(a.text.contains("NOBODY IS SENT, "), "who decided it is not told: " + a.text);
        assertEquals(UnitStatus.AVAILABLE, m.findUnit("M1").status);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertTrue(told("M1").contains("STAND DOWN from I1001: Called back by the control room. Wait for your next task."));
        assertTrue(history("M1 called back by the control room"));
        minutes(3);
        assertEquals(IncidentStatus.WAITING, i.status);
        m.endEvacuation("Ann");
        assertEquals("M1", i.unitId, "now it is safe");
    }

    @Test
    void whenTheEvacuationIsOverItGoesOnByItself() {
        fireWhileM1IsOnTheWay();
        m.acknowledge("M1");
        m.endEvacuation("Ann");
        assertNull(m.stopped(i));
        assertTrue(told("M1").contains("GO ON: TASK I1001 CRITICAL: Medical at BAR (Bar). Route: [GATE -> HALL -> BAR] (2 min)."
                + " Details: a man, 40. Acknowledge on your device or by radio."), told("M1").toString());
        assertTrue(history("M1 told to go on"));
        assertNull(i.acknowledged);
        minutes(2);
        assertTrue(last("M1").startsWith("REMINDER - not acknowledged: GO ON: TASK I1001"), last("M1"));
    }

    @Test
    void andAlsoWhenOnlyThisPlaceIsSafeAgain() {
        fireWhileM1IsOnTheWay();
        m.unblock("BAR", null, "Ann");
        assertNull(m.stopped(i));
        assertTrue(told("M1").stream().anyMatch(t -> t.startsWith("GO ON: TASK I1001")));
        m.block("BAR", null, "smoke", true, "Ann");
        assertEquals("BAR is being evacuated (smoke)", m.stopped(i), "and it stops again");
        assertEquals(1, told("M1").stream().filter(t -> t.startsWith("STOP before BAR: BAR is being evacuated (smoke)")).count());
    }

    @Test
    void afterARestartItIsStillToldToStop() {
        fireWhileM1IsOnTheWay();
        i.toldToStop = false; // as after loading
        i.toldWay = null;
        m.saved().orders();
        assertEquals("BAR is being evacuated (Fire)", m.stopped(i));
        i.sentAnyway = true;
        m.saved().orders();
        assertNull(m.stopped(i), "a person has sent it in before the restart");
    }

    @Test
    void aRadioThatIsConnectedNowGetsTheStopAndNotTheTask() throws Exception {
        fireWhileM1IsOnTheWay();
        List<String> got = Collections.synchronizedList(new ArrayList<>());
        m.addChannel(new UnitChannel() {
            public String name() {
                return "radio";
            }

            public void deliver(Unit unit, UnitMessage message) {
                got.add(unit.id + " " + message.text);
            }
        });
        for (int k = 0; k < 500 && !got.contains("M1 " + STOP); k++) Thread.sleep(10);
        assertTrue(got.contains("M1 " + STOP), got.toString());
        for (String t : got) assertFalse(t.contains("TASK I1001"), t);
    }

    @Test
    void aSilentPhoneIsNamedWithTheStop() {
        m.reportIncident("MED", "BAR", "a man, 40", "", null);
        i = m.findIncident(1001);
        for (int k = 0; k < 40; k++) { // the phones of the others are on
            time = time.plusSeconds(3);
            m.devicePoll("S1");
            m.devicePoll("P1");
            if (k == 0) m.devicePoll("M1");
        }
        m.acknowledge("M1");
        m.alarm("BAR", "Fire");
        m.evacuate("Inside", "Ann");
        assertNotNull(alert(
                AlertKind.EVACUATION,
                "was told to stop before it: BAR is being evacuated (Fire). Decide whether somebody goes in. CALL M1 BY RADIO NOW:"
                        + " its phone has been silent for 1 min"));
        assertEquals("phone silent: call M1 by radio", m.device(i));
    }

    // ------------------------------------------------------------------ units without a task

    private void sentTo(String area) {
        Area goal = m.onTheWay.goal(m.findUnit("S1"));
        assertEquals(area, goal == null ? null : goal.id, last("S1"));
    }

    private static final String NOT_LANE =
            "STOP: do not go to LANE any more, LANE is not safe (smoke). Wait for your next task.";

    private void reinforceLane() {
        m = load(NobodyIntoDangerTest.VENUE.replace("auto: CROWD HIGH\n", ""));
        m.updateOccupancy("LANE", 95, Source.STAFF);
        assertTrue(last("S1").startsWith("REINFORCE LANE"), last("S1"));
        assertEquals("LANE", m.findUnit("S1").area.id, "it counts as being there");
        sentTo("LANE"); // five minutes from GATE
    }

    @Test
    void aReinforcementThatCannotBeThereYetStops() {
        reinforceLane();
        time = time.plusMinutes(3);
        m.block("LANE", null, "smoke", true, "Bob");
        Unit s = m.findUnit("S1");
        assertTrue(told("S1").contains(NOT_LANE), last("S1"));
        assertEquals("HALL", s.area.id, "after three minutes it is past HALL, which is a minute away");
        assertNull(s.reinforcing);
        assertNull(s.home);
        sentTo(null);
        assertNotNull(alert(
                AlertKind.REPOSITION, "On the way to LANE and told to stop, because LANE is not safe (smoke): "), "with who");
        assertTrue(count(": M1, P1, S1") + count(": S1") > 0);
    }

    // sent through the area where the fire broke out half a minute later, and nobody told it
    @Test
    void whoseWayLeadsThroughTheFireStopsUnlessItIsPastIt() {
        m = load(NobodyIntoDangerTest.VENUE.replace("auto: CROWD HIGH\n", "").replace("link: GATE HALL 1", "link: GATE HALL 3"));
        m.updateOccupancy("LANE", 95, Source.STAFF); // GATE, HALL after 3 minutes, LANE after 7
        time = time.plusMinutes(1);
        m.alarm("HALL", "Fire");
        String stop = "STOP: do not go to LANE any more, the way there leads through HALL (Fire). Wait for your next task.";
        assertTrue(told("S1").contains(stop), told("S1").toString());
        assertEquals("GATE", m.findUnit("S1").area.id);
        assertNotNull(alert(
                AlertKind.REPOSITION,
                "On the way to LANE and told to stop, because the way there leads through HALL (Fire): "));

        m = load(NobodyIntoDangerTest.VENUE.replace("auto: CROWD HIGH\n", "").replace("link: GATE HALL 1", "link: GATE HALL 3"));
        m.updateOccupancy("LANE", 95, Source.STAFF);
        time = time.plusMinutes(4);
        m.alarm("HALL", "Fire");
        assertFalse(told("S1").contains(stop), "it is on the other side by now: nobody sends it back");
    }

    @Test
    void whoIsInAZoneWhenItIsEvacuatedIsNeededThere() {
        m = load(NobodyIntoDangerTest.VENUE
                .replace("auto: CROWD HIGH\n", "")
                .replace("unit: S1 | Steward | GATE", "unit: S1 | Steward | STAGE"));
        m.updateOccupancy("LANE", 95, Source.STAFF); // four minutes from STAGE
        time = time.plusMinutes(1);
        m.evacuate("Inside", "Ann");
        assertTrue(
                told("S1").contains("STOP: do not go to LANE any more, STAGE is being evacuated. Wait for your next task."),
                told("S1").toString());
        assertTrue(
                told("S1").stream().anyMatch(t -> t.startsWith("EVACUATE Inside: guide everyone from STAGE to exit DOCK")),
                told("S1").toString());
    }

    // it was believed to be where it had been sent a moment ago, and got the SOS there
    @Test
    void anSosGoesToWhoIsNearestNowNotToWhoWasJustSentThereFromFarAway() {
        m = load("""
            venue: Far
            code: far
            thresholds: 40 70 90
            area: A | A | S | HALL | 100
            area: B | B | S | HALL | 100
            area: C | C | S | HALL | 100
            link: A B 9
            link: B C 4
            unit: U1 | One | A | crowd-control
            unit: U2 | Two | A | first-aid
            unit: U3 | Three | C | first-aid
            """);
        m.updateOccupancy("B", 95, Source.STAFF);
        assertEquals("B", m.findUnit("U1").area.id, "sent as reinforcement, nine minutes away");
        Result r = m.sos("B", null, "fight");
        assertEquals("I1001 SOS at B: assigned to U3. 0 nearby unit(s) alerted.", r.message, "four minutes away");
        time = time.plusMinutes(7);
        r = m.sos("B", null, "another");
        assertTrue(r.message.startsWith("I1002 SOS at B: assigned to U1."), r.message);
        assertTrue(last("U1").contains("Route: you are there"), "two minutes before it arrives: " + last("U1"));
        load();
    }

    // somebody 25 minutes away was sent, because whoever was near had a question about a toilet to answer
    @Test
    void aTaskThatCanWaitDoesNotMakeAnSosWait() {
        String venue = """
            venue: Near
            code: near
            thresholds: 40 70 90
            area: A | A | S | HALL | 100
            area: B | B | S | HALL | 100
            area: C | C | S | HALL | 100
            link: A B 1
            link: B C 9
            category: INFO | Question | LOW
            category: MED | Medical | CRITICAL
            unit: U1 | One | A
            unit: U2 | Two | C
            """;
        m = load(venue);
        m.reportIncident("INFO", "A", "toilet?", "", null);
        assertEquals("U1", m.findIncident(1001).unitId);
        Result r = m.sos("B", null, "help");
        assertEquals(
                "I1002 SOS at B: assigned to U1 (taken from a lower-priority task). 0 nearby unit(s) alerted.", r.message);
        assertEquals(IncidentStatus.WAITING, m.findIncident(1001).status);

        m = load(venue);
        m.reportIncident("INFO", "A", "toilet?", "", null);
        m.confirmOnScene(1001);
        r = m.sos("B", null, "help");
        assertEquals("I1002 SOS at B: assigned to U2. 1 nearby unit(s) alerted.", r.message, "it is with somebody");

        m = load(venue);
        m.reportIncident("MED", "A", "", "", null);
        assertTrue(m.sos("B", null, "help").message.contains("assigned to U2."), "nor from somebody else in danger");

        m = load(venue.replace("link: B C 9", "link: B C 5"));
        m.reportIncident("INFO", "A", "toilet?", "", null);
        assertTrue(m.sos("B", null, "help").message.contains("assigned to U2."), "four minutes are not worth it");
    }

    @Test
    void theControlRoomHearsWhereNobodyGuidesPeopleOut() {
        for (String a : new String[] {"HALL", "BAR", "STAGE", "GATE"}) m.updateOccupancy(a, 10, Source.OFFICIAL);
        m.updateOccupancy("STAGE", 30, Source.OFFICIAL);
        m.moveUnit("S1", "BAR", null);
        Result r = m.evacuate("Inside", "Ann");
        assertTrue(r.message.contains(" NO UNIT in 2 area(s) to guide people out: see the plan."), r.message);
        assertNotNull(
                alert(
                        AlertKind.EVACUATION,
                        "NO UNIT IN STAGE (30 people), HALL (10 people) to guide them out: send somebody by radio, or use the"
                                + " loudspeakers"));
        for (String[] row : m.evacuationRows(null))
            assertEquals(row[0].equals("STAGE") || row[0].equals("HALL") ? "alone" : "", row[7], row[0]);
        m.block("LANE", null, "x", false, "Bob");
        assertEquals(1, count("NO UNIT IN "), "not again as long as it is the same");
        m.moveUnit("S1", "GATE", null);
        r = m.unblock("LANE", null, "Bob");
        assertTrue(r.message.contains(" NO UNIT in 3 area(s) to guide people out: see the plan."), r.message);
        // one who is there but on the way to a task elsewhere guides nobody
        m.endEvacuation("Ann");
        for (String a : new String[] {"HALL", "BAR", "STAGE"}) m.updateOccupancy(a, 0, Source.OFFICIAL);
        m.updateOccupancy("STAGE", 5, Source.OFFICIAL);
        for (String u : new String[] {"M1", "P1", "S1"}) m.moveUnit(u, "STAGE", null);
        assertFalse(m.evacuate("Inside", "Ann").message.contains("NO UNIT"));
        m.endEvacuation("Ann");
        for (int k = 0; k < 3; k++) m.sos("DOCK", null, "");
        assertTrue(m.evacuate("Inside", "Ann").message.contains("NO UNIT in 1 area(s)"));
    }

    // a unit was moved there "to cover the sector" while the officer was deciding about the fire
    @Test
    void nobodyIsMovedIntoAZoneWhoseAlarmIsNotDecidedYet() {
        m.alarm("BAR", "Fire");
        minutes(3);
        for (String u : new String[] {"M1", "P1", "S1"})
            for (String t : told(u)) assertFalse(t.matches("(MOVE TO|REINFORCE) (HALL|BAR|STAGE) .*"), u + ": " + t);
        m.updateOccupancy("STAGE", 95, Source.STAFF);
        for (String u : new String[] {"M1", "P1", "S1"})
            for (String t : told(u)) assertFalse(t.startsWith("REINFORCE"), u + ": " + t);
        assertTrue(m.dangers.leaving(m.findArea("STAGE")));
        m.decideProposal(false, "Ann", null);
        assertFalse(m.dangers.leaving(m.findArea("STAGE")), "no fire: the rules look after the crowd there again");
    }

    @Test
    void aTaskElsewhereBeginsWhereTheUnitTurnsOff() {
        reinforceLane();
        time = time.plusMinutes(1); // in HALL now
        m.findUnit("M1").status = m.findUnit("P1").status = UnitStatus.OFF_DUTY;
        m.sos("BAR", null, "");
        assertTrue(last("S1").contains("Route: [HALL -> BAR] (1 min)."), last("S1"));
        sentTo(null);
    }

    // the woman who could not walk waited, and only the helper who could not get to her knew
    @Test
    void theControlRoomHearsThatSomebodyCannotBeReachedAnyMore() {
        m.reportIncident("MED", "STAGE", "", "", null);
        m.block("LANE", null, "locked", false, "Bob");
        assertEquals(0, count("cannot get to"));
        m.block("BAR", null, "smoke", true, "Bob");
        assertNotNull(
                alert(
                        AlertKind.EVACUATION,
                        "M1 cannot get to I1001 (Medical) at STAGE any more: NO WAY that avoids BAR (smoke). Send somebody from"
                                + " another side, or tell the emergency services"));
        m.unblock("LANE", null, "Bob");
        assertTrue(last("M1").startsWith("ANOTHER WAY to I1001 at STAGE: [GATE -> HALL -> LANE -> STAGE]"), last("M1"));
    }

    @Test
    void theEndOfAnEvacuationDoesNotSoundLikeTheEndOfEveryDanger() {
        m.evacuate("Lanes", "Ann");
        m.block("BAR", null, "smoke", true, "Bob");
        m.endEvacuation("Ann");
        assertEquals(
                "Evacuation of Lanes ENDED by Ann. Resume normal duties. Keep everyone away from BAR (smoke).", last("S1"));
        m.unblock("BAR", null, "Bob");
        m.evacuate("Lanes", "Ann");
        m.endEvacuation("Ann");
        assertEquals("Evacuation of Lanes ENDED by Ann. Resume normal duties.", last("S1"));
    }

    @Test
    void whoIsThereByNowIsNotToldToTurnBack() {
        reinforceLane();
        time = time.plusMinutes(6);
        m.block("LANE", null, "smoke", true, "Bob");
        assertFalse(told("S1").contains(NOT_LANE));
        assertEquals("LANE", m.findUnit("S1").area.id);
        reinforceLane();
        m.reportPosition("S1", "LANE");
        sentTo(null);
        m.block("LANE", null, "smoke", true, "Bob");
        assertFalse(told("S1").contains(NOT_LANE), "it said that it is there");
    }

    @Test
    void whoIsOnTheWayStopsWhereItIsNow() {
        reinforceLane();
        m.reportPosition("S1", "HALL");
        sentTo("LANE");
        m.block("LANE", null, "smoke", true, "Bob");
        assertTrue(told("S1").contains(NOT_LANE), last("S1"));
        assertEquals("HALL", m.findUnit("S1").area.id);
    }

    @Test
    void aBlockedDoorStopsNobodyAndNeitherDoesADangerElsewhere() {
        reinforceLane();
        m.block("LANE", null, "door jammed", false, "Bob");
        m.block("DOCK", null, "smoke", true, "Bob");
        sentTo("LANE");
        assertFalse(told("S1").stream().anyMatch(t -> t.startsWith("STOP")));
    }

    @Test
    void whoGetsATaskOnTheWayHasOtherOrders() {
        reinforceLane();
        assertTrue(m.sos("GATE", null, "").ok);
        Unit s = m.findUnit("S1");
        for (String u : new String[] {"M1", "P1"}) if (m.findUnit(u).status == UnitStatus.AVAILABLE) m.sos("GATE", null, "");
        m.sos("GATE", null, "");
        assertEquals(UnitStatus.BUSY, s.status);
        sentTo(null);
        m.block("LANE", null, "smoke", true, "Bob");
        assertFalse(told("S1").contains(NOT_LANE));
    }

    @Test
    void whoIsToCountAndWhoIsBackupStopAsWell() {
        m.updateOccupancy("HALL", 5, Source.SENSOR);
        time = time.plusSeconds(20);
        m.updateOccupancy("HALL", 65, Source.SENSOR);
        String who = null;
        for (String u : new String[] {"M1", "P1", "S1"}) if (last(u).startsWith("COUNT CHECK at HALL")) who = u;
        assertNotNull(who);
        m.block("HALL", null, "smoke", true, "Bob");
        assertTrue(told(who).contains("STOP: do not go to HALL any more, HALL is not safe (smoke). Wait for your next task."));
        assertEquals("LET NOBODY INTO HALL any more, because HALL is not safe (smoke). Let everybody out.", last(who));
        assertEquals("GATE", m.findUnit(who).area.id);

        load();
        m.reportIncident("MED", "STAGE", "", "", null);
        i = m.findIncident(1001);
        m.acknowledge("M1");
        minutes(20);
        String backup = null;
        for (String u : new String[] {"P1", "S1"}) if (told(u).stream().anyMatch(t -> t.startsWith("BACKUP for I1001"))) backup = u;
        assertNotNull(backup);
        m.block("STAGE", null, "smoke", true, "Bob");
        assertTrue(
                told(backup).contains("STOP: do not go to STAGE any more, STAGE is not safe (smoke). Wait for your next task."),
                told(backup).toString());
    }
}

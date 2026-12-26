package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Nobody is sent into a burning area or a zone that is being evacuated unless somebody there is in danger, and into the
 * burning area itself only by a person. That holds for tasks, SOS calls, reinforcements, count checks, sector cover and
 * lost persons, and people who are leaving are not held back.
 */
class NobodyIntoDangerTest {
    // GATE - HALL - BAR - STAGE - DOCK in a line, a longer way HALL - LANE - STAGE around BAR; the zone is Inside
    static final String VENUE = """
        venue: Into
        code: into
        thresholds: 40 70 90
        exit: GATE DOCK
        meeting: BAR
        auto: CROWD HIGH
        ack: 2
        onscene: 10
        area: GATE | Gate | Outside | EXIT | 1000
        area: DOCK | Dock | Outside | EXIT | 1000
        area: HALL | Hall | Inside | HALL | 100
        area: BAR | Bar | Inside | HALL | 100
        area: STAGE | Stage | Inside | HALL | 100
        area: LANE | Lane | Lanes | HALL | 100
        link: GATE HALL 1
        link: HALL BAR 1
        link: BAR STAGE 1
        link: STAGE DOCK 1
        link: HALL LANE 4
        link: LANE STAGE 4
        category: INFO | Question | LOW
        category: MED | Medical | CRITICAL | first-aid
        category: PRM | Wheelchair help | NORMAL | wheelchair
        category: CROWD | Crowd control | HIGH | crowd-control
        category: LOST | Lost person | HIGH | lost-person | personal
        unit: M1 | Medic | GATE | first-aid
        unit: P1 | Helper | GATE | wheelchair
        unit: S1 | Steward | GATE | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    private CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    /** Fire in BAR, and the zone is evacuated. */
    private void fire() {
        m.alarm("BAR", "Fire");
        String unit = m.findIncident(1001).unitId;
        m.resolve(1001, "seen"); // the alarm's own check; whoever did it has left again
        m.moveUnit(unit, "GATE", null);
        assertTrue(m.evacuate("Inside", "Ann").ok);
    }

    private Incident report(String category, String area) {
        Result r = m.reportIncident(category, area, "a man, 40", "", null);
        assertTrue(r.ok, r.message);
        Incident last = null;
        for (Incident i : m.incidentTree().inOrder()) last = i;
        return last;
    }

    private String last(String unit) {
        UnitMessage x = m.findUnit(unit).inbox.last();
        return x == null ? "" : x.text;
    }

    private boolean told(String unit, String start) {
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) if (in.get(k).text.startsWith(start)) return true;
        return false;
    }

    private Alert alert(AlertKind kind, String text) {
        for (Alert a : m.alerts()) if (a.kind == kind && a.text.contains(text)) return a;
        return null;
    }

    private void minutes(int n) {
        for (int k = 0; k < n; k++) {
            time = time.plusMinutes(1);
            m.tick();
        }
    }

    // ------------------------------------------------------------------ new incidents

    @Test
    void aQuestionInTheBurningAreaWaitsForAPerson() {
        fire();
        Result r = m.reportIncident("INFO", "BAR", "where can I buy water", "", null);
        assertEquals(
                "I1002 recorded. NOBODY IS SENT: BAR is being evacuated (Fire). It waits; if somebody must go,"
                        + " choose the unit yourself.",
                r.message);
        Incident i = m.findIncident(1002);
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNotNull(alert(AlertKind.EVACUATION, "I1002 Question at BAR: NOBODY IS SENT, BAR is being evacuated (Fire). It"));
        assertEquals("waits: nobody is sent there", m.device(i));
        assertNull(m.nobodySent(i), "nothing to decide");
        minutes(30);
        assertEquals(IncidentStatus.WAITING, i.status, "no stand-in and no other rule sends somebody later");
        assertEquals(Priority.LOW, i.priority);
    }

    @Test
    void aPersonCanStillSendSomebodyAndIsNotOverruledLater() {
        fire();
        Incident i = report("INFO", "BAR");
        assertTrue(m.reassign(i.id, "S1", "knows the building").ok);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertTrue(last("S1").contains(" WARNING, Fire at BAR: do not put yourself at risk."), last("S1"));
        m.block("LANE", null, "smoke", true, "Bob");
        assertEquals("S1", i.unitId);
        assertTrue(i.sentAnyway);
        assertTrue(i.history.toArray(new crowdwatch.model.HistoryEntry[0]).length > 0);
        boolean said = false;
        for (var h : i.history) said |= h.text.equals("Sent by the control room although BAR is being evacuated (Fire)");
        assertTrue(said);
        assertFalse(told("S1", "STAND DOWN from " + i));
    }

    @Test
    void elsewhereInTheZoneOnlySomebodyInDangerGetsAUnitByAWayAroundTheFire() {
        fire();
        Incident question = report("INFO", "STAGE"), hurt = report("MED", "STAGE");
        assertEquals(IncidentStatus.WAITING, question.status);
        assertEquals("M1", hurt.unitId);
        assertTrue(
                last("M1").contains("Route: [GATE -> HALL -> LANE -> STAGE] (9 min). Keep away from BAR (Fire)."), last("M1"));
    }

    @Test
    void whoeverCannotLeaveAloneIsInDangerWhateverThePriorityWas() {
        fire();
        Incident i = report("PRM", "HALL");
        assertEquals(Priority.CRITICAL, i.priority);
        assertEquals("P1", i.unitId);
        Incident lost = report("LOST", "HALL");
        assertEquals(Priority.CRITICAL, lost.priority);
    }

    @Test
    void somebodyInDangerInTheBurningAreaIsForThePersonInChargeUnlessAUnitStandsThere() {
        fire();
        Incident i = report("MED", "BAR");
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNotNull(alert(AlertKind.EVACUATION, "I1002 Medical at BAR: NOBODY IS SENT, BAR is being evacuated (Fire). " + CALL));
        minutes(5);
        assertEquals(1, count("I1002 Medical at BAR: NOBODY IS SENT"), "said once");
        m.resolve(i.id, "carried out");
        m.moveUnit("M1", "BAR", null);
        assertEquals("M1", report("MED", "BAR").unitId, "it is there already");
    }

    // Somebody hurt waited for a free unit when the fire broke out. From then on nobody was sent, and nobody was told: the list
    // went on saying "waiting in the CRITICAL queue".
    @Test
    void whoeverWaitedAlreadyIsNotForgottenWhenTheFireBreaksOut() {
        Incident first = report("MED", "HALL"), hurt = report("MED", "BAR"), wheelchair = report("PRM", "BAR");
        assertEquals("M1", first.unitId);
        assertEquals("waiting in the CRITICAL queue", m.device(hurt));
        m.moveUnit(wheelchair.unitId, "GATE", null);
        m.alarm("BAR", "Fire");
        assertNull(m.nobodySent(hurt), "while there is only an alarm a unit is still sent");
        assertNull(alert(AlertKind.EVACUATION, "NOBODY IS SENT"));
        assertTrue(m.evacuate("Inside", "Ann").ok);
        String said = hurt + " Medical at BAR: NOBODY IS SENT, BAR is being evacuated (Fire). " + CALL;
        assertNotNull(alert(AlertKind.EVACUATION, said));
        assertEquals("BAR is being evacuated (Fire). " + CALL, m.nobodySent(hurt));
        assertEquals("nobody is sent - decide", m.device(hurt));
        assertNull(m.nobodySent(first), "its unit goes on to the HALL");
        assertNull(m.nobodySent(wheelchair), "a unit was on its way: there it is asked whether that goes in");
        minutes(1);
        m.block("LANE", null, "smoke", true, "Bob");
        assertEquals(1, count(said), "said once");
        m.resolve(first.id, "bandaged");
        assertEquals(IncidentStatus.WAITING, hurt.status, "also when a unit is free nobody is sent in");
        m.endEvacuation("Ann");
        assertEquals("M1", hurt.unitId, "the fire is out: it goes at once");
        assertNull(m.nobodySent(hurt));
    }

    // two ways were found by which somebody in danger went on waiting although a unit had become free
    @Test
    void theRegularCheckSendsAFreeUnitToSomebodyInDangerWhateverHasFreedIt() {
        Incident first = report("MED", "HALL"), hurt = report("MED", "STAGE"), question = report("INFO", "LANE");
        assertEquals("M1", first.unitId);
        assertNull(hurt.unitId);
        first.unitId = null; // no rule of today does this without looking who waits
        first.status = IncidentStatus.RESOLVED;
        m.findUnit("M1").status = UnitStatus.AVAILABLE;
        m.tick();
        assertEquals("M1", hurt.unitId);
        assertNotEquals("M1", question.unitId);
    }

    @Test
    void whoIsCalledBackIsFreeForSomebodyInDanger() {
        Incident question = report("INFO", "BAR"), hurt = report("MED", "GATE");
        assertEquals("M1", question.unitId);
        assertNull(hurt.unitId);
        Result r = m.evacuate("Inside", "Ann");
        assertEquals("M1", hurt.unitId, r.message);
        assertTrue(r.message.contains(" Next from queue: " + hurt + " -> M1."), r.message);
    }

    @Test
    void onlySomebodyWhoCannotLeaveAloneIsCalledSo() {
        fire();
        Incident i = report("CROWD", "BAR");
        assertNull(m.nobodySent(i), "a crowd waits");
        m.escalate(i.id);
        assertEquals(
                "BAR is being evacuated (Fire). TELL THE EMERGENCY SERVICES. If one of your units must go, choose it yourself",
                m.nobodySent(i));
        minutes(1);
        assertNotNull(alert(AlertKind.EVACUATION, i + " Crowd control at BAR: NOBODY IS SENT, "), "it is urgent now");
        assertTrue(m.reassign(i.id, "S1", "").ok);
        assertNull(m.nobodySent(i), "decided");
    }

    private static final String CALL =
            "TELL THE EMERGENCY SERVICES: this person may not get out alone. If one of your units must go, choose it yourself";

    private int count(String text) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.text.contains(text)) n++;
        return n;
    }

    @Test
    void anSosFromTheBurningAreaSoundsInTheControlRoomAndSendsNobodyIn() {
        fire();
        Result r = m.sos("BAR", null, "trapped");
        assertEquals(
                "I1002 SOS at BAR: NOBODY IS SENT, BAR is being evacuated (Fire). Tell the emergency services, or choose a unit"
                        + " yourself. 0 nearby unit(s) alerted.",
                r.message);
        assertNotNull(alert(AlertKind.SOS, "NOBODY IS SENT, BAR is being evacuated (Fire)"));
        minutes(1);
        assertNull(alert(AlertKind.EVACUATION, "I1002 SOS"), "the SOS has said it already");
        assertEquals("nobody is sent - decide", m.device(m.findIncident(1002)));
        assertFalse(told("S1", "SOS NEARBY at BAR (Bar), 2 min from you: SOS: trapped"));
        assertEquals(IncidentStatus.WAITING, m.findIncident(1002).status);
        m.moveUnit("S1", "BAR", null);
        m.findUnit("S1").status = UnitStatus.UNREACHABLE; // not free, but it stands there
        m.sos("BAR", null, "help");
        assertTrue(told("S1", "SOS NEARBY at BAR (Bar), 0 min from you: SOS: help. Do not put yourself at risk;"), last("S1"));
    }

    @Test
    void anUndecidedAlarmHoldsBackQuestionsButStillGetsAnSosAnswered() {
        m.alarm("BAR", "Fire");
        assertEquals(IncidentStatus.ASSIGNED, m.findIncident(1001).status, "somebody has to look: the alarm's own check");
        String check = last(m.findIncident(1001).unitId);
        assertTrue(check.contains(" WARNING, Fire at BAR: do not put yourself at risk."), check);
        Result r = m.reportIncident("INFO", "BAR", "", "", null);
        assertTrue(r.message.contains("NOBODY IS SENT: BAR is not safe (Fire)."), r.message);
        assertNotNull(alert(AlertKind.NO_UNIT, "NOBODY IS SENT, BAR is not safe (Fire). It waits;"));
        assertEquals(Priority.CRITICAL, report("PRM", "BAR").priority);
        m.decideProposal(false, "Ann", null);
        assertEquals(IncidentStatus.ASSIGNED, m.findIncident(1002).status, "no fire: the question is answered now");
    }

    @Test
    void ablockedPlaceIsNoDangerForWhoeverIsNeededThere() {
        m.block("BAR", null, "door jammed", false, "Bob");
        Incident i = report("INFO", "BAR");
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertTrue(last(i.unitId).contains(" BAR is blocked: door jammed."), last(i.unitId));
        assertEquals(Priority.NORMAL, report("PRM", "BAR").priority);
    }

    @Test
    void raisingAHeldIncidentToCriticalSendsSomebody() {
        fire();
        Incident i = report("INFO", "HALL");
        m.escalate(i.id);
        m.escalate(i.id);
        assertEquals(IncidentStatus.WAITING, i.status);
        m.escalate(i.id);
        assertEquals(Priority.CRITICAL, i.priority);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
    }

    // ------------------------------------------------------------------ units under way

    @Test
    void whoIsOnTheWayToAQuestionInTheZoneIsCalledBackAndSentAgainAfterwards() {
        Incident i = report("INFO", "STAGE");
        String unit = i.unitId;
        m.evacuate("Inside", "Ann");
        assertEquals(IncidentStatus.WAITING, i.status);
        assertNull(i.unitId);
        assertEquals(UnitStatus.AVAILABLE, m.findUnit(unit).status);
        assertTrue(told(unit, "STAND DOWN from " + i + ": STAGE is being evacuated."));
        assertTrue(last(unit).startsWith("EVACUATION of Inside in progress"), "the order of the evacuation comes last: " + last(unit));
        assertNotNull(alert(AlertKind.NO_UNIT, "Called back: " + unit + " (" + i + ")."));
        Result end = m.endEvacuation("Ann");
        assertTrue(end.message.contains(" Next from queue: " + i + " -> "), end.message);
        assertEquals(IncidentStatus.ASSIGNED, i.status);
    }

    @Test
    void whoHasArrivedStays() {
        Incident i = report("INFO", "STAGE");
        m.confirmOnScene(i.id);
        String unit = i.unitId;
        fireElsewhere();
        assertEquals(IncidentStatus.ON_SCENE, i.status);
        assertEquals(unit, i.unitId);
        assertTrue(told(unit, "EVACUATE Inside: guide everyone from STAGE"));
    }

    private void fireElsewhere() {
        m.alarm("BAR", "Fire");
        m.evacuate("Inside", "Ann");
    }

    @Test
    void whoIsOnTheWayToSomebodyInTheBurningAreaStopsBeforeItAndAPersonDecides() {
        Incident i = report("MED", "BAR");
        assertEquals("M1", i.unitId);
        fireElsewhere();
        assertEquals(IncidentStatus.ASSIGNED, i.status);
        assertTrue(told("M1", "STOP before BAR: BAR is being evacuated (Fire). Do not put yourself at risk;"), last("M1"));
        Alert a = alert(AlertKind.EVACUATION, "M1 is on the way to " + i + " (Medical) at BAR and was told to stop before it");
        assertNotNull(a);
        long before = m.alerts().size();
        m.block("GATE", "HALL", "x", false, "Bob");
        int n = 0;
        for (Alert x : m.alerts()) if (x.text.startsWith("M1 is on the way to " + i)) n++;
        assertEquals(1, n, "asked once, not at every change; alerts before: " + before);
    }

    @Test
    void whoseWayLeadsThroughTheFireIsToldAnotherOneOnce() {
        Incident i = report("MED", "STAGE");
        assertTrue(last("M1").contains("Route: [GATE -> HALL -> BAR -> STAGE] (3 min)."), last("M1"));
        m.alarm("BAR", "Fire");
        String text = "ANOTHER WAY to " + i + " at STAGE: [GATE -> HALL -> LANE -> STAGE] (9 min). Keep away from BAR (Fire).";
        assertTrue(told("M1", text), last("M1"));
        int n = m.findUnit("M1").inbox.size();
        m.block("BAR", "STAGE", "x", false, "Bob");
        assertEquals(n, m.findUnit("M1").inbox.size(), "its way is still the right one");
        m.block("LANE", null, "smoke", true, "Bob");
        assertTrue(last("M1").startsWith("ANOTHER WAY to " + i + " at STAGE: NO WAY that avoids "), last("M1"));
        m.unblock("LANE", null, "Bob");
        assertEquals("ANOTHER WAY to " + i + " at STAGE: [GATE -> HALL -> LANE -> STAGE] (9 min).", last("M1"));
    }

    @Test
    void aSentUnitIsToldOfADangerThatCameUpAfterARestart() {
        Incident i = report("MED", "STAGE");
        i.toldWay = null; // as after loading
        m.saved().orders();
        m.alarm("BAR", "Fire");
        assertTrue(told("M1", "ANOTHER WAY to " + i), last("M1"));
    }

    // ------------------------------------------------------------------ everything else that sends units

    @Test
    void noCrowdTaskNoCountCheckAndNoReinforcementLeadsIntoTheZone() {
        fire();
        int before = m.incidentTree().size();
        m.updateOccupancy("STAGE", 95, Source.STAFF);
        assertEquals(before, m.incidentTree().size(), "no automatic crowd incident");
        assertFalse(told("S1", "REINFORCE STAGE"));
        m.updateOccupancy("HALL", 5, Source.SENSOR);
        time = time.plusSeconds(20);
        Result r = m.updateOccupancy("HALL", 95, Source.SENSOR);
        assertNotNull(alert(AlertKind.SENSOR, "Nobody is sent there to count now: check the cameras."), r.message);
        for (String u : new String[] {"M1", "P1", "S1"}) assertFalse(told(u, "COUNT CHECK"), u);
        minutes(20);
        for (String u : new String[] {"M1", "P1", "S1"}) assertEquals("GATE", m.findUnit(u).area.id, u);
    }

    @Test
    void aReinforcementIsNotSentHomeIntoTheFire() {
        m = load(VENUE.replace("unit: S1 | Steward | GATE", "unit: S1 | Steward | BAR").replace("auto: CROWD HIGH\n", "")
                + "reinforcehold: 1\n");
        m.updateOccupancy("LANE", 95, Source.STAFF);
        assertEquals("LANE", m.findUnit("S1").area.id, "sent there from its post in BAR");
        assertEquals("LANE", m.findUnit("S1").reinforcing);
        time = time.plusMinutes(10); // it has arrived
        m.alarm("BAR", "Fire");
        m.resolve(1001, "seen");
        m.updateOccupancy("LANE", 10, Source.STAFF);
        minutes(10);
        assertEquals("LANE", m.findUnit("S1").area.id);
        assertFalse(told("S1", "STAND DOWN reinforcement"));
        m.decideProposal(false, "Ann", null);
        minutes(2);
        assertEquals("BAR", m.findUnit("S1").area.id, "back when it is safe again");
    }

    @Test
    void peopleWhoLeaveAreNotHeldBackAndNotAskedToWait() {
        m = load(VENUE + "signs: on\n");
        m.updateOccupancy("STAGE", 75, Source.STAFF);
        m.moveUnit("S1", "BAR", null);
        m.updateOccupancy("STAGE", 30, Source.STAFF);
        m.updateOccupancy("STAGE", 75, Source.STAFF);
        assertTrue(m.findArea("STAGE").flowHeld);
        assertTrue(told("S1", "HOLD FLOW into STAGE"));
        assertEquals(1, m.pendingAnnouncements().length);
        m.alarm("BAR", "Fire"); // next to it: whoever comes from there flees
        assertFalse(m.findArea("STAGE").flowHeld);
        assertTrue(told("S1", "HOLD FLOW into STAGE is OVER: hold nobody back, let people through to leave."));
        assertEquals(0, m.pendingAnnouncements().length, "\"Please wait here\" is not shown any more");
        m.updateOccupancy("HALL", 80, Source.STAFF);
        assertTrue(told("M1", "HOLD FLOW into HALL"), "nobody has to go from the GATE towards the fire");
        assertEquals(0, m.pendingAnnouncements().length);
        m.evacuate("Inside", "Ann");
        assertFalse(m.findArea("HALL").flowHeld);
        assertTrue(told("M1", "LET NOBODY INTO HALL any more, because HALL is being evacuated. Let everybody out."), last("M1"));
        m.updateOccupancy("LANE", 80, Source.STAFF);
        assertFalse(m.findArea("LANE").flowHeld, "outside the zone, but whoever comes there leaves the zone");
        assertEquals(1, m.pendingAnnouncements().length);
        assertEquals(
                "Attention please. For your safety, please leave Inside calmly by the nearest exit (GATE, DOCK). Keep away from Bar."
                        + " Follow staff directions. Do not use lifts.",
                m.pendingAnnouncements()[0].text);
    }

    @Test
    void thePublicIsToldAgainWhenAnExitIsLost() {
        m = load(VENUE + "signs: on\n");
        m.evacuate("Inside", "Ann");
        assertTrue(m.decideAnnouncement(m.pendingAnnouncements()[0].id, true, "Ann").ok);
        m.block("HALL", null, "x", false, "Bob");
        m.unblock("HALL", null, "Bob");
        int had = m.pendingAnnouncements().length;
        m.alarm("DOCK", "Fire");
        assertEquals(1, m.pendingAnnouncements().length, "before: " + had);
        assertTrue(
                m.pendingAnnouncements()[0].text.contains("nearest exit (GATE). Keep away from Dock."),
                m.pendingAnnouncements()[0].text);
        m.endEvacuation("Ann");
        assertEquals(0, m.pendingAnnouncements().length, "nobody approves \"please leave\" after the end");
    }

    @Test
    void theMeetingPointIsNeverInTheZoneAndWhoeverIsConcernedHearsOfIt() {
        Incident i = report("LOST", "HALL");
        assertEquals("BAR", m.meetingFor("HALL"));
        m.alarm("BAR", "Fire");
        assertEquals("HALL", m.meetingFor("HALL"), "where the reporter is, as long as that is safe");
        assertTrue(told("S1", "NEW MEETING POINT for " + i + ": HALL, NOT BAR. Bring the person there."), last("S1"));
        assertNotNull(alert(AlertKind.LOST, "New meeting point for " + i + ": HALL, not BAR."));
        assertNotNull(alert(AlertKind.EVACUATION, i + " (Lost person): nobody is asked to search BAR (Fire): tell the fire brigade"));
        assertFalse(m.searchAreas(i).contains("BAR"));
        m.evacuate("Inside", "Ann");
        assertEquals("GATE", m.meetingFor("HALL"), "the nearest exit that is safe");
        assertTrue(told("S1", "NEW MEETING POINT for " + i + ": GATE, NOT HALL."), last("S1"));
        m.endEvacuation("Ann");
        assertEquals("BAR", m.meetingFor("HALL"));
        assertTrue(told("S1", "NEW MEETING POINT for " + i + ": BAR, NOT GATE."), last("S1"));
    }

    @Test
    void nobodyIsSignedOffInTheMiddleOfAnEvacuation() {
        m = load(VENUE.replace("unit: S1 | Steward | GATE | crowd-control", "unit: S1 | Steward | GATE | crowd-control | 08:00-10:05"));
        m.tick();
        m.evacuate("Inside", "Ann");
        minutes(10);
        assertEquals(UnitStatus.AVAILABLE, m.findUnit("S1").status);
        m.endEvacuation("Ann");
        minutes(1);
        assertEquals(UnitStatus.OFF_DUTY, m.findUnit("S1").status);
    }

    @Test
    void whoComesOnDutyOrIntoTheZoneGetsItsOrder() {
        m.duty("S1", false);
        m.evacuate("Inside", "Ann");
        assertEquals("", last("S1"));
        m.duty("S1", true);
        assertTrue(last("S1").startsWith("EVACUATION of Inside in progress: keep exits"), last("S1"));
        m.moveUnit("S1", "HALL", null);
        assertTrue(last("S1").startsWith("EVACUATE Inside: guide everyone from HALL to exit GATE"), last("S1"));
    }

    @Test
    void aSeparateSiteGoesOnAsUsual() {
        m = load(VENUE
                + """
                area: PARK | Park | Park | HALL | 100
                area: POND | Pond | Park | HALL | 100
                link: PARK POND 1
                unit: K1 | Keeper | POND | crowd-control
                """);
        fireElsewhere();
        m.updateOccupancy("PARK", 80, Source.STAFF);
        assertEquals(CrowdLevel.HIGH, m.findArea("PARK").level);
        assertTrue(m.findArea("PARK").flowHeld, "no way leads from there to the zone");
        assertTrue(told("K1", "HOLD FLOW into PARK"), last("K1"));
        assertTrue(told("K1", "TASK "), last("K1"));
    }
}

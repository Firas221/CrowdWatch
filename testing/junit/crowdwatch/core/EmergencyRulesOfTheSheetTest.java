package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Incident;
import crowdwatch.sheet.Says;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Part 1 of the sheet for the safety officer (fire and danger), sentence by sentence. */
public class EmergencyRulesOfTheSheetTest {
    private static final String CAUTION = "do not put yourself at risk";

    private LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    private CrowdMonitor m;

    // GATE - HALL - BAR - STAGE - DOCK in a line, a longer way HALL - LANE - STAGE around BAR; the zone is Inside
    private void venue() { // with a second unit of every kind, because one looks what the alarm is about
        venue(NobodyIntoDangerTest.VENUE + "unit: M2 | Medic two | DOCK | first-aid\nunit: P2 | Helper two | DOCK | wheelchair\n"
                + "unit: L1 | Finder | DOCK | lost-person\nunit: L2 | Finder two | DOCK | lost-person\n");
    }

    private void venue(String text) {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(text), true);
    }

    private void minutes(int n) {
        for (int k = 0; k < n; k++) {
            time = time.plusMinutes(1);
            m.tick();
        }
    }

    private String way(boolean staff) {
        CrowdMonitor.Route r = m.route("HALL", "STAGE", false, staff);
        return r.found() ? r.path.toString() : "none";
    }

    private List<String> told(String unit) {
        List<String> l = new ArrayList<>();
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) l.add(in.get(k).text);
        return l;
    }

    private boolean told(String unit, String start) {
        return told(unit).stream().anyMatch(t -> t.startsWith(start));
    }

    private boolean alert(String text) {
        for (Alert a : m.alerts()) if (a.text.contains(text)) return true;
        return false;
    }

    /** An SOS, or a report of a category. */
    private Incident call(String what, String area) {
        assertTrue((what.equals("SOS") ? m.sos(area, null, "help") : m.reportIncident(what, area, "boy, 6", "", null)).ok);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private static final String[] IN_DANGER = {"SOS", "MED", "PRM", "LOST"};

    @Test
    @Says("A fire alarm makes the place dangerous at once. No way for visitors or staff leads through it any more, and staff next to "
            + "it are told to let nobody in. This happens before an officer has decided anything.")
    void anAlarmAlone() {
        venue();
        m.moveUnit("S1", "HALL", null);
        assertEquals("[HALL -> BAR -> STAGE]", way(false));
        m.alarm("BAR", "Fire");
        assertEquals("[HALL -> LANE -> STAGE]", way(false), "visitors");
        assertEquals("[HALL -> LANE -> STAGE]", way(true), "staff");
        assertTrue(told("S1", "LET NOBODY INTO BAR"), told("S1").toString());
        assertNull(m.evacuationZone(), "nobody has decided anything");
    }

    @Test
    @Says("As long as there is only an alarm, it may be a false one. One unit is sent to look, and units are still sent to somebody "
            + "there who needs help: SOS, medical, lost child. All of them read \"do not put yourself at risk\".")
    void whileNobodyHasDecidedYet() {
        for (String what : IN_DANGER) {
            venue();
            m.alarm("BAR", "Fire");
            Incident look = m.findIncident(1001), i = call(what, "BAR");
            assertTrue(look.details.endsWith("check and report"), look.details);
            for (Incident x : new Incident[] {look, i}) {
                assertNotNull(x.unitId, what);
                assertTrue(told(x.unitId).stream().anyMatch(t -> t.contains(x + " ") && t.contains(CAUTION)), told(x.unitId).toString());
            }
        }
        venue();
        m.alarm("BAR", "Fire");
        assertNull(call("INFO", "BAR").unitId, "but not to a question");
    }

    @Test
    @Says("As soon as the evacuation has begun, or somebody in the control room has said that the place is dangerous, nobody is sent "
            + "into it any more, not even for an SOS there. Only staff who are already inside get the call. The control room is told, "
            + "and a person decides.")
    void whenTheDangerIsCertain() {
        for (String what : IN_DANGER)
            for (boolean marked : new boolean[] {true, false}) {
                venue();
                if (marked) assertTrue(m.block("BAR", null, "Fire", true, "Olga").message.contains("nobody is sent there unless you choose the unit yourself"));
                else {
                    m.alarm("BAR", "Fire");
                    assertTrue(m.evacuate("Inside", "Ann").ok);
                }
                Incident i = call(what, "BAR");
                minutes(30);
                assertNull(i.unitId, what);
                assertEquals(IncidentStatus.WAITING, i.status);
                assertTrue(alert("NOBODY IS SENT, BAR is " + (marked ? "not safe" : "being evacuated") + " (Fire)"), what);
                assertNotNull(m.nobodySent(i), "it stands in the consoles until somebody decides");
                String who = m.choices(i).getFirst().unit().id;
                Result sent = m.reassign(i.id, who, "knows the building");
                assertTrue(sent.ok, sent.message);
                assertTrue(told(who).stream().anyMatch(t -> t.contains(i + " ") && t.contains(CAUTION)), told(who).toString());

                venue();
                m.moveUnit("M1", "BAR", null);
                if (marked) m.block("BAR", null, "Fire", true, "Olga");
                else m.evacuate("Inside", "Ann", "BAR");
                assertEquals("M1", call("SOS", "BAR").unitId, "already inside");
            }
        venue(); // an alarm, and an officer names its place as the danger while evacuating another one
        m.alarm("BAR", "Fire");
        assertTrue(m.evacuate("Lanes", "Ann", "BAR").ok);
        for (String what : IN_DANGER) assertNull(call(what, "BAR").unitId, what);
    }

    @Test
    @Says("Staff who are inside a place that the control room has called dangerous are told at once to get out and to take everybody "
            + "with them. The phone sounds until they press \"Seen\". The visitors there are told only when an officer starts an "
            + "evacuation or sends an announcement, or when they ask for help with their own phone.")
    void whoIsInsideIsToldToGetOut() { // the sound: web console test 69; the visitor's phone: ServerRulesOfTheSheetTest
        for (boolean marked : new boolean[] {true, false}) {
            venue(NobodyIntoDangerTest.VENUE + "signs: on\n");
            m.moveUnit("S1", "BAR", null);
            if (marked) m.block("BAR", null, "Fire", true, "Olga");
            else {
                m.alarm("BAR", "Fire");
                assertFalse(told("S1", "GET OUT"), "an alarm may be false");
                m.evacuate("Lanes", "Ann", "BAR");
            }
            assertTrue(told("S1", "GET OUT of BAR and take everybody with you: BAR is not safe (Fire). "), told("S1").toString());
            minutes(10);
            for (AutoRules.Announcement s : m.pendingAnnouncements()) assertNotEquals("BAR", s.ref, s.text);
            m.evacuate("BAR", "Ann");
            assertTrue(m.pendingAnnouncements().length > 0, "a message to the public is drafted then");
        }
    }

    @Test
    @Says("In the rest of the zone that is being evacuated, units are still sent to people in danger: medical, wheelchair, lost person, "
            + "SOS.")
    void inTheRestOfTheZone() {
        for (String what : IN_DANGER) {
            venue();
            m.alarm("BAR", "Fire");
            m.evacuate("Inside", "Ann");
            Incident i = call(what, "STAGE");
            assertNotNull(i.unitId, what);
            assertFalse(told(i.unitId).stream().anyMatch(t -> t.contains(i + " ") && t.contains("BAR -> STAGE")), "not through the fire");
        }
        assertNull(call("INFO", "STAGE").unitId);
    }

    @Test
    @Says("A unit that is already on its way stops in front of the dangerous place. It waits until somebody in the control room presses "
            + "\"Send in\" or \"Call back\", or until the danger is over.")
    void whoIsOnTheWay() {
        for (boolean marked : new boolean[] {true, false})
            for (String end : new String[] {"Send in", "Call back", "over"}) {
                venue();
                Incident i = call("MED", "BAR");
                assertEquals("M1", i.unitId);
                if (marked) m.block("BAR", null, "Fire", true, "Olga");
                else {
                    m.alarm("BAR", "Fire");
                    m.evacuate("Inside", "Ann");
                }
                assertTrue(told("M1", "STOP before BAR: "), told("M1").toString());
                m.acknowledge("M1");
                int before = told("M1").size();
                minutes(60);
                List<String> since = told("M1").subList(before, told("M1").size());
                assertFalse(since.stream().anyMatch(t -> t.startsWith("GO ") || t.startsWith("TASK")), since.toString());
                switch (end) {
                    case "Send in" -> m.decideStopped(i.id, true);
                    case "Call back" -> m.decideStopped(i.id, false);
                    default -> {
                        if (marked) m.unblock("BAR", null, "Olga");
                        else m.endEvacuation("Ann");
                    }
                }
                assertTrue(told("M1", end.equals("Send in") ? "GO IN: " : end.equals("Call back") ? "STAND DOWN from " + i : "GO ON: "), told("M1").toString());
            }
    }

    @Test
    @Says("The place stays dangerous until an officer dismisses the alarm or ends the evacuation; a place that somebody has marked by "
            + "hand, until an officer opens it again. After a false alarm that nobody dismisses, all ways go on avoiding it.")
    void howLongItStaysSo() { // that it has to be an officer: ServerRulesOfTheSheetTest
        String around = "[HALL -> LANE -> STAGE]", through = "[HALL -> BAR -> STAGE]";
        venue();
        m.alarm("BAR", "Fire");
        minutes(24 * 60);
        assertEquals(around, way(true));
        assertTrue(m.decideProposal(false, "Ann").ok);
        assertEquals(through, way(true));
        m.alarm("BAR", "Fire");
        m.evacuate("Inside", "Ann");
        minutes(60);
        m.endEvacuation("Ann");
        assertEquals(through, way(true));
        m.block("BAR", null, "smoke", true, "Olga");
        m.evacuate("Inside", "Ann");
        m.endEvacuation("Ann");
        minutes(24 * 60);
        assertEquals(around, way(true));
        m.unblock("BAR", null, "Ann");
        assertEquals(through, way(true));
    }

    @Test
    @Says("If a way out becomes dangerously full, the control room is told. The plan does not change by itself: a person has to choose "
            + "another way out.")
    void aWayOutThatIsTooFull() {
        venue(FlowHoldsTest.VENUE);
        m.updateOccupancy("STAGE", 60, Source.STAFF);
        m.evacuate("Show", "Ann");
        String plan = plan();
        assertTrue(plan.contains("[STAGE -> MID -> EAST]"), plan);
        m.updateOccupancy("MID", 130, Source.STAFF);
        assertTrue(alert("THE WAY OUT IS TOO FULL: people from STAGE are led through MID (130%)"));
        minutes(30);
        assertEquals(plan, plan());
        m.block("MID", "EAST", "too full", false, "Ann");
        assertTrue(plan().contains("[STAGE -> MID -> BAR -> WEST]"), plan());
    }

    private String plan() {
        StringBuilder sb = new StringBuilder();
        for (String[] r : m.evacuationRows(null)) if (r[4].equals("zone")) sb.append(r[0]).append(' ').append(r[1]).append(' ').append(r[2]).append('\n');
        return sb.toString();
    }

    @Test
    @Says("During an evacuation staff still hold people back from areas that are too full. Only people who are leaving the danger or the "
            + "zone may pass.")
    void aCrushSomewhereElse() {
        venue(FlowHoldsTest.VENUE);
        m.updateOccupancy("MID", 95, Source.STAFF);
        m.updateOccupancy("BAR", 95, Source.STAFF);
        m.evacuate("Show", "Ann");
        assertTrue(told("W").get(told("W").size() - 1).startsWith("EVACUATION of Show in progress"));
        assertFalse(told("W", "OPEN"), "nobody from the zone comes from there, so people are held back from BAR as before");
        assertTrue(told("W", "HOLD FLOW into BAR"));
        assertTrue(told("S", "OPEN: hold nobody back from MID any more, let people through to leave."), told("S").toString());
        assertFalse(told("B", "OPEN"), "nobody has to leave from BAR");
    }

    @Test
    @Says("Before an evacuation ends, the program asks once more. If anything has changed since the question, for example a second fire, "
            + "nothing ends, and the officer has to look again.")
    void theLastQuestion() { // that all three consoles ask: DesktopConsoleTest, web console test 54
        venue();
        m.alarm("BAR", "Fire");
        m.evacuate("Inside", "Ann");
        String seen = m.dangerState();
        m.alarm("STAGE", "Fire");
        assertFalse(m.ifStill(seen, m::dangerState, () -> m.endEvacuation("Ann")).ok);
        assertNotNull(m.evacuationZone());
        assertTrue(m.ifStill(m.dangerState(), m::dangerState, () -> m.endEvacuation("Ann")).ok);
        assertNull(m.evacuationZone());
    }
}

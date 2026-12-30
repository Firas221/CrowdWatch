package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Incident;
import crowdwatch.sheet.Says;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Part 2 of the sheet for the safety officer (SOS, staff and phones), sentence by sentence. */
public class StaffRulesOfTheSheetTest {
    // A at P0, B 3 minutes away, C 12 minutes away
    private static final String VENUE = """
        venue: Staff
        code: staff
        preposition: off
        reinforce: 0 0
        meeting: P1
        exit: P4
        area: P0 | Place 0 | S | HALL | 100
        area: P1 | Place 1 | S | HALL | 100
        area: P2 | Place 2 | S | HALL | 100
        area: P3 | Place 3 | S | HALL | 100
        area: P4 | Place 4 | S | EXIT | 100
        link: P0 P1 3
        link: P1 P2 3
        link: P2 P3 3
        link: P3 P4 3
        category: INFO | Question | LOW
        category: FIGHT | Fight | HIGH
        category: MED | Medical | CRITICAL
        category: LOST | Lost person | NORMAL | lost-person | personal
        unit: A | Ann | P0
        unit: B | Bob | P1
        unit: C | Cat | P4
        """;

    private LocalDateTime time;
    private CrowdMonitor m;
    private String[] awake;

    @BeforeEach
    void venue() {
        time = LocalDateTime.of(2026, 12, 16, 10, 0);
        awake = new String[0];
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    /** Time passes; the phones that are awake ask every three seconds, the program checks every fifteen. */
    private void seconds(int n) {
        for (int s = 1; s <= n; s++) {
            time = time.plusSeconds(1);
            if (s % 3 == 0) for (String u : awake) m.devicePoll(u);
            if (s % 15 == 0) m.tick();
        }
    }

    /** Everybody's phone is on for some minutes, then those of all but the given units fall silent. */
    private void onlyAwake(String... units) {
        awake = new String[] {"A", "B", "C"};
        seconds(120);
        awake = units;
        seconds(600);
    }

    private Incident report(String category, String area, String details) {
        assertTrue(m.reportIncident(category, area, details, "", null).ok);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private Incident sos(String area, String unit) {
        assertTrue(m.sos(area, unit, "help").ok);
        return m.findIncident(m.nextIncidentId() - 1);
    }

    private boolean told(String unit, String start) {
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) if (in.get(k).text.startsWith(start)) return true;
        return false;
    }

    private boolean alert(AlertKind kind, String text) {
        for (Alert a : m.alerts()) if (a.kind == kind && a.text.contains(text)) return true;
        return false;
    }

    @Test
    @Says("An SOS goes at once to the nearest free unit, and rather to one whose phone works. If the phone of that unit is silent, the "
            + "control room is told to call it by radio, and a second unit goes as well.")
    void whoAnswersAnSos() {
        assertEquals("A", sos("P0", null).unitId);
        venue();
        onlyAwake("B", "C");
        assertEquals("B", sos("P0", null).unitId, "3 minutes away, but it hears");
        venue();
        onlyAwake("C");
        assertEquals("A", sos("P0", null).unitId);
        assertTrue(alert(AlertKind.SOS, "CALL A BY RADIO NOW"));
        assertTrue(told("C", "BACKUP for I1001"));
    }

    @Test
    @Says("If nobody is free, or if a unit on its way to a less urgent task can be there 5 minutes sooner, that unit is taken away from "
            + "its task. If all have urgent tasks, the SOS waits in line with the other critical cases, and the oldest one is served "
            + "first. Everybody within 5 minutes' walk is told as well.")
    void ifNobodyIsFree() {
        for (int k = 0; k < 3; k++) assertNotNull(report("INFO", "P0", "").unitId);
        assertEquals("A", sos("P0", null).unitId);
        assertTrue(told("A", "STAND DOWN from I1001: Pulled away for SOS I1004"));

        venue();
        m.duty("B", false);
        assertEquals("A", report("INFO", "P1", "").unitId);
        assertEquals("A", sos("P0", null).unitId, "C is free, but 12 minutes away");
        venue();
        assertEquals("A", report("INFO", "P0", "").unitId);
        assertEquals("B", sos("P0", null).unitId, "free, and only 3 minutes away");

        venue();
        Incident first = report("MED", "P0", "");
        report("FIGHT", "P0", "");
        report("FIGHT", "P0", "");
        Incident older = sos("P3", null), newer = sos("P0", null);
        assertEquals(IncidentStatus.WAITING, older.status);
        assertEquals(IncidentStatus.WAITING, newer.status);
        m.resolve(first.id, "he is well");
        assertNotNull(older.unitId);
        assertNull(newer.unitId);

        venue();
        sos("P0", null);
        assertTrue(told("B", "SOS NEARBY at P0 (Place 0), 3 min from you"));
        assertFalse(told("C", "SOS NEARBY"));
        assertEquals(5, CrowdMonitor.SOS_NEARBY_MINUTES);
    }

    @Test
    @Says("Whoever calls for help with their own phone gets nothing else to do until that SOS is closed, by whoever came to help or by "
            + "the control room. They are never sent to their own SOS: if nobody else is free, the SOS stays open at the top of the "
            + "list, and the control room is told.")
    void whoeverCallsForHelp() {
        m.duty("B", false);
        m.duty("C", false);
        report("MED", "P3", "");
        assertEquals("A", m.findIncident(1001).unitId);
        m.resolve(1001, "well again");
        Incident i = sos("P0", "A"), later = report("MED", "P0", "");
        seconds(3600);
        assertNull(i.unitId);
        assertNull(later.unitId, "A gets nothing else to do");
        assertSame(i, m.openIncidentsByPriority()[0]);
        assertTrue(alert(AlertKind.SOS, "NO UNIT AVAILABLE"));
        m.duty("B", true);
        assertEquals("B", i.unitId);
        assertNull(later.unitId);
        m.resolve(i.id, "she is safe");
        assertNotNull(later.unitId);
    }

    @Test
    @Says("The same holds for a unit that calls for help by radio, also if the call is typed in as a medical case, if the person at the "
            + "console says which unit it was. If not, the program cannot know it and may send that unit to itself. It then says who is "
            + "there already, so that the person can correct it.")
    void whoeverCallsForHelpByRadio() { // that all three consoles ask who it was: web console test 68, DesktopConsoleTest
        assertTrue(m.sosByRadio(null, "A", "help").ok);
        Incident i = m.findIncident(1001);
        assertNotEquals("A", i.unitId);
        Incident later = report("MED", "P0", "");
        assertNotEquals("A", later.unitId, "A gets nothing else to do");
        m.resolve(i.id, "she is safe");
        m.resolve(later.id, "well again");
        Result r = m.sosByRadio("P0", null, "help");
        i = m.findIncident(1003);
        assertEquals("A", i.unitId, "nobody has said who called");
        assertTrue(r.message.contains("A is there already: if it called for help itself, say so in I1003"), r.message);
        assertTrue(m.sosCaller(i.id, "A").ok);
        assertNotNull(i.unitId);
        assertNotEquals("A", i.unitId);
        m.resolve(i.id, "she is safe");
        r = m.reportIncident("MED", "P0", "fell down the stairs", "", null);
        i = m.findIncident(1004);
        assertEquals("A", i.unitId);
        assertTrue(r.message.contains("A is there already: if it called for help itself, say so in I1004"), r.message);
        assertTrue(m.sosCaller(i.id, "A").ok);
        assertNotNull(i.unitId);
        assertNotEquals("A", i.unitId);
        assertFalse(m.findUnit("A").free(), "and gets nothing else to do");
    }

    @Test
    @Says("A task must be confirmed on the phone within 2 minutes. Then the unit gets one reminder. After 2 more minutes somebody else is "
            + "sent, and the unit counts as not reachable. If its phone is silent, that happens after the first 2 minutes.")
    void aTaskThatNobodyConfirms() {
        Incident i = report("INFO", "P0", "");
        seconds(105);
        assertFalse(told("A", "REMINDER"));
        seconds(15);
        assertTrue(told("A", "REMINDER - not acknowledged: TASK I1001"));
        assertEquals("A", i.unitId);
        seconds(120);
        assertEquals("B", i.unitId);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status);

        venue();
        onlyAwake("C");
        i = report("INFO", "P0", "");
        assertEquals("A", i.unitId);
        seconds(120);
        assertNotEquals("A", i.unitId);
        assertEquals(UnitStatus.UNREACHABLE, m.findUnit("A").status);
        assertFalse(told("A", "REMINDER"));
    }

    @Test
    @Says("Only a task and STOP must be confirmed. Other orders (evacuation, hold people back, another way) sound once. The control room "
            + "sees which phones are silent, but not who has read these orders.")
    void whatHasToBeConfirmed() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(NobodyIntoDangerTest.VENUE), true);
        Incident i = report("MED", "STAGE", ""); // M1, through BAR
        assertTrue(m.acknowledge("M1").ok);
        for (String u : new String[] {"P1", "S1"}) m.moveUnit(u, "HALL", null); // next to it
        m.alarm("BAR", "Fire");
        String looks = m.findIncident(1002).unitId, other = looks.equals("S1") ? "P1" : "S1";
        assertTrue(m.acknowledge(looks).ok);
        m.evacuate("Inside", "Ann");
        assertTrue(told("M1", "ANOTHER WAY to I1001") && told(other, "LET NOBODY INTO BAR") && told(other, "EVACUATE Inside"));
        assertTrue(told(looks, "STOP before BAR"));
        seconds(9 * 60);
        assertTrue(told(looks, "REMINDER - not acknowledged: STOP before BAR"));
        for (String u : new String[] {"M1", other}) assertFalse(told(u, "REMINDER - not acknowledged"), u);
        assertNotNull(i.acknowledged, "another way is nothing new to confirm");
    }

    @Test
    @Says("A phone that has not called the server for 30 seconds counts as silent. The control room is told to use the radio.")
    void aSilentPhone() {
        awake = new String[] {"A", "B", "C"};
        seconds(120);
        awake = new String[0];
        seconds(29);
        assertFalse(m.phoneSilent(m.findUnit("A")));
        seconds(1);
        assertTrue(m.phoneSilent(m.findUnit("A")));
        assertTrue(m.sos("P0", null, "help").message.contains("CALL A BY RADIO NOW"));
    }

    @Test
    @Says("If you connect a radio or SMS system: an order that does not get through is tried again for 10 minutes and then given up. The "
            + "control room is told.")
    void anOrderThatDoesNotGetThrough() { // that it is given up, and what is said then: DeliveryTest
        DeliveryTest.Recorder radio = new DeliveryTest.Recorder("radio");
        radio.fail = true;
        m.addChannel(radio);
        report("INFO", "P0", "");
        assertTrue(m.awaitListeners(10_000));
        assertTrue(alert(AlertKind.DELIVERY, "TASK for A not delivered via radio (boom): reach the unit another way. It is tried again"));
        assertEquals(10, Outbox.GIVE_UP_MINUTES);
    }

    @Test
    @Says("An officer must check in every 15 minutes. If nobody does, an alarm sounds in the control room.")
    void theOfficerOnWatch() { // that it sounds: web console test 20, DesktopConsoleTest
        assertTrue(m.officerCheckIn("Ann").ok);
        seconds(14 * 60);
        assertFalse(alert(AlertKind.SUPERVISION, "check in"));
        seconds(60);
        assertTrue(alert(AlertKind.SUPERVISION, "An officer must check in now."));
    }

    @Test
    @Says("A lost child or a vulnerable person is critical at once, if the description says so in English or Arabic, for example \"boy\", "
            + "\"7 years\" or \"wheelchair\". Everybody on duty gets the description, and units at exits check who leaves. After 30 "
            + "minutes the program suggests calling the police.")
    void aLostChild() {
        assertEquals(Priority.NORMAL, report("LOST", "P2", "a tall man in a blue coat").priority);
        for (String who : new String[] {"boy, red shirt", "7 years", "woman in a wheelchair", "طفل يرتدي قميصاً أحمر", "عمره ٧ سنوات"}) {
            venue();
            Incident i = report("LOST", "P2", who);
            assertEquals(Priority.CRITICAL, i.priority, who);
            for (String u : new String[] {"A", "B", "C"}) if (!u.equals(i.unitId)) assertTrue(told(u, "LOOKOUT I1001: " + who), u);
        }
        assertTrue(m.findUnit("C").inbox.last().text.contains("YOU ARE AT AN EXIT: check everyone leaving"), m.findUnit("C").inbox.last().text);
        seconds(29 * 60);
        assertFalse(alert(AlertKind.LOST, "calling the police"));
        seconds(60);
        assertTrue(alert(AlertKind.LOST, "I1001 missing for 30 min: consider calling the police"));
    }
}

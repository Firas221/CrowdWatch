package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.db.Database;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.UnitMessage;
import java.nio.file.Path;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * People are held back in front of an area that is too full, also while another part of the venue is evacuated or burns. Round 12
 * had ended that for the whole venue as soon as any zone was evacuated: staff in front of a crush at 130 % were told to let
 * everybody through.
 */
class FlowHoldsTest {
    // STAGE - MID - EAST and MID - BAR - WEST; whoever leaves the STAGE goes by the MID to the EAST
    static final String VENUE = """
        venue: Holds
        code: holds
        thresholds: 40 70 90
        preposition: off
        reinforce: 0 0
        signs: on
        exit: EAST WEST
        area: EAST | East exit | Outside | EXIT | 1000
        area: WEST | West exit | Outside | EXIT | 1000
        area: MID | Middle | Middle | HALL | 100
        area: BAR | Bar | Bars | HALL | 100
        area: STAGE | Stage | Show | HALL | 100
        link: STAGE MID 1
        link: MID EAST 1
        link: MID BAR 1
        link: BAR WEST 1
        category: INFO | Question | LOW
        category: MED | Medical | CRITICAL | first-aid
        unit: S | Steward S | STAGE | crowd-control
        unit: M | Steward M | MID | crowd-control
        unit: B | Steward B | BAR | crowd-control
        unit: E | Steward E | EAST | crowd-control
        unit: W | Steward W | WEST | crowd-control
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 27, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    private void count(String area, int people) {
        assertTrue(m.updateOccupancy(area, people, Source.STAFF).ok);
    }

    /** What a unit was told last about the people who go into an area. */
    private String word(String unit, String area) {
        String last = "";
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) {
            UnitMessage x = in.get(k);
            if (x.kind == MessageKind.HOLD && x.text.matches("(?i)(.* into|OPEN AGAIN:|OPEN: .* from) " + area + "\\b.*")) last = x.text;
        }
        return last;
    }

    private boolean holds(String unit, String area) {
        return word(unit, area).startsWith("HOLD FLOW into " + area + " (");
    }

    private String alert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a.text;
        return "";
    }

    private String signs() {
        StringBuilder sb = new StringBuilder();
        for (AutoRules.Announcement a : m.pendingAnnouncements()) sb.append(a.text).append('\n');
        return sb.toString();
    }

    @Test
    void anEvacuationSomewhereElseDoesNotEndIt() {
        count("BAR", 130);
        assertTrue(holds("M", "BAR") && holds("W", "BAR"));
        m.evacuate("Show", "Ann");
        assertTrue(holds("M", "BAR") && holds("W", "BAR"), "nobody from the STAGE comes through the BAR");
        assertTrue(m.findArea("BAR").flowHeld);
        assertFalse(signs().contains("Please wait"), "whoever has to leave could take it for themselves");
        count("BAR", 20);
        assertEquals("OPEN AGAIN: BAR is back to LOW. Let people through as usual.", word("W", "BAR"));
        count("BAR", 95);
        assertTrue(holds("M", "BAR") && holds("W", "BAR"), "and an area that fills up now is protected as well");
        m.endEvacuation("Ann");
        assertTrue(holds("M", "BAR") && holds("W", "BAR"));
        assertTrue(signs().contains("Bar is very busy. Please wait here"), signs());
    }

    @Test
    void onTheWayOutOnlyWhoHasToLeaveIsLetThrough() {
        count("MID", 85);
        assertTrue(holds("S", "MID") && holds("B", "MID") && holds("E", "MID"));
        m.evacuate("Show", "Ann");
        assertEquals("OPEN: hold nobody back from MID any more, let people through to leave.", word("S", "MID"));
        assertTrue(holds("B", "MID") && holds("E", "MID"), "nobody else has to go there now");
        assertEquals("People who have to leave are let into MID by S, everybody else is held back by E, B", alert(AlertKind.FLOW));
        assertTrue(m.findArea("MID").flowHeld);
        m.endEvacuation("Ann");
        assertTrue(holds("S", "MID"), "it is still too full: " + word("S", "MID"));
        assertEquals("Flow into MID held: S told to slow people coming in", alert(AlertKind.FLOW));
    }

    @Test
    void nobodyIsLetIntoAZoneFromOutside() {
        count("STAGE", 85);
        assertTrue(holds("M", "STAGE"));
        m.evacuate("Show", "Ann");
        assertEquals(
                "LET NOBODY INTO STAGE any more, because STAGE is being evacuated. Let everybody out.", word("M", "STAGE"));
        assertEquals("Nobody is let into STAGE any more, because STAGE is being evacuated: M told so", alert(AlertKind.FLOW));
        assertFalse(m.findArea("STAGE").flowHeld, "that is more than holding back");
        m.endEvacuation("Ann");
        assertTrue(holds("M", "STAGE"), "people come back, and it is still full");
        m.evacuate("Show", "Ann");
        count("STAGE", 0);
        assertTrue(word("M", "STAGE").startsWith("LET NOBODY INTO STAGE"), "an empty zone is still a zone");
        m.endEvacuation("Ann");
        assertEquals("OPEN AGAIN: STAGE is back to LOW. Let people through as usual.", word("M", "STAGE"));
        String shown = m.findUnit("M").inbox.last().toString();
        assertTrue(shown.endsWith("  OPEN AGAIN: STAGE is back to LOW. Let people through as usual."), shown);
        assertFalse(shown.contains("HOLD"), "\"HOLD\" in front of it would say the opposite: " + shown);
    }

    @Test
    void whoStandsInFrontOfAZoneLetsNobodyInWhetherItIsFullOrNot() {
        m.evacuate("Show", "Ann");
        String order = m.findUnit("M").inbox.last().text;
        assertTrue(order.startsWith("EVACUATION of Show in progress: keep exits EAST, WEST clear"), order);
        assertTrue(order.contains(" Let nobody into STAGE."), order);
        assertFalse(m.findUnit("B").inbox.last().text.contains("Let nobody"), "the STAGE is not next to the BAR");
    }

    // the first repair remembered only who holds people back: whoever had been told to let them through heard nothing any more
    @Test
    void whoLetsPeopleThroughHearsWhenItBurnsThere() {
        count("MID", 85);
        m.evacuate("Show", "Ann");
        assertTrue(word("S", "MID").contains("let people through to leave"));
        m.alarm("MID", "Fire");
        for (String u : new String[] {"S", "B", "E"})
            assertEquals("LET NOBODY INTO MID any more, because MID is not safe (Fire). Let everybody out.", word(u, "MID"), u);
        m.unblock("MID", null, "Ann");
        assertTrue(word("S", "MID").contains("let people through to leave"), "it is the way out again: " + word("S", "MID"));
        assertTrue(holds("B", "MID") && holds("E", "MID"));
    }

    @Test
    void anAlarmNextDoorHoldsNobodyBackWhoFlees() {
        count("MID", 85);
        m.alarm("BAR", "Fire");
        assertEquals("OPEN: hold nobody back from MID any more, let people through to leave.", word("B", "MID"));
        assertTrue(holds("S", "MID") && holds("E", "MID"));
        m.decideProposal(false, "Ann", null);
        assertTrue(holds("B", "MID"), "a false alarm: " + word("B", "MID"));
    }

    // a zone with an alarm may be evacuated any moment: when the officer decides that it is not, everything is as before
    @Test
    void afterAFalseAlarmPeopleAreHeldBackAgainEverywhereInItsZone() {
        m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse(VENUE.replace("| Bars |", "| Middle |")), true);
        count("EAST", 850);
        assertTrue(holds("M", "EAST"));
        m.alarm("BAR", "Smoke"); // the MID belongs to its zone
        assertTrue(word("M", "EAST").contains("let people through to leave"));
        m.block("BAR", null, "smell of burning", true, "Bob"); // stays when the alarm is dismissed
        m.decideProposal(false, "Ann", null);
        assertEquals("BAR", m.dangers().getFirst()[0]);
        assertTrue(holds("M", "EAST"), word("M", "EAST"));
    }

    @Test
    void theControlRoomHearsThatTheWayOutIsTooFull() {
        count("STAGE", 60);
        count("MID", 130);
        String said = m.evacuate("Show", "Ann").message;
        assertTrue(said.contains(" THE WAY OUT IS TOO FULL at MID: see the alert."), said);
        String alert = null;
        for (Alert a : m.alerts()) if (a.text.startsWith("THE WAY OUT")) alert = a.kind + " " + a.text;
        assertEquals(
                "EVACUATION THE WAY OUT IS TOO FULL: people from STAGE are led through MID (130%). Send staff there, let nobody else"
                        + " in, and open another way if you can",
                alert);
        assertFalse(m.evacuate("Show", "Ann").message.contains("TOO FULL"), "said once");
    }

    @Test
    void alsoWhenItFillsUpDuringTheEvacuation() {
        count("STAGE", 60);
        assertFalse(m.evacuate("Show", "Ann").message.contains("TOO FULL"));
        count("BAR", 130);
        assertFalse(alert(AlertKind.EVACUATION).contains("TOO FULL"), "nobody is led there");
        count("MID", 96);
        assertTrue(alert(AlertKind.EVACUATION).startsWith("THE WAY OUT IS TOO FULL: people from STAGE are led through MID (96%)."));
        count("MID", 85);
        count("MID", 97);
        int said = 0;
        for (Alert a : m.alerts()) if (a.text.startsWith("THE WAY OUT IS TOO FULL")) said++;
        assertEquals(1, said, "once for each area");
    }

    @Test
    void withAutomationOffNobodyBeginsToHoldButAWrongWordIsStillPutRight() {
        count("MID", 85);
        m.evacuate("Show", "Ann");
        m.setAutomation(false);
        m.endEvacuation("Ann");
        assertTrue(holds("S", "MID"), "it was told to let everybody through, and that is not true any more");
        count("BAR", 130);
        assertEquals("", word("W", "BAR"));
    }

    @Test
    void whatWasHeldIsKnownAfterARestart() {
        count("MID", 85);
        m.evacuate("Show", "Ann");
        String mid = m.findArea("MID").rules();
        CrowdMonitor after = new CrowdMonitor(() -> time);
        after.loadVenue(VenueProfile.parse(VENUE), true);
        after.findArea("MID").rules(mid);
        assertTrue(after.findArea("MID").tooFull && after.findArea("MID").flowHeld);
        after.findArea("BAR").rules("flowHeld=1");
        assertTrue(after.findArea("BAR").tooFull, "as an earlier version has saved it");
    }

    private CrowdMonitor restarted(Path folder) throws Exception {
        Database db = new Database(folder.resolve("holds").toString());
        try {
            db.save(m);
            CrowdMonitor again = new CrowdMonitor(() -> time);
            assertTrue(db.load(again));
            return again;
        } finally {
            db.close();
        }
    }

    // W was on a task in the EAST when the BAR emptied, and the server was started again before it came back: it went on
    // holding people back
    @Test
    void whoWasAwayWhenItEndedHearsItAlsoAfterARestart(@TempDir Path dir) throws Exception {
        count("BAR", 130);
        assertTrue(holds("W", "BAR") && holds("M", "BAR"));
        m.moveUnit("W", "EAST", null);
        time = time.plusMinutes(10);
        m.tick();
        count("BAR", 20);
        assertTrue(holds("W", "BAR"), "it does not stand there now");
        String before = word("W", "BAR") + word("M", "BAR");
        m = restarted(dir);
        assertEquals(before, word("W", "BAR") + word("M", "BAR"), "nobody is told anything because of a restart");
        m.moveUnit("W", "WEST", null);
        time = time.plusMinutes(10);
        m.tick();
        assertEquals("OPEN AGAIN: BAR is back to LOW. Let people through as usual.", word("W", "BAR"));
        assertEquals(2, all("M").split("OPEN AGAIN: BAR", -1).length, "that one has heard it before, once: " + all("M"));
    }

    private String all(String unit) {
        StringBuilder sb = new StringBuilder();
        var in = m.findUnit(unit).inbox;
        for (int k = 0; k < in.size(); k++) sb.append(in.get(k).text).append('\n');
        return sb.toString();
    }

    @Test
    void afterARestartWhoeverHoldsPeopleBackFindsItOnThePhone(@TempDir Path dir) throws Exception {
        count("BAR", 130);
        m.block("MID", null, "smoke", true, "Bob");
        String hold = word("W", "BAR"), stop = word("E", "MID"), let = word("M", "BAR");
        assertTrue(hold.startsWith("HOLD FLOW into BAR (") && stop.startsWith("LET NOBODY INTO MID "), hold + stop);
        assertEquals("OPEN: hold nobody back from BAR any more, let people through to leave.", let);
        m = restarted(dir);
        assertEquals(hold, word("W", "BAR"));
        assertEquals(stop, word("E", "MID"));
        assertEquals(let, word("M", "BAR"));
        m.unblock("MID", null, "Bob");
        assertTrue(holds("M", "BAR"), "it hears that this has changed");
        // a unit or an area that is not in the venue file any more, or a text that nobody can read
        for (String odd : new String[] {"X|BAR|HOLD", "M|X|HOLD", "M|BAR|x", "M|BAR", "", "|||"}) m.saved().told(odd);
        assertTrue(holds("M", "BAR"));
    }
}

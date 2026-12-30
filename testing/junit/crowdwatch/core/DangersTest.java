package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Places nobody is led through ({@link Dangers}): an alarm marks its area at once, a person can mark a door or a corridor, and
 * no way out, no public route and no unit's route leads through one. Where there is no other way the program says so.
 */
class DangersTest {
    // two ways from HALL to the exits: over BAR to EAST, and over the longer LANE and YARD to WEST; ROOM has one door, to BAR;
    // BACK is staff-only and leads from ROOM to WEST; LOFT has no link at all
    static final String VENUE = """
        venue: Dangers
        code: dangers
        thresholds: 40 70 90
        exit: EAST WEST
        area: EAST | East exit | Out | EXIT | 1000
        area: WEST | West exit | Out | EXIT | 1000
        area: HALL | Hall | In | HALL | 1000
        area: BAR | Bar | In | HALL | 1000
        area: LANE | Lane | In | HALL | 1000
        area: YARD | Yard | In | HALL | 1000
        area: ROOM | Room | In | HALL | 1000
        area: LOFT | Loft | In | HALL | 1000
        area: BACK | Service corridor | Staff | PLANT | 10 | restricted
        link: HALL BAR 1
        link: BAR EAST 1
        link: HALL LANE 3
        link: LANE YARD 3
        link: YARD WEST 3
        link: ROOM BAR 1
        link: ROOM BACK 1
        link: BACK WEST 1
        category: SOS | SOS | CRITICAL
        category: INFO | Question | LOW
        unit: U1 | One | HALL
        unit: U2 | Two | ROOM
        unit: U3 | Three | WEST
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VenueProfile.parse(VENUE));
    }

    private CrowdMonitor load(VenueProfile v) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(v, true);
        return x;
    }

    private String line(String area) {
        for (String l : m.evacuationPlan()) if (l.startsWith(area + " ") || l.startsWith(area + ":")) return l;
        return null;
    }

    private String last(String unit) {
        UnitMessage x = m.findUnit(unit).inbox.last();
        return x == null ? null : x.text;
    }

    private String lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a.text;
        return null;
    }

    private long alerts(AlertKind kind) {
        long n = 0;
        for (Alert a : m.alerts()) if (a.kind == kind) n++;
        return n;
    }

    // ---------------------------------------------------------- every area of the sample venues on fire

    /** The areas people can still walk to from {@code from}: another search than the program's, straight over the links. */
    private static LinkedList<String> reachable(CrowdMonitor m, String from, String fire) {
        LinkedList<String> seen = new LinkedList<>();
        seen.addLast(from);
        Graph g = m.map();
        boolean inside = m.findArea(from).evacuating, more = true;
        while (more) {
            more = false;
            for (String id : seen.toArray(new String[0]))
                for (Graph.Edge e : g.neighbours(g.indexOf(id))) {
                    Area next = m.findArea(g.name(e.to));
                    if (next.id.equals(fire) || next.restricted || next.evacuating && !inside || m.isLift(id, next.id)) continue;
                    if (seen.contains(next.id)) continue;
                    seen.addLast(next.id);
                    more = true;
                }
        }
        return seen;
    }

    @ParameterizedTest
    @ValueSource(strings = {"airport", "stadium", "umrah"})
    void whereverItBurnsNobodyIsLedThroughTheFireAndWhoeverCanGetOutIsShownTheWay(String venue) {
        int fires = 0, ways = 0;
        for (Area burning : load(VenueProfile.builtIn(venue)).areaTree().inOrder()) {
            if (burning.restricted) continue;
            fires++;
            CrowdMonitor v = load(VenueProfile.builtIn(venue));
            String fire = burning.id;
            assertTrue(v.alarm(fire, "Fire").ok);
            assertTrue(v.decideProposal(true, "Ann", null).ok, fire);
            for (String[] r : v.evacuationRows(null)) {
                LinkedList<String> reach = reachable(v, r[0], fire);
                boolean canLeave = false;
                for (String e : v.venue().exits) canLeave |= reach.contains(e) && !e.equals(fire);
                assertEquals(canLeave, !r[1].equals("-"), venue + ", fire at " + fire + ", people in " + r[0] + ": " + r[2]);
                if (!canLeave) continue;
                ways++;
                LinkedList<String> path = EvacuationPlanner.ids(r[2]);
                assertEquals(r[0], path.getFirst());
                path.remove(r[0]);
                assertFalse(path.contains(fire), venue + ", fire at " + fire + ": " + r[0] + " is led " + r[2]);
                assertNotEquals(fire, r[1], "to a burning exit");
            }
            for (Unit u : v.unitTree().inOrder())
                for (int k = 0; k < u.inbox.size(); k++) {
                    UnitMessage x = u.inbox.get(k);
                    if (x.kind != MessageKind.EVACUATE) continue;
                    if (x.text.contains(" via [")) {
                        String way = x.text.replaceAll(".* via \\[|\\].*", "");
                        assertTrue(way.lastIndexOf(fire) <= 0, venue + ", fire at " + fire + ", " + u + ": " + x.text);
                    } else if (x.text.contains("keep exits "))
                        assertFalse(
                                x.text.replaceAll(".*keep exits | clear and.*", "").contains(fire),
                                venue + ", fire at " + fire + ", " + u + ": " + x.text);
                    assertTrue(x.text.contains("Keep everyone away from " + fire + " (Fire)"), x.text);
                }
        }
        assertTrue(fires >= 13 && ways > 5 * fires, fires + " fires, " + ways + " ways");
    }

    // ---------------------------------------------------------- an alarm

    @Test
    void anAlarmTurnsEveryWayAroundItsAreaBeforeAnybodyHasDecided() {
        assertEquals("[HALL -> BAR -> EAST]", m.route("HALL", "EAST", false).path.toString());
        m.alarm("BAR", "Fire");
        assertEquals("Fire", m.findArea("BAR").danger);
        assertTrue(m.findArea("BAR").keepOut);
        assertFalse(m.route("HALL", "EAST", false).found(), "BAR is the only way to EAST");
        assertTrue(m.route("HALL", "BAR", false).found(), "whoever has to go there gets a way");
        assertEquals(1, m.distancesFrom("BAR").distanceTo("HALL"), "the way from the fire is known");
        assertEquals(Graph.INF, m.distancesFrom("HALL").distanceTo("EAST"));
        String[] d = m.dangers().getFirst();
        assertArrayEquals(new String[] {"BAR", "", "Fire", "danger", "", d[5], ""}, d);
        assertEquals(1, m.dangers().size());
    }

    @Test
    void thePlanLeadsAroundTheFireAndSaysWhereThereIsNoOtherWay() {
        m.updateOccupancy("ROOM", 30, Source.STAFF);
        m.alarm("BAR", "Fire");
        Result r = m.evacuate("In", "Ann");
        assertEquals("HALL (zone) -> WEST via [HALL -> LANE -> YARD -> WEST] (9 min)", line("HALL"));
        assertEquals("BAR (zone) -> EAST via [BAR -> EAST] (1 min)", line("BAR"), "whoever is in it gets out the shortest way");
        assertEquals(
                "ROOM (zone): NO WAY OUT that avoids BAR (Fire); through staff-only areas: [ROOM -> BACK -> WEST]", line("ROOM"));
        assertEquals("LOFT (zone): no route to an exit: send staff", line("LOFT"), "the fire has nothing to do with that");
        assertTrue(r.message.endsWith(" NO WAY OUT for 2 area(s): see the plan and decide."), r.message);
        assertTrue(lastAlert(AlertKind.EVACUATION).startsWith("NO WAY OUT for "), lastAlert(AlertKind.EVACUATION));
        assertTrue(
                lastAlert(AlertKind.EVACUATION)
                        .contains("ROOM (30 people): NO WAY OUT that avoids BAR (Fire); through staff-only areas: [ROOM -> BACK -> WEST]"),
                lastAlert(AlertKind.EVACUATION));
        assertEquals(
                "EVACUATE In: guide everyone from HALL to exit WEST via [HALL -> LANE -> YARD -> WEST] (9 min). Then report at WEST."
                        + " Keep everyone away from BAR (Fire).",
                last("U1"));
        assertEquals(
                "EVACUATE In: NO WAY OUT that avoids BAR (Fire); through staff-only areas: [ROOM -> BACK -> WEST] for the people in"
                        + " ROOM. Call the control room now. Keep everyone away from BAR (Fire).",
                last("U2"));
        assertEquals(
                "EVACUATION of In in progress: keep exits EAST, WEST clear and do not enter the zone unless sent. Let nobody into YARD."
                        + " Keep everyone away from BAR (Fire).",
                last("U3"));
    }

    // An officer heard of the fire by radio and started the evacuation at once: nobody had told the program where it burns, the
    // plan led through it, and nothing said so.
    @Test
    void whoeverStartsAnEvacuationIsAskedWhereTheDangerIs() {
        Result r = m.evacuate("In", "Ann");
        assertTrue(r.message.contains(" unit(s). NOBODY HAS SAID WHERE THE DANGER IS: the ways out may lead through it."), r.message);
        assertFalse(m.knowsDanger());
        assertTrue(line("HALL").contains("BAR"), line("HALL"));
        m.endEvacuation("Ann");

        m.block("BAR", "EAST", "door jammed", false, "Bob");
        assertTrue(m.evacuate("In", "Ann").message.contains(Evacuation.WHERE), "a jammed door is not the danger");
        m.endEvacuation("Ann");
        m.unblock("BAR", "EAST", "Bob");

        r = m.evacuate("In", "Ann", " bar ");
        assertFalse(r.message.contains("NOBODY HAS SAID"), r.message);
        assertTrue(m.knowsDanger());
        assertFalse(line("HALL").contains("BAR"), line("HALL"));
        assertTrue(m.findArea("BAR").keepOut);
        m.endEvacuation("Ann");
        assertTrue(m.findArea("BAR").keepOut, "what a person has marked stays until a person opens it");
        m.unblock("BAR", null, "Ann");

        assertFalse(m.evacuate("In", "Ann", "NOWHERE").ok);
        assertNull(m.evacuationZone(), "a slip of the pen starts nothing");
        m.alarm("BAR", "Fire");
        assertFalse(m.evacuate("In", "Ann", "BAR").message.contains("NOBODY HAS SAID"));
        assertEquals("Fire", m.findArea("BAR").danger, "the alarm has said it, and what it is");
    }

    @Test
    void whoeverStandsInABurningExitIsLedToAnotherOne() {
        m.alarm("EAST", "Fire");
        m.evacuate("EAST", "Ann");
        assertEquals("BAR -> WEST via [BAR -> HALL -> LANE -> YARD -> WEST] (10 min)", line("BAR"));
        assertEquals("EAST (zone) -> WEST via [EAST -> BAR -> HALL -> LANE -> YARD -> WEST] (11 min)", line("EAST"));
        assertTrue(last("U1").contains("keep exits WEST clear"), last("U1"));
    }

    @Test
    void theOnlyExitOnFireIsNamedAsSuch() {
        m = load(VenueProfile.parse(VENUE.replace("exit: EAST WEST", "exit: EAST")));
        m.alarm("EAST", "Fire");
        m.evacuate("EAST", "Ann");
        assertEquals("EAST (zone): NO OTHER WAY OUT than EAST (Fire)", line("EAST"));
        assertEquals("BAR: NO WAY OUT that avoids EAST (Fire)", line("BAR"));
        assertTrue(last("U1").contains("keep exits EAST clear"), "there is no other to name: " + last("U1"));
    }

    @Test
    void anAlarmDuringAnEvacuationChangesThePlanAndTellsEveryUnit() {
        m.evacuate("In", "Ann");
        assertEquals("HALL (zone) -> EAST via [HALL -> BAR -> EAST] (2 min)", line("HALL"));
        m.alarm("BAR", "Smoke");
        assertEquals("HALL (zone) -> WEST via [HALL -> LANE -> YARD -> WEST] (9 min)", line("HALL"));
        for (String u : new String[] {"U1", "U2", "U3"}) {
            String order = "";
            for (int k = 0; k < m.findUnit(u).inbox.size(); k++)
                if (m.findUnit(u).inbox.get(k).kind == MessageKind.EVACUATE) order = m.findUnit(u).inbox.get(k).text;
            assertTrue(order.endsWith("Keep everyone away from BAR (Smoke)."), u + ": " + order);
        }
        boolean told = false;
        for (Alert a : m.alerts())
            told |= a.text.equals("EVACUATION of In: plan worked out again because of BAR (Smoke), new orders sent to 3 unit(s).");
        assertTrue(told);
    }

    @Test
    void theSameAlarmAgainChangesNothingAndAnotherOneIsAdded() {
        m.evacuate("In", "Ann");
        m.alarm("BAR", "Smoke");
        long before = alerts(AlertKind.EVACUATION);
        int inbox = m.findUnit("U3").inbox.size();
        m.alarm("BAR", "Smoke");
        assertEquals(before, alerts(AlertKind.EVACUATION));
        assertEquals(inbox, m.findUnit("U3").inbox.size(), "a fire panel may repeat an alarm every minute");
        m.alarm("BAR", "Fire");
        assertEquals("Smoke; Fire", m.findArea("BAR").danger);
        assertEquals(1, m.dangers().size());
    }

    @Test
    void aDismissedAlarmOpensTheWaysAgainAndSaysSo() {
        m.alarm("BAR", "Fire");
        Result r = m.decideProposal(false, "Ann", null);
        assertEquals(
                "Evacuation proposal for In dismissed. Routes lead through BAR again: mark it as dangerous if it is not safe.",
                r.message);
        assertNull(m.findArea("BAR").danger);
        assertFalse(m.findArea("BAR").keepOut);
        assertTrue(m.dangers().isEmpty());
        assertTrue(m.route("HALL", "EAST", false).found());
        assertEquals(2, m.distancesFrom("HALL").distanceTo("EAST"));
    }

    @Test
    void dismissingAProposalMadeByACrowdSaysNothingAboutAFire() {
        m = load(VenueProfile.parse(VENUE + "\npropose: 1\n"));
        for (int k = 0; k < 5; k++) {
            time = time.plusMinutes(1);
            m.updateOccupancy("BAR", 900 + 15 * k, Source.STAFF);
            m.tick();
        }
        m.alarm("BAR", "Fire");
        assertEquals(2, m.proposals().size(), "one for the crowd in BAR, one for the alarm");
        assertEquals("It is not proposed again for 1 min.", m.proposals().getFirst()[3]);
        assertEquals("From then on routes and units lead through BAR (Fire) again.", m.proposals().get(1)[3]);
        assertTrue(m.decideProposal(false, "Ann", "BAR").ok);
        assertEquals("Fire", m.findArea("BAR").danger);
        assertTrue(m.decideProposal(false, "Ann", "In").ok);
        assertNull(m.findArea("BAR").danger);
    }

    @Test
    void whereTheCrowdItselfIsTheDangerNobodyIsAskedForAnother() {
        m = load(VenueProfile.parse(VENUE + "\npropose: 1\n"));
        for (int k = 0; k < 5; k++) {
            time = time.plusMinutes(1);
            m.updateOccupancy("BAR", 900 + 15 * k, Source.STAFF);
            m.tick();
        }
        assertNotNull(m.proposal());
        Result r = m.decideProposal(true, "Ann", null);
        assertTrue(r.ok);
        assertFalse(r.message.contains("NOBODY HAS SAID"), r.message);
    }

    @Test
    void theEndOfTheEvacuationIsTheEndOfTheAlarmButNotOfWhatAPersonMarked() {
        m.alarm("BAR", "Fire");
        m.evacuate("In", "Ann");
        m.block("LANE", "YARD", "gate locked", false, "Bob");
        Result r = m.endEvacuation("Ann");
        assertEquals("Evacuation of In ended. Still marked as blocked: LANE - YARD (gate locked).", r.message);
        assertNull(m.findArea("BAR").danger);
        assertEquals(1, m.dangers().size());
        assertTrue(m.unblock("YARD", "LANE", "Bob").ok);
        assertTrue(m.dangers().isEmpty());
    }

    @Test
    void anAlarmStaysWhileAnotherZoneWithItsAreaGoesOn() {
        m = load(VenueProfile.parse(VENUE + "\nzone: Mid | BAR HALL\n"));
        m.alarm("BAR", "Fire");
        m.evacuate("Mid", "Ann");
        m.evacuate("In", "Ann");
        m.endEvacuation("Ann", "Mid");
        assertEquals("Fire", m.findArea("BAR").danger, "In goes on, and BAR is in it");
        m.endEvacuation("Ann", "In");
        assertNull(m.findArea("BAR").danger);
    }

    // ---------------------------------------------------------- marked by a person

    @Test
    void aBlockedPassageIsAvoidedInBothDirectionsButItsAreasAreNot() {
        Result r = m.block("bar", "east", " door  jammed ", false, "Bob");
        assertEquals("BAR - EAST (door jammed) is marked as blocked: every route leads around it.", r.message);
        assertEquals("BAR - EAST (door jammed) marked as blocked by Bob: every route leads around it", lastAlert(AlertKind.FLOW));
        assertFalse(m.route("HALL", "EAST", false).found());
        assertFalse(m.route("EAST", "BAR", false).found());
        assertTrue(m.route("HALL", "BAR", false).found());
        assertTrue(m.route("ROOM", "HALL", false).found(), "through BAR, which is not blocked itself");
        assertNull(m.findArea("BAR").danger);
        assertArrayEquals(
                new String[] {"BAR", "EAST", "door jammed", "blocked", "Bob", m.dangers().getFirst()[5], ""},
                m.dangers().getFirst());
        m.evacuate("In", "Ann");
        assertEquals("BAR (zone) -> WEST via [BAR -> HALL -> LANE -> YARD -> WEST] (10 min)", line("BAR"));
        assertEquals("ROOM (zone) -> WEST via [ROOM -> BAR -> HALL -> LANE -> YARD -> WEST] (11 min)", line("ROOM"));
        assertEquals("BAR - EAST is open again: routes may lead through it. The evacuation plan was worked out again, new orders"
                + " sent to 3 unit(s). NO WAY OUT for 1 area(s): see the plan and decide.", m.unblock("EAST", "BAR", null).message);
        assertEquals("BAR (zone) -> EAST via [BAR -> EAST] (1 min)", line("BAR"));
    }

    @Test
    void whatCannotBeMarkedIsRefused() {
        assertEquals("Choose the place.", m.block(" ", null, "x", false, "Bob").message);
        assertEquals("Unknown area: NOWHERE", m.block("NOWHERE", null, "x", false, "Bob").message);
        assertEquals("Unknown area: NOWHERE", m.block("BAR", "NOWHERE", "x", false, "Bob").message);
        assertEquals("HALL and EAST have no walking link.", m.block("hall", "EAST", "x", false, "Bob").message);
        assertFalse(m.block("BAR", null, "x".repeat(121), false, "Bob").ok);
        assertEquals("BAR is not marked as blocked.", m.unblock("BAR", null, "Bob").message);
        assertEquals("BAR - HALL is not marked as blocked.", m.unblock("HALL", "BAR", "Bob").message);
        assertTrue(m.dangers().isEmpty());
    }

    @Test
    void withoutAReasonItIsCalledWhatItIs() {
        m.block("BAR", "", null, false, null);
        assertEquals("blocked", m.findArea("BAR").danger);
        assertFalse(m.findArea("BAR").keepOut);
        assertEquals("control room", m.dangers().getFirst()[4]);
        m.block("LANE", "", " ", true, null);
        assertEquals("danger", m.findArea("LANE").danger);
        assertTrue(m.findArea("LANE").keepOut);
    }

    @Test
    void whatAPersonMarkedStaysWhenTheAlarmThereIsDismissed() {
        m.block("BAR", null, "floor collapsed", true, "Bob");
        m.alarm("BAR", "Fire");
        assertEquals("Fire; floor collapsed", m.findArea("BAR").danger);
        assertEquals(1, m.dangers().size());
        Result r = m.decideProposal(false, "Ann", null);
        assertEquals("Evacuation proposal for In dismissed.", r.message, "the ways do not lead through BAR again");
        assertEquals("floor collapsed", m.findArea("BAR").danger);
        assertTrue(m.unblock("BAR", null, "Bob").ok);
        assertNull(m.findArea("BAR").danger);
    }

    @Test
    void aPlaceMarkedAgainGetsTheNewReason() {
        m.block("BAR", null, "wet floor", false, "Bob");
        m.block("BAR", null, "smoke", true, "Eve");
        assertEquals(1, m.dangers().size());
        String[] d = m.dangers().getFirst();
        assertArrayEquals(new String[] {"BAR", "", "smoke", "danger", "Eve", d[5], ""}, d);
    }

    @Test
    void ordersNameAtMostFivePlacesAndTheNewestAmongThem() {
        for (String a : new String[] {"EAST", "WEST", "HALL", "BAR", "LANE", "YARD"}) m.block(a, null, "x", false, "Bob");
        m.evacuate("ROOM", "Ann");
        assertTrue(
                last("U3").endsWith("Keep everyone away from YARD (x), LANE (x), BAR (x), HALL (x), WEST (x) and 1 more."),
                last("U3"));
    }

    // ---------------------------------------------------------- after a restart

    @Test
    void theyAreSavedAndKnownAgainBeforeThePlanIsWorkedOut() {
        m.alarm("BAR", "Fire");
        m.block("LANE", "YARD", "gate | locked", false, "Bob");
        m.block("ROOM", null, "smoke", true, "Eve");
        m.evacuate("In", "Ann");
        CrowdMonitor again = load(VenueProfile.parse(VENUE));
        for (Object[] row : m.saved().rows())
            if (((String) row[0]).startsWith("danger ")) again.saved().danger((String) row[1], (LocalDateTime) row[2]);
        again.saved().officer("Ann", time, "In", "Ann", time);
        assertEquals(3, again.dangers().size());
        for (int k = 0; k < 3; k++) assertArrayEquals(m.dangers().get(k), again.dangers().get(k));
        assertEquals("Fire", again.findArea("BAR").danger);
        assertTrue(again.findArea("ROOM").keepOut);
        assertArrayEquals(m.evacuationPlan().toArray(new String[0]), again.evacuationPlan().toArray(new String[0]));
        assertTrue(line("HALL").startsWith("HALL (zone): NO WAY OUT that avoids BAR (Fire)"), line("HALL"));
    }

    @Test
    void aPlaceThatIsNotInTheVenueAnyMoreIsLeftOut() {
        m.block("BAR", "EAST", "x", false, "Bob");
        m.block("YARD", null, "x", false, "Bob");
        CrowdMonitor other = load(VenueProfile.parse(VENUE.replace("link: BAR EAST 1\n", "").replace("YARD", "GARDEN")));
        for (Object[] row : m.saved().rows())
            if (((String) row[0]).startsWith("danger ")) other.saved().danger((String) row[1], (LocalDateTime) row[2]);
        assertTrue(other.dangers().isEmpty());
        assertTrue(other.saved().rows().size() >= 0);
    }

    @Test
    void anotherVenueStartsWithoutAny() {
        m.alarm("BAR", "Fire");
        m.block("LANE", "YARD", "x", false, "Bob");
        m.loadVenue(VenueProfile.parse(VENUE), true);
        assertTrue(m.dangers().isEmpty());
        assertNull(m.findArea("BAR").danger);
        assertTrue(m.route("HALL", "EAST", false).found());
    }
}

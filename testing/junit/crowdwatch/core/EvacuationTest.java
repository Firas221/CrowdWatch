package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.UnitMessage;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Evacuations: starting and ending one, what the units are told, and the plan - the exit and route for every
 * public area, kept out of the zone, away from lifts, restricted areas and crowds, and spread over the exits when
 * their capacities are known.
 */
class EvacuationTest {
    // E1 - C - A - B - E2 in a line, with a side way D - R - E2 through a restricted plant room, an upper floor
    // with no link (the lift is added where a test needs it), and W, reached only through A
    static final String VENUE = """
        venue: Evac
        code: evac
        thresholds: 40 70 90
        exit: E1 E2
        area: E1 | East exit | OUT | EXIT | 1000
        area: E2 | West exit | OUT | EXIT | 1000
        area: A | Hall A | WEST | HALL | 1000
        area: B | Hall B | WEST | HALL | 1000
        area: C | Cafe | MID | HALL | 1000
        area: D | Deck | MID | HALL | 1000
        area: R | Plant room | MID | PLANT | 100 | restricted
        area: U | Upper | UP | HALL | 1000
        area: W | Wing | WING | HALL | 1000
        link: E1 C 3
        link: C A 2
        link: A B 2
        link: B E2 4
        link: C D 1
        link: D R 1
        link: R E2 1
        link: W A 1
        zone: Z1 | E1 E2 C D
        category: X | Other | LOW
        unit: U1 | One | A
        unit: U2 | Two | C
        unit: U3 | Three | D
        """;

    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;

    @BeforeEach
    void load() {
        m = load(VENUE);
    }

    CrowdMonitor load(String venue) {
        CrowdMonitor x = new CrowdMonitor(() -> time);
        x.loadVenue(VenueProfile.parse(venue), true);
        return x;
    }

    private String line(String area) {
        for (String l : m.evacuationPlan()) if (l.startsWith(area + " ") || l.startsWith(area + ":")) return l;
        return null;
    }

    private String[] row(LinkedList<String[]> rows, String area) {
        for (String[] r : rows) if (r[0].equals(area)) return r;
        return null;
    }

    private UnitMessage lastMessage(String unit) {
        return m.findUnit(unit).inbox.last();
    }

    private Alert lastAlert(AlertKind kind) {
        for (Alert a : m.alerts()) if (a.kind == kind) return a;
        return null;
    }

    // ------------------------------------------------------------------ starting

    @Test
    void anEvacuationStartsMarksTheZoneAndTellsTheUnitsOnDuty() {
        m.duty("U3", false);
        Result r = m.evacuate(" west ", "Ann");
        assertEquals("Evacuation of west started: 2 area(s), plan sent to 2 unit(s). " + Evacuation.WHERE, r.message);
        assertTrue(r.ok);
        assertEquals("west", m.evacuationZone());
        assertEquals("Ann", m.evacuationBy());
        assertEquals("Ann", m.officer());
        assertEquals(time, m.evacuationStarted());
        assertTrue(m.findArea("A").evacuating);
        assertTrue(m.findArea("B").evacuating);
        assertFalse(m.findArea("C").evacuating);
        assertEquals(
                "EVACUATION of west (2 area(s)) ordered by Ann. Plan sent to 2 unit(s). " + Evacuation.WHERE,
                lastAlert(AlertKind.EVACUATION).text);
        assertEquals("west", lastAlert(AlertKind.EVACUATION).ref);
    }

    @Test
    void aUnitInTheZoneGetsItsExitAndRouteAndOthersAreToldToKeepTheExitsClear() {
        m.duty("U3", false);
        int before = m.findUnit("U3").inbox.size();
        m.evacuate("WEST", "Ann");
        UnitMessage in = lastMessage("U1");
        assertEquals(MessageKind.EVACUATE, in.kind);
        assertEquals(
                "EVACUATE WEST: guide everyone from A to exit E1 via [A -> C -> E1] (5 min). Then report at E1.",
                in.text);
        assertEquals(
                "EVACUATION of WEST in progress: keep exits E1, E2 clear and do not enter the zone unless sent. Let nobody into A.",
                lastMessage("U2").text);
        assertEquals(before, m.findUnit("U3").inbox.size(), "an off-duty unit is not told");
    }

    @Test
    void anEvacuationNeedsExitsAZoneAndAnOfficer() {
        assertEquals("Choose the area or sector to evacuate.", m.evacuate("  ", "Ann").message);
        assertEquals("Choose the area or sector to evacuate.", m.evacuate(null, "Ann").message);
        assertEquals("No area, sector or fire zone called NOWHERE.", m.evacuate("NOWHERE", "Ann").message);
        assertEquals("Officer name is required.", m.evacuate("WEST", " ").message);
        assertNull(m.evacuationZone());
        assertFalse(m.findArea("A").evacuating, "nothing is marked when it is refused");
        CrowdMonitor noExits = load(VENUE.replace("exit: E1 E2\n", ""));
        assertEquals(
                "No exits are defined: add an 'exit:' line to the venue file.",
                noExits.evacuate("WEST", "Ann").message);
        CrowdMonitor none = new CrowdMonitor(() -> time);
        assertFalse(none.evacuate("WEST", "Ann").ok);
    }

    // the fire spreads: ending the first evacuation to start a bigger one told every unit to resume normal duties
    @Test
    void aRunningEvacuationIsExtendedToAnotherZone() {
        m.evacuate("WEST", "Ann");
        time = time.plusMinutes(3);
        Result r = m.evacuate("MID", "Bob");
        assertTrue(r.ok, r.message);
        assertTrue(r.message.startsWith("Evacuation extended to MID: 3 more area(s), new orders sent to "), r.message);
        assertEquals("WEST + MID", m.evacuationZone());
        assertEquals("Ann", m.evacuationBy(), "the evacuation began with Ann");
        assertEquals("[MID, Bob]", "[" + m.evacuationZones().get(1)[0] + ", " + m.evacuationZones().get(1)[1] + "]");
        for (String a : new String[] {"A", "B", "C"}) assertTrue(m.findArea(a).evacuating, a);
        assertTrue(lastAlert(AlertKind.EVACUATION).text.startsWith("EVACUATION EXTENDED to MID (3 more area(s)) by Bob: now WEST + MID."));
        assertEquals("zone", row(m.evacuationRows(null), "A")[4]);
        assertEquals("zone", row(m.evacuationRows(null), "C")[4]);
        for (String u : new String[] {"U1", "U2", "U3"})
            for (int k = 0; k < m.findUnit(u).inbox.size(); k++)
                assertFalse(m.findUnit(u).inbox.get(k).text.contains("Resume normal duties"), u);
    }

    @Test
    void onlyUnitsWhoseOrdersChangeAreToldAgain() {
        m.evacuate("WEST", "Ann");
        int before = m.findUnit("U1").inbox.size();
        Result r = m.evacuate("WEST", "Ann"); // the same zone again: the plan is worked out with the crowds of now
        assertEquals("Evacuation of WEST: plan worked out again, no unit's orders changed.", r.message);
        assertEquals(before, m.findUnit("U1").inbox.size());
        assertEquals(1, m.evacuationZones().size());
    }

    @Test
    void oneZoneCanEndWhileTheOtherGoesOn() {
        m.evacuate("WEST", "Ann");
        m.evacuate("MID", "Ann");
        assertEquals("NOWHERE is not being evacuated; WEST + MID is.", m.endEvacuation("Ann", "NOWHERE").message);
        Result r = m.endEvacuation("Bob", "west");
        assertEquals("Evacuation of WEST ended. The evacuation of MID goes on.", r.message);
        assertEquals("MID", m.evacuationZone());
        assertFalse(m.findArea("A").evacuating);
        assertTrue(m.findArea("C").evacuating);
        UnitMessage told = m.findUnit("U1").inbox.get(m.findUnit("U1").inbox.size() - 2);
        assertEquals("Evacuation of WEST ended by Bob, but the evacuation of MID GOES ON.", told.text);
        assertEquals(
                "EVACUATION of MID in progress: keep exits E1, E2 clear and do not enter the zone unless sent. Let nobody into C.",
                lastMessage("U1").text);
        assertEquals("Evacuation of MID ended.", m.endEvacuation("Bob", "MID").message);
        assertNull(m.evacuationZone());
        assertTrue(lastMessage("U1").text.endsWith("Resume normal duties."));
    }

    @Test
    void anAreaInBothZonesStaysEvacuatedUntilTheLastOneEnds() {
        m.evacuate("MID", "Ann");
        assertTrue(m.evacuate("Z1", "Ann").message.startsWith("Evacuation extended to Z1"));
        assertTrue(m.zoneAreas("MID").contains(m.findArea("D")) && m.zoneAreas("Z1").contains(m.findArea("D")));
        m.endEvacuation("Ann", "MID");
        assertTrue(m.findArea("D").evacuating);
        m.endEvacuation("Ann");
        assertFalse(m.findArea("D").evacuating);
    }

    @Test
    void aSingleAreaOrAFireZoneCanBeEvacuated() {
        assertEquals(
                "Evacuation of c started: 1 area(s), plan sent to 3 unit(s). " + Evacuation.WHERE, m.evacuate("c", "Ann").message);
        m.endEvacuation("Ann");
        assertTrue(m.evacuate("z1", "Ann").message.contains(": 4 area(s)"));
        assertTrue(m.findArea("E2").evacuating);
        assertTrue(m.findArea("D").evacuating);
    }

    // ------------------------------------------------------------------ ending

    @Test
    void endingClearsTheZoneAndTellsTheUnits() {
        m.evacuate("WEST", "Ann");
        m.duty("U3", false);
        int before = m.findUnit("U3").inbox.size();
        Result r = m.endEvacuation("Bob");
        assertEquals("Evacuation of WEST ended.", r.message);
        assertNull(m.evacuationZone());
        assertNull(m.evacuationBy());
        assertNull(m.evacuationStarted());
        assertTrue(m.evacuationPlan().isEmpty());
        assertFalse(m.findArea("A").evacuating);
        assertFalse(m.findArea("B").evacuating);
        assertEquals("Evacuation of WEST ended by Bob", lastAlert(AlertKind.EVACUATION).text);
        UnitMessage told = lastMessage("U2");
        assertEquals(MessageKind.BROADCAST, told.kind);
        assertEquals("Evacuation of WEST ENDED by Bob. Resume normal duties.", told.text);
        assertEquals(before, m.findUnit("U3").inbox.size());
    }

    @Test
    void endingNeedsAnEvacuationAndAnOfficer() {
        assertEquals("No evacuation is in progress.", m.endEvacuation("Ann").message);
        m.evacuate("WEST", "Ann");
        assertEquals("Officer name is required.", m.endEvacuation("").message);
        assertEquals("WEST", m.evacuationZone(), "still in progress");
        assertTrue(m.findArea("A").evacuating);
    }

    // ------------------------------------------------------------------ the plan

    @Test
    void everyPublicAreaGetsItsNearestExitAndExitsAreKeptClear() {
        m.evacuate("WEST", "Ann");
        assertEquals("A (zone) -> E1 via [A -> C -> E1] (5 min)", line("A"));
        assertEquals("B (zone) -> E2 via [B -> E2] (4 min)", line("B"));
        assertEquals("C -> E1 via [C -> E1] (3 min)", line("C"));
        assertEquals("E1 is an exit: keep it clear", line("E1"));
        assertEquals("E2 is an exit: keep it clear", line("E2"));
        assertNull(line("R"), "restricted areas are not in the plan");
        assertEquals(0, m.evacuationClearMinutes(), "not known without capacities");
        assertFalse(m.evacuationClearMinutesKnown());
    }

    @Test
    void theRouteNeverGoesThroughARestrictedArea() {
        m.evacuate("WEST", "Ann");
        assertEquals("D -> E1 via [D -> C -> E1] (4 min)", line("D"), "not through the plant room to E2");
    }

    @Test
    void anAreaWithNoWayOutNeedsStaff() {
        m.evacuate("WEST", "Ann");
        assertArrayEquals(
                new String[] {"W", "-", "no route to an exit: send staff", "-", "", "0", "-", ""},
                row(m.evacuationRows(null), "W"));
    }

    @Test
    void aLiftIsNeverUsed() {
        CrowdMonitor l = load(VENUE + "link: U C 1 lift\n");
        l.evacuate("WEST", "Ann");
        String u = null;
        for (String x : l.evacuationPlan()) if (x.startsWith("U:")) u = x;
        assertEquals("U: no route to an exit: send staff", u);
        assertFalse(l.route("U", "C", false, false).path.isEmpty(), "staff can still take it on a normal day");
    }

    @Test
    void peopleOutsideTheZoneAreNotSentThroughIt() {
        m.evacuate("WEST", "Ann");
        assertEquals("W: no route to an exit: send staff", line("W"), "its only way is through A");
        LinkedList<String[]> mid = new CrowdMonitor(() -> time).evacuationRows("MID");
        assertTrue(mid.isEmpty(), "no venue, no plan");
    }

    @Test
    void theZoneSendsTheOutsideCrowdToAnotherExit() {
        String[] a = row(m.evacuationRows("MID"), "A");
        assertArrayEquals(new String[] {"A", "E2", "[A -> B -> E2]", "6", "", "0", "6", ""}, a);
        String[] c = row(m.evacuationRows("MID"), "C");
        assertEquals("zone", c[4]);
        assertEquals("E1", c[1]);
    }

    @Test
    void peopleInsideTheZoneMayCrossItOnTheirWayOut() {
        m.evacuate("WEST", "Ann");
        m.endEvacuation("Ann");
        m.updateOccupancy("B", 900, Source.SENSOR); // B so crowded that A's way through it is slow
        String[] a = row(m.evacuationRows("A B C"), "A");
        assertNull(a, "an unknown zone gives no rows");
        a = row(m.evacuationRows("WEST"), "A");
        assertEquals("E1", a[1]);
    }

    @Test
    void aCrowdedAreaIsAvoided() {
        m.updateOccupancy("C", 750, Source.SENSOR); // HIGH: walking through it counts four times as long
        m.evacuate("WEST", "Ann");
        assertEquals("A (zone) -> E2 via [A -> B -> E2] (6 min)", line("A"));
    }

    // staff led people around it, while the loudspeakers named it as the nearest exit
    @Test
    void anExitThatIsEvacuatedItselfIsNamedToNobody() {
        m = load(VENUE + "signs: on\nzone: East side | E1 C D\nunit: U4 | Four | B\n");
        m.evacuate("East side", "Ann");
        assertEquals("E2", row(m.evacuationRows("East side"), "C")[1], "where staff lead them");
        assertTrue(m.pendingAnnouncements()[0].text.contains("by the nearest exit (E2)."), m.pendingAnnouncements()[0].text);
        assertTrue(lastMessage("U4").text.contains("keep exits E2 clear"), lastMessage("U4").text);
        m.evacuate("E2", "Ann"); // now both are in a zone, and people are led to them all the same
        assertTrue(lastMessage("U4").text.contains("keep exits E1, E2 clear"), lastMessage("U4").text);
        m.block("E1", null, "flooded", false, "Ann");
        assertTrue(lastMessage("U4").text.contains("keep exits E2 clear"), "never where it is dangerous: " + lastMessage("U4").text);
    }

    @Test
    void whenEveryExitIsInTheZoneTheyAreUsedAsALastResort() {
        m.evacuate("Z1", "Ann");
        assertEquals("C (zone) -> E1 via [C -> E1] (3 min)", line("C"));
        assertEquals("D (zone) -> E1 via [D -> C -> E1] (4 min)", line("D"));
        assertEquals("A: no route to an exit: send staff", line("A"), "outside: may not go in");
    }

    @Test
    void aPreviewLeavesNothingMarkedOrChanged() {
        LinkedList<String[]> rows = m.evacuationRows("WEST");
        assertEquals("zone", row(rows, "A")[4]);
        assertEquals("", row(rows, "C")[4]);
        assertFalse(m.findArea("A").evacuating);
        assertNull(m.evacuationZone());
        assertTrue(m.evacuationPlan().isEmpty());
        assertTrue(m.evacuationRows(null).isEmpty());
        assertTrue(m.evacuationRows("  ").isEmpty());
        assertTrue(m.evacuationRows("NOWHERE").isEmpty());
    }

    @Test
    void aPreviewDuringAnEvacuationShowsBothZonesAndKeepsTheLivePlan() {
        m.evacuate("WEST", "Ann");
        LinkedList<String> before = m.evacuationPlan();
        LinkedList<String[]> rows = m.evacuationRows("MID");
        assertEquals("zone", row(rows, "A")[4]);
        assertEquals("zone", row(rows, "C")[4], "as it would be if the zone were added");
        assertEquals("", row(m.evacuationRows(null), "C")[4], "as it is");
        assertEquals(before.toString(), m.evacuationPlan().toString());
        assertFalse(m.findArea("C").evacuating);
    }

    @Test
    void aPreviewWhileNothingIsEvacuatedPutsBackThePlanItHad() {
        CrowdMonitor c = load(CAPACITY);
        c.updateOccupancy("H", 600, Source.SENSOR);
        c.evacuate("MAIN", "Ann");
        int clear = c.evacuationClearMinutes();
        c.endEvacuation("Ann");
        c.evacuationRows("MAIN");
        assertEquals(clear, c.evacuationClearMinutes(), "the preview's numbers are not kept");
    }

    @Test
    void anEvacuationLoadedFromTheDatabaseIsMarkedAndPlannedAgain() {
        m.saved().officer("Ann", time, "WEST", "Bob", time.minusMinutes(5));
        assertEquals("WEST", m.evacuationZone());
        assertEquals("Bob", m.evacuationBy());
        assertEquals(time.minusMinutes(5), m.evacuationStarted());
        assertTrue(m.findArea("A").evacuating);
        assertFalse(m.findArea("C").evacuating);
        assertEquals("A (zone) -> E1 via [A -> C -> E1] (5 min)", line("A"));
        m.saved().officer("Ann", time, null, null, null);
        assertNull(m.evacuationZone());
        assertTrue(m.findArea("A").evacuating, "no evacuation saved: nothing is marked or cleared");
    }

    @Test
    void anotherSiteNotConnectedToTheZoneIsLeftOut() {
        CrowdMonitor two = load(VENUE.replace("exit: E1 E2", "exit: E1 E2 X1")
                + "area: X1 | Far exit | FAR | EXIT | 100\narea: X2 | Far hall | FAR | HALL | 100\nlink: X1 X2 1\n");
        two.evacuate("WEST", "Ann");
        LinkedList<String> plan = two.evacuationPlan();
        for (String l : plan) assertFalse(l.startsWith("X"), l);
        assertEquals(7, plan.size(), "the first site's areas but the restricted one, and U, which has no link");
    }

    // ------------------------------------------------------------------ with capacities

    // one hall with two exits that each let 100 people a minute out
    static final String CAPACITY = """
        venue: Cap
        code: cap
        thresholds: 40 70 90
        exit: E1 E2
        exitflow: E1 100
        exitflow: E2 100
        area: E1 | Exit one | OUT | EXIT | 100000
        area: E2 | Exit two | OUT | EXIT | 100000
        area: H | Hall | MAIN | HALL | 100000
        area: S | Side | SIDE | HALL | 100000
        link: H E1 2
        link: H E2 3
        link: S E2 1
        """;

    @Test
    void aBigCrowdIsSpreadOverTheExits() {
        CrowdMonitor c = load(CAPACITY);
        c.updateOccupancy("H", 12_000, Source.SENSOR); // three groups of 4,000
        c.evacuate("MAIN", "Ann");
        LinkedList<String> plan = c.evacuationPlan();
        LinkedList<String> h = new LinkedList<>();
        for (String l : plan) if (l.startsWith("H ")) h.addLast(l);
        assertEquals(2, h.size());
        assertEquals("H (zone) -> E1 via [H -> E1] (2 min, 8000 people out in about 82 min) - NO UNIT THERE", h.getFirst());
        assertEquals("H (zone) -> E2 via [H -> E2] (3 min, 4000 people out in about 43 min) - NO UNIT THERE", h.getLast());
        assertEquals(82, c.evacuationClearMinutes());
        assertTrue(c.evacuationClearMinutesKnown());
        assertEquals(100, c.exitFlow("e1"));
        assertEquals(0, c.exitFlow("H"));
    }

    @Test
    void theClearTimeIsForTheZoneOnly() {
        CrowdMonitor c = load(CAPACITY);
        c.updateOccupancy("H", 100, Source.SENSOR);
        c.updateOccupancy("S", 30_000, Source.SENSOR);
        c.evacuate("MAIN", "Ann");
        assertEquals(
                3,
                c.evacuationClearMinutes(),
                "2 min walk and one minute through E1; the side room's crowd does not count");
        String s = null;
        for (String l : c.evacuationPlan()) if (l.startsWith("S ")) s = l;
        assertNotNull(s);
        assertTrue(s.contains("people out in about"), s);
    }

    @Test
    void aSmallCrowdTakesTheExitWhereItIsOutSoonest() {
        CrowdMonitor c = load(CAPACITY);
        c.updateOccupancy("S", 2_000, Source.SENSOR); // S goes first (the bigger crowd) and loads E2 with 20 minutes
        c.updateOccupancy("H", 1_000, Source.SENSOR);
        c.evacuate("MAIN", "Ann");
        String h = null;
        for (String l : c.evacuationPlan()) if (l.startsWith("H ")) h = l;
        assertEquals("H (zone) -> E1 via [H -> E1] (2 min, 1000 people out in about 12 min) - NO UNIT THERE", h);
    }

    @Test
    void aNarrowLinkSlowsTheWayThroughIt() {
        CrowdMonitor c = load(CAPACITY.replace("link: H E2 3", "link: H E2 3 20"));
        c.updateOccupancy("H", 12_000, Source.SENSOR);
        c.evacuate("MAIN", "Ann");
        LinkedList<String> h = new LinkedList<>();
        for (String l : c.evacuationPlan()) if (l.startsWith("H ")) h.addLast(l);
        assertEquals("[H (zone) -> E1 via [H -> E1] (2 min, 12000 people out in about 122 min) - NO UNIT THERE]", h.toString());
        assertEquals(20, c.linkCapacity("H", "E2"));
        assertEquals(122, c.evacuationClearMinutes());
    }

    @Test
    void theWholeCrowdOfAQueueingAreaIsCountedEvenWhenTheExitIsTheSame() {
        CrowdMonitor c = load(CAPACITY.replace("link: H E2 3\n", ""));
        c.updateOccupancy("H", 20_000, Source.SENSOR); // four groups, all to E1: one row
        c.evacuate("MAIN", "Ann");
        LinkedList<String[]> rows = c.evacuationRows(null);
        assertArrayEquals(new String[] {"H", "E1", "[H -> E1]", "2", "zone", "20000", "202", "alone"}, row(rows, "H"));
    }

    @Test
    void anAreaWithNoWayOutStillCountsItsPeople() {
        CrowdMonitor c = load(CAPACITY + "area: L | Loft | LOFT | HALL | 100\nlink: L H 1 lift\n");
        c.updateOccupancy("L", 40, Source.SENSOR);
        c.evacuate("MAIN", "Ann");
        assertArrayEquals(
                new String[] {"L", "-", "no route to an exit: send staff", "-", "", "40", "-", ""},
                row(c.evacuationRows(null), "L"));
        assertTrue(c.isLift("H", "L"));
        assertFalse(c.isLift("H", "E1"));
    }
}

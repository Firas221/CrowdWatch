package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.Graph;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Walking routes: shortest, around staff-only areas, the evacuation zone and crowds; and the distance cache. */
class RoutingTest {
    // A -2- B -2- C, a shortcut A -1- R -1- C through a staff-only room, a long direct A -6- C, and an island
    static final String VENUE = """
        venue: Routes
        code: routes
        thresholds: 40 70 90
        exit: C
        area: A | Start | S | HALL | 100
        area: B | Middle | S | HALL | 100
        area: C | End | S | HALL | 100
        area: R | Staff room | S | OFFICE | 100 | restricted
        area: I | Island | S | HALL | 100
        link: A B 2
        link: B C 2
        link: A R 1
        link: R C 1
        link: A C 6
        """;

    CrowdMonitor m;

    @BeforeEach
    void load() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 16, 10, 0);
        m = new CrowdMonitor(() -> t);
        m.loadVenue(VenueProfile.parse(VENUE), true);
    }

    @Test
    void theShortestPublicRouteGoesAroundAStaffOnlyArea() {
        CrowdMonitor.Route r = m.route("A", "C", false);
        assertEquals("[A -> B -> C]", r.path.toString());
        assertEquals(4, r.cost);
        assertEquals(4, r.walk);
        assertTrue(r.found());
        assertEquals("A (0)", r.visitOrder.getFirst(), "settled first, at 0 minutes");
    }

    @Test
    void aStaffOnlyAreaCanBeTheDestination() {
        CrowdMonitor.Route r = m.route("A", "R", false);
        assertEquals("[A -> R]", r.path.toString());
        assertEquals(1, r.walk);
    }

    @Test
    void aCrowdedAreaCountsAsSlowerButTheWalkIsStillReal() {
        m.updateOccupancy("B", 75, Source.SENSOR); // HIGH: four times as slow
        CrowdMonitor.Route around = m.route("A", "C", true);
        assertEquals("[A -> C]", around.path.toString(), "6 minutes beats 2 x 4 + 2");
        assertEquals(6, around.cost);
        assertEquals(6, around.walk);
        CrowdMonitor.Route into = m.route("A", "B", true);
        assertEquals(8, into.cost);
        assertEquals(2, into.walk);
        assertEquals("[A -> B -> C]", m.route("A", "C", false).path.toString(), "not crowd-aware: shortest");
    }

    @Test
    void publicRoutesAvoidTheEvacuationZoneButResponderRoutesMayCrossIt() {
        assertTrue(m.evacuate("B", "Ann").ok);
        assertEquals("[A -> C]", m.route("A", "C", false).path.toString());
        assertEquals("[A -> B -> C]", m.route("A", "C", false, false).path.toString());
        assertEquals("[A -> B]", m.route("A", "B", false).path.toString(), "the zone itself can be the destination");
    }

    @Test
    void noRouteToAnIslandOrAnUnknownArea() {
        CrowdMonitor.Route island = m.route("A", "I", false);
        assertFalse(island.found());
        assertEquals(Graph.INF, island.walk);
        assertEquals(Graph.INF, island.cost);
        CrowdMonitor.Route unknown = m.route("A", "NOPE", false);
        assertFalse(unknown.found());
        assertEquals(Graph.INF, unknown.walk);
        assertEquals(Graph.INF, unknown.cost);
        assertTrue(unknown.visitOrder.isEmpty());
        assertFalse(m.route("NOPE", "A", false).found());
    }

    @Test
    void theCongestionFactorsAreOneTwoFourTen() {
        assertEquals(1, m.congestionFactor(CrowdLevel.LOW));
        assertEquals(2, m.congestionFactor(CrowdLevel.MODERATE));
        assertEquals(4, m.congestionFactor(CrowdLevel.HIGH));
        assertEquals(10, m.congestionFactor(CrowdLevel.CRITICAL));
    }

    @Test
    void distancesAreWorkedOutOnceUntilTheMapChanges() {
        int hits = m.cacheHits(), misses = m.cacheMisses();
        Graph.Paths p = m.distancesFrom("A");
        assertEquals(misses + 1, m.cacheMisses());
        assertSame(p, m.distancesFrom("A"));
        assertEquals(hits + 1, m.cacheHits());
        assertEquals(4, p.distanceTo("C"), "as on the route a unit is given: not through the staff-only area");
        assertEquals(m.route("A", "C", false).walk, p.distanceTo("C"));
        assertEquals(1, p.distanceTo("R"), "but a unit can be sent into it");
        assertTrue(m.connect("B", "I", 3));
        assertNotSame(p, m.distancesFrom("A"), "a new link: worked out again");
        assertEquals(5, m.distancesFrom("A").distanceTo("I"));
        Graph.Paths before = m.distancesFrom("A");
        m.addArea("J", "New", "S", "HALL", 10, false);
        assertNotSame(before, m.distancesFrom("A"), "a new area: worked out again");
    }

    @Test
    void aLinkIsRefusedForAnUnknownAreaATwinOrAZeroTime() {
        assertFalse(m.connect("A", "NOPE", 1));
        assertFalse(m.connect("A", "B", 1), "already linked");
        assertFalse(m.connect("A", "I", 0));
        assertTrue(m.connect("A", "I", 1));
    }

    @Test
    void peopleCanOnlyBeCountedMovingAlongALink() {
        m.updateOccupancy("A", 10, Source.SENSOR);
        assertTrue(m.movePeople("A", "B", 1, Source.SENSOR).ok);
        assertTrue(m.movePeople("B", "A", 1, Source.SENSOR).ok, "links go both ways");
        assertFalse(m.movePeople("A", "I", 1, Source.SENSOR).ok);
        assertFalse(m.movePeople("B", "R", 1, Source.SENSOR).ok);
    }
}

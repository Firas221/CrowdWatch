package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/**
 * Seeded WRONG test cases: every expectation here is deliberately false.
 * Run with testing/run-wrong-tests.sh. Every test must FAIL. A wrong test that passes means the test,
 * the code or the harness is not checking what we think (see W8, a real case found in this project).
 */
class WrongExpectationsTest {
    CrowdMonitor mall() {
        CrowdMonitor m = new CrowdMonitor(() -> LocalDateTime.of(2026, 12, 14, 10, 0));
        m.loadVenue(VenueProfile.parse(crowdwatch.core.CrowdMonitorTest.MALL), true);
        return m;
    }

    @Test void w1_60PercentIsHigh() { assertEquals(CrowdLevel.HIGH, mall().levelFor(60)); }            // really MODERATE (40/70/90)

    @Test void w2_dijkstraTakesTheDirectLink() {                                                       // really 3, via C
        Graph g = new Graph(); for (String s : new String[] {"A", "B", "C"}) g.addNode(s);
        g.connect("A", "B", 4); g.connect("A", "C", 1); g.connect("C", "B", 2);
        assertEquals(4, g.shortestPaths("A").distanceTo("B"));
    }

    @Test void w3_avlIsAsTallAsAList() {                                                                // really 2
        AVLTree<Integer, Integer> t = new AVLTree<>(); t.insert(1, 1); t.insert(2, 2); t.insert(3, 3);
        assertEquals(3, t.height());
    }

    @Test void w4_negativeCountAccepted() { assertTrue(mall().updateOccupancy("FOOD", -10, Source.SENSOR).ok); }   // refused

    @Test void w5_farUnitIsSent() {                                                                     // really G1
        CrowdMonitor m = mall(); m.reportIncident("LOST", "FOOD", "Girl, 5", "", "");
        assertEquals("G2", m.findIncident(m.nextIncidentId() - 1).unitId);
    }

    @Test void w6_expectsAnExceptionThatNeverComes() {                                                  // search returns null
        assertThrows(RuntimeException.class, () -> new AVLTree<String, Integer>().search("missing"));
    }

    @Test void w7_timeoutTooShort() {                                                                   // 200 ms of work, 1 ms allowed
        assertTimeoutPreemptively(java.time.Duration.ofMillis(1), () -> Thread.sleep(200));
    }

    // W8 is the real wrong test found in this project, as first written: it expected a refusal for the
    // thresholds but the venue had no area, so it was refused for that instead and PASSED on buggy code.
    // Made strict (the reason must be the thresholds), it fails on the old code and passes on the fixed code.
    @Test void w8_falsePassFromTheProject_strictVersionOnFixedCodeExpectsTheOldBehaviour() {
        assertDoesNotThrow(() -> VenueProfile.parse("venue: X\ncode: x\narea: A | Hall | S | HALL | 100\nthresholds: 90 50 10\n"));
    }
}

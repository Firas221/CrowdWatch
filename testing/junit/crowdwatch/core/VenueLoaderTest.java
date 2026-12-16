package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Loading a venue: what is built from it, and each mistake that stops the load with a message naming the line. */
class VenueLoaderTest {
    static final String BASE = """
        venue: Loader
        code: loader
        area: A | Area A | Ground | HALL | 100
        area: B | Area B | Ground | HALL | 100
        area: C | Area C | Upper | HALL | 100
        category: MED | Medical | CRITICAL | first-aid
        """;

    private static CrowdMonitor load(String extra) {
        CrowdMonitor m = new CrowdMonitor(() -> LocalDateTime.of(2026, 12, 16, 10, 0));
        m.loadVenue(VenueProfile.parse(BASE + extra), false);
        return m;
    }

    private static String refused(String extra) {
        return assertThrows(IllegalArgumentException.class, () -> load(extra)).getMessage();
    }

    @Test
    void aLowerCasePriorityLoadsOnAComputerSetToTurkish() {
        // in Turkish, "critical".toUpperCase() gives "CRİTİCAL" (dotted capital I), which is no priority
        java.util.Locale before = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
        try {
            CrowdMonitor m = load("category: FIRE | Fire | critical | fire\ncategory: LIFT | Lift | high | tech\n");
            assertEquals(crowdwatch.model.Enums.Priority.CRITICAL, m.findCategory("FIRE").priority);
            assertEquals(crowdwatch.model.Enums.Priority.HIGH, m.findCategory("LIFT").priority);
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    @Test
    void aLinkWithPeoplePerMinuteAndALiftIsKept() {
        CrowdMonitor m = load("link: A B 2 60 lift\nlink: B C 3 stairs\n");
        assertEquals(60, m.linkCapacity("A", "B"));
        assertTrue(m.isLift("B", "A"));
        assertFalse(m.isLift("B", "C"));
        assertEquals(0, m.linkCapacity("B", "C"), "stairs: no limit");
    }

    @Test
    void anAutoLinkTakesItsMinutesFromTheDrawing() {
        // centres 0,0 and 300,400: 500 units at 0.5 m = 250 m
        CrowdMonitor m = load("scale: 0.5\npos: A 0 0 0 0\npos: B 300 400 0 0\nlink: A B auto\n");
        int expected = (int) Math.ceil(250 / VenueProfile.WALK_METRES_PER_MINUTE);
        assertEquals(expected, m.distancesFrom("A").distanceTo("B"));
    }

    @Test
    void anAutoLinkIsAtLeastOneMinute() {
        // two areas drawn at the same place are still a minute apart
        CrowdMonitor m = load("scale: 1\npos: A 0 0 10 10\npos: B 0 0 10 10\nlink: A B auto\n");
        assertEquals(1, m.distancesFrom("A").distanceTo("B"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {
        "link: A B auto;                      add a 'scale:' line",
        "scale: 1\\nlink: A B auto;           both areas need a 'pos:' line",
        "link: A NOWHERE 2;                   cannot link A and NOWHERE",
        "link: A B 2 escalator;               unknown option 'escalator'",
        "exitflow: A 50;                      A is not on the exit: line",
        "exit: NOWHERE;                       exit: unknown area NOWHERE",
        "meeting: A NOWHERE;                  meeting: unknown area NOWHERE",
        "zone: North | A NOWHERE;             zone North: unknown area NOWHERE",
        "event: 18:00 | 30 | NOWHERE | Show;  event: no area or sector called NOWHERE",
        "size: NOWHERE 100;                   size: unknown area NOWHERE",
        "pos: NOWHERE 0 0 10 10;              pos: unknown area NOWHERE",
        "auto: FIRE HIGH;                     auto: category FIRE is not defined"
    })
    void aMistakeStopsTheLoadAndSaysWhatIsWrong(String extra, String message) {
        String got = refused(extra.replace("\\n", "\n") + "\n");
        assertTrue(got.contains(message), got);
    }

    @Test
    void anExitWithItsFlowIsKept() {
        CrowdMonitor m = load("exit: A\nexitflow: A 80\n");
        assertEquals(80, m.exitFlow("A"));
    }

    @Test
    void anEventMayNameASector() {
        assertDoesNotThrow(() -> load("event: 18:00 | 30 | Upper | Show\n"));
    }

    @Test
    void aCategoryWithoutALabelUsesItsCode() {
        CrowdMonitor m = load("category: LOST |  | HIGH\n");
        assertNotNull(m.findCategory("LOST"));
    }
}

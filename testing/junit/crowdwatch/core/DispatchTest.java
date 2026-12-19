package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** Which unit an incident goes to: the nearest, and the caller's language only between equally near units. */
class DispatchTest {
    static final String VENUE = """
        venue: Dispatch test
        code: dispatch
        area: HALL | Hall | Ground | HALL | 500
        area: NEAR1 | Near one | Ground | HALL | 500
        area: NEAR2 | Near two | Ground | HALL | 500
        area: FAR | Far | Ground | HALL | 500
        link: HALL NEAR1 1
        link: HALL NEAR2 1
        link: HALL FAR 2
        category: MED | Medical | CRITICAL | first-aid
        """;

    private static CrowdMonitor monitor(String units) {
        LocalDateTime t = LocalDateTime.of(2026, 12, 15, 10, 0);
        CrowdMonitor m = new CrowdMonitor(() -> t);
        m.loadVenue(VenueProfile.parse(VENUE + units), true);
        return m;
    }

    private static String assigned(CrowdMonitor m, String language) {
        Result r = m.reportIncident("MED", "HALL", "fell", "", language);
        assertTrue(r.ok, r.message);
        return m.findIncident(m.nextIncidentId() - 1).unitId;
    }

    @Test
    void aNearerUnitWinsEvenWithoutTheLanguage() {
        CrowdMonitor m = monitor("""
            unit: N1 | Near medic | NEAR1 | first-aid
            unit: F1 | Far medic | FAR | first-aid, French
            """);
        assertEquals("N1", assigned(m, "French"), "one minute nearer beats speaking the language");
    }

    @Test
    void theLanguageDecidesBetweenEquallyNearUnits() {
        CrowdMonitor m = monitor("""
            unit: N1 | Near medic | NEAR1 | first-aid
            unit: N2 | Near medic who speaks French | NEAR2 | first-aid, French
            """);
        assertEquals("N2", assigned(m, "French"));
    }

    @Test
    void withNoLanguageTheFirstOfEquallyNearUnitsIsUsed() {
        CrowdMonitor m = monitor("""
            unit: N2 | Near medic who speaks French | NEAR2 | first-aid, French
            unit: N1 | Near medic | NEAR1 | first-aid
            """);
        assertEquals("N1", assigned(m, null), "units are tried in ID order");
    }

    @Test
    void anIncidentWaitsWhenNoUnitHasTheSkillAndIsServedWhenOneIsFree() {
        CrowdMonitor m = monitor("""
            unit: N1 | Near medic | NEAR1 | first-aid
            """);
        assertEquals("N1", assigned(m, null));
        assertNull(assigned(m, null), "the only medic is busy: the second waits");
        assertEquals(1, m.waitingCount());
        int first = m.nextIncidentId() - 2;
        assertTrue(m.resolve(first, "done").ok);
        assertEquals(0, m.waitingCount(), "the freed medic takes the waiting incident");
        assertEquals("N1", m.findIncident(first + 1).unitId);
    }
}

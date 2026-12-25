package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Alert;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/**
 * The automatic checks run one after the other every 15 seconds. A mistake in one of them ended the round, every time, and
 * with it everything that comes after it, without a word to the control room.
 */
class FailingRuleTest {
    LocalDateTime time = LocalDateTime.of(2026, 12, 16, 10, 0);

    private static int count(CrowdMonitor m, String text) {
        int n = 0;
        for (Alert a : m.alerts()) if (a.text.contains(text)) n++;
        return n;
    }

    @Test
    void aFailingCheckStopsOnlyItselfAndIsReported() {
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.parse("venue: V\nexit: OUT\nthresholds: 40 70 90\narea: HALL | Hall | S | HALL | 100\n"
                + "area: OUT | Out | S | EXIT | 100\nlink: HALL OUT 1\ncategory: X | Other | LOW\nunit: U1 | One | OUT\npropose: 2\n"), true);
        m.venue().events.addLast(new String[] {"not a time", "60", "S", "Concert"});
        for (int k = 0; k < 6; k++) {
            m.updateOccupancy("HALL", 91 + k, Source.SENSOR);
            m.tick();
            time = time.plusMinutes(1);
        }
        assertEquals(1, count(m, "The automatic check of scheduled peaks FAILED ("), "said once in ten minutes");
        assertNotNull(m.proposal(), "the check after it still runs");
        assertTrue(count(m, "check in") + count(m, "checked in") > 0, "and so does the officer's check-in");
        time = time.plusMinutes(10);
        m.tick();
        assertEquals(2, count(m, "The automatic check of scheduled peaks FAILED ("));
        for (Alert a : m.alerts()) if (a.text.contains("FAILED")) assertEquals(AlertKind.SYSTEM, a.kind);
    }

    @Test
    void theTimeOfTheLastRoundIsKnownWhileTheWatchdogRuns() {
        CrowdMonitor m = new CrowdMonitor(() -> time);
        m.loadVenue(VenueProfile.builtIn("airport"), true);
        m.tick();
        assertEquals(-1, m.secondsSinceTick());
        Watchdog w = new Watchdog(m);
        w.start();
        assertEquals(0, m.secondsSinceTick());
        w.stop();
        assertEquals(-1, m.secondsSinceTick());
    }
}

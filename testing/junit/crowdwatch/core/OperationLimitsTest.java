package crowdwatch.core;

import static org.junit.jupiter.api.Assertions.*;

import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The single-operation speed limits of {@code testing/perf/README.md}, checked on every build. Each operation of the
 * JMH benchmark {@code testing/perf/.../MonitorBench.java} is warmed up, then timed many times; the mean must stay
 * within its limit. JMH stays the tool for exact numbers; this catches an operation that becomes many times slower.
 */
class OperationLimitsTest {
    LocalDateTime now = LocalDateTime.of(2026, 12, 16, 10, 0);
    CrowdMonitor m;
    String[] areas;
    String from, to, category, zone;
    int k;

    private void load(String venue) {
        m = new CrowdMonitor(() -> now);
        if (venue.equals("airport")) {
            m.loadVenue(VenueProfile.builtIn("airport"), false);
            category = "MEDICAL";
            from = "CURB-1";
            to = "GATE-A";
            zone = "Landside T1";
        } else {
            m.loadVenue(VenueProfile.parse(grid(20, 40)), false);
            category = "MED";
            from = "A0_0";
            to = "A19_19";
            zone = "Z";
        }
        m.setAutomation(true);
        areas = new String[m.areaTree().size()];
        int i0 = 0;
        for (String a : m.areaTree().keysInOrder()) areas[i0++] = a;
        for (int i = 0; i < areas.length; i += 3) m.updateOccupancy(areas[i], 70 + i % 30, Source.SENSOR);
    }

    /** A venue of n x n areas in one zone, each linked to its right and lower neighbours, with u medics. */
    static String grid(int n, int u) {
        StringBuilder sb = new StringBuilder("venue: Grid\ncode: grid\nthresholds: 60 80 95\n");
        sb.append("exit: A0_0 A0_")
                .append(n - 1)
                .append(" A")
                .append(n - 1)
                .append("_0 A")
                .append(n - 1)
                .append('_')
                .append(n - 1)
                .append('\n');
        for (int r = 0; r < n; r++)
            for (int c = 0; c < n; c++)
                sb.append("area: A")
                        .append(r)
                        .append('_')
                        .append(c)
                        .append(" | Area ")
                        .append(r)
                        .append(' ')
                        .append(c)
                        .append(" | Z | ")
                        .append(r == 0 && c == 0 ? "ENTRANCE" : "HALL")
                        .append(" | 100\n");
        for (int r = 0; r < n; r++)
            for (int c = 0; c < n; c++) {
                if (c + 1 < n)
                    sb.append("link: A")
                            .append(r)
                            .append('_')
                            .append(c)
                            .append(" A")
                            .append(r)
                            .append('_')
                            .append(c + 1)
                            .append(" 1\n");
                if (r + 1 < n)
                    sb.append("link: A")
                            .append(r)
                            .append('_')
                            .append(c)
                            .append(" A")
                            .append(r + 1)
                            .append('_')
                            .append(c)
                            .append(" 1\n");
            }
        sb.append("category: MED | Medical | CRITICAL | first-aid\n");
        for (int i = 0; i < u; i++)
            sb.append("unit: M")
                    .append(i)
                    .append(" | Medic ")
                    .append(i)
                    .append(" | A")
                    .append((i * 7) % n)
                    .append('_')
                    .append((i * 13) % n)
                    .append(" | first-aid\n");
        return sb.toString();
    }

    /** @return the mean time of one call in microseconds, after a warm-up of about a second */
    static double meanMicros(Supplier<Object> op) {
        Object sink = null;
        long warm = System.nanoTime() + 1_000_000_000L;
        int n = 0;
        while (System.nanoTime() < warm) {
            sink = op.get();
            n++;
        }
        int runs = Math.max(5, Math.min(n, 20_000));
        long t0 = System.nanoTime();
        for (int i = 0; i < runs; i++) sink = op.get();
        double mean = (System.nanoTime() - t0) / 1000.0 / runs;
        assertNotNull(sink);
        return mean;
    }

    private void within(String what, double micros, double limitMicros) {
        System.out.printf("%s: %.1f µs (limit %.0f µs)%n", what, micros, limitMicros);
        assertTrue(micros <= limitMicros, what + " took " + micros + " µs on average; the limit is " + limitMicros);
    }

    @ParameterizedTest
    @ValueSource(strings = {"airport", "grid400"})
    void eachHotOperationStaysWithinItsLimit(String venue) {
        load(venue);
        within(
                venue + " sensorCount",
                meanMicros(() -> {
                    k++;
                    return m.updateOccupancy(areas[k % areas.length], 40 + k % 50, Source.SENSOR);
                }),
                50);
        within(
                venue + " incidentReportedAndResolved",
                meanMicros(() -> {
                    k++;
                    Result r = m.reportIncident(category, areas[k % areas.length], "bench", "", null);
                    int id = Integer.parseInt(r.message.replaceAll("^I(\\d+).*$", "$1"));
                    return m.resolve(id, "done");
                }),
                1_000);
        load(venue); // each operation on a fresh venue, as JMH does
        within(venue + " crowdAwareRoute", meanMicros(() -> m.route(from, to, true)), 5_000);
        within(
                venue + " minuteOfAutomation",
                meanMicros(() -> {
                    now = now.plusMinutes(1);
                    return m.tick();
                }),
                10_000);
        load(venue); // each operation on a fresh venue, as JMH does
        within(venue + " evacuationPlan", meanMicros(() -> m.evacuationRows(zone)), 250_000);
    }

    /**
     * Resolved incidents stay in memory for a day before they are archived, and the minute's automation looks at
     * every incident. A very busy day (5,000 incidents, about one every 17 s) must still leave it well within its
     * limit.
     */
    @ParameterizedTest
    @ValueSource(ints = {5_000, 20_000})
    void aBusyDaysIncidentsKeepTheMinutesAutomationWithinItsLimit(int incidents) {
        load("airport");
        for (int i = 0; i < incidents; i++) {
            Result r = m.reportIncident(category, areas[i % areas.length], "busy day", "", null);
            m.resolve(Integer.parseInt(r.message.replaceAll("^I(\\d+).*$", "$1")), "done");
        }
        within(
                incidents + " incidents: minuteOfAutomation",
                meanMicros(() -> {
                    now = now.plusSeconds(15);
                    return m.tick();
                }),
                10_000);
    }
}

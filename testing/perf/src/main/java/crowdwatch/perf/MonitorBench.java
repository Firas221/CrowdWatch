package crowdwatch.perf;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.core.VenueProfile;
import crowdwatch.model.Enums.Source;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

/**
 * The operations a busy venue repeats most: a sensor count (every few seconds per area), an
 * incident reported and dispatched (the nearest free unit with the skill, by route), a route that
 * avoids crowds, the minute's automation, and an evacuation plan. Each on the built-in airport (16
 * areas) and on a generated venue of 400 areas in a 20 x 20 grid with 40 units, larger than any
 * built-in venue, to show how the work grows.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class MonitorBench {
    @Param({"airport", "grid400"})
    public String venue;

    CrowdMonitor m;
    LocalDateTime now = LocalDateTime.of(2026, 12, 16, 10, 0);
    String[] areas;
    String from, to, category, zone;
    int k;

    @Setup(Level.Trial)
    public void load() {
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
        // a crowd so that routes and plans have something to avoid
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

    @Benchmark
    public Result sensorCount() {
        k++;
        return m.updateOccupancy(areas[k % areas.length], 40 + k % 50, Source.SENSOR);
    }

    @Benchmark
    public void incidentReportedAndResolved(Blackhole bh) {
        k++;
        Result r = m.reportIncident(category, areas[k % areas.length], "bench", "", null);
        bh.consume(r);
        int id = Integer.parseInt(r.message.replaceAll("^I(\\d+).*$", "$1"));
        bh.consume(m.resolve(id, "done"));
    }

    @Benchmark
    public CrowdMonitor.Route crowdAwareRoute() {
        return m.route(from, to, true);
    }

    @Benchmark
    public String minuteOfAutomation() {
        now = now.plusMinutes(1);
        return m.tick();
    }

    @Benchmark
    public Object evacuationPlan() {
        return m.evacuationRows(zone);
    }
}

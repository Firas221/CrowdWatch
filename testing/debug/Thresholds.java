import crowdwatch.core.*;
import crowdwatch.model.Enums.Source;
public class Thresholds {
    public static void main(String[] a) {
        CrowdMonitor m = new CrowdMonitor(() -> java.time.LocalDateTime.of(2026, 12, 14, 10, 0));
        m.loadVenue(VenueProfile.parse("venue: T\ncode: t\nthresholds: 90 50 10\narea: A | Hall | S | HALL | 100\n"), false);
        for (int p : new int[] {5, 20, 60, 95}) System.out.println(p + "% -> " + m.levelFor(p));
        System.out.println(m.updateOccupancy("A", 20, Source.SENSOR));
        System.out.println("links: " + m.map().edgeCount());
    }
}

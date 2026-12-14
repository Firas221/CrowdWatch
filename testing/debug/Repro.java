import crowdwatch.core.VenueProfile;
public class Repro {
    public static void main(String[] a) {
        String base = "venue: T\ncode: t\narea: A | Hall | S | HALL | 100\n";
        String[] bad = { "thresholds: 50 abc 90", "thresholds: 50 999999999999 90", "size: A abc", "event: 12:99 | 60 | A | Peak",
                         "shift: Day 07:00 25:00", "reinforce: 2 x", "pos: A 1 x", "link: A A 0", "thresholds: 90 50 10" };
        for (String line : bad) {
            try { VenueProfile.parse(base + line + "\n"); System.out.printf("%-34s accepted%n", line); }
            catch (Exception e) { System.out.printf("%-34s %s: %s%n", line, e.getClass().getSimpleName(), e.getMessage()); }
        }
    }
}

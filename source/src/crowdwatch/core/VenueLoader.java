package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.Priority;
import java.util.Locale;

/**
 * Builds a venue into an emptied monitor: areas with their sizes, walking links (minutes worked out from the drawing
 * where a link says {@code auto}) with their capacity, exits' flow and incident categories, and checks that exits,
 * meeting points, fire zones and events name areas of the venue. A mistake in the file stops the load with an
 * {@link IllegalArgumentException} that names the line. Called by {@link CrowdMonitor#loadVenue} under its lock.
 */
final class VenueLoader {
    private final CrowdMonitor m;
    private final CrowdLevels levels;
    private final AVLTree<String, int[]> linkInfo;
    private final AVLTree<String, Integer> exitFlow;

    VenueLoader(
            CrowdMonitor m, CrowdLevels levels, AVLTree<String, int[]> linkInfo, AVLTree<String, Integer> exitFlow) {
        this.m = m;
        this.levels = levels;
        this.linkInfo = linkInfo;
        this.exitFlow = exitFlow;
    }

    /** Loads the venue's areas, links and categories and checks the names it uses. */
    void load(VenueProfile p) {
        loadAreas(p);
        loadLinks(p);
        loadCategories(p);
        checkAreaNames(p);
    }

    /** The venue's areas, density thresholds and floor sizes; drawing positions must name areas. */
    private void loadAreas(VenueProfile p) {
        for (String[] a : p.areas) {
            boolean restricted = a.length > 5 && a[5].equalsIgnoreCase("restricted");
            m.addArea(a[0], a[1], a[2], a[3], Integer.parseInt(a[4]), restricted);
        }
        levels.setDensity(p.density);
        for (String[] sz : p.sizes) {
            Area a = m.findArea(sz[0]);
            if (a == null) throw new IllegalArgumentException("size: unknown area " + sz[0]);
            a.sizeM2 = Double.parseDouble(sz[1]);
        }
        for (String[] pos : p.positions)
            if (m.findArea(pos[0]) == null) throw new IllegalArgumentException("pos: unknown area " + pos[0]);
    }

    /** Walking links between areas (with people per minute, stairs or lift) and the exits' flow. */
    private void loadLinks(VenueProfile p) {
        linkInfo.clear();
        exitFlow.clear();
        for (String[] l : p.links) {
            int minutes = l[2].equalsIgnoreCase("auto") ? autoMinutes(p, l[0], l[1]) : Integer.parseInt(l[2]);
            if (!m.connect(l[0], l[1], minutes))
                throw new IllegalArgumentException("link: cannot link " + l[0] + " and " + l[1]);
            int capacity = 0, lift = 0;
            for (int k = 3; k < l.length; k++) {
                if (l[k].equalsIgnoreCase("lift")) lift = 1;
                else if (l[k].matches("\\d+")) capacity = Integer.parseInt(l[k]);
                else if (!l[k].equalsIgnoreCase("stairs") && !l[k].isEmpty())
                    throw new IllegalArgumentException("link " + l[0] + " " + l[1] + ": unknown option '" + l[k]
                            + "' (people per minute, stairs or lift)");
            }
            if (capacity > 0 || lift > 0) linkInfo.insert(CrowdMonitor.linkKey(l[0], l[1]), new int[] {capacity, lift});
        }
        for (String[] f : p.exitFlows) {
            if (!p.exits.contains(f[0]))
                throw new IllegalArgumentException("exitflow: " + f[0] + " is not on the exit: line");
            exitFlow.insert(f[0], Integer.parseInt(f[1]));
        }
    }

    /** Incident categories; the automatic-dispatch category must be one of them. */
    private void loadCategories(VenueProfile p) {
        for (String[] c : p.categories) {
            m.addCategory(
                    c[0],
                    c.length > 1 ? c[1] : c[0],
                    Priority.valueOf(c[2].toUpperCase(Locale.ROOT)),
                    c.length > 3 ? c[3] : null,
                    c.length > 4 && c[4].equalsIgnoreCase("personal"));
        }
        if (p.autoCategory != null && m.categoryTree().search(p.autoCategory) == null)
            throw new IllegalArgumentException(
                    "auto: category " + p.autoCategory + " is not defined in the venue file");
    }

    /** Exits, meeting points, fire zones and events must name areas (or sectors) of the venue. */
    private void checkAreaNames(VenueProfile p) {
        for (String e : p.exits)
            if (m.findArea(e) == null) throw new IllegalArgumentException("exit: unknown area " + e);
        if (p.meetingPoint != null)
            for (String mp : p.meetingPoint.split("\\s+"))
                if (m.findArea(mp) == null) throw new IllegalArgumentException("meeting: unknown area " + mp);
        for (String[] z : p.fireZones)
            for (int k = 1; k < z.length; k++)
                if (m.findArea(z[k]) == null)
                    throw new IllegalArgumentException("zone " + z[0] + ": unknown area " + z[k]);
        for (String[] ev : p.events)
            if (m.zoneAreas(ev[2]).isEmpty())
                throw new IllegalArgumentException("event: no area or sector called " + ev[2]);
    }

    /**
     * Walking minutes between two areas worked out from the drawing: the straight distance between the
     * centres of their positions, times the venue's scale, at {@link VenueProfile#WALK_METRES_PER_MINUTE}
     * (rounded up, at least 1 minute).
     */
    private static int autoMinutes(VenueProfile p, String a, String b) {
        if (p.scale <= 0)
            throw new IllegalArgumentException(
                    "link " + a + " " + b + " auto: add a 'scale:' line (metres per map unit)");
        double[] ca = centre(p, a), cb = centre(p, b);
        if (ca == null || cb == null)
            throw new IllegalArgumentException("link " + a + " " + b + " auto: both areas need a 'pos:' line");
        double metres = Math.hypot(ca[0] - cb[0], ca[1] - cb[1]) * p.scale;
        return Math.max(1, (int) Math.ceil(metres / VenueProfile.WALK_METRES_PER_MINUTE));
    }

    /** @return the centre of an area's position on the drawing, or null */
    private static double[] centre(VenueProfile p, String id) {
        for (String[] pos : p.positions)
            if (pos[0].equalsIgnoreCase(id))
                return new double[] {
                    Double.parseDouble(pos[1]) + Double.parseDouble(pos[3]) / 2,
                    Double.parseDouble(pos[2]) + Double.parseDouble(pos[4]) / 2
                };
        return null;
    }
}

package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.model.Enums.Priority;
import java.net.URI;
import java.util.Locale;

/**
 * Finds what is wrong in a venue file although every line of it can be read: a unit in an area that is not there, an ID
 * used twice, a capacity of 0. The program would go on with it, only without that unit, or without a crowd alert for that
 * area, and nobody would know.
 * <p>
 * It is used for files and for the venue editor. A venue that was saved before is loaded as it is.
 */
final class VenueCheck {
    /** Longest IDs the database keeps. A longer one would be cut: not found again after a restart, or there twice. */
    private static final int ID = 40, UNIT_ID = 20;

    private interface Line {
        void read(String keyword, String value, int number);
    }

    private final VenueProfile p;
    // ID -> the line it is in, counted from 0
    private final AVLTree<String, Integer> areas = new AVLTree<>(), units = new AVLTree<>(), categories = new AVLTree<>(),
            links = new AVLTree<>();

    private VenueCheck(VenueProfile p) {
        this.p = p;
    }

    /** @throws IllegalArgumentException naming the line of the first mistake */
    static void check(VenueProfile p) {
        VenueCheck c = new VenueCheck(p);
        // the areas and categories first: other lines may name one that comes later in the file
        c.lines((keyword, value, i) -> {
            if (keyword.equals("area")) c.area(VenueProfile.fields(value, "\\|"), i);
            else if (keyword.equals("category")) c.category(VenueProfile.fields(value, "\\|"), i);
        });
        c.lines(c::other);
    }

    private void lines(Line to) {
        String[] all = p.text.split("\\r?\\n");
        for (int i = 0; i < all.length; i++) {
            String line = all[i].trim();
            int colon = line.indexOf(':');
            if (colon > 0 && !line.startsWith("#"))
                to.read(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim(), i);
        }
    }

    private void other(String keyword, String value, int i) {
        String[] f = VenueProfile.fields(value, "\\s+");
        switch (keyword) {
            case "code" -> length("the venue's code", value, ID, i);
            case "link" -> link(f, i);
            case "unit" -> unit(VenueProfile.fields(value, "\\|"), i);
            case "occupancy" -> {
                known(f[0], i);
                if (whole(f[1], i) < 0) throw bad(i, "a count cannot be negative");
            }
            case "exit", "outdoor", "meeting" -> {
                for (String a : f) if (!a.isEmpty()) known(a, i);
            }
            case "camera", "size", "pos", "shape" -> known(f[0], i);
            case "exitflow" -> {
                known(f[0], i);
                if (!p.exits.contains(up(f[0]))) throw bad(i, up(f[0]) + " is not on the exit: line");
            }
            case "zone" -> {
                for (String a : VenueProfile.fields(VenueProfile.fields(value, "\\|")[1], "\\s+")) known(a, i);
            }
            case "event" -> place(VenueProfile.fields(value, "\\|")[2], i);
            case "auto" -> {
                if (categories.search(up(f[0])) == null) throw bad(i, "the category " + up(f[0]) + " is not defined");
            }
            case "eventoffset" -> {
                if (p.eventOffset >= p.thresholds[0])
                    throw bad(i, "eventoffset must be smaller than the lowest threshold (" + p.thresholds[0] + ")");
            }
            case "gateway" -> address("gateway", value, i);
            case "notify" -> address("notify", f[0], i);
            case "feed" -> feed(f, i);
            default -> {}
        }
    }

    private void area(String[] f, int i) {
        if (f[0].isEmpty() || f[1].isEmpty()) throw bad(i, "an area needs an ID and a name");
        length("an area's ID", f[0], ID, i);
        once("the area ID " + up(f[0]) + " is used twice", areas, up(f[0]), i);
        if (whole(f[4], i) < 1) throw bad(i, "the capacity of an area must be at least 1");
        flag(f, 5, "restricted", i);
    }

    private void category(String[] f, int i) {
        if (f[0].isEmpty() || f[1].isEmpty()) throw bad(i, "a category needs a code and a name");
        length("a category's code", f[0], ID, i);
        once("the category code " + up(f[0]) + " is used twice", categories, up(f[0]), i);
        try {
            Priority.valueOf(up(f[2]));
        } catch (IllegalArgumentException e) {
            throw bad(i, "the priority must be CRITICAL, HIGH, NORMAL or LOW, not '" + f[2] + "'");
        }
        if (f.length > 3) length("a skill", f[3], ID, i);
        flag(f, 4, "personal", i);
    }

    private void unit(String[] f, int i) {
        if (f[0].isEmpty() || f[1].isEmpty()) throw bad(i, "a unit needs an ID and a name");
        length("a unit's ID", f[0], UNIT_ID, i);
        once("the unit ID " + up(f[0]) + " is used twice", units, up(f[0]), i);
        known(f[2], i);
        if (f.length > 3) for (String skill : f[3].split(",")) length("a skill", skill.trim(), ID, i);
        if (f.length > 4 && !f[4].isEmpty() && !f[4].matches("([01]?\\d|2[0-3]):[0-5]\\d\\s*-\\s*([01]?\\d|2[0-3]):[0-5]\\d"))
            throw bad(i, "working hours must be HH:MM-HH:MM, not '" + f[4] + "'");
    }

    private void link(String[] f, int i) {
        String a = up(f[0]), b = up(f[1]);
        known(a, i);
        known(b, i);
        if (a.equals(b)) throw bad(i, "an area cannot be linked to itself");
        once(a + " and " + b + " are linked twice", links, CrowdMonitor.linkKey(a, b), i);
        if (!f[2].equalsIgnoreCase("auto") && !f[2].matches("0*[1-9]\\d{0,4}"))
            throw bad(i, "expected the walking minutes (at least 1) or auto, got '" + f[2] + "'");
    }

    private void feed(String[] f, int i) {
        boolean tcp = f[0].equalsIgnoreCase("tcp");
        if (tcp && !(f[1].matches("\\d{1,5}") && whole(f[1], i) >= 1 && whole(f[1], i) <= 65_535))
            throw bad(i, "'" + f[1] + "' is not a port number");
        if (f[0].equalsIgnoreCase("poll")) address("feed: poll", f[1], i);
        if (!tcp && f.length > 2 && !f[2].matches("[1-9]\\d{0,5}"))
            throw bad(i, "expected the seconds from one look to the next, got '" + f[2] + "'");
    }

    private void known(String area, int i) {
        if (areas.search(up(area)) == null) throw bad(i, "unknown area " + up(area));
    }

    // an area, a sector or a fire zone
    private void place(String name, int i) {
        if (areas.search(up(name)) != null) return;
        for (String[] a : p.areas) if (a[2].equalsIgnoreCase(name)) return;
        for (String[] z : p.fireZones) if (z[0].equalsIgnoreCase(name)) return;
        throw bad(i, "no area, sector or fire zone called " + name);
    }

    private static void once(String message, AVLTree<String, Integer> seen, String id, int i) {
        Integer first = seen.search(id);
        if (first != null) throw bad(i, message + " (first in line " + (first + 1) + ")");
        seen.insert(id, i);
    }

    // a word that is written wrong must not quietly mean "no": a restricted area would be open, a name kept for ever
    private static void flag(String[] f, int at, String word, int i) {
        if (f.length > at && !f[at].isEmpty() && !f[at].equalsIgnoreCase(word))
            throw bad(i, "expected '" + word + "' or nothing, got '" + f[at] + "'");
    }

    private static void length(String what, String value, int max, int i) {
        if (value.length() > max)
            throw bad(i, what + " can have at most " + max + " characters, not " + value.length() + ": " + value);
    }

    private static void address(String what, String url, int i) {
        if (!url.matches("(?i)https?://\\S+")) throw bad(i, what + " needs an http:// or https:// address");
        try {
            if (URI.create(url).getHost() != null) return;
        } catch (IllegalArgumentException e) {
            // said below
        }
        throw bad(i, "'" + url + "' is not a valid address");
    }

    private static int whole(String s, int i) {
        return VenueProfile.whole(s, i, "expected a whole number, got '" + s + "'");
    }

    private static String up(String id) {
        return CrowdMonitor.norm(id);
    }

    private static IllegalArgumentException bad(int i, String message) {
        return VenueProfile.bad(i, message);
    }
}

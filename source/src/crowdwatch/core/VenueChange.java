package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Compares two versions of a venue's file: whether they are the same, and what changed, in words for the control room.
 */
public final class VenueChange {
    // how many names are listed for one kind of change
    private static final int NAMED = 6;

    private VenueChange() {}

    /**
     * @return a short fingerprint of a venue file. Line ends do not count, nor does the folder of the drawing, which
     *         differs between the main server and its standby
     */
    public static String fingerprint(VenueProfile p) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines(p)) sb.append(line).append('\n');
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // the lines that mean something, without the drawing's folder
    private static LinkedList<String> lines(VenueProfile p) {
        LinkedList<String> out = new LinkedList<>();
        for (String raw : p.text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.toLowerCase(Locale.ROOT).startsWith("map:")) line = line.replaceFirst("(?i)^map:.*[/\\\\]", "map: ");
            out.addLast(line);
        }
        return out;
    }

    /** @return what is different in the new version: "areas added: GATE-D; units removed: U3; also changed: thresholds" */
    public static String describe(VenueProfile was, VenueProfile now) {
        StringBuilder sb = new StringBuilder();
        compare(sb, "areas", was.areas, now.areas);
        compare(sb, "units", was.units, now.units);
        compare(sb, "categories", was.categories, now.categories);
        LinkedList<String> before = lines(was), after = lines(now), other = new LinkedList<>();
        keywords(before, after, other);
        keywords(after, before, other);
        if (!other.isEmpty()) sb.append(sb.length() == 0 ? "" : "; ").append("also changed: ").append(AutoRules.join(other));
        return sb.length() == 0 ? "only notes in the file" : sb.toString();
    }

    // the keywords of lines that are only in the first version; areas, units and categories are listed by name already
    private static void keywords(LinkedList<String> in, LinkedList<String> notIn, LinkedList<String> out) {
        for (String line : in) {
            int colon = line.indexOf(':');
            if (colon < 0 || line.startsWith("#") || notIn.contains(line)) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (!key.matches("area|unit|category") && !out.contains(key)) out.addLast(key);
        }
    }

    private static void compare(
            StringBuilder sb, String what, LinkedList<String[]> was, LinkedList<String[]> now) {
        LinkedList<String> added = new LinkedList<>(), removed = new LinkedList<>(), changed = new LinkedList<>();
        for (String[] n : now) {
            String[] w = row(was, n[0]);
            if (w == null) added.addLast(n[0]);
            else if (!java.util.Arrays.equals(w, n)) changed.addLast(n[0]);
        }
        for (String[] w : was) if (row(now, w[0]) == null) removed.addLast(w[0]);
        list(sb, what + " added", added);
        list(sb, what + " removed", removed);
        list(sb, what + " changed", changed);
    }

    private static void list(StringBuilder sb, String what, LinkedList<String> names) {
        if (names.isEmpty()) return;
        int more = names.size() - NAMED;
        while (names.size() > NAMED) names.removeLast();
        sb.append(sb.length() == 0 ? "" : "; ").append(what).append(": ").append(AutoRules.join(names));
        if (more > 0) sb.append(" and ").append(more).append(" more");
    }

    /** @return the line for an area, a unit or a category, or null */
    static String[] row(LinkedList<String[]> rows, String id) {
        for (String[] r : rows) if (r[0].equalsIgnoreCase(id)) return r;
        return null;
    }
}

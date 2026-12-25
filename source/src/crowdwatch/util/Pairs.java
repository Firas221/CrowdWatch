package crowdwatch.util;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/**
 * A few named values in one text, for example {@code home=GATE-A;shiftOff=1}: what a rule needs to remember about a unit
 * or an area over a restart, without a database column for each.
 */
public final class Pairs {
    private final StringBuilder text = new StringBuilder();

    /** Adds a value; null, false and 0 are what is assumed anyway and are left out. */
    public Pairs put(String name, Object value) {
        if (value == null || value.equals(false) || value.equals(0)) return this;
        String v = value.equals(true) ? "1" : value.toString();
        text.append(text.length() == 0 ? "" : ";")
                .append(name)
                .append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        return this;
    }

    /** @return the text, or null if there is nothing to remember */
    public String text() {
        return text.length() == 0 ? null : text.toString();
    }

    /** @return the value with that name, or null */
    public static String get(String text, String name) {
        if (text != null)
            for (String p : text.split(";"))
                if (p.startsWith(name + "="))
                    return URLDecoder.decode(p.substring(name.length() + 1), StandardCharsets.UTF_8);
        return null;
    }

    public static boolean is(String text, String name) {
        return "1".equals(get(text, name));
    }

    /** @return the time with that name, or null */
    public static LocalDateTime time(String text, String name) {
        String v = get(text, name);
        return v == null ? null : LocalDateTime.parse(v);
    }
}

package crowdwatch.util;

/**
 * Writes JSON text, one member at a time: objects and arrays are opened and ended in turn, and the commas between
 * members are put in by the writer. Strings are escaped by {@link #str}, which writes a null string as
 * {@code null}. The API, the standby, the witness, the radio gateway, the alert notifier and the reports all write
 * their JSON with it, so text is escaped the same way everywhere.
 *
 * <pre>
 * new Json().object().put("ok", true).array("path").value("GATE-A").value("CURB-1").end().end().toString()
 * </pre>
 *
 * gives {@code {"ok":true,"path":["GATE-A","CURB-1"]}}.
 */
public final class Json {
    private final StringBuilder sb = new StringBuilder();
    // for each object or array still open, innermost last: its closing bracket, and whether it has a member yet
    private final char[] closers = new char[32];
    private final boolean[] started = new boolean[32];
    private int depth;

    /** Starts a member: a comma if the enclosing object or array already has one. */
    private Json next() {
        if (depth > 0) {
            if (started[depth - 1]) sb.append(',');
            started[depth - 1] = true;
        }
        return this;
    }

    /** Starts an object member: the comma if needed, then the quoted key and a colon. */
    private Json key(String key) {
        next();
        sb.append(str(key)).append(':');
        return this;
    }

    private Json open(char open, char close) {
        sb.append(open);
        closers[depth] = close;
        started[depth++] = false;
        return this;
    }

    /** Opens an object, as a value in an array (or the whole text). */
    public Json object() {
        return next().open('{', '}');
    }

    /** Opens an array, as a value in an array (or the whole text). */
    public Json array() {
        return next().open('[', ']');
    }

    /** Opens an object as the value of a key. */
    public Json object(String key) {
        return key(key).open('{', '}');
    }

    /** Opens an array as the value of a key. */
    public Json array(String key) {
        return key(key).open('[', ']');
    }

    /** Ends the innermost open object or array. */
    public Json end() {
        sb.append(closers[--depth]);
        return this;
    }

    public Json put(String key, String value) {
        key(key).sb.append(str(value));
        return this;
    }

    public Json put(String key, long value) {
        key(key).sb.append(value);
        return this;
    }

    public Json put(String key, double value) {
        key(key).sb.append(value);
        return this;
    }

    public Json put(String key, boolean value) {
        key(key).sb.append(value);
        return this;
    }

    /** A member whose value is already JSON text (an object, array, number or null made elsewhere). */
    public Json raw(String key, String json) {
        key(key).sb.append(json);
        return this;
    }

    /** A string in an array. */
    public Json value(String value) {
        next().sb.append(str(value));
        return this;
    }

    /** A number in an array. */
    public Json value(long value) {
        next().sb.append(value);
        return this;
    }

    /** Each of the strings, in an array. */
    public Json values(Iterable<String> values) {
        for (String v : values) value(v);
        return this;
    }

    /** A value in an array that is already JSON text. */
    public Json raw(String json) {
        next().sb.append(json);
        return this;
    }

    /** A member whose value is a number of any type, written as Java writes it (null as null). */
    public Json put(String key, Number value) {
        key(key).sb.append(value);
        return this;
    }

    /**
     * @return the string as a JSON string, quotes, backslashes and control characters escaped; {@code null} for a
     *     null string
     */
    public static String str(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    /** @return the strings as a JSON array */
    public static String list(Iterable<String> values) {
        return new Json().array().values(values).end().toString();
    }

    /** @return the text written so far (complete once every object and array is ended) */
    @Override
    public String toString() {
        return sb.toString();
    }
}

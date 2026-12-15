package crowdwatch.net;

/**
 * Writes JSON text, one member at a time: objects and arrays are opened and ended in turn, and the commas between
 * members are put in by the writer. Strings are escaped by {@link ApiServer#str}, which writes a null string as
 * {@code null}.
 *
 * <pre>
 * new Json().object().put("ok", true).array("path").value("GATE-A").value("CURB-1").end().end().toString()
 * </pre>
 *
 * gives {@code {"ok":true,"path":["GATE-A","CURB-1"]}}.
 */
final class Json {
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
        sb.append(ApiServer.str(key)).append(':');
        return this;
    }

    private Json open(char open, char close) {
        sb.append(open);
        closers[depth] = close;
        started[depth++] = false;
        return this;
    }

    /** Opens an object, as a value in an array (or the whole text). */
    Json object() {
        return next().open('{', '}');
    }

    /** Opens an array, as a value in an array (or the whole text). */
    Json array() {
        return next().open('[', ']');
    }

    /** Opens an object as the value of a key. */
    Json object(String key) {
        return key(key).open('{', '}');
    }

    /** Opens an array as the value of a key. */
    Json array(String key) {
        return key(key).open('[', ']');
    }

    /** Ends the innermost open object or array. */
    Json end() {
        sb.append(closers[--depth]);
        return this;
    }

    Json put(String key, String value) {
        key(key).sb.append(ApiServer.str(value));
        return this;
    }

    Json put(String key, long value) {
        key(key).sb.append(value);
        return this;
    }

    Json put(String key, double value) {
        key(key).sb.append(value);
        return this;
    }

    Json put(String key, boolean value) {
        key(key).sb.append(value);
        return this;
    }

    /** A member whose value is already JSON text (an object, array, number or null made elsewhere). */
    Json raw(String key, String json) {
        key(key).sb.append(json);
        return this;
    }

    /** A string in an array. */
    Json value(String value) {
        next().sb.append(ApiServer.str(value));
        return this;
    }

    /** A number in an array. */
    Json value(long value) {
        next().sb.append(value);
        return this;
    }

    /** Each of the strings, in an array. */
    Json values(Iterable<String> values) {
        for (String v : values) value(v);
        return this;
    }

    /** A value in an array that is already JSON text. */
    Json raw(String json) {
        next().sb.append(json);
        return this;
    }

    /** @return the text written so far (complete once every object and array is ended) */
    @Override
    public String toString() {
        return sb.toString();
    }
}

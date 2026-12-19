package crowdwatch.db;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.Base64;
import crowdwatch.ds.LinkedList;

/**
 * The changes written to a database since it was opened, in order, so a standby server can follow
 * them as they happen (see {@link crowdwatch.net.Standby}). Each entry is one committed transaction
 * as text: the statements it ran with their values, already encrypted where the database encrypts.
 * Entries are numbered from 1 within an epoch; the epoch is new each time the database is opened,
 * so a standby notices a restart. The oldest entries are dropped once the kept text passes
 * {@link #LIMIT} characters.
 * <p>
 * Text format, one item a line: {@code S<tab>sql} starts a statement (sql in Base64), each
 * {@code R} line that follows is one set of its values; a statement without R lines runs once
 * without values. {@code A<tab>content} carries the accounts file (Base64). Values are {@code -}
 * for null, {@code i} int, {@code l} long, {@code t} timestamp and {@code s} text (Base64).
 */
public final class Journal {
    /** Characters of entries kept (property crowdwatch.journalChars, at least 1 MB; default 32 MB). */
    public static final long LIMIT = Math.max(1L << 20, Long.getLong("crowdwatch.journalChars", 32L << 20));

    /** One committed transaction. */
    public record Entry(long seq, String text) {}

    /** This opening of the database. */
    public final String epoch = java.util.UUID.randomUUID().toString();

    private final LinkedList<Entry> entries = new LinkedList<>();
    private long last, chars;
    private volatile Runnable listener;

    /** Calls the listener after each new entry (the server wakes a waiting standby). */
    public void onAppend(Runnable r) {
        listener = r;
    }

    /** Adds an entry. @return its number */
    public long append(String text) {
        long seq;
        synchronized (this) {
            seq = ++last;
            entries.addLast(new Entry(seq, text));
            chars += text.length();
            while (chars > LIMIT && entries.size() > 1)
                chars -= entries.removeFirst().text().length();
        }
        Runnable r = listener;
        if (r != null) r.run();
        return seq;
    }

    /** @return the number of the newest entry, 0 before the first */
    public synchronized long last() {
        return last;
    }

    /** @return true if a standby following {@code epoch} from entry {@code from} has something to fetch, or must take a new copy */
    public synchronized boolean ready(String epoch, long from) {
        return !this.epoch.equals(epoch) || from <= last;
    }

    // true if entry from was already dropped
    private boolean gone(long from) {
        return from <= last && (entries.isEmpty() || entries.getFirst().seq() > from);
    }

    /**
     * @return entries from number {@code from} on, up to about {@code maxChars} characters (at least
     *         one), or null if they belong to another epoch or were already dropped
     */
    public synchronized LinkedList<Entry> from(String epoch, long from, long maxChars) {
        if (!this.epoch.equals(epoch) || from < 1 || gone(from)) return null;
        LinkedList<Entry> out = new LinkedList<>();
        long n = 0;
        for (Entry e : entries) {
            if (e.seq() < from) continue;
            if (!out.isEmpty() && n + e.text().length() > maxChars) break;
            out.addLast(e);
            n += e.text().length();
        }
        return out;
    }

    /** @return an entry carrying the accounts file */
    public static String accounts(byte[] content) {
        return "A\t" + Base64.getEncoder().encodeToString(content);
    }

    /** @return the accounts file an entry carries, or null if it carries statements */
    public static byte[] accountsOf(String text) {
        return text.startsWith("A\t")
                ? Base64.getDecoder().decode(text.substring(2).trim())
                : null;
    }

    static void statement(StringBuilder sb, String sql, LinkedList<Object[]> rows) {
        sb.append("S\t").append(b64(sql)).append('\n');
        if (rows != null)
            for (Object[] r : rows) {
                sb.append('R');
                for (Object v : r) {
                    sb.append('\t');
                    if (v == null) sb.append('-');
                    else if (v instanceof Integer x) sb.append('i').append(x);
                    else if (v instanceof Long x) sb.append('l').append(x);
                    else if (v instanceof Timestamp t) sb.append('t').append(t);
                    else sb.append('s').append(b64((String) v));
                }
                sb.append('\n');
            }
    }

    /** A statement read back from an entry; rows is null for one run without values. */
    record Statement(String sql, LinkedList<Object[]> rows) {}

    static LinkedList<Statement> statements(String text) {
        LinkedList<Statement> out = new LinkedList<>();
        String sql = null;
        LinkedList<Object[]> rows = null;
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            if (line.startsWith("S\t")) {
                if (sql != null) out.addLast(new Statement(sql, rows));
                sql = unb64(line.substring(2));
                rows = null;
            } else if (line.startsWith("R") && sql != null) {
                String[] f = line.split("\t", -1);
                Object[] r = new Object[f.length - 1];
                for (int k = 1; k < f.length; k++) {
                    String v = f[k];
                    r[k - 1] = switch (v.isEmpty() ? '-' : v.charAt(0)) {
                        case 'i' -> Integer.parseInt(v.substring(1));
                        case 'l' -> Long.parseLong(v.substring(1));
                        case 't' -> Timestamp.valueOf(v.substring(1));
                        case 's' -> unb64(v.substring(1));
                        default -> null;
                    };
                }
                if (rows == null) rows = new LinkedList<>();
                rows.addLast(r);
            } else throw new IllegalArgumentException("not a journal entry");
        }
        if (sql != null) out.addLast(new Statement(sql, rows));
        return out;
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }
}

package crowdwatch.net;

import crowdwatch.ds.CircularBuffer;
import crowdwatch.ds.LinkedList;
import crowdwatch.net.Accounts.Entry;
import crowdwatch.net.Accounts.Sink;
import crowdwatch.util.Log;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;

/**
 * The audit log being written: numbers each entry, links it to the one before ({@link AuditChain}), keeps the newest in
 * memory for the consoles and hands every one to the {@link Sink}s (the venue's database, a daily text file).
 * <p>
 * Writing may take as long as the database is busy. Do not call {@link #record} while holding a lock that other requests
 * need.
 */
final class AuditTrail {
    // numbering and memory; held for moments only
    private final Object numbers = new Object();
    // one writer at a time, so the sinks get the entries in order
    private final Object writing = new Object();
    private final CircularBuffer<Entry> newest = new CircularBuffer<>(Accounts.AUDIT_KEPT);
    private final LinkedList<Sink> sinks = new LinkedList<>();
    private final LinkedList<Entry> queued = new LinkedList<>();
    private byte[] key;
    private long seq = -1;
    private String hash = AuditChain.START;
    private Supplier<AuditChain.Result> checker;
    private boolean failing;

    void addSink(Sink s) {
        synchronized (numbers) {
            sinks.addLast(s);
        }
    }

    /**
     * Writes one entry (memory, then every sink). A failing sink never stops the request it records, but it is reported.
     */
    void record(LocalDateTime at, String user, String role, String action, String summary, boolean ok) {
        at = at.truncatedTo(ChronoUnit.MILLIS);
        user = clip(user, 40);
        role = clip(role, 12);
        action = clip(action, 40);
        summary = clip(summary, 400);
        synchronized (numbers) {
            long n = seq + 1;
            String h = AuditChain.hash(key, hash, n, at, user, role, action, summary, ok);
            Entry e = new Entry(n, at, user, role, action, summary, ok, hash, h);
            seq = n;
            hash = h;
            newest.add(e);
            queued.addLast(e);
        }
        synchronized (writing) {
            for (Entry e; (e = next()) != null; ) write(e);
        }
    }

    private Entry next() {
        synchronized (numbers) {
            return queued.isEmpty() ? null : queued.removeFirst();
        }
    }

    private void write(Entry e) {
        Sink[] to;
        synchronized (numbers) {
            to = sinks.toArray(new Sink[0]);
        }
        boolean failed = false;
        for (Sink s : to)
            try {
                s.write(e);
            } catch (RuntimeException x) {
                failed = true;
                if (!failing) Log.error("the audit log could not be written completely (entry " + e.seq + ")", x);
            }
        failing = failed; // said once, and again after it worked in between
    }

    void continueFrom(byte[] key, long seq, String hash) {
        synchronized (numbers) {
            this.key = key == null ? null : key.clone();
            this.seq = seq;
            this.hash = seq < 0 ? AuditChain.START : hash;
        }
    }

    byte[] key() {
        synchronized (numbers) {
            return key == null ? null : key.clone();
        }
    }

    void checkWith(Supplier<AuditChain.Result> how) {
        synchronized (numbers) {
            checker = how;
        }
    }

    AuditChain.Result check() {
        Supplier<AuditChain.Result> how;
        LinkedList<Entry> kept = new LinkedList<>();
        long head;
        synchronized (numbers) {
            how = checker;
            head = seq;
            for (int k = 0; k < newest.size(); k++) kept.addLast(newest.get(k));
        }
        return how != null ? how.get() : AuditChain.check(key(), kept, null, head);
    }

    /** @return the number of the newest entry written (-1 = none) */
    long head() {
        synchronized (numbers) {
            return seq;
        }
    }

    /** @return the newest entries, newest first, at most {@code max} */
    Entry[] recent(int max) {
        synchronized (numbers) {
            Entry[] out = new Entry[Math.min(max, newest.size())];
            for (int k = 0; k < out.length; k++) out[k] = newest.get(newest.size() - 1 - k);
            return out;
        }
    }

    private static String clip(String s, int max) {
        s = s == null ? "" : s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
        return s.length() > max ? s.substring(0, max) : s;
    }
}

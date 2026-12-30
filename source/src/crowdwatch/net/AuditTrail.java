package crowdwatch.net;

import crowdwatch.ds.CircularBuffer;
import crowdwatch.ds.LinkedList;
import crowdwatch.net.Accounts.Entry;
import crowdwatch.net.Accounts.Sink;
import crowdwatch.util.Log;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The audit log being written: numbers each entry, links it to the one before ({@link AuditChain}), keeps the newest in
 * memory for the consoles and hands every one to the {@link Sink}s (the venue's database, a daily text file).
 * <p>
 * A sink that fails, as on a full disk, never stops the request it records: its entries wait and are written, in their
 * order, as soon as it works again. The control room is told both times. An entry left out would look for ever as if
 * somebody had taken it away.
 * <p>
 * Writing may take as long as the database is busy. Do not call {@link #record} while holding a lock that other requests
 * need.
 */
final class AuditTrail {
    /** A sink, the entries it has not taken yet, oldest first, and how many had to be given up. */
    private static final class Kept {
        final Sink to;
        final LinkedList<Entry> waiting = new LinkedList<>();
        boolean failing;
        int late, lost;

        Kept(Sink to) {
            this.to = to;
        }

        void add(Entry e) {
            waiting.addLast(e);
            if (waiting.size() <= Accounts.AUDIT_WAITING) return;
            waiting.removeFirst();
            lost++;
        }
    }

    // numbering and memory; held for moments only
    private final Object numbers = new Object();
    // one writer at a time, so the sinks get the entries in order
    private final Object writing = new Object();
    private final CircularBuffer<Entry> newest = new CircularBuffer<>(Accounts.AUDIT_KEPT);
    private final LinkedList<Entry> queued = new LinkedList<>();
    // guarded by "writing": the sinks, whether a thread tries the failing ones again, and what the control room must hear
    private final LinkedList<Kept> sinks = new LinkedList<>();
    private final LinkedList<String> news = new LinkedList<>();
    private boolean tryingAgain;
    private final long againMs;
    private final Consumer<String> tell;
    private byte[] key;
    private long seq = -1;
    private String hash = AuditChain.START;
    private Supplier<AuditChain.Result> checker;

    /**
     * @param againMs how long to wait before a sink that failed is tried again
     * @param tell    is told when the log cannot be written, and when it is complete again
     */
    AuditTrail(long againMs, Consumer<String> tell) {
        this.againMs = againMs;
        this.tell = tell;
    }

    void addSink(Sink s, LinkedList<Entry> missing) {
        Kept k = new Kept(s);
        for (Entry e : missing) k.add(e);
        synchronized (writing) {
            sinks.addLast(k);
        }
    }

    /** Writes one entry (memory, then every sink). */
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
            for (Entry e; (e = next()) != null; ) for (Kept k : sinks) k.add(e);
            for (Kept k : sinks) if (!k.failing) write(k);
        }
        tellNews();
    }

    private Entry next() {
        synchronized (numbers) {
            return queued.isEmpty() ? null : queued.removeFirst();
        }
    }

    // hands a sink what waits for it, oldest first, until it is done or fails
    private void write(Kept k) {
        while (!k.waiting.isEmpty()) {
            try {
                hand(k.waiting.getFirst(), k.to);
            } catch (RuntimeException x) {
                if (!k.failing) failed(k, x);
                return;
            }
            k.waiting.removeFirst();
            if (k.failing) k.late++;
        }
        if (!k.failing) return;
        news.addLast(
                k.lost == 0
                        ? "The audit log is complete again: " + k.late + " entries were added late"
                        : "The audit log can be written again, but it has a gap: " + k.lost + " entries could not be kept");
        k.failing = false;
        k.late = k.lost = 0;
    }

    /**
     * Derby interrupts whoever is in it when it closes itself after an error, such as a full disk. That is not meant for the
     * thread itself: it would end its next pause or wait, and close the connection of the phone it is about to answer. Nobody
     * else interrupts whoever writes here.
     */
    private static void hand(Entry e, Sink to) {
        try {
            to.write(e);
        } finally {
            Thread.interrupted();
        }
    }

    private void failed(Kept k, RuntimeException x) {
        k.failing = true;
        Log.error("the audit log could not be written (entry " + k.waiting.getFirst().seq + "); it is tried again", x);
        Throwable why = x;
        while (why.getCause() != null) why = why.getCause();
        String reason = why.getMessage() == null ? why.toString() : why.getMessage();
        news.addLast("The audit log cannot be written (" + reason + "). What is done is kept in memory and added as soon as "
                + "it works again; it is lost if the server stops before that");
        if (tryingAgain) return;
        tryingAgain = true;
        Thread t = new Thread(
                () -> {
                    try {
                        do Thread.sleep(againMs);
                        while (!writeWaiting());
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                    }
                },
                "audit log");
        t.setDaemon(true);
        t.start();
    }

    /** Tries to write what waits, now. @return true if nothing waits any more */
    boolean writeWaiting() {
        boolean done = true;
        synchronized (writing) {
            for (Kept k : sinks) {
                write(k);
                done &= !k.failing;
            }
            if (done) tryingAgain = false;
        }
        tellNews();
        return done;
    }

    // outside every lock: whoever is told may need others
    private void tellNews() {
        while (true) {
            String text;
            synchronized (writing) {
                if (news.isEmpty()) return;
                text = news.removeFirst();
            }
            tell.accept(text);
        }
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

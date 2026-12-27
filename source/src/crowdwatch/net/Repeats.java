package crowdwatch.net;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import java.nio.charset.StandardCharsets;

/**
 * Changes that are sent more than once. A phone with a bad connection sends an SOS again until it has an answer. If only
 * the answer was lost, the SOS must not be raised twice, with a second unit on its way. So the pages give every change a
 * number (the parameter {@code once}), and the second time the answer of the first is given again. The answers are kept in
 * memory; that a change was made at all is saved with it ({@link #mark}), for the time after a restart.
 */
final class Repeats {
    /** An answer as it was sent. */
    record Reply(int code, String type, byte[] body) {}

    static final int KEPT = 2000, KEPT_MINUTES = 30;
    // how long the second one waits while the first is still being worked on
    private static final int WAIT_SECONDS = 8;
    private static final Reply BUSY = new Reply(
            503,
            "application/json",
            ApiServer.err("this is still being worked on, ask again").getBytes(StandardCharsets.UTF_8));

    private static final class Entry {
        final String id;
        final long at = System.nanoTime();
        Reply reply;

        Entry(String id) {
            this.id = id;
        }
    }

    private final AVLTree<String, Entry> seen = new AVLTree<>();
    private final LinkedList<Entry> oldestFirst = new LinkedList<>();

    /** @return 32 characters that stand for an id in the database, where nobody can read from them who sent what */
    static String mark(String id) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param id who sends what under which number
     * @return the answer given before, or null: then this call makes the change and must call {@link #end}
     */
    synchronized Reply begin(String id) {
        long until = System.nanoTime() + WAIT_SECONDS * 1_000_000_000L;
        for (Entry e; (e = seen.search(id)) != null; ) {
            if (e.reply != null) return e.reply;
            long left = (until - System.nanoTime()) / 1_000_000;
            if (left <= 0) return BUSY;
            try {
                wait(left);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return BUSY;
            }
        }
        Entry mine = new Entry(id);
        seen.insert(id, mine);
        oldestFirst.addLast(mine);
        while (oldestFirst.size() > KEPT || System.nanoTime() - oldestFirst.getFirst().at > KEPT_MINUTES * 60_000_000_000L) {
            Entry old = oldestFirst.removeFirst();
            if (seen.search(old.id) == old) seen.delete(old.id);
        }
        return null;
    }

    /** @param reply the answer, or null if there was none because of a fault: then the next one tries again */
    synchronized void end(String id, Reply reply) {
        Entry e = seen.search(id);
        if (e == null || e.reply != null) return;
        if (reply == null) seen.delete(id);
        else e.reply = reply;
        notifyAll();
    }
}

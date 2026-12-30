package crowdwatch.net;

import crowdwatch.ds.AVLTree;

/**
 * Short-lived cache for the read-only dashboard data (/api/areas, /api/summary, /api/incidents,
 * /api/alerts, /api/status).
 * <p>
 * Many dashboards ask for the same data every few seconds. A reply is reused for
 * {@link #TTL_MILLIS} milliseconds, so it is built once and then served many times without touching the
 * monitor's lock. Any change made through the API clears the cache before the change is answered. A reply
 * that was being built meanwhile may show the state from before the change: it is not kept (see
 * {@link #generation}), so a terminal always sees its own change.
 */
final class ReplyCache {
    /** How long a reply is reused, in milliseconds. */
    static final long TTL_MILLIS = 500;
    // request path and query -> {time built (ns), content type, body}
    private final AVLTree<String, Object[]> entries = new AVLTree<>();
    // counts the changes
    private long generation;

    /** @return the cached reply {type, body} if it is fresh, otherwise null */
    synchronized String[] get(String key) {
        Object[] e = entries.search(key);
        if (e == null || System.nanoTime() - (Long) e[0] > TTL_MILLIS * 1_000_000) return null;
        return new String[] {(String) e[1], (String) e[2]};
    }

    /** @return a number to take before a reply is built, and to give to {@link #put} with it */
    synchronized long generation() {
        return generation;
    }

    /** Stores a reply, unless something was changed since it was begun. */
    synchronized void put(String key, String type, String body, long begun) {
        if (begun != generation) return;
        if (entries.size() > 1000) entries.clear();
        entries.insert(key, new Object[] {System.nanoTime(), type, body});
    }

    /** Forgets every reply: called after a change was made and before it is answered. */
    synchronized void clear() {
        generation++;
        entries.clear();
    }
}

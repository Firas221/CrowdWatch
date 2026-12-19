package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Incident;

/**
 * Resolved incidents taken out of memory, waiting for the next save to write them to the archive table, and how
 * many have been archived since the venue was created. With no database the oldest waiting ones are dropped after
 * {@link CrowdMonitor#MAX_PENDING_ARCHIVE}.
 */
final class ArchiveQueue {
    private LinkedList<Incident> pending = new LinkedList<>();
    private int count;

    void reset() {
        count = 0;
        pending = new LinkedList<>();
    }

    void add(Incident i) {
        pending.addLast(i);
        count++;
    }

    /** Drops the oldest waiting incidents beyond the limit. */
    void trim() {
        while (pending.size() > CrowdMonitor.MAX_PENDING_ARCHIVE) pending.remove(pending.getFirst());
    }

    /** @return the waiting incidents, and empties the queue */
    LinkedList<Incident> take() {
        LinkedList<Incident> out = pending;
        pending = new LinkedList<>();
        return out;
    }

    /** Puts incidents back in front after a failed save, so they are written next time. */
    void giveBack(LinkedList<Incident> list) {
        LinkedList<Incident> merged = new LinkedList<>();
        for (Incident i : list) merged.addLast(i);
        for (Incident i : pending) merged.addLast(i);
        pending = merged;
    }

    int count() {
        return count;
    }

    void setCount(int n) {
        count = n;
    }
}

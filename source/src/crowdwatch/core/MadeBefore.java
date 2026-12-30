package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * The marks of the changes that phones and browsers made lately. They are saved together with the changes. If the server is
 * cut off after it saved an SOS and before its answer arrived, the phone sends the SOS again, and the server that is started
 * again, or the standby that takes over, sees that it was made: nobody sends a second unit. The monitor holds its lock
 * around every call.
 */
final class MadeBefore {
    /** One change: a mark that stands for it and for whoever sent it, and when it was made. */
    record Change(String mark, LocalDateTime at) {}

    static final int KEPT = 2000, MINUTES = 30;

    private final LinkedList<Change> oldestFirst = new LinkedList<>();
    private final AVLTree<String, Change> byMark = new AVLTree<>();

    void add(String mark, LocalDateTime at) {
        if (byMark.contains(mark)) return;
        Change c = new Change(mark, at);
        byMark.insert(mark, c);
        oldestFirst.addLast(c);
        while (oldestFirst.size() > KEPT
                || WallTime.between(oldestFirst.getFirst().at(), at).toMinutes() >= MINUTES)
            byMark.delete(oldestFirst.removeFirst().mark());
    }

    boolean has(String mark) {
        return byMark.contains(mark);
    }

    /** @return the changes, the oldest first */
    LinkedList<Change> all() {
        return oldestFirst;
    }
}

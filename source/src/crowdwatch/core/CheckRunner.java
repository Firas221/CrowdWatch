package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.Log;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Runs the automatic checks of {@link CrowdMonitor#tick} one by one. If one fails, that is written to the log and the
 * control room is told, and the others still run: a mistake in one of them must not take the officer's check-in or the
 * SOS follow-up with it. It also knows when the checks last ran, so it is noticed if they stop.
 */
final class CheckRunner {
    private final CrowdMonitor m;
    // when the checks last finished; 0 while nobody runs them regularly
    private volatile long ranAt;
    // checks that failed, and when the control room was last told
    private final AVLTree<String, LocalDateTime> failed = new AVLTree<>();

    CheckRunner(CrowdMonitor m) {
        this.m = m;
    }

    void run(String name, Runnable check) {
        try {
            check.run();
        } catch (RuntimeException e) {
            Log.error("the automatic check of " + name + " failed", e);
            LocalDateTime said = failed.search(name), t = m.now();
            if (said != null && WallTime.between(said, t).toMinutes() < Storage.REMIND_MINUTES) return;
            failed.insert(name, t);
            m.alert(
                    AlertKind.SYSTEM,
                    "rules",
                    "The automatic check of " + name + " FAILED (" + e + "). The others go on; look after " + name
                            + " yourself until it is repaired");
        }
    }

    /** All checks were run once more. */
    void done() {
        if (ranAt != 0) ranAt = System.nanoTime() | 1;
    }

    /** They are run regularly from now on, or not any more. */
    void watched(boolean on) {
        ranAt = on ? System.nanoTime() | 1 : 0;
    }

    /** @return seconds since they last ran, or -1 if nobody runs them */
    long secondsAgo() {
        long at = ranAt;
        return at == 0 ? -1 : (System.nanoTime() - at) / 1_000_000_000;
    }
}

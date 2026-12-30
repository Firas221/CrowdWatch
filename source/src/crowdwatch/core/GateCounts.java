package crowdwatch.core;

import java.time.LocalDateTime;
import crowdwatch.model.Enums.*;
import crowdwatch.util.WallTime;

/**
 * The count check: people counted in and out through the venue's gates, compared with the total of
 * all areas. The monitor owns one and calls it with its lock held.
 */
final class GateCounts {
    private final CrowdMonitor m;
    // total in the areas when the count was last checked by hand, and people in and out since
    long baseline, in, out;
    boolean counting;
    // when the areas' total and the gate counts started to disagree (null while they agree)
    private LocalDateTime mismatchSince;
    private boolean mismatchAlerted;

    GateCounts(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets all gate counts (a new venue was loaded). */
    void reset() {
        baseline = 0;
        in = 0;
        out = 0;
        counting = false;
        mismatchSince = null;
        mismatchAlerted = false;
    }

    /** Starts counting from the people already counted inside, the first time a gate counts someone. */
    void startIfNeeded() {
        if (counting) return;
        baseline = m.peopleCounted();
        counting = true;
    }

    /** People came in through a gate. */
    void entered(int people) {
        in += people;
        counting = true;
    }

    /** People left through a gate. */
    void left(int people) {
        out += people;
        counting = true;
    }

    /** @return {expected, counted, difference}, or null if gates are not being counted */
    long[] check() {
        if (!counting) return null;
        long expected = baseline + in - out, counted = m.peopleCounted();
        return new long[] {expected, counted, counted - expected};
    }

    /** After a full recount by hand: the areas' total is the new starting point. */
    void restart() {
        baseline = m.peopleCounted();
        in = 0;
        out = 0;
        mismatchSince = null;
        mismatchAlerted = false;
    }

    /** @see CrowdMonitor#checkCounts */
    String watch(LocalDateTime t, int reconcilePercent) {
        long[] c = check();
        if (c == null || reconcilePercent <= 0) return "";
        long allowed = Math.max(50, Math.abs(c[0]) * reconcilePercent / 100);
        if (Math.abs(c[2]) <= allowed) {
            if (mismatchAlerted)
                m.alert(AlertKind.SENSOR, "count", "Counts agree again: " + c[1] + " in the areas, gates say " + c[0]);
            mismatchSince = null;
            mismatchAlerted = false;
            return "";
        }
        if (mismatchSince == null) mismatchSince = t;
        if (mismatchAlerted || WallTime.between(mismatchSince, t).toMinutes() < CrowdMonitor.COUNT_MISMATCH_MINUTES)
            return "";
        mismatchAlerted = true;
        m.alert(
                AlertKind.SENSOR,
                "count",
                "Counts do not add up: " + c[1] + " people in the areas, but the gates say " + c[0] + " are inside ("
                        + (c[2] > 0
                                ? c[2]
                                        + " too many: someone is counted twice, for example overlapping cameras or a counter that only adds"
                                : -c[2] + " missing: an area is not counted or a counter is lost")
                        + "). Recount, then reset the count check.");
        return "COUNT_MISMATCH ";
    }
}

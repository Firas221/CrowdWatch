package crowdwatch.core;

import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * The security officer on watch: who checked in last and when, and when the last SUPERVISION alert was raised.
 * An officer must check in every supervision period (the venue's {@code supervision:} minutes).
 */
final class Supervision {
    // last name checked in, time of the check-in, time of the last SUPERVISION alert
    private String officer;
    private LocalDateTime checkIn, alerted;

    void reset() {
        officer = null;
        checkIn = null;
        alerted = null;
    }

    /** Restores a check-in loaded from the database. */
    void restore(String name, LocalDateTime time) {
        officer = name;
        checkIn = time;
    }

    /** Records a check-in; the next SUPERVISION alert waits a full period again. */
    void checkIn(String name, LocalDateTime now) {
        officer = name;
        checkIn = now;
        alerted = null;
    }

    /** @return name of the last officer who checked in, or null */
    String officer() {
        return officer;
    }

    /** @return when the officer last checked in, or null */
    LocalDateTime checkInTime() {
        return checkIn;
    }

    /** @return the officer's name and how long ago they checked in, or "none checked in" / "OVERDUE" */
    String status(LocalDateTime now, int minutes) {
        if (checkIn == null) return "none checked in";
        long ago = WallTime.between(checkIn, now).toMinutes();
        return officer + ", checked in " + ago + " min ago" + (overdue(now, minutes) ? " - OVERDUE" : "");
    }

    /** @return true if nobody has checked in for the period */
    boolean overdue(LocalDateTime now, int minutes) {
        return checkIn == null || WallTime.between(checkIn, now).toMinutes() >= minutes;
    }

    /**
     * @return true if a SUPERVISION alert is due at time t (no check-in for the period, and none raised in the
     *     period); it is then counted as raised
     */
    boolean alertDue(LocalDateTime t, int minutes) {
        if (!overdue(t, minutes) || (alerted != null && WallTime.between(alerted, t).toMinutes() < minutes)) return false;
        alerted = t;
        return true;
    }
}

package crowdwatch.core;

import crowdwatch.model.Enums.AlertKind;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * How saving goes, as the database reports it: the last save and backup, and what keeps the next one from working.
 * A problem is an alert on every console at once, and again every {@link #REMIND_MINUTES} minutes while it lasts,
 * because everything entered meanwhile would be lost if the server stopped. The monitor holds its lock around every
 * call.
 */
final class Storage {
    /** Minutes between two alerts about a problem that goes on. */
    static final int REMIND_MINUTES = 10;
    /** Minutes without a finished save after which saving counts as stuck (or three regular saves, if that is longer). */
    static final int STUCK_MINUTES = 5;

    /** One thing that can fail: what is wrong now (null while it works), since when, and when it was last said. */
    private static final class Trouble {
        String why;
        LocalDateTime since, said;
    }

    private final CrowdMonitor m;
    private final Trouble save = new Trouble(), backup = new Trouble(), copy = new Trouble();
    LocalDateTime lastSaved;
    // the newest backup folder
    String lastBackup;
    // seconds between the regular saves and since when they run; 0 if nothing saves by itself
    private int every;
    private LocalDateTime expectedSince;

    Storage(CrowdMonitor m) {
        this.m = m;
    }

    /** From now on the monitor is saved every so many seconds (0: no more), and it is noticed if that stops. */
    void expectSaves(int seconds, LocalDateTime now) {
        every = seconds;
        expectedSince = now;
    }

    /** Run by every tick: a save that hangs reports nothing, so its silence is the alarm. */
    void watch(LocalDateTime t) {
        if (every <= 0) return;
        LocalDateTime last = lastSaved != null && WallTime.after(lastSaved, expectedSince) ? lastSaved : expectedSince;
        long minutes = WallTime.between(last, t).toMinutes();
        if (minutes >= Math.max(STUCK_MINUTES, 3 * every / 60) && (save.why == null || save.why.startsWith(STUCK)))
            saved(t, STUCK + minutes + " min");
    }

    private static final String STUCK = "no save has finished for ";

    /** The database was saved, or not: {@code why} is null when it was. */
    void saved(LocalDateTime when, String why) {
        if (why == null) lastSaved = when;
        report(
                save,
                when,
                why,
                "NOT SAVED: " + why + ". Everything since "
                        + (lastSaved == null ? "the start" : lastSaved.toLocalTime().withNano(0))
                        + " is only in memory and is lost if the server stops: check the server's disk and log now",
                "Saving works again");
    }

    /** The day's backup was made in {@code folder}, or not: {@code why} is null when it was. */
    void backedUp(LocalDateTime when, String folder, String why) {
        if (why == null) lastBackup = folder;
        report(
                backup,
                when,
                why,
                "Today's backup FAILED: " + why + ". It is tried again every hour",
                "The daily backup works again");
    }

    /** The backup was copied to the second folder, or not: {@code why} is null when it was. */
    void copied(LocalDateTime when, String why) {
        report(
                copy,
                when,
                why,
                "The backup could not be copied to the second folder: " + why + ". It is tried again every hour",
                "The backup is copied to the second folder again");
    }

    private void report(Trouble t, LocalDateTime when, String why, String problem, String over) {
        if (why == null) {
            if (t.why == null) return;
            m.alert(
                    AlertKind.SYSTEM,
                    "storage",
                    over + " (it had failed for " + WallTime.between(t.since, when).toMinutes() + " min)");
            t.why = null;
            m.changed();
            return;
        }
        boolean first = t.why == null;
        if (first) t.since = when;
        t.why = why;
        if (!first && WallTime.between(t.said, when).toMinutes() < REMIND_MINUTES) return;
        t.said = when;
        m.alert(AlertKind.SYSTEM, "storage", problem);
        m.changed();
    }

    /** @return what is wrong with saving now, for the consoles, or null */
    String saveProblem() {
        return save.why == null
                ? null
                : "Not saved since "
                        + (lastSaved == null
                                ? "the start (" + save.since.toLocalTime().withNano(0) + ")"
                                : lastSaved.toLocalTime().withNano(0))
                        + ": " + save.why;
    }

    /** @return what is wrong with the backups now, or null */
    String backupProblem() {
        return backup.why != null
                ? "backup failed: " + backup.why
                : copy.why != null ? "backup not copied to the second folder: " + copy.why : null;
    }

    /** Some stored texts could not be decrypted. */
    void unreadable(int texts) {
        m.alert(
                AlertKind.SYSTEM,
                "storage",
                texts + " stored text(s) could not be read back and are shown as unreadable; everything else was loaded");
    }
}

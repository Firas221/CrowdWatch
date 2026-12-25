package crowdwatch.db;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.MonitorListener;
import crowdwatch.model.Alert;
import crowdwatch.util.Timers;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Saves the monitor to its database on one background thread: every {@link #SECONDS} seconds, and also
 * {@link #AFTER_CHANGE_SECONDS} seconds after a change or an alert. Without a standby, a server whose
 * process is killed loses only what changed since the last save, so saving soon after a change keeps
 * that loss to a few seconds instead of a whole autosave interval.
 *
 * <p>A burst of changes gives one save: a save is planned when the first change comes and none is
 * planned yet; changes made while it runs plan the next one. Saves never overlap (one thread), and a
 * save no longer holds up changes ({@link Database#auditSink()}).
 */
public final class Autosave {
    /** Seconds between regular saves (property crowdwatch.autosave, at least 10; default 60). */
    public static final int SECONDS = Math.max(10, Integer.getInteger("crowdwatch.autosave", 60));

    /** Seconds from a change to its save (property crowdwatch.saveAfterChange; default 2; 0 switches it off). */
    public static final int AFTER_CHANGE_SECONDS = Math.max(0, Integer.getInteger("crowdwatch.saveAfterChange", 2));

    private final CrowdMonitor m;
    private final Supplier<Database> db;
    private final int every, afterChange;
    private final Consumer<String> onFail;
    private final AtomicBoolean planned = new AtomicBoolean();
    private final ScheduledThreadPoolExecutor saver = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "autosave");
        t.setDaemon(true);
        return t;
    });

    {
        saver.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); // stopping does not wait for planned saves
    }

    private final MonitorListener listener = new MonitorListener() {
        @Override
        public void onChange() {
            soon();
        }

        @Override
        public void onAlert(Alert a) {
            soon();
        }
    };

    /**
     * @param db          the database to save to (asked each time: the desktop console can switch venue); null
     *                    saves nothing
     * @param every       seconds between regular saves
     * @param afterChange seconds from a change to its save, 0 for none
     * @param onFail      told the reason when a save fails
     */
    public Autosave(CrowdMonitor m, Supplier<Database> db, int every, int afterChange, Consumer<String> onFail) {
        this.m = m;
        this.db = db;
        this.every = every;
        this.afterChange = afterChange;
        this.onFail = onFail;
    }

    /** Starts saving with the intervals set by the properties. */
    public static Autosave start(CrowdMonitor m, Supplier<Database> db, Consumer<String> onFail) {
        return new Autosave(m, db, SECONDS, AFTER_CHANGE_SECONDS, onFail).start();
    }

    /** Starts the regular saves and the saves after changes. @return this */
    public Autosave start() {
        saver.scheduleAtFixedRate(Timers.guarded("autosave", this::save), every, every, TimeUnit.SECONDS);
        if (db.get() != null) m.expectSaves(every);
        if (afterChange > 0) m.addListener(listener);
        return this;
    }

    // plans a save after a change, unless one is already planned
    private void soon() {
        if (!planned.compareAndSet(false, true)) return;
        try {
            saver.schedule(
                    () -> {
                        planned.set(false); // a change made during this save plans the next one
                        save();
                    },
                    afterChange,
                    TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopped) {
            planned.set(false);
        }
    }

    private void save() {
        Database d = db.get();
        if (d == null) return;
        try {
            d.save(m);
        } catch (Exception e) {
            onFail.accept(Database.explain(e));
        } catch (Error e) { // out of memory, for example: the database had no chance to report it
            m.noteSave(e.toString());
            throw e;
        }
    }

    /** Stops planning saves and waits up to {@code seconds} for a save that is running. */
    public void stop(int seconds) {
        m.removeListener(listener);
        m.expectSaves(0);
        saver.shutdown();
        try {
            saver.awaitTermination(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops at once (a save that is running finishes on its own). */
    public void stopNow() {
        m.removeListener(listener);
        m.expectSaves(0);
        saver.shutdownNow();
    }
}

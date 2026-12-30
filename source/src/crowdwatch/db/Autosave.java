package crowdwatch.db;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.MonitorListener;
import crowdwatch.model.Alert;
import crowdwatch.util.Timers;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Saves the monitor to its database on one background thread:
 * <ul>
 * <li>at once for whoever waits for it ({@link #saved}): a phone or a browser is told "OK" when its change is in the
 *     database, so nothing it was told is lost if the server is cut off the next moment;</li>
 * <li>at once after an alert, and after what somebody does at the desktop console ({@link #now});</li>
 * <li>{@link #AFTER_CHANGE_SECONDS} seconds after any other change, a sensor's count for example;</li>
 * <li>every {@link #SECONDS} seconds in any case.</li>
 * </ul>
 * Saves never overlap (one thread), and one save serves everybody who made a change before it began, so many changes at
 * the same time cost little more than one.
 */
public final class Autosave {
    /** Seconds between regular saves (property crowdwatch.autosave, at least 10; default 60). */
    public static final int SECONDS = Math.max(10, Integer.getInteger("crowdwatch.autosave", 60));

    /**
     * Seconds from a change nobody waits for to its save (property crowdwatch.saveAfterChange; default 2; 0 switches it
     * off, and the saves after alerts too).
     */
    public static final int AFTER_CHANGE_SECONDS = Math.max(0, Integer.getInteger("crowdwatch.saveAfterChange", 2));

    private final CrowdMonitor m;
    private final Supplier<Database> db;
    private final int every, afterChange;
    private final Consumer<String> onFail;
    private final AtomicBoolean planned = new AtomicBoolean();
    // the save that has not begun yet, for those who wait for it; null if nobody does
    private CompletableFuture<Boolean> next;
    // when the save that is running now began (System.nanoTime), 0 if none is running
    private volatile long began;
    // the save that somebody has waited for in vain, and for how long
    private volatile Wait inVain = new Wait(0, 0);

    /** So many milliseconds were not enough for the save that began then. */
    private record Wait(long began, long millis) {}

    // the monitor's version that is in the database
    private volatile long stored = -1;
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
            now();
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
                        if (m.version() != stored) save();
                    },
                    afterChange,
                    TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopped) {
            planned.set(false);
        }
    }

    /** Saves at once, without waiting for it. */
    public void now() {
        next();
    }

    /**
     * Waits until everything that was changed before this call is in the database.
     *
     * @param millis the longest time to wait
     * @return false if it is not: saving failed, or takes too long. The change is in memory only then, and the control room
     *         is told ({@link CrowdMonitor#noteSave})
     */
    public boolean saved(long millis) {
        if (db.get() == null) return true; // a drill: nothing is ever saved
        CompletableFuture<Boolean> mine = next();
        long since = began;
        // the disk hangs: whoever comes now does not wait for it as well, but is saved when it goes on. Only somebody with more
        // time does, such as the copy for the standby: it may be no more than slow
        Wait before = inVain;
        boolean hangs = since == before.began && millis <= before.millis || System.nanoTime() - since > millis * 1_000_000;
        if (mine == null || since != 0 && hangs) return false;
        try {
            return mine.get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            inVain = new Wait(began, millis);
            return false;
        } catch (ExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** @return true if everything that was changed so far is in the database */
    public boolean upToDate() {
        return m.version() == stored;
    }

    // the save that begins next; null if there will be none any more
    private synchronized CompletableFuture<Boolean> next() {
        if (next == null)
            try {
                CompletableFuture<Boolean> f = new CompletableFuture<>();
                saver.execute(Timers.guarded("save", () -> {
                    if (waiting()) save(); // otherwise another save has served them meanwhile
                }));
                next = f;
            } catch (RejectedExecutionException stopped) {
                return null;
            }
        return next;
    }

    private synchronized boolean waiting() {
        return next != null;
    }

    // whoever comes from now on waits for the next save, not for the one that begins now
    private synchronized CompletableFuture<Boolean> begin() {
        CompletableFuture<Boolean> these = next;
        next = null;
        return these;
    }

    private void save() {
        Database d = db.get();
        CompletableFuture<Boolean> waiting = begin();
        boolean done = false;
        long version = m.version();
        began = System.nanoTime() | 1;
        try {
            if (d != null) d.saveNow(m);
            stored = version;
            done = true;
        } catch (Exception e) {
            onFail.accept(Database.explain(e));
        } catch (Error e) { // out of memory, for example: the database had no chance to report it
            m.noteSave(e.toString());
            throw e;
        } finally {
            began = 0;
            if (waiting != null) waiting.complete(done);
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
        letGo();
    }

    /** Stops at once (a save that is running finishes on its own). */
    public void stopNow() {
        m.removeListener(listener);
        m.expectSaves(0);
        saver.shutdownNow();
        letGo();
    }

    // nobody waits for a save that will never begin
    private void letGo() {
        CompletableFuture<Boolean> these = begin();
        if (these != null) these.complete(false);
    }
}

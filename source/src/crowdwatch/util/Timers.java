package crowdwatch.util;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Background tasks that repeat. The JDK's timer never runs a repeating task again once it has thrown anything, and says
 * nothing about it; the ones made here report the failure and run on.
 */
public final class Timers {
    private Timers() {}

    /**
     * Runs a task on a daemon thread of its own: first after {@code first}, then always {@code period} after it ended.
     *
     * @param thread name of the thread, also used to report a failure
     * @return the timer, to shut it down
     */
    public static ScheduledExecutorService every(String thread, long first, long period, TimeUnit unit, Runnable task) {
        ScheduledExecutorService timer = one(thread);
        timer.scheduleWithFixedDelay(guarded(thread, task), first, period, unit);
        return timer;
    }

    /** @return a timer with one daemon thread */
    public static ScheduledExecutorService one(String thread) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, thread);
            t.setDaemon(true);
            return t;
        });
    }

    /** @return the task, made so that whatever goes wrong in it is reported and goes no further */
    public static Runnable guarded(String what, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable e) {
                Log.error("background task '" + what + "' failed; it runs again as planned", e);
            }
        };
    }
}

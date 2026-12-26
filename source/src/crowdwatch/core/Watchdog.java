package crowdwatch.core;

import crowdwatch.util.Log;
import java.util.function.LongSupplier;

/**
 * Background timer that calls {@link CrowdMonitor#tick()} every 15 seconds, so time-based
 * rules run even when nobody is using the system: the security-officer check-in, reminders to
 * units that have not acknowledged a task, and reassignment of tasks from units that stay silent. It also notices when
 * nothing has run for a long time: then the computer slept, no SOS came in, and the control room has to know.
 */
public final class Watchdog {
    /** Seconds between checks. */
    public static final int PERIOD_SECONDS = 15;
    /** If the checks have not run for longer than this, the computer slept. */
    static final int SLEPT_SECONDS = 90;

    private final CrowdMonitor monitor;
    // the time that has passed, which summer time does not change
    private final LongSupplier millis;
    // when the checks ran last, 0 before the first time
    private long last;
    // the timer thread, null while stopped
    private volatile Thread thread;

    /** @param monitor the monitor to check */
    public Watchdog(CrowdMonitor monitor) {
        this(monitor, System::currentTimeMillis);
    }

    Watchdog(CrowdMonitor monitor, LongSupplier millis) {
        this.monitor = monitor;
        this.millis = millis;
    }

    /** Runs the checks once. */
    void check() {
        long now = millis.getAsLong(), pause = last == 0 ? 0 : (now - last) / 1000;
        last = now;
        if (pause > SLEPT_SECONDS) monitor.slept(pause);
        monitor.tick();
    }

    /** Starts the timer (a daemon thread). Does nothing if it is already running. */
    public synchronized void start() {
        if (thread != null) return;
        Thread t = new Thread(
                () -> {
                    while (thread == Thread.currentThread()) {
                        try {
                            Thread.sleep(PERIOD_SECONDS * 1000L);
                        } catch (InterruptedException e) {
                            return;
                        }
                        try {
                            check();
                        } catch (Throwable e) { // whatever it was, the checks must go on
                            Log.error("the automatic checks failed", e);
                        }
                    }
                },
                "watchdog");
        t.setDaemon(true);
        thread = t;
        last = millis.getAsLong();
        monitor.checks.watched(true);
        t.start();
    }

    /** Stops the timer. */
    public synchronized void stop() {
        Thread t = thread;
        thread = null;
        monitor.checks.watched(false);
        if (t != null) t.interrupt();
    }
}

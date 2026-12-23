package crowdwatch.core;

import crowdwatch.ds.Queue;
import crowdwatch.util.Log;

/**
 * Calls one listener on a background thread of its own, in the order the calls were posted.
 * <p>
 * The monitor posts alerts and change notices here instead of calling the listener while it holds its lock. A slow
 * listener (a PA system, a screen) therefore delays only itself, never the sensors, the dispatch rules, the other
 * terminals or the other listeners. It may call back into the monitor safely, because it does not run under its lock.
 */
final class EventDispatcher {
    /** Calls that may wait; a listener this far behind is stuck, and more would only fill the memory. */
    static final int MAX_WAITING = 10_000;

    private final String name;
    private final int max;
    private final Queue<Runnable> queue = new Queue<>();
    // posted tasks not finished yet (queued or running)
    private int pending;
    // the delivery thread, started on first use
    private Thread thread;
    private boolean closed;
    // calls left out since the listener got stuck
    private int left;

    /** @param name for the thread and the log, for example what is being told */
    EventDispatcher(String name) {
        this(name, MAX_WAITING);
    }

    EventDispatcher(String name, int max) {
        this.name = name;
        this.max = max;
    }

    /** Adds a task at the end of the queue; never blocks the caller. If the listener is stuck, the task is left out. */
    synchronized void post(Runnable task) {
        if (closed) return;
        if (pending >= max) {
            if (left++ == 0) Log.error(name + " is stuck: it is left out until it has caught up", null);
            return;
        }
        left = 0;
        queue.enqueue(task);
        pending++;
        if (thread == null) {
            thread = new Thread(this::run, "crowdwatch-" + name);
            thread.setDaemon(true);
            thread.start();
        }
        notifyAll();
    }

    /** Ends the thread after the call it is in; what is still queued is dropped. */
    synchronized void close() {
        closed = true;
        while (!queue.isEmpty()) {
            queue.dequeue();
            pending--;
        }
        notifyAll();
    }

    /**
     * Delivery loop: waits for a task, runs it outside the lock, then counts it as done.
     * A listener that fails, in whatever way, is reported and does not stop later deliveries.
     */
    private void run() {
        while (true) {
            Runnable task;
            synchronized (this) {
                while (queue.isEmpty()) {
                    if (closed) return;
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                task = queue.dequeue();
            }
            try {
                task.run();
            } catch (Throwable e) {
                Log.error(name + " failed", e);
            }
            synchronized (this) {
                pending--;
                notifyAll();
            }
        }
    }

    /**
     * Waits until every posted task has been delivered.
     *
     * @param timeoutMillis longest time to wait
     * @return true if all tasks finished, false if the time ran out
     */
    synchronized boolean awaitIdle(long timeoutMillis) throws InterruptedException {
        long end = System.nanoTime() + timeoutMillis * 1_000_000;
        while (pending > 0) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) return false;
            wait(left);
        }
        return true;
    }
}

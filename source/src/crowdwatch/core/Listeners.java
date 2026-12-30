package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Alert;

/**
 * The monitor's listeners, each called on a thread of its own ({@link EventDispatcher}): a slow or broken one holds up
 * only itself. The monitor holds its lock around every call except {@link #awaitIdle}.
 */
final class Listeners {
    /** One listener, its thread, and whether a change notice for it is queued already. */
    private static final class Lane {
        final MonitorListener listener;
        final EventDispatcher events;
        boolean changePending;

        Lane(MonitorListener listener) {
            this.listener = listener;
            this.events = new EventDispatcher("listener " + listener.getClass().getName());
        }

        synchronized boolean takeChange(boolean pending) {
            boolean was = changePending;
            changePending = pending;
            return !was;
        }
    }

    private final LinkedList<Lane> lanes = new LinkedList<>();

    void add(MonitorListener l) {
        lanes.addLast(new Lane(l));
    }

    /** From now on the listener is not called any more (a call it is in now may still finish). */
    void remove(MonitorListener l) {
        for (Lane lane : lanes.toArray(new Lane[0]))
            if (lane.listener == l) {
                lanes.remove(lane);
                lane.events.close();
                return;
            }
    }

    void alert(Alert a) {
        for (Lane lane : lanes) lane.events.post(() -> lane.listener.onAlert(a));
    }

    /** Queues a change notice for every listener that has none queued, so a burst of updates causes a single call. */
    void changed() {
        for (Lane lane : lanes)
            if (lane.takeChange(true))
                lane.events.post(() -> {
                    // first, so a change that comes in while the listener reads is told again
                    lane.takeChange(false);
                    lane.listener.onChange();
                });
    }

    /** @return every listener's queue, to wait for them without the monitor's lock */
    EventDispatcher[] queues() {
        LinkedList<EventDispatcher> out = new LinkedList<>();
        for (Lane lane : lanes) out.addLast(lane.events);
        return out.toArray(new EventDispatcher[0]);
    }
}

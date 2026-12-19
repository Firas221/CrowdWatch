package crowdwatch.core;

import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * Hands unit messages and public announcements to the delivery channels (radio gateway, console
 * relay). Channels run on the monitor's event thread, outside its lock; a failure raises a DELIVERY
 * alert. While the monitor stands by, nothing goes out.
 */
final class UnitDelivery {
    private final CrowdMonitor m;
    private final EventDispatcher events;
    // registered channels
    private final LinkedList<UnitChannel> channels = new LinkedList<>();
    // why the monitor is standing by (another server may be in charge), or null while it is in charge
    private volatile String standingBy;

    UnitDelivery(CrowdMonitor m, EventDispatcher events) {
        this.m = m;
        this.events = events;
    }

    /** @return true if at least one channel (a radio) is connected */
    boolean hasChannels() {
        return !channels.isEmpty();
    }

    /** Queues a message for every channel, unless there are none or the monitor stands by. */
    void send(Unit u, UnitMessage msg) {
        if (channels.isEmpty() || standingBy != null) return;
        post(channels.toArray(new UnitChannel[0]), u, msg);
    }

    // delivers on the event thread
    private void post(UnitChannel[] cs, Unit u, UnitMessage msg) {
        events.post(() -> {
            for (UnitChannel c : cs) {
                try {
                    c.deliver(u, msg);
                } catch (Exception e) {
                    failed(c.name(), msg.kind + " for " + u.id, u.id, e, ": reach the unit another way");
                }
            }
        });
    }

    // called on the event thread when a channel could not deliver: tells the control room
    private void failed(String channel, String what, String ref, Exception e, String advice) {
        try (CrowdMonitor.Hold lockHeld = m.write()) {
            m.alert(
                    AlertKind.DELIVERY,
                    ref,
                    what + " not delivered via " + channel + " (" + e.getMessage() + ")" + advice);
            m.changed();
        }
    }

    /** @see CrowdMonitor#addChannel */
    void add(UnitChannel c) {
        channels.addLast(c);
        if (standingBy == null) resendOpenTasks(new UnitChannel[] {c});
    }

    /** @see CrowdMonitor#removeChannel */
    void remove(UnitChannel c) {
        channels.remove(c);
    }

    // sends every open task that has not been acknowledged yet to the given channels
    private void resendOpenTasks(UnitChannel[] cs) {
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.ASSIGNED || i.acknowledged != null) continue;
            Unit u = m.findUnit(i.unitId);
            if (u == null) continue;
            MessageKind kind = i.category == m.sosCategory() ? MessageKind.SOS : MessageKind.TASK;
            post(cs, u, new UnitMessage(m.now(), kind, i.id, m.taskText(i, u)));
        }
    }

    /** @see CrowdMonitor#standBy */
    void standBy(String why) {
        standingBy = why == null ? "standing by" : why;
    }

    /** @see CrowdMonitor#takeCharge */
    void takeCharge() {
        if (standingBy == null) return;
        standingBy = null;
        if (!channels.isEmpty()) resendOpenTasks(channels.toArray(new UnitChannel[0]));
    }

    /** @return why the monitor is standing by, or null while it is in charge */
    String standingBy() {
        return standingBy;
    }

    /** Hands a public message (signs, PA) to every channel, on the event thread. */
    void announce(String text) {
        if (channels.isEmpty() || standingBy != null) return;
        UnitChannel[] cs = channels.toArray(new UnitChannel[0]);
        events.post(() -> {
            for (UnitChannel c : cs) {
                try {
                    c.announce(text);
                } catch (Exception e) {
                    failed(c.name(), "Public message", "signs", e, "");
                }
            }
        });
    }
}

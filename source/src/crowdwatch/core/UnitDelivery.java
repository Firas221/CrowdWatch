package crowdwatch.core;

import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * Hands unit messages and public announcements to the delivery channels (radio gateway, console relay), each of which has
 * an {@link Outbox} of its own that delivers, tries again and tells the control room what did not arrive. While the
 * monitor stands by, nothing goes out. The monitor holds its write lock around every call that is not marked otherwise.
 */
final class UnitDelivery {
    private final CrowdMonitor m;
    // one per channel; replaced as a whole, so it can be read without the monitor's lock
    private volatile Outbox[] outboxes = {};
    // why the monitor is standing by (another server may be in charge), or null while it is in charge
    private volatile String standingBy;
    /** Milliseconds in a second of waiting before the next try; the tests make it shorter. */
    long second = 1000;

    UnitDelivery(CrowdMonitor m) {
        this.m = m;
    }

    /** @return true if at least one channel (a radio) is connected */
    boolean hasChannels() {
        return outboxes.length > 0;
    }

    /** Queues a message for every channel, unless there are none or the monitor stands by. */
    void send(Unit u, UnitMessage msg, String about) {
        if (standingBy != null) return;
        for (Outbox o : outboxes) o.post(u, msg, about);
    }

    /** Hands a public message (signs, PA) to every channel. */
    void announce(String text) {
        if (standingBy != null) return;
        for (Outbox o : outboxes) o.announce(text);
    }

    /** Orders of a kind that no longer hold are not tried again. */
    void dropFailed(MessageKind kind) {
        for (Outbox o : outboxes) o.dropFailed(kind);
    }

    /** @see CrowdMonitor#addChannel */
    void add(UnitChannel c) {
        Outbox o = new Outbox(m, c, second);
        Outbox[] all = new Outbox[outboxes.length + 1];
        System.arraycopy(outboxes, 0, all, 0, outboxes.length);
        all[outboxes.length] = o;
        outboxes = all;
        if (standingBy == null) sendWhatHolds(o);
    }

    /** @see CrowdMonitor#removeChannel */
    void remove(UnitChannel c) {
        crowdwatch.ds.LinkedList<Outbox> keep = new crowdwatch.ds.LinkedList<>();
        for (Outbox o : outboxes)
            if (o.channel == c) o.close();
            else keep.addLast(o);
        outboxes = keep.toArray(new Outbox[0]);
    }

    /**
     * Sends what holds now to a channel that may not have got it (this server just started or took over): every open task
     * that has not been acknowledged yet, who holds people back or has to get out of a danger, and the orders of an evacuation in
     * progress. Twice is better than never.
     */
    private void sendWhatHolds(Outbox o) {
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.ASSIGNED || i.acknowledged != null) continue;
            Unit u = m.findUnit(i.unitId);
            if (u == null) continue;
            MessageKind kind = i.category == m.sos ? MessageKind.SOS : MessageKind.TASK;
            o.post(u, new UnitMessage(m.now(), kind, i.id, m.dispatch.order(i, u), m.orderSign(i)), i.toString());
        }
        m.rules.standingOrders((u, about, order) -> o.post(u, new UnitMessage(m.now(), MessageKind.HOLD, 0, order), about));
        for (Unit u : m.unitTree().inOrder()) {
            String order = m.evacuationOrder(u);
            if (order != null) o.post(u, new UnitMessage(m.now(), MessageKind.EVACUATE, 0, order), "");
        }
    }

    /** @see CrowdMonitor#standBy (needs no lock: it must work at once, whatever the monitor is doing) */
    void standBy(String why) {
        standingBy = why == null ? "standing by" : why;
        for (Outbox o : outboxes) o.clear();
    }

    /** @see CrowdMonitor#takeCharge */
    void takeCharge() {
        if (standingBy == null) return;
        standingBy = null;
        for (Outbox o : outboxes) sendWhatHolds(o);
    }

    /** @return why the monitor is standing by, or null while it is in charge (needs no lock) */
    String standingBy() {
        return standingBy;
    }

    /** Run by every tick: a channel that hangs reports nothing, so somebody else must. */
    void watch() {
        for (Outbox o : outboxes) {
            String stuck = o.stuck();
            if (stuck != null) m.alert(AlertKind.DELIVERY, "units", stuck);
        }
    }

    /** Waits until every channel has delivered or failed; without the monitor's lock. */
    boolean awaitIdle(long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000;
        for (Outbox o : outboxes) if (!o.awaitIdle((end - System.nanoTime()) / 1_000_000)) return false;
        return true;
    }

    /**
     * Sends a message to a unit: stores it in the unit's inbox (shown on its device) and queues it
     * for every delivery channel. Channels have their own threads, outside the lock; a failure
     * raises a DELIVERY alert.
     */
    void tell(Unit u, MessageKind kind, Incident i, String text) {
        tell(u, kind, i, text, i == null ? "" : i.toString());
    }

    /**
     * Sends a message to a unit. {@code about} is what it concerns: if an earlier order of the same kind about the same
     * could not be delivered yet, this one takes its place.
     */
    void tell(Unit u, MessageKind kind, Incident i, String text, String about) {
        UnitMessage msg = new UnitMessage(m.now(), kind, i == null ? 0 : i.id, text, i == null ? "" : m.orderSign(i));
        u.receive(msg);
        m.phones.sent(u, msg);
        send(u, msg, about);
    }
}

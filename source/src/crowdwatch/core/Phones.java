package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Which units hear what is sent to their phones. The page on a scout's phone asks the server every three seconds what is
 * new. A phone that sleeps in a pocket, has an empty battery or no network does not ask, and nobody would notice until the
 * task was not acknowledged. So
 * <ul>
 * <li>a unit whose phone is silent counts as {@link #delay} minutes further away when somebody is sent,
 * <li>if it is sent all the same, the control room is told at once to call it by radio ({@link #call}),
 * <li>and every order that a phone has not fetched after {@link #FETCH_SECONDS} seconds is reported, once ({@link #watch}).
 * </ul>
 * A venue where no phone is in use, or that has a radio gateway, is not concerned: its units are reached in another way. The
 * monitor holds its write lock around every call but {@link #seen}, which many phones make side by side.
 */
final class Phones {
    /** A phone that has not asked for this long is silent. */
    static final int SILENT_SECONDS = ConsoleRelay.DEVICE_ONLINE_SECONDS;
    /** An order that was not fetched for this long is reported. */
    static final int FETCH_SECONDS = 20;
    /** After a start the phones get this long to come back before one counts as silent. */
    static final int SETTLE_SECONDS = 60;
    /** Phones are in use if one has asked in the last hours. */
    static final int IN_USE_HOURS = 12;
    /** A phone that stays silent is mentioned after this many minutes, and such mentions are at least so far apart. */
    static final int LONG_SILENT_MINUTES = 5, MENTIONS_APART_MINUTES = 10;

    private static final int MAX_OPEN = 2000;

    /** An order of which it is not known yet whether the phone has fetched it. */
    private record Open(Unit unit, UnitMessage order) {}

    private final CrowdMonitor m;
    // since when phones have been able to ask, and when one did for the last time; null while no phone is in use
    private volatile LocalDateTime first, last;
    private final LinkedList<Open> open = new LinkedList<>();
    // units whose long silence was mentioned already, and when somebody's was mentioned last
    private final LinkedList<String> mentioned = new LinkedList<>();
    private LocalDateTime lastMention;

    Phones(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        first = last = lastMention = null;
        open.clear();
        mentioned.clear();
    }

    /** A unit's phone has asked what is new, and got everything that was sent to it before. */
    void seen(Unit u) {
        LocalDateTime now = m.now();
        u.phoneSeen = now;
        last = now;
        if (first == null) first = now;
    }

    /** @return when a phone asked for the last time, or null; the database keeps it */
    LocalDateTime last() {
        return last;
    }

    /** After a restart: phones were in use before it, and one that does not come back is as silent as one that fell asleep. */
    void restore(LocalDateTime asked) {
        last = asked;
        first = m.now();
    }

    /** The server could not be reached for a while: that a phone has not asked meanwhile says nothing about the phone. */
    void comeBack() {
        if (first != null) first = m.now();
    }

    private boolean inUse() {
        LocalDateTime f = first, l = last, now = m.now();
        return f != null
                && m.venue().gateway == null
                && WallTime.between(f, now).getSeconds() >= SETTLE_SECONDS
                && WallTime.between(l, now).toHours() < IN_USE_HOURS;
    }

    /** @return true if a unit does not hear what is sent to it, unless somebody calls it by radio */
    boolean silent(Unit u) {
        LocalDateTime seen = u.phoneSeen;
        return inUse() && (seen == null || WallTime.between(seen, m.now()).getSeconds() >= SILENT_SECONDS);
    }

    /** @return the minutes that are likely lost if this unit is sent: until its silence is noticed, twice; 0 if it hears */
    int delay(Unit u) {
        return silent(u) ? 2 * m.venue().ackMinutes : 0;
    }

    /** @return whole minutes since the unit's phone has asked, or -1 if it never did */
    long minutes(Unit u) {
        return u.phoneSeen == null ? -1 : WallTime.between(u.phoneSeen, m.now()).toMinutes();
    }

    /** Remembers a message until the phone has fetched it. */
    void sent(Unit u, UnitMessage order) {
        if (first == null || order.kind == MessageKind.RELEASED || order.kind == MessageKind.SHIFT) return;
        if (open.size() >= MAX_OPEN) open.removeFirst();
        open.addLast(new Open(u, order));
    }

    /**
     * @return "CALL A03 BY RADIO NOW: its phone has been silent for 12 min", or "" if the unit hears its phone. Whoever reads
     *     this is told; the same order is not reported again
     */
    String call(Unit u) {
        if (!silent(u)) return "";
        forget(u);
        long min = minutes(u);
        return "CALL " + u.id + " BY RADIO NOW: "
                + (min < 0
                        ? "it has no phone connected"
                        : "its phone has been silent for " + (min < 1 ? "less than a minute" : min + " min"));
    }

    /** @return " CALL BY RADIO, their phones are silent: A03, A05." for those units on duty that do not hear, or "" */
    String callAll() {
        LinkedList<String> who = new LinkedList<>();
        for (Unit u : m.unitTree().inOrder())
            if (onDuty(u) && silent(u)) {
                who.addLast(u.id);
                forget(u);
            }
        return who.isEmpty() ? "" : " CALL BY RADIO, their phones are silent: " + AutoRules.join(who) + ".";
    }

    private void forget(Unit u) {
        for (Open o : open.toArray(new Open[0])) if (o.unit == u) open.remove(o);
    }

    private static boolean onDuty(Unit u) {
        return u.status == UnitStatus.AVAILABLE || u.status == UnitStatus.BUSY;
    }

    /** @return how many units on duty do not hear what is sent to them */
    int silentCount() {
        int n = 0;
        for (Unit u : m.unitTree().inOrder()) if (onDuty(u) && silent(u)) n++;
        return n;
    }

    /** Reports orders that were not fetched, and phones that have been silent for long. */
    void watch(LocalDateTime t) {
        reportUnheard(t);
        mentionLongSilent(t);
    }

    private void reportUnheard(LocalDateTime t) {
        if (!inUse()) return;
        // kind -> units
        LinkedList<MessageKind> kinds = new LinkedList<>();
        LinkedList<LinkedList<String>> units = new LinkedList<>();
        int n = 0;
        for (Open o : open.toArray(new Open[0])) {
            LocalDateTime seen = o.unit.phoneSeen;
            boolean fetched = seen != null && seen.isAfter(o.order.time);
            if (!fetched && WallTime.between(o.order.time, t).getSeconds() < FETCH_SECONDS) continue;
            open.remove(o);
            if (fetched || !onDuty(o.unit)) continue;
            n++;
            int k = 0;
            for (MessageKind x : kinds) {
                if (x == o.order.kind) break;
                k++;
            }
            if (k == kinds.size()) {
                kinds.addLast(o.order.kind);
                units.addLast(new LinkedList<>());
            }
            if (!units.get(k).contains(o.unit.id)) units.get(k).addLast(o.unit.id);
        }
        if (n == 0) return;
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < kinds.size(); k++)
            sb.append(k == 0 ? "" : "; ")
                    .append(kinds.get(k))
                    .append(" for ")
                    .append(AutoRules.join(units.get(k)));
        m.alert(
                AlertKind.DELIVERY,
                "phones",
                n + " order(s) not heard, because the phone is silent: " + sb + ". Call them by radio");
    }

    private void mentionLongSilent(LocalDateTime t) {
        LinkedList<String> now = new LinkedList<>();
        for (Unit u : m.unitTree().inOrder()) {
            boolean quiet = onDuty(u) && u.phoneSeen != null && silent(u) && minutes(u) >= LONG_SILENT_MINUTES;
            if (!quiet) mentioned.remove(u.id);
            else if (!mentioned.contains(u.id)) now.addLast(u.id);
        }
        if (now.isEmpty()
                || lastMention != null && WallTime.between(lastMention, t).toMinutes() < MENTIONS_APART_MINUTES) return;
        for (String id : now) mentioned.addLast(id);
        lastMention = t;
        m.alert(
                AlertKind.SYSTEM,
                "phones",
                "Phone silent for more than " + LONG_SILENT_MINUTES + " min: " + AutoRules.join(now)
                        + ". Orders reach them only if you call them by radio");
    }

    /**
     * A person on the unit answered (acknowledge, on scene, SOS). An UNREACHABLE unit becomes
     * AVAILABLE again and can take waiting incidents.
     */
    void contact(Unit u) {
        u.lastContact = m.now();
        if (u.status == UnitStatus.UNREACHABLE) {
            u.status = UnitStatus.AVAILABLE;
            u.history.addLast(new HistoryEntry(m.now(), "Answered again: AVAILABLE"));
            m.alert(AlertKind.SYSTEM, u.id, u.id + " is reachable again");
            m.dispatchWaiting();
        }
    }

    /** A phone asked for its tasks, so it is there. */
    void polled(String unitId) {
        Unit u = m.findUnit(unitId);
        if (u == null) return;
        u.lastContact = m.now();
        seen(u);
    }
}

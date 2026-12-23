package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import crowdwatch.util.Http;
import crowdwatch.util.Log;

/**
 * The messages on their way over one channel (a radio gateway, the console's radio relay). A channel may be slow, refuse
 * or hang: it only ever delays its own messages.
 * <ul>
 * <li>Different units are told side by side, as many at a time as the channel allows; one unit gets its orders in the
 *     order they were given.</li>
 * <li>An SOS goes first, then orders, then news (broadcasts, lookouts, shifts), and news never takes every line, so an
 *     SOS does not wait behind a message to all units on a gateway that hangs.</li>
 * <li>What could not be delivered is tried again after 5 seconds, then more slowly, until it is delivered, a newer order
 *     takes its place, or {@link #GIVE_UP_MINUTES} minutes are over.</li>
 * <li>The control room is told at once which units must be reached another way, and again when they were reached after
 *     all. Many failures at the same time are one alert, not one each.</li>
 * </ul>
 */
final class Outbox {
    /** How long a message is tried. After that an order is too old to be followed without asking. */
    static final int GIVE_UP_MINUTES = 10;
    // seconds until the next try, the last one for all further tries
    private static final int[] AGAIN = {5, 10, 20, 40, 60};
    // seconds in which failures are collected for one alert, and at least between two alerts
    private static final int COLLECT = 1, APART = 10;
    // units named for one kind of message in an alert
    private static final int NAMED = 12;
    private static final int IDLE_MILLIS = 30_000;

    private enum Rank {
        SOS,
        ORDER,
        NEWS
    }

    /** One message to a unit, or to the public signs (unit null). */
    private static final class Item {
        final Unit unit;
        final UnitMessage message;
        // the public message (a unit's text stays in its message, so it is erased with it)
        final String announcement;
        final String about;
        final long posted = System.nanoTime();
        // when it may be tried (again), and since when it is being sent
        long due = posted, started;
        int tries;
        // told: the control room knows that it failed; last: no further try
        boolean running, told, last;

        Item(Unit unit, UnitMessage message, String announcement, String about) {
            this.unit = unit;
            this.message = message;
            this.announcement = announcement;
            this.about = about;
        }

        Rank rank() {
            if (message == null) return Rank.NEWS;
            return switch (message.kind) {
                case SOS, SOS_NEARBY -> Rank.SOS;
                    // the end of a task belongs to the orders, or "you are free" would follow the next task
                case TASK, REMINDER, BACKUP, EVACUATE, HOLD, CANCELLED, RELEASED -> Rank.ORDER;
                default -> Rank.NEWS;
            };
        }

        String to() {
            return unit == null ? "PUBLIC" : unit.id;
        }

        String name() {
            return unit == null ? "Public message" : message.kind + " for " + unit.id;
        }

        /** @return true if this message, which failed before, is pointless once the newer one is given */
        boolean replacedBy(Item newer) {
            if (tries == 0 || unit == null || newer.unit != unit) return false;
            MessageKind now = newer.message.kind;
            if (now == MessageKind.CANCELLED || now == MessageKind.RELEASED)
                return message.incidentId == newer.message.incidentId && message.incidentId != 0;
            return now == message.kind
                    && about.equals(newer.about)
                    && (now == MessageKind.EVACUATE
                            || now == MessageKind.MOVE
                            || now == MessageKind.HOLD
                            || now == MessageKind.LOOKOUT);
        }
    }

    private final CrowdMonitor m;
    final UnitChannel channel;
    // milliseconds in a "second" of waiting (the tests make it shorter)
    private final long second;

    // Everything below is guarded by this outbox. Its lock may be taken while the monitor's is held, never the other
    // way round.
    private final LinkedList<Item> items = new LinkedList<>();
    private final AVLTree<String, Item> underWay = new AVLTree<>(); // unit -> the message it is being sent
    private int lines, running;
    private boolean closed;
    // for the next alert: failed for the first time, given up, delivered after all; and when it is due (0: nothing to say)
    private LinkedList<Item> failed = new LinkedList<>(), lost = new LinkedList<>(), late = new LinkedList<>();
    private String why;
    private long sayAt, lastSaid, saidStuck;
    private boolean saying;

    Outbox(CrowdMonitor m, UnitChannel channel, long second) {
        this.m = m;
        this.channel = channel;
        this.second = second;
        lastSaid = saidStuck = System.nanoTime() - nanos(24 * 3600);
    }

    private long nanos(long seconds) {
        return seconds * second * 1_000_000;
    }

    /** Queues a message for a unit. {@code about} is what the order concerns: a newer one about the same replaces it. */
    void post(Unit unit, UnitMessage message, String about) {
        post(new Item(unit, message, null, about));
    }

    /** Queues an approved public message for the signs and the PA. */
    void announce(String text) {
        post(new Item(null, null, text, "signs"));
    }

    private synchronized void post(Item i) {
        if (closed) return;
        drop(old -> old.replacedBy(i));
        items.addLast(i);
        if (lines < all() && lines - running < items.size() - running) {
            lines++;
            Thread t = new Thread(this::work, "crowdwatch-out-" + channel.name());
            t.setDaemon(true);
            t.start();
        }
        notifyAll();
    }

    private int all() {
        return Math.max(1, channel.parallel());
    }

    /** Drops orders of a kind that wait for another try, because they no longer hold (the evacuation is over). */
    synchronized void dropFailed(MessageKind kind) {
        drop(i -> i.tries > 0 && i.message != null && i.message.kind == kind);
    }

    /** Drops everything that is not being sent right now: another server is in charge and sends it. */
    synchronized void clear() {
        drop(i -> true);
        for (Item i : items) i.last = true;
        failed = new LinkedList<>();
        lost = new LinkedList<>();
        late = new LinkedList<>();
        sayAt = 0;
        notifyAll();
    }

    /** The channel is not used any more. */
    synchronized void close() {
        closed = true;
        clear();
    }

    private void drop(java.util.function.Predicate<Item> which) {
        for (Item i : items.toArray(new Item[0])) if (!i.running && which.test(i)) items.remove(i);
    }

    // ---------------------------------------------------------------- the lines (one thread each)

    /** One line: takes the next message that may go and delivers it, or tells the control room what it must know. */
    private void work() {
        while (true) {
            Item i = null;
            String[][] alerts;
            synchronized (this) {
                while ((alerts = takeAlerts()) == null && (i = next()) == null)
                    if (!pause()) {
                        lines--;
                        return;
                    }
                if (i != null) {
                    i.running = true;
                    i.started = System.nanoTime();
                    running++;
                    underWay.insert(i.to(), i);
                }
            }
            if (i != null) deliver(i);
            else say(alerts);
        }
    }

    /**
     * The message to send now: the most urgent one whose unit is not being told something already, or null. If the unit
     * has older orders waiting, the oldest of them goes first, so orders never arrive in the wrong order.
     */
    private Item next() {
        long now = System.nanoTime();
        for (Item i : items.toArray(new Item[0]))
            if (i.tries == 0 && !i.running && now - i.posted > nanos(GIVE_UP_MINUTES * 60)) giveUp(i, "too late");
        Item best = null;
        Rank rank = null;
        AVLTree<String, Item> oldest = new AVLTree<>();
        for (Item i : items) {
            if (i.running || i.due - now > 0 || underWay.search(i.to()) != null) continue;
            String line = i.to() + (i.rank() == Rank.NEWS ? " news" : "");
            Item first = oldest.search(line);
            if (first == null) oldest.insert(line, first = i);
            if ((rank == null || i.rank().compareTo(rank) < 0) && free(i.rank())) {
                best = first;
                rank = i.rank();
            }
        }
        return best;
    }

    // one line is always left for an SOS, and half of them for orders, if the channel has several
    private boolean free(Rank r) {
        return running < (r == Rank.SOS ? all() : Math.max(1, r == Rank.ORDER ? all() - 1 : all() / 2));
    }

    /** Waits for something to do. @return false if there was nothing for a while, so the line can end */
    private boolean pause() {
        if (closed) return false;
        long now = System.nanoTime(), wait = Long.MAX_VALUE;
        for (Item i : items) if (!i.running && i.due - now > 0) wait = Math.min(wait, i.due - now);
        if (sayAt != 0 && !saying) wait = Math.min(wait, Math.max(0, sayAt - now));
        boolean nothing = wait == Long.MAX_VALUE;
        try {
            wait(nothing ? IDLE_MILLIS : wait / 1_000_000 + 1);
        } catch (InterruptedException e) {
            return false;
        }
        return !nothing || System.nanoTime() - now < IDLE_MILLIS * 1_000_000L;
    }

    private void deliver(Item i) {
        String problem = null;
        try {
            if (i.unit == null) channel.announce(i.announcement);
            else channel.deliver(i.unit, i.message);
        } catch (Throwable e) { // whatever goes wrong in a channel must not end the line
            problem = Http.why(e);
            if (e instanceof Error || e instanceof RuntimeException) Log.error(channel.name() + " failed", e);
        }
        synchronized (this) {
            i.running = false;
            i.tries++;
            running--;
            underWay.delete(i.to());
            if (problem == null) {
                items.remove(i);
                if (i.told) say(late, i);
            } else if (i.last || replaced(i)) items.remove(i);
            else if (System.nanoTime() - i.posted > nanos(GIVE_UP_MINUTES * 60)) giveUp(i, problem);
            else {
                i.due = System.nanoTime() + nanos(AGAIN[Math.min(i.tries, AGAIN.length) - 1]);
                why = problem;
                if (!i.told) say(failed, i);
                i.told = true;
            }
            notifyAll();
        }
    }

    // a newer order came in while this one was being sent
    private boolean replaced(Item i) {
        for (Item n : items) if (n != i && n.posted - i.posted > 0 && i.replacedBy(n)) return true;
        return false;
    }

    private void giveUp(Item i, String problem) {
        items.remove(i);
        why = problem;
        say(lost, i);
    }

    // ---------------------------------------------------------------- what the control room is told

    private void say(LinkedList<Item> list, Item i) {
        list.addLast(i);
        if (sayAt == 0) sayAt = Math.max(System.nanoTime() + nanos(COLLECT), lastSaid + nanos(APART));
    }

    /** @return the alerts that are due, {ref, text} each, or null; the caller then says them */
    private String[][] takeAlerts() {
        if (sayAt == 0 || saying || System.nanoTime() - sayAt < 0) return null;
        LinkedList<String[]> out = new LinkedList<>();
        String via = " via " + channel.name(), what = " (" + why + ")";
        if (failed.size() == 1) {
            Item i = failed.getFirst();
            out.addLast(new String[] {
                i.unit == null ? "signs" : i.unit.id,
                i.name() + " not delivered" + via + what
                        + (i.unit == null ? "" : ": reach the unit another way") + ". It is tried again" + more()
            });
        } else if (!failed.isEmpty())
            out.addLast(new String[] {
                "units",
                failed.size() + " messages not delivered" + via + what + ": reach the units another way: "
                        + which(failed) + ". They are tried again" + more()
            });
        if (!lost.isEmpty())
            out.addLast(new String[] {
                "units",
                "GIVEN UP after " + GIVE_UP_MINUTES + " min" + via + what + ": " + which(lost)
                        + ". They never got it: reach them another way"
            });
        if (!late.isEmpty())
            out.addLast(new String[] {
                late.size() == 1 && late.getFirst().unit != null ? late.getFirst().unit.id : "units",
                which(late) + ": delivered" + via + " after all, up to "
                        + (System.nanoTime() - late.getFirst().posted) / 1_000_000_000 + " s late"
            });
        failed = new LinkedList<>();
        lost = new LinkedList<>();
        late = new LinkedList<>();
        sayAt = 0;
        lastSaid = System.nanoTime();
        saying = true;
        return out.toArray(new String[0][]);
    }

    // messages nobody has tried yet, so that the control room sees at once how much hangs behind the first failure
    private String more() {
        int n = 0;
        for (Item i : items) if (i.tries == 0 && !i.running) n++;
        return n == 0 ? "" : "; " + n + " more are waiting";
    }

    private void say(String[][] alerts) {
        try (CrowdMonitor.Hold lockHeld = m.write()) {
            for (String[] a : alerts) m.alert(AlertKind.DELIVERY, a[0], a[1]);
            m.changed();
        }
        synchronized (this) {
            saying = false;
            notifyAll();
        }
    }

    /** @return the messages by kind: "SOS for A01; EVACUATE for A02, A03 and 7 more" */
    private static String which(LinkedList<Item> list) {
        StringBuilder sb = new StringBuilder();
        for (Item i : list) if (i.unit == null && sb.length() == 0) sb.append("public message");
        for (MessageKind k : MessageKind.values()) {
            LinkedList<String> units = new LinkedList<>();
            for (Item i : list)
                if (i.message != null && i.message.kind == k && !units.contains(i.unit.id)) units.addLast(i.unit.id);
            if (units.isEmpty()) continue;
            int more = units.size() - NAMED;
            while (units.size() > NAMED) units.removeLast();
            sb.append(sb.length() == 0 ? "" : "; ").append(k).append(" for ").append(AutoRules.join(units));
            if (more > 0) sb.append(" and ").append(more).append(" more");
        }
        return sb.toString();
    }

    /**
     * Run by every tick of the monitor, for a channel that neither delivers nor fails.
     *
     * @return what to tell the control room, at most every 10 minutes, or null
     */
    synchronized String stuck() {
        long now = System.nanoTime();
        Item longest = null;
        for (Item i : items) if (i.running && (longest == null || i.started - longest.started < 0)) longest = i;
        if (longest == null || now - longest.started < nanos(60) || now - saidStuck < nanos(600)) return null;
        saidStuck = now;
        return channel.name() + " hangs: " + longest.name() + " has been under way for "
                + (now - longest.started) / nanos(60) + " min and " + (items.size() - running)
                + " more are waiting. Reach the units another way";
    }

    /**
     * Waits until nothing is being sent, due to be sent, or still to be told (a later try does not count).
     *
     * @return false if that was not so within the time
     */
    synchronized boolean awaitIdle(long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000;
        while (!idle()) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) return false;
            wait(Math.min(left, 100));
        }
        return true;
    }

    private boolean idle() {
        if (running > 0 || sayAt != 0 || saying) return false;
        long now = System.nanoTime();
        for (Item i : items) if (i.due - now <= 0) return false;
        return true;
    }
}

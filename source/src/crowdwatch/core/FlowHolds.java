package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;

/**
 * Holds people back in front of an area that is too full: the units next to it are told to slow whoever goes there, and a public
 * message that asks people to wait is drafted.
 * <p>
 * An area that is too full is a danger of its own, so this goes on while another part of the venue is evacuated. Every passage
 * into the area is looked at by itself ({@link #order}): whoever leaves a danger or a zone is let through, nobody is let into
 * one, and everybody else is held back as before. Whoever stands in a dangerous area itself is told to get out ({@link
 * Dangers#getOut}). Who was told anything about an area hears of every change, so that the last word is always the right one: when
 * all is over, people are held back again if the area is still too full. The monitor holds its write lock around every call.
 */
final class FlowHolds {
    /** What a unit does about people who go from where it stands into an area, or who are in the same one. */
    private enum Order {
        /** The area is too full: slow them. */
        HOLD,
        /** It is too full, but they have to leave through it. */
        LET,
        /** It is dangerous or being evacuated: let nobody in. */
        STOP,
        /** It is dangerous, and the unit stands in it: get out, with everybody. */
        LEAVE,
        /** It was told so, and is out: it still has to hear that the place is safe again; and to get out again if it goes back. */
        LEFT,
        NORMAL
    }

    /** What a unit was told last about people who go into an area. */
    private record Word(String unit, String area, Order order) {}

    private final CrowdMonitor m;
    private final PublicSigns signs;
    // by "unit|area"; nothing for a unit that was never told anything about the area
    private final AVLTree<String, Word> told = new AVLTree<>();
    // the areas about which somebody was told anything
    private final AVLTree<String, Boolean> talkedAbout = new AVLTree<>();
    // the areas for which "please wait here" was drafted and not withdrawn
    private final LinkedList<String> signed = new LinkedList<>();

    FlowHolds(CrowdMonitor m, PublicSigns signs) {
        this.m = m;
        this.signs = signs;
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        told.clear();
        talkedAbout.clear();
        signed.clear();
    }

    /** Called when an area's level changes: holds or releases the flow into it when it crosses HIGH. @return text for the result */
    String onLevel(Area a, CrowdLevel before, CrowdLevel level) {
        boolean high = level.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0,
                wasHigh = before.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0;
        if (high && !wasHigh && !a.tooFull && m.automation() && m.venue().holdFlow && !a.restricted) {
            a.tooFull = true;
            int begin = tell(a, standing());
            sign(a);
            return begin == 0 ? "" : " FLOW: " + begin + " unit(s) told to hold people back.";
        }
        if (high || !a.tooFull) return "";
        boolean held = a.flowHeld;
        a.tooFull = false;
        tell(a, standing());
        if (held) alert(a, "Flow into " + a.id + " back to normal (" + level + ")");
        withdraw(a);
        return "";
    }

    /** An evacuation or a danger began, changed or ended: who is held back and who is let through is worked out again. */
    void lookAgain() {
        watch();
        for (Area a : m.areaTree().inOrder()) {
            if (nobodyWaits(a)) withdraw(a);
            else if (a.tooFull && !signed.contains(a.id)) sign(a);
        }
    }

    /**
     * Looks whether the last word that every unit has is still right for the place where it stands. The regular checks do this
     * too, because units come and go.
     */
    void watch() {
        AVLTree<String, LinkedList<Unit>> standing = null;
        for (Area a : m.areaTree().inOrder()) {
            if (!a.tooFull && !a.keepOut && !a.flowHeld && !talkedAbout.contains(a.id)) continue;
            if (standing == null) standing = standing();
            tellInside(a);
            tell(a, standing);
        }
    }

    // as long as there is an evacuation its order says it (Evacuation.order)
    private void tellInside(Area a) {
        LinkedList<String> out = new LinkedList<>();
        StringBuilder call = new StringBuilder();
        for (Unit u : m.unitTree().inOrder()) {
            Order last = last(u, a);
            if (u.status == UnitStatus.OFF_DUTY || m.onTheWay.where(u) != a) {
                if (last == Order.LEAVE) remember(u, a, Order.LEFT);
                continue;
            }
            String order = m.dangers.getOut(u);
            if (order != null && last != Order.LEAVE) {
                remember(u, a, Order.LEAVE);
                if (m.evacuationZone() != null) continue;
                m.delivery.tell(u, MessageKind.HOLD, null, order, a.id);
                out.addLast(u.id);
                String silent = m.phones.call(u);
                if (!silent.isEmpty()) call.append(". ").append(silent);
            } else if ((last == Order.LEAVE || last == Order.LEFT) && !a.keepOut && !a.evacuating) { // or it was far away then
                m.delivery.tell(u, MessageKind.HOLD, null, words(Order.NORMAL, a, a), a.id);
                remember(u, a, Order.NORMAL);
            }
        }
        if (!out.isEmpty())
            alert(a, "In " + a.id + ", which is not safe (" + a.danger + "): " + AutoRules.join(out) + " told to get out" + call);
    }

    /** Everybody was told to go on with normal duties. Whoever is in a dangerous place has to hear again that this does not hold there. */
    void normalDuties() {
        for (Word w : told.inOrder()) if (w.order == Order.LEAVE) told.delete(w.unit + "|" + w.area);
    }

    /** @return {unit and number, "unit|area|order"} for everybody who was told more than to let people through as usual */
    LinkedList<String[]> saved() {
        LinkedList<String[]> out = new LinkedList<>();
        String unit = "";
        int k = 0;
        for (Word w : told.inOrder()) {
            if (w.order == Order.NORMAL) continue;
            k = w.unit.equals(unit) ? k + 1 : 1;
            unit = w.unit;
            out.addLast(new String[] {unit + " " + k, unit + "|" + w.area + "|" + w.order});
        }
        return out;
    }

    /** Puts back what a unit was told, as {@link #saved} gave it: also one that was away when it changed has to hear of it. */
    void restore(String saved) {
        String[] f = saved.split("\\|", -1);
        Unit u = m.findUnit(f[0]);
        Area a = f.length < 3 ? null : m.findArea(f[1]);
        for (Order o : Order.values()) if (u != null && a != null && o.name().equals(f[2])) remember(u, a, o);
    }

    /**
     * After a restart: whoever holds people back, keeps them out of a danger or has to get out of one finds that on the phone, also
     * if the message is not among the last ones that were saved. The data of earlier versions does not say who was told what; then
     * it is worked out, as far as that is possible.
     */
    void toldSoFar() {
        if (told.size() == 0) {
            AVLTree<String, LinkedList<Unit>> standing = standing();
            for (Area a : m.areaTree().inOrder())
                for (Unit u : unitsNextTo(a, standing)) {
                    Order now = order(u.area, a);
                    if (now != Order.NORMAL && (now != Order.HOLD || a.flowHeld)) remember(u, a, now);
                }
        }
        standingOrders((u, about, text) -> {
            String begin = text.substring(0, text.indexOf(" " + about + " ") + about.length() + 2); // "HOLD FLOW into BAR "
            // it names a percentage, which may be another one now
            u.stillHolds(new UnitMessage(m.now(), MessageKind.HOLD, 0, text), x -> x.startsWith(begin), false);
        });
        for (Area a : m.areaTree().inOrder()) if (a.tooFull && !nobodyWaits(a)) signed.addLast(a.id);
    }

    /** Gets an order that holds now. */
    interface Told {
        /** @param about the area it is about */
        void order(Unit u, String about, String text);
    }

    /** Hands out every order to hold people back, to keep them out of a danger or to get out of one that was told and still holds. */
    void standingOrders(Told each) {
        AVLTree<String, LinkedList<Unit>> standing = standing();
        for (Area a : m.areaTree().inOrder()) {
            for (Unit u : unitsNextTo(a, standing)) {
                Order now = order(u.area, a);
                if (now == last(u, a) && (now == Order.HOLD || now == Order.STOP && a.keepOut)) each.order(u, a.id, words(now, u.area, a));
            }
            if (m.evacuationZone() == null) // otherwise its order says it
                for (Unit u : m.dangers.in(a)) if (last(u, a) == Order.LEAVE) each.order(u, a.id, m.dangers.getOut(u));
        }
    }

    /**
     * What happens to people who go from one area into another.
     * <ul>
     * <li>Nobody is let into a danger, nor into a zone from outside.
     * <li>Whoever comes from a danger or a zone, or from one that may be evacuated any moment, is let through, and so is
     *     everybody on a way out that the plan uses.
     * <li>Everybody else is held back if the area is too full, also while there is an evacuation somewhere else.
     * </ul>
     */
    private Order order(Area from, Area a) {
        boolean leave = from.evacuating || from.keepOut || m.rules.proposals.alarmIn(from) || m.evacuation.leads(from, a);
        if (a.keepOut || a.evacuating && !leave) return Order.STOP;
        return !a.tooFull ? Order.NORMAL : leave ? Order.LET : Order.HOLD;
    }

    // tells the units next to an area what has changed for them; returns how many begin to hold people back
    private int tell(Area a, AVLTree<String, LinkedList<Unit>> standing) {
        LinkedList<String> begin = new LinkedList<>(), let = new LinkedList<>(), stop = new LinkedList<>();
        LinkedList<String> hold = new LinkedList<>();
        LinkedList<Unit> next = unitsNextTo(a, standing);
        for (Unit u : next) {
            Order now = order(u.area, a), before = last(u, a);
            // the first word is to hold people back, or to keep them out of a danger; in front of a zone the order of the
            // evacuation says it
            if (before == null && !(now == Order.HOLD ? m.automation() : now == Order.STOP && a.keepOut)) continue;
            if (now == Order.HOLD) hold.addLast(u.id);
            if (now == before || now == Order.NORMAL && before == Order.LET) continue; // it lets people through already
            if (now == Order.HOLD) begin.addLast(u.id);
            if (now == Order.LET) let.addLast(u.id);
            if (now == Order.STOP) stop.addLast(u.id);
            m.delivery.tell(u, MessageKind.HOLD, null, words(now, u.area, a), a.id);
            remember(u, a, now);
        }
        a.flowHeld = !hold.isEmpty() || next.isEmpty() && heldFromSomewhere(a);
        if (!begin.isEmpty())
            alert(a, "Flow into " + a.id + " held: " + AutoRules.join(begin) + " told to slow people coming in");
        if (!stop.isEmpty())
            alert(a, "Nobody is let into " + a.id + " any more, because " + Dispatch.unsafe(a) + ": " + AutoRules.join(stop) + " told so");
        if (!let.isEmpty())
            alert(
                    a,
                    hold.isEmpty()
                            ? "Flow into " + a.id + " is not held any more: people have to leave"
                            : "People who have to leave are let into " + a.id + " by " + AutoRules.join(let)
                                    + ", everybody else is held back by " + AutoRules.join(hold));
        return begin.size();
    }

    // the first word says what to do: a radio or a small screen may bring no more than that. "HOLD FLOW into X is over" and
    // "HOLD: flow normal into X" were read as the opposite
    private static String words(Order order, Area from, Area a) {
        return switch (order) {
            case HOLD -> "HOLD FLOW into " + a.id + " (" + a.name + ", " + a.percent() + "% " + a.level + "): slow people going from "
                    + from.id + " towards " + a.id
                    + " - queue them or offer another way. You will be told when it is normal again.";
            case LET -> "OPEN: hold nobody back from " + a.id + " any more, let people through to leave.";
            case STOP, LEAVE, LEFT -> "LET NOBODY INTO " + a.id + " any more, because " + Dispatch.unsafe(a) + ". Let everybody out.";
            case NORMAL -> a.danger == null
                    ? "OPEN AGAIN: " + a.id + " is back to " + a.level + ". Let people through as usual."
                    : "STILL BLOCKED: " + a.id + " (" + a.danger + "). Lead nobody through it, but you need not hold people back any more.";
        };
    }

    private static String key(Unit u, Area a) {
        return u.id + "|" + a.id;
    }

    private void remember(Unit u, Area a, Order order) {
        told.delete(key(u, a));
        told.insert(key(u, a), new Word(u.id, a.id, order));
        talkedAbout.insert(a.id, true);
    }

    /** @return what a unit was told last about people who go into an area, or null */
    private Order last(Unit u, Area a) {
        Word w = told.search(key(u, a));
        return w == null ? null : w.order;
    }

    private void alert(Area a, String text) {
        m.alert(AlertKind.FLOW, a.id, text);
    }

    private boolean heldFromSomewhere(Area a) {
        for (Area from : neighbours(a)) if (order(from, a) == Order.HOLD) return true;
        return false;
    }

    // ------------------------------------------------------------------ the public

    /**
     * @return true if nobody is asked to wait in front of an area: people leave through it, or may, or it is next to a danger.
     *     Whoever has to leave could take the message for themselves, so none is shown while a part of the same site is evacuated
     */
    private boolean nobodyWaits(Area a) {
        if (m.dangers.leaving(a)) return true;
        for (Area n : neighbours(a)) if (n.keepOut) return true;
        return false;
    }

    private void withdraw(Area a) {
        signs.expireAbout(a.id, WAIT);
        signed.remove(a.id);
    }

    private static final String WAIT = " is very busy. Please wait here";

    private void sign(Area a) {
        if (!m.venue().signs || nobodyWaits(a)) return;
        signed.addLast(a.id);
        signs.draft(a.id, a.name + WAIT + " or follow staff directions" + alternative(a) + ".");
    }

    /**
     * @return ", or use X" for another access point (gate, entrance or checkpoint) of the same type in the
     *         same sector that is LOW: a real alternative, such as another gate; "" for halls, stands and
     *         other areas, where a neighbour of the same type is not something people can switch to
     */
    private String alternative(Area a) {
        if (!a.type.equals("GATE") && !a.type.equals("ENTRANCE") && !a.type.equals("CHECKPOINT")) return "";
        for (Area b : m.areaTree().inOrder())
            if (b != a
                    && !b.restricted
                    && !b.evacuating
                    && b.danger == null
                    && b.type.equals(a.type)
                    && b.sector.equals(a.sector)
                    && b.level == CrowdLevel.LOW
                    && m.distancesFrom(a.id).distanceTo(b.id) <= 10) return ", or use " + b.name;
        return "";
    }

    // ------------------------------------------------------------------ who stands where

    private LinkedList<Area> neighbours(Area a) {
        LinkedList<Area> out = new LinkedList<>();
        Graph g = m.map();
        for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) out.addLast(m.findArea(g.name(e.to)));
        return out;
    }

    /** @return the areas that a unit was told to keep people back from, or out of; "" if none */
    String keeps(Unit u) {
        LinkedList<String> out = new LinkedList<>();
        for (Area a : neighbours(u.area)) {
            Order now = last(u, a);
            if (now == Order.HOLD || now == Order.STOP) out.addLast(a.id);
        }
        return out.isEmpty() ? "" : AutoRules.join(out);
    }

    /**
     * @return the units on duty by the area they stand in; one that is still on its way to an area does not stand there, and one
     *     that called for help itself holds nobody back
     */
    private AVLTree<String, LinkedList<Unit>> standing() {
        AVLTree<String, LinkedList<Unit>> out = new AVLTree<>();
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status != UnitStatus.AVAILABLE && u.status != UnitStatus.BUSY) continue;
            if (m.onTheWay.goal(u) != null || u.call() != null) continue;
            LinkedList<Unit> there = out.search(u.area.id);
            if (there == null) out.insert(u.area.id, there = new LinkedList<>());
            there.addLast(u);
        }
        return out;
    }

    private LinkedList<Unit> unitsNextTo(Area a, AVLTree<String, LinkedList<Unit>> standing) {
        LinkedList<Unit> out = new LinkedList<>();
        for (Area n : neighbours(a)) {
            LinkedList<Unit> there = standing.search(n.id);
            if (there != null) for (Unit u : there) out.addLast(u);
        }
        return out;
    }
}

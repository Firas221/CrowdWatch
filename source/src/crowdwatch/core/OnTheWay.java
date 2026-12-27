package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Unit;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Units without a task that were told to go somewhere: as backup, as reinforcement, ahead of a peak, or to count. The rules
 * treat most of them as being there from then on, so that nobody else is sent as well. But they are still walking, and this
 * class knows about where:
 * <ul>
 * <li>somebody who needs help gets the unit that is nearest now, not one that has just been sent there from far away
 *     ({@link #minutes});
 * <li>a unit whose way ahead, or whose goal, becomes dangerous is told to stop, and so is one that is in a zone when that is
 *     evacuated: it is needed there ({@link #turnBack}).
 * </ul>
 * Whoever has a task is looked after by {@link Dispatch#lookAgain}. The monitor holds its write lock around every call that
 * changes something.
 */
final class OnTheWay {
    /** One unit's way: the places, and after how many minutes it is at each. */
    private record Trip(Area to, String[] places, int[] minutes, LocalDateTime left) {}

    private final CrowdMonitor m;
    // unit ID -> its trip; one that has ended stays until somebody looks
    private final AVLTree<String, Trip> trips = new AVLTree<>();

    OnTheWay(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        trips.clear();
    }

    /** A unit is told to go to an area; to be called before it counts as being there. */
    void sent(Unit u, Area to) {
        trips.delete(u.id);
        CrowdMonitor.Route r = m.route(u.area.id, to.id, false, true);
        if (!r.found() || u.area == to) return;
        String[] places = r.path.toArray(new String[0]);
        int[] minutes = new int[places.length];
        for (int k = 1; k < places.length; k++) minutes[k] = minutes[k - 1] + walk(places[k - 1], places[k]);
        trips.insert(u.id, new Trip(to, places, minutes, m.now()));
    }

    private int walk(String a, String b) {
        Graph map = m.map();
        int to = map.indexOf(b);
        for (Graph.Edge e : map.neighbours(map.indexOf(a))) if (e.to == to) return e.weight;
        return 1; // there is a link: the way was found
    }

    /** A unit has said where it is: it has arrived, or goes on from there. */
    void at(Unit u, Area a) {
        Trip t = trip(u);
        trips.delete(u.id);
        if (t != null && t.to != a) sent(u, t.to);
    }

    /** The control room has moved a unit. */
    void ended(Unit u) {
        trips.delete(u.id);
    }

    private int gone(Trip t) {
        return (int) WallTime.between(t.left, m.now()).toMinutes();
    }

    private Trip trip(Unit u) {
        Trip t = trips.search(u.id);
        return t == null || gone(t) > t.minutes[t.minutes.length - 1] ? null : t;
    }

    /** @return where a unit is going, or null if it is not on the way, or should have arrived by now */
    Area goal(Unit u) {
        Trip t = trip(u);
        return t == null ? null : t.to;
    }

    /** @return the place on its way where a unit should be by now, or the area it is in */
    Area where(Unit u) {
        Trip t = trip(u);
        return t == null ? u.area : m.findArea(t.places[at(t)]);
    }

    private int at(Trip t) {
        int k = 0;
        while (k + 1 < t.places.length && t.minutes[k + 1] <= gone(t)) k++;
        return k;
    }

    /**
     * @param from the walking times from an area
     * @return how many minutes away from that area a unit is now, or {@link Graph#INF}
     */
    int minutes(Unit u, Graph.Paths from) {
        Trip t = trip(u);
        if (t == null) return from.distanceTo(u.area.id);
        int k = turn(t, from), d = from.distanceTo(t.places[k]);
        return d >= Graph.INF ? Graph.INF : d + Math.abs(t.minutes[k] - gone(t));
    }

    // the place on its way, behind it or ahead, by which a unit gets there soonest
    private int turn(Trip t, Graph.Paths from) {
        int best = 0;
        long least = Long.MAX_VALUE;
        for (int k = 0; k < t.places.length; k++) {
            long d = (long) from.distanceTo(t.places[k]) + Math.abs(t.minutes[k] - gone(t));
            if (d < least) {
                least = d;
                best = k;
            }
        }
        return best;
    }

    /** A unit on the way gets a task elsewhere: from now on it counts as being where it turns off. */
    void divert(Unit u, Area to) {
        Trip t = trip(u);
        trips.delete(u.id);
        if (t == null) return;
        u.area = m.findArea(t.places[turn(t, m.distancesFrom(to.id))]);
        m.evacuation.tell(u); // until now it had the order for the place it was going to
    }

    // why a unit is not to go on, or null
    private String stop(Trip t) {
        String why = Dispatch.unsafe(t.to);
        if (why != null) return why;
        LinkedList<String> ahead = new LinkedList<>();
        for (int k = at(t); k < t.places.length; k++) ahead.addLast(t.places[k]);
        String danger = m.dangers.on(ahead, false);
        if (!danger.isEmpty()) return "the way there leads through " + danger;
        Area here = m.findArea(t.places[at(t)]);
        return here.evacuating ? here.id + " is being evacuated" : null;
    }

    /** An evacuation or a danger changed: tells whoever is not to go on to stop; it counts as being where it is by now. */
    void turnBack() {
        LinkedList<Area> goals = new LinkedList<>();
        LinkedList<String> why = new LinkedList<>();
        LinkedList<LinkedList<String>> who = new LinkedList<>();
        for (Unit u : m.unitTree().inOrder()) {
            Trip t = trip(u);
            String stop = t == null || u.status != UnitStatus.AVAILABLE ? null : stop(t);
            if (stop == null) continue;
            u.area = m.findArea(t.places[at(t)]);
            u.stagedFor = u.reinforcing = u.home = null;
            trips.delete(u.id);
            m.delivery.tell(
                    u,
                    MessageKind.CANCELLED,
                    null,
                    "STOP: do not go to " + t.to.id + " any more, " + stop + ". Wait for your next task.");
            u.history.addLast(new HistoryEntry(m.now(), "Told not to go to " + t.to.id + " any more: " + stop));
            int k = 0;
            while (k < goals.size() && !(goals.get(k) == t.to && why.get(k).equals(stop))) k++;
            if (k == goals.size()) {
                goals.addLast(t.to);
                why.addLast(stop);
                who.addLast(new LinkedList<>());
            }
            who.get(k).addLast(u.id);
        }
        for (int k = 0; k < goals.size(); k++)
            m.alert(
                    AlertKind.REPOSITION,
                    goals.get(k).id,
                    "On the way to " + goals.get(k).id + " and told to stop, because " + why.get(k) + ": "
                            + AutoRules.join(who.get(k)));
    }
}

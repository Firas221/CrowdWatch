package crowdwatch.core;

import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.HistoryEntry;
import java.time.LocalDateTime;

/**
 * Places nobody is led through: areas where an alarm was raised, and areas or passages between two areas that the control
 * room marked. Evacuation plans, public routes and the ways given to units go around them; where no such way is left, the
 * plan says so instead of leading people through.
 * <p>
 * The place of an alarm is marked at once, before anybody has decided about the alarm. It is open again when an officer
 * dismisses the evacuation proposed because of it, or ends the one that was started. A place marked by a person stays until a
 * person opens it. A person marks it as <b>blocked</b> (a jammed door, a broken lift: whoever is needed there still goes) or as
 * <b>dangerous</b> (fire, smoke, a collapse), which an alarm always is: the program sends nobody there by itself, see
 * {@link Dispatch#heldBack}. The monitor holds its write lock around every change.
 */
final class Dangers {
    /**
     * One of them.
     *
     * @param place  an area's ID or, for a passage, "A|B" ({@link CrowdMonitor#linkKey})
     * @param alarm  what was raised there, or null if it was only marked by a person
     * @param mark   why a person marked it, or null if there is only an alarm
     * @param keepOut whether that person marked it as dangerous
     * @param by     who marked it, or null
     */
    record Danger(String place, String alarm, String mark, boolean keepOut, String by, LocalDateTime since) {
        boolean passage() {
            return place.indexOf('|') >= 0;
        }

        String why() {
            return alarm == null ? mark : mark == null || alarm.contains(mark) ? alarm : alarm + "; " + mark;
        }

        /** @return true if the program sends nobody there by itself */
        boolean dangerous() {
            return alarm != null || keepOut;
        }

        /** @return "DUTYFREE-1 (Fire)" or "PASS-1 - SEC-1 (door jammed)" */
        @Override
        public String toString() {
            return shown(place) + " (" + why() + ")";
        }
    }

    /** Longest reason that can be given. */
    static final int MAX_WHY = 120;
    /** Orders and answers name this many places at most. */
    static final int MAX_NAMED = 5;

    private final CrowdMonitor m;
    private final Routing routing;
    // oldest first
    private final LinkedList<Danger> all = new LinkedList<>();
    // whether one of them is a passage, so that a search looks them up only then
    private boolean passages;
    // how many alarms there have been, also those that were raised before in the same place
    private int alarms;

    Dangers(CrowdMonitor m, Routing routing) {
        this.m = m;
        this.routing = routing;
        routing.dangers = this;
    }

    /** Forgets all of them (a new venue was loaded). */
    void reset() {
        all.clear();
        passages = false;
        routing.forget();
    }

    boolean none() {
        return all.isEmpty();
    }

    /** @return true if there is a dangerous place, not only a blocked one */
    boolean anywhere() {
        for (Danger d : all) if (d.dangerous()) return true;
        return false;
    }

    /** @return true if the passage between two nodes of the map is blocked */
    boolean closed(Graph map, int u, int v) {
        return passages && at(CrowdMonitor.linkKey(map.name(u), map.name(v))) != null;
    }

    /** @return what is wrong at a place, or null */
    Danger at(String place) {
        for (Danger d : all) if (d.place.equals(place)) return d;
        return null;
    }

    /** An alarm was raised in an area. @return false if the same one was raised there before */
    boolean alarm(Area a, String kind) {
        alarms++;
        Danger d = at(a.id);
        String what = oneLine(kind), before = d == null ? null : d.alarm;
        if (before != null && before.contains(what)) return false;
        what = before == null ? what : cut(before + "; " + what);
        put(d, new Danger(a.id, what, d == null ? null : d.mark, d != null && d.keepOut, d == null ? null : d.by, m.now()));
        return true;
    }

    /**
     * The control room marks an area, or the passage from it to another one.
     *
     * @see CrowdMonitor#block
     */
    Result mark(String areaId, String toId, String why, boolean dangerous, String by) {
        String place = place(areaId, toId);
        if (place == null) return Result.fail(whyNot(areaId, toId));
        Result tooLong = CrowdMonitor.tooLong("Reason", why, MAX_WHY);
        if (tooLong != null) return tooLong;
        String who = who(by), reason = oneLine(why);
        if (reason.isEmpty()) reason = dangerous ? "danger" : "blocked";
        Danger d = at(place);
        put(d, new Danger(place, d == null ? null : d.alarm, reason, dangerous, who, d == null ? m.now() : d.since));
        d = at(place);
        String as = dangerous ? " marked as dangerous by " : " marked as blocked by ";
        m.alert(kind(), firstOf(place), d + as + who + ": every route leads around it");
        String told = m.lookAgain(d.toString());
        m.changed();
        return Result.ok(d + (dangerous ? " is marked as dangerous" : " is marked as blocked")
                + ": every route leads around it"
                + (dangerous && !d.passage() ? ", and nobody is sent there unless you choose the unit yourself." : ".")
                + told);
    }

    /**
     * Opens a place again, whatever the reason was that nobody was led through it.
     *
     * @see CrowdMonitor#unblock
     */
    Result open(String areaId, String toId, String by) {
        String place = place(areaId, toId);
        if (place == null) return Result.fail(whyNot(areaId, toId));
        Danger d = at(place);
        if (d == null) return Result.fail(shown(place) + " is not marked as blocked.");
        put(d, null);
        m.alert(kind(), firstOf(place), d + " opened again by " + who(by) + ": routes may lead through it");
        String told = m.lookAgain(shown(place) + " is open again");
        m.changed();
        return Result.ok(shown(place) + " is open again: routes may lead through it." + told);
    }

    /**
     * An officer decided that there is no danger, or that it is over: the alarms in these areas are.
     *
     * @return the areas that are open again; what a person marked there stays
     */
    LinkedList<String> over(LinkedList<Area> areas) {
        LinkedList<String> opened = new LinkedList<>();
        for (Danger d : all.toArray(new Danger[0])) {
            boolean here = false;
            for (Area a : areas) here |= a.id.equals(d.place);
            if (!here || d.alarm == null) continue;
            put(d, d.mark == null ? null : new Danger(d.place, null, d.mark, d.keepOut, d.by, d.since));
            if (d.mark == null) opened.addLast(d.place);
        }
        return opened;
    }

    /** @return in words what {@link #over} would do, for the question before it; "" if nothing */
    String ifOver(LinkedList<Area> areas) {
        LinkedList<String> open = new LinkedList<>();
        for (Danger d : all) {
            boolean here = false;
            for (Area a : areas) here |= a.id.equals(d.place);
            if (here && d.alarm != null && d.mark == null) open.addLast(d.toString());
        }
        return open.isEmpty() ? "" : "From then on routes and units lead through " + AutoRules.join(open) + " again.";
    }

    /** @return the areas among these that would not be dangerous any more after {@link #over} */
    LinkedList<Area> safeIfOver(LinkedList<Area> areas) {
        LinkedList<Area> safe = new LinkedList<>();
        for (Area a : areas) if (at(a.id) != null && !at(a.id).keepOut) safe.addLast(a);
        return safe;
    }

    /** @return everything that is known about them, and the number of alarms: another text as soon as something is new */
    String state() {
        StringBuilder sb = new StringBuilder().append(alarms);
        for (Danger d : all) sb.append('\n').append(d).append(d.keepOut).append(d.since);
        return sb.toString();
    }

    // puts one in the place of another (either may be null), tells the areas and forgets the ways worked out before
    private void put(Danger before, Danger now) {
        if (before != null) all.remove(before);
        if (now != null) all.addLast(now);
        apply();
    }

    private void apply() {
        passages = false;
        for (Area a : m.areaTree().inOrder()) {
            a.danger = null;
            a.keepOut = a.confirmed = false;
        }
        for (Danger d : all) {
            passages |= d.passage();
            Area a = d.passage() ? null : m.findArea(d.place);
            if (a == null) continue;
            a.danger = d.why();
            a.keepOut = d.dangerous();
            a.confirmed = d.keepOut;
        }
        routing.forget();
    }

    // in an evacuation the consoles sound for it
    private AlertKind kind() {
        return m.evacuationZone() == null ? AlertKind.FLOW : AlertKind.EVACUATION;
    }

    private static String who(String by) {
        return by == null || by.isBlank() ? "control room" : by.trim();
    }

    private static String oneLine(String s) {
        return s == null ? "" : cut(s.trim().replaceAll("\\s+", " "));
    }

    private static String cut(String s) {
        return s.length() > MAX_WHY ? s.substring(0, MAX_WHY) : s;
    }

    private static String shown(String place) {
        return place.replace("|", " - ");
    }

    private static String firstOf(String place) {
        return place.split("\\|")[0];
    }

    private String place(String areaId, String toId) {
        Area a = m.findArea(areaId), b = toId == null || toId.isBlank() ? null : m.findArea(toId);
        if (a == null || (toId != null && !toId.isBlank() && (b == null || !routing.linked(a.id, b.id)))) return null;
        return b == null ? a.id : CrowdMonitor.linkKey(a.id, b.id);
    }

    private String whyNot(String areaId, String toId) {
        if (areaId == null || areaId.isBlank()) return "Choose the place.";
        if (m.findArea(areaId) == null) return "Unknown area: " + areaId.trim();
        if (m.findArea(toId) == null) return "Unknown area: " + toId.trim();
        return m.findArea(areaId) + " and " + m.findArea(toId) + " have no walking link.";
    }

    /** @return the places in words, "DUTYFREE-1 (Fire), PASS-1 - SEC-1 (door jammed)", or "" */
    String list() {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        // the newest first, so that it is among those that are named
        Danger[] a = all.toArray(new Danger[0]);
        for (int k = a.length - 1; k >= 0; k--) if (n++ < MAX_NAMED) sb.append(sb.length() == 0 ? "" : ", ").append(a[k]);
        return n > MAX_NAMED ? sb + " and " + (n - MAX_NAMED) + " more" : sb.toString();
    }

    /**
     * @param toTheEnd whether the place it leads to counts as well: an exit does, the place of a task does not
     * @return the places on a way (not the one it starts in) that nobody is led through, in words, or ""
     */
    String on(LinkedList<String> way, boolean toTheEnd) {
        StringBuilder sb = new StringBuilder();
        String prev = null;
        int left = way.size();
        for (String id : way) {
            left--;
            Danger between = prev == null ? null : at(CrowdMonitor.linkKey(prev, id)),
                    there = prev == null || left == 0 && !toTheEnd ? null : at(id);
            for (Danger d : new Danger[] {between, there})
                if (d != null) sb.append(sb.length() == 0 ? "" : " and ").append(d);
            prev = id;
        }
        return sb.toString();
    }

    /** @return {area, other area or "", why, "danger" or "blocked", who marked it or "" for an alarm, since}, oldest first */
    LinkedList<String[]> rows() {
        LinkedList<String[]> out = new LinkedList<>();
        for (Danger d : all) {
            String[] p = d.place.split("\\|");
            out.addLast(new String[] {
                p[0],
                p.length > 1 ? p[1] : "",
                d.why(),
                d.dangerous() ? "danger" : "blocked",
                d.by == null ? "" : d.by,
                d.since.format(HistoryEntry.FORMAT)
            });
        }
        return out;
    }

    /** @return them as they are saved: one text and the time */
    LinkedList<Object[]> saved() {
        LinkedList<Object[]> out = new LinkedList<>();
        for (Danger d : all)
            out.addLast(new Object[] {
                d.place + "\n" + (d.alarm == null ? "" : d.alarm) + "\n" + (d.mark == null ? "" : d.mark) + "\n"
                        + (d.keepOut ? "danger" : "blocked") + "\n" + (d.by == null ? "" : d.by),
                d.since
            });
        return out;
    }

    /** Puts back one that {@link #saved} gave, unless its place is not in the venue any more. */
    void restore(String saved, LocalDateTime since) {
        String[] f = saved.split("\n", -1), p = f[0].split("\\|");
        if (f.length < 5 || m.findArea(p[0]) == null || (p.length > 1 && !routing.linked(p[0], p[1]))) return;
        put(
                null,
                new Danger(
                        f[0],
                        f[1].isEmpty() ? null : f[1],
                        f[2].isEmpty() ? null : f[2],
                        f[3].equals("danger"),
                        f[4].isEmpty() ? null : f[4],
                        since));
    }

    /**
     * @return true if the rules send nobody to an area for a crowd that is expected there, and ask nobody to wait in front of
     *     it: a part of the same site is evacuated, or it is dangerous, or it may be evacuated any moment because of an alarm.
     *     People are held back from an area that is too full all the same ({@link FlowHolds})
     */
    boolean leaving(Area a) {
        return a.keepOut || m.evacuation.affects(a) || m.rules.proposals.alarmIn(a);
    }

    /** @return " Keep away from ..." with the names of the areas with a danger, for the public, or "" */
    String keepAway() {
        StringBuilder sb = new StringBuilder();
        for (Area a : m.areas.inOrder())
            if (a.danger != null && !a.restricted) sb.append(sb.length() == 0 ? "" : ", ").append(a.name);
        return sb.length() == 0 ? "" : " Keep away from " + sb + ".";
    }
}

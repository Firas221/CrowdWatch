package crowdwatch.core;

import java.time.LocalDateTime;
import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * The evacuation in progress: which zones, who ordered it and when, and the plan the units were sent.
 * <p>
 * A fire does not stay in one zone, so an evacuation can grow: evacuating another zone adds it, works the plan out
 * again for all of them, and tells every unit whose orders changed. Evacuating a zone that is being evacuated works the
 * plan out again with the crowds of now. It can also end zone by zone, and units are never told to resume normal duties
 * while another zone is still being evacuated.
 * <p>
 * The monitor owns one and calls it with its write lock held; {@link EvacuationPlanner} works out each plan.
 */
final class Evacuation {
    private final CrowdMonitor m;
    private final AVLTree<String, int[]> linkInfo;
    private final AVLTree<String, Integer> exitFlow;

    /** A zone being evacuated: an area ID, a sector or a fire zone, who ordered it and when. */
    record Zone(String name, String by, LocalDateTime started) {}

    // the zones being evacuated, in the order they were added; empty when nothing is
    private final LinkedList<Zone> zones = new LinkedList<>();
    // unit ID -> the order it was sent last, so only units whose orders changed are told again
    private final AVLTree<String, String> orders = new AVLTree<>();
    // one row per area: {area, exit, path, walk minutes, people, minutes to clear}
    final LinkedList<String[]> plan = new LinkedList<>();
    // estimated minutes until the last person is out, for the current plan (0 if not known)
    int clear;

    Evacuation(CrowdMonitor m, AVLTree<String, int[]> linkInfo, AVLTree<String, Integer> exitFlow) {
        this.m = m;
        this.linkInfo = linkInfo;
        this.exitFlow = exitFlow;
    }

    /** Forgets any evacuation (a new venue was loaded). */
    void reset() {
        zones.clear();
        orders.clear();
        plan.clear();
    }

    /** @return the zones being evacuated, or null if none */
    String zone() {
        if (zones.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Zone z : zones) sb.append(sb.length() == 0 ? "" : " + ").append(z.name);
        return sb.toString();
    }

    LinkedList<Zone> zones() {
        return zones;
    }

    /** @see CrowdMonitor#evacuate */
    Result start(String zoneName, String orderedBy) {
        VenueProfile venue = m.venue();
        if (venue == null || venue.exits.isEmpty())
            return Result.fail("No exits are defined: add an 'exit:' line to the venue file.");
        if (zoneName == null || zoneName.isBlank()) return Result.fail("Choose the area or sector to evacuate.");
        LinkedList<Area> inZone = m.zoneAreas(zoneName);
        if (inZone.isEmpty()) return Result.fail("No area, sector or fire zone called " + zoneName + ".");
        Result in = m.officerCheckIn(orderedBy);
        if (!in.ok) return in;
        int added = 0;
        for (Area a : inZone) {
            if (!a.evacuating) added++;
            a.evacuating = true;
        }
        if (added == 0) return planAgain();
        boolean first = zones.isEmpty();
        String name = zoneName.trim(), by = m.officer();
        zones.addLast(new Zone(name, by, m.now()));
        buildPlan();
        int told = tellUnits();
        m.alert(
                AlertKind.EVACUATION,
                name,
                first
                        ? "EVACUATION of " + name + " (" + added + " area(s)) ordered by " + by + ". Plan sent to " + told
                                + " unit(s)."
                        : "EVACUATION EXTENDED to " + name + " (" + added + " more area(s)) by " + by + ": now "
                                + zone() + ". New orders sent to " + told + " unit(s).");
        m.rules.onEvacuation(name);
        m.changed();
        return Result.ok(
                first
                        ? "Evacuation of " + name + " started: " + added + " area(s), plan sent to " + told + " unit(s)."
                        : "Evacuation extended to " + name + ": " + added + " more area(s), new orders sent to " + told
                                + " unit(s).");
    }

    // the zone is being evacuated already: the crowds have moved since, so the best ways out may be others now
    private Result planAgain() {
        buildPlan();
        int told = tellUnits();
        if (told > 0)
            m.alert(
                    AlertKind.EVACUATION,
                    zone(),
                    "EVACUATION of " + zone() + ": plan worked out again by " + m.officer() + ", new orders sent to "
                            + told + " unit(s).");
        m.changed();
        return Result.ok("Evacuation of " + zone() + ": plan worked out again, "
                + (told == 0 ? "no unit's orders changed." : "new orders sent to " + told + " unit(s)."));
    }

    /**
     * Tells every unit on duty what to do now, unless it was told the same before: units inside a zone get their exit
     * and route, the others are told to keep the exits clear.
     *
     * @return how many units were told
     */
    private int tellUnits() {
        int told = 0;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status == UnitStatus.OFF_DUTY) continue;
            String text = order(u);
            if (text.equals(orders.search(u.id))) continue;
            orders.insert(u.id, text);
            m.notifyUnit(u, MessageKind.EVACUATE, null, text);
            told++;
        }
        return told;
    }

    /** @return what a unit has to do now: guide people out if it is in a zone, otherwise keep the exits clear */
    String order(Unit u) {
        String[] row = planFor(u.area.id);
        return u.area.evacuating && row != null
                ? "EVACUATE " + zoneOf(u.area) + ": guide everyone from " + u.area.id + " to exit " + row[1] + " via "
                        + row[2] + " (" + row[3] + " min). Then report at " + row[1] + "."
                : "EVACUATION of " + zone() + " in progress: keep exits " + exitList()
                        + " clear and do not enter the zone unless sent.";
    }

    // the first of the zones an area belongs to
    private String zoneOf(Area a) {
        for (Zone z : zones) if (m.zoneAreas(z.name).contains(a)) return z.name;
        return zone();
    }

    /**
     * Ends the evacuation of one zone, or of all of them.
     *
     * @param zoneName the zone, or null or blank for all
     * @see CrowdMonitor#endEvacuation
     */
    Result end(String endedBy, String zoneName) {
        if (zones.isEmpty()) return Result.fail("No evacuation is in progress.");
        Zone one = null;
        if (zoneName != null && !zoneName.isBlank()) {
            for (Zone z : zones) if (z.name.equalsIgnoreCase(zoneName.trim())) one = z;
            if (one == null) return Result.fail(zoneName.trim() + " is not being evacuated; " + zone() + " is.");
        }
        Result in = m.officerCheckIn(endedBy);
        if (!in.ok) return in;
        String ended = one == null ? zone() : one.name, officer = m.officer();
        if (one == null || zones.size() == 1) {
            reset();
            markAreas();
            m.delivery.dropFailed(MessageKind.EVACUATE);
            for (Unit u : m.unitTree().inOrder())
                if (u.status != UnitStatus.OFF_DUTY)
                    m.notifyUnit(
                            u,
                            MessageKind.BROADCAST,
                            null,
                            "Evacuation of " + ended + " ENDED by " + officer + ". Resume normal duties.");
        } else {
            zones.remove(one);
            markAreas();
            buildPlan();
            for (Unit u : m.unitTree().inOrder())
                if (u.status != UnitStatus.OFF_DUTY)
                    m.notifyUnit(
                            u,
                            MessageKind.EVACUATE,
                            null,
                            "Evacuation of " + ended + " ended by " + officer + ", but the evacuation of " + zone()
                                    + " GOES ON.");
            tellUnits();
        }
        m.alert(
                AlertKind.EVACUATION,
                ended,
                "Evacuation of " + ended + " ended by " + officer
                        + (zones.isEmpty() ? "" : "; the evacuation of " + zone() + " goes on"));
        m.changed();
        return Result.ok("Evacuation of " + ended + " ended."
                + (zones.isEmpty() ? "" : " The evacuation of " + zone() + " goes on."));
    }

    // marks exactly the areas of the zones being evacuated
    private void markAreas() {
        for (Area a : m.areaTree().inOrder()) {
            a.evacuating = false;
            for (Zone z : zones) a.evacuating |= m.zoneAreas(z.name).contains(a);
        }
    }

    /** Puts back a zone that was being evacuated, loaded from the database, and works the plan out again. */
    void restore(String zoneName, String orderedBy, LocalDateTime start) {
        zones.addLast(new Zone(zoneName, orderedBy, start));
        markAreas();
        buildPlan();
    }

    /** Works out the plan for the areas marked as evacuating and keeps it, with the minutes until clear. */
    private void buildPlan() {
        EvacuationPlanner planner =
                new EvacuationPlanner(m, m.areaTree(), m.map(), linkInfo, exitFlow, m.venue().exits).plan();
        plan.clear();
        for (String[] r : planner.rows()) plan.addLast(r);
        clear = planner.clearMinutes();
    }

    /**
     * The plan as rows. With a zone to preview, the plan as it would be if that zone were evacuated now, together with
     * the zones that are; nothing is changed and nobody is told.
     *
     * @see CrowdMonitor#evacuationRows
     */
    LinkedList<String[]> rows(String preview) {
        LinkedList<String[]> out = new LinkedList<>();
        if (m.venue() == null || m.venue().exits.isEmpty()) return out;
        LinkedList<Area> marked = new LinkedList<>();
        if (preview != null && !preview.isBlank())
            for (Area a : m.zoneAreas(preview)) if (!a.evacuating) marked.addLast(a);
        if (marked.isEmpty()) return zones.isEmpty() ? out : withZoneMark(out);
        LinkedList<String[]> saved = new LinkedList<>();
        for (String[] r : plan) saved.addLast(r);
        int savedClear = clear;
        for (Area a : marked) a.evacuating = true;
        buildPlan();
        withZoneMark(out);
        for (Area a : marked) a.evacuating = false;
        plan.clear();
        for (String[] r : saved) plan.addLast(r);
        clear = savedClear;
        return out;
    }

    // adds the plan's rows to out as {area, exit, path, walk, "zone" or "", people, minutes to clear}
    private LinkedList<String[]> withZoneMark(LinkedList<String[]> out) {
        for (String[] r : plan) {
            Area a = m.findArea(r[0]);
            out.addLast(new String[] {r[0], r[1], r[2], r[3], a != null && a.evacuating ? "zone" : "", r[4], r[5]});
        }
        return out;
    }

    /** @see CrowdMonitor#evacuationPlan */
    LinkedList<String> lines() {
        LinkedList<String> out = new LinkedList<>();
        for (String[] r : plan)
            out.addLast(
                    r[0].equals(r[1])
                            ? r[0] + " is an exit: keep it clear"
                            : r[0] + (m.findArea(r[0]).evacuating ? " (zone)" : "") + " -> " + r[1] + " via " + r[2]
                                    + " (" + r[3] + " min"
                                    + (clear > 0 && !r[5].equals("-")
                                            ? ", " + r[4] + " people out in about " + r[5] + " min"
                                            : "")
                                    + ")");
        return out;
    }

    /** @return the plan row for an area, or null */
    private String[] planFor(String areaId) {
        for (String[] r : plan) if (r[0].equals(areaId)) return r;
        return null;
    }

    /** @return the venue's exits separated by commas */
    String exitList() {
        StringBuilder sb = new StringBuilder();
        for (String e : m.venue().exits) sb.append(sb.length() == 0 ? "" : ", ").append(e);
        return sb.toString();
    }
}

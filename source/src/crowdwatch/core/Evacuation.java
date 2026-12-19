package crowdwatch.core;

import java.time.LocalDateTime;
import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * The evacuation in progress: which zone, who ordered it and when, and the plan the units were sent.
 * The monitor owns one and calls it with its write lock held; {@link EvacuationPlanner} works out
 * each plan.
 */
final class Evacuation {
    private final CrowdMonitor m;
    private final AVLTree<String, int[]> linkInfo;
    private final AVLTree<String, Integer> exitFlow;
    // zone (area ID, sector or fire zone), who ordered it and when; null when none
    String zone, by;
    LocalDateTime started;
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
        zone = null;
        by = null;
        started = null;
        plan.clear();
    }

    /** @see CrowdMonitor#evacuate */
    Result start(String zoneName, String orderedBy) {
        VenueProfile venue = m.venue();
        if (venue == null || venue.exits.isEmpty())
            return Result.fail("No exits are defined: add an 'exit:' line to the venue file.");
        if (zone != null) return Result.fail("An evacuation of " + zone + " is already in progress. End it first.");
        if (zoneName == null || zoneName.isBlank()) return Result.fail("Choose the area or sector to evacuate.");
        LinkedList<Area> inZone = m.zoneAreas(zoneName);
        if (inZone.isEmpty()) return Result.fail("No area, sector or fire zone called " + zoneName + ".");
        Result in = m.officerCheckIn(orderedBy);
        if (!in.ok) return in;
        for (Area a : inZone) a.evacuating = true;
        zone = zoneName.trim();
        by = m.officer();
        started = m.now();
        buildPlan();
        int told = tellUnits();
        m.alert(
                AlertKind.EVACUATION,
                zone,
                "EVACUATION of " + zone + " (" + inZone.size() + " area(s)) ordered by " + by + ". Plan sent to " + told
                        + " unit(s).");
        m.rules.onEvacuation(zone);
        m.changed();
        return Result.ok("Evacuation of " + zone + " started: " + inZone.size() + " area(s), plan sent to " + told
                + " unit(s).");
    }

    // units inside the zone get their exit and route, the others are told to keep the exits clear
    private int tellUnits() {
        int told = 0;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status == UnitStatus.OFF_DUTY) continue;
            String[] row = planFor(u.area.id);
            String text = u.area.evacuating && row != null
                    ? "EVACUATE " + zone + ": guide everyone from " + u.area.id + " to exit " + row[1] + " via "
                            + row[2] + " (" + row[3] + " min). Then report at " + row[1] + "."
                    : "EVACUATION of " + zone + " in progress: keep exits " + exitList()
                            + " clear and do not enter the zone unless sent.";
            m.notifyUnit(u, MessageKind.EVACUATE, null, text);
            told++;
        }
        return told;
    }

    /** @see CrowdMonitor#endEvacuation */
    Result end(String endedBy) {
        if (zone == null) return Result.fail("No evacuation is in progress.");
        Result in = m.officerCheckIn(endedBy);
        if (!in.ok) return in;
        for (Area a : m.areaTree().inOrder()) a.evacuating = false;
        String ended = zone;
        reset();
        String officer = m.officer();
        for (Unit u : m.unitTree().inOrder())
            if (u.status != UnitStatus.OFF_DUTY)
                m.notifyUnit(
                        u,
                        MessageKind.BROADCAST,
                        null,
                        "Evacuation of " + ended + " ENDED by " + officer + ". Resume normal duties.");
        m.alert(AlertKind.EVACUATION, ended, "Evacuation of " + ended + " ended by " + officer);
        m.changed();
        return Result.ok("Evacuation of " + ended + " ended.");
    }

    /** Puts back an evacuation loaded from the database: the areas are marked again and the plan worked out. */
    void restore(String zoneName, String orderedBy, LocalDateTime start) {
        zone = zoneName;
        by = orderedBy;
        started = start;
        if (zoneName == null) return;
        LinkedList<Area> z = m.zoneAreas(zoneName);
        for (Area a : m.areaTree().inOrder()) a.evacuating = z.contains(a);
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

    /** @see CrowdMonitor#evacuationRows */
    LinkedList<String[]> rows(String preview) {
        LinkedList<String[]> out = new LinkedList<>();
        if (m.venue() == null || m.venue().exits.isEmpty()) return out;
        if (zone != null) return withZoneMark(out);
        if (preview == null || preview.isBlank()) return out;
        LinkedList<String[]> saved = new LinkedList<>();
        for (String[] r : plan) saved.addLast(r);
        int savedClear = clear;
        LinkedList<Area> marked = m.zoneAreas(preview);
        if (marked.isEmpty()) return out;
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

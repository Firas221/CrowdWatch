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
 * plan out again with the crowds of now; so does every new alarm and every place marked as blocked ({@link Dangers}),
 * because no way out leads through one. It can also end zone by zone, and units are never told to resume normal duties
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
    // the areas with people and without a unit that the control room was told of last
    private LinkedList<String> toldAlone = new LinkedList<>();
    // areas on the ways out that are dangerously full, as far as the control room was told in this evacuation
    private final LinkedList<String> toldFull = new LinkedList<>();
    // one row per area: {area, exit, path, walk minutes, people, minutes to clear}
    final LinkedList<String[]> plan = new LinkedList<>();
    // "A>B" for every passage on the way out of a zone
    private final AVLTree<String, Boolean> passages = new AVLTree<>();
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
        passages.clear();
        toldAlone = new LinkedList<>();
        toldFull.clear();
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

    static final String WHERE = "NOBODY HAS SAID WHERE THE DANGER IS: the ways out may lead through it. Raise the alarm there, or mark "
            + "the place.";

    /** @see CrowdMonitor#evacuate(String, String, String) */
    Result start(String zoneName, String orderedBy, String dangerAt) {
        VenueProfile venue = m.venue();
        if (venue == null || venue.exits.isEmpty())
            return Result.fail("No exits are defined: add an 'exit:' line to the venue file.");
        if (zoneName == null || zoneName.isBlank()) return Result.fail("Choose the area or sector to evacuate.");
        LinkedList<Area> inZone = m.zoneAreas(zoneName);
        if (inZone.isEmpty()) return Result.fail("No area, sector or fire zone called " + zoneName + ".");
        Result in = m.officerCheckIn(orderedBy);
        if (!in.ok) return in;
        Area burns = dangerAt == null ? null : m.findArea(dangerAt);
        if (burns != null && burns.keepOut) m.dangers.confirm(burns, m.officer()); // if it was only an alarm so far
        else if (dangerAt != null && !dangerAt.isBlank()) { // first, so that the plan leads around it
            Result marked = m.dangers.mark(dangerAt, null, null, true, m.officer());
            if (!marked.ok) return marked;
        }
        int added = 0;
        for (Area a : inZone) {
            if (!a.evacuating) added++;
            a.evacuating = true;
        }
        // it may burn outside the zone, and then the plan says nothing about whoever is there
        String there = burns == null ? "" : m.dangers.whoIsIn(burns);
        if (added == 0) return planAgain(there);
        boolean first = zones.isEmpty();
        String name = zoneName.trim(), by = m.officer();
        zones.addLast(new Zone(name, by, m.now()));
        buildPlan();
        // whoever is on the way into the zone is called back first, so that the order of the evacuation is the last one
        m.dispatch.lookAgain();
        int told = tellUnits();
        String around = m.dangers.none() ? "" : " Every way out leads around " + m.dangers.list() + ".";
        // whoever hears of a fire by radio and starts the evacuation at once has not told the program where it burns
        String where = m.dangers.anywhere() || m.rules.proposals.becauseOfCrowd(name) ? "" : " " + WHERE;
        m.alert(
                AlertKind.EVACUATION,
                name,
                (first
                                ? "EVACUATION of " + name + " (" + added + " area(s)) ordered by " + by + ". Plan sent to "
                                        + told + " unit(s)."
                                : "EVACUATION EXTENDED to " + name + " (" + added + " more area(s)) by " + by + ": now "
                                        + zone() + ". New orders sent to " + told + " unit(s).")
                        + around
                        + where);
        String stuck = tellNoWayOut() + tellTooFull() + tellNobodyGuides() + tellSilent();
        m.rules.onEvacuation(name);
        String next = m.dispatchWaiting(); // whoever was called back is free for somebody who waits
        m.changed();
        return Result.ok(
                (first
                                ? "Evacuation of " + name + " started: " + added + " area(s), plan sent to " + told
                                        + " unit(s)."
                                : "Evacuation extended to " + name + ": " + added + " more area(s), new orders sent to "
                                        + told + " unit(s).")
                        + where
                        + there
                        + stuck
                        + next);
    }

    /**
     * A danger came or went: the plan is worked out again, and units whose orders changed are told.
     *
     * @param because what changed, for the control room
     * @return text for the answer, or "" if no evacuation is in progress
     */
    String replan(String because) {
        if (zones.isEmpty()) return "";
        buildPlan();
        int told = tellUnits();
        m.alert(
                AlertKind.EVACUATION,
                zone(),
                "EVACUATION of " + zone() + ": plan worked out again because of " + because + ", new orders sent to " + told
                        + " unit(s).");
        m.rules.onNewPlan(zones);
        return " The evacuation plan was worked out again, new orders sent to " + told + " unit(s)." + tellNoWayOut()
                + tellTooFull()
                + tellNobodyGuides()
                + (told == 0 ? "" : tellSilent());
    }

    // an order that nobody hears gets nobody out
    private String tellSilent() {
        String call = m.phones.callAll();
        if (!call.isEmpty())
            m.alert(AlertKind.DELIVERY, zone(), "EVACUATION of " + zone() + ", orders not heard." + call.replaceFirst("\\.$", ""));
        return call;
    }

    /**
     * @return true if people leave through this area, or may: it belongs to a zone or has a walking connection with one (a
     *     separate site has not)
     */
    boolean affects(Area a) {
        return !zones.isEmpty() && (a.evacuating || a.restricted || planFor(a.id) != null);
    }

    /** @return true if the way out for people in a zone leads from one area straight into the other */
    boolean leads(Area from, Area to) {
        return passages.contains(from.id + ">" + to.id);
    }

    // reads from the plan which passages people from a zone are led through
    private void readPassages() {
        passages.clear();
        for (String[] r : plan) {
            if (!m.findArea(r[0]).evacuating || r[1].equals("-")) continue; // without a way there are only words about it
            String before = null;
            for (String id : EvacuationPlanner.ids(r[2])) {
                if (before != null) passages.insert(before + ">" + id, true);
                before = id;
            }
        }
    }

    // people in the zone whom no way out avoids the danger: that is for a person to decide, at once
    private String tellNoWayOut() {
        LinkedList<String> stuck = new LinkedList<>();
        for (String[] r : plan)
            if (r[1].equals("-") && m.findArea(r[0]).evacuating) stuck.addLast(r[0] + " (" + r[4] + " people): " + r[2]);
        if (stuck.isEmpty()) return "";
        m.alert(
                AlertKind.EVACUATION,
                zone(),
                "NO WAY OUT for " + String.join("; ", stuck.toArray(new String[0]))
                        + ". Decide now what the people there do, and tell the emergency services.");
        return " NO WAY OUT for " + stuck.size() + " area(s): see the plan and decide.";
    }

    /**
     * Tells the control room, once for each area, that people from a zone are led through one that is dangerously full already.
     * The plan goes around such an area if it can: this is where there is no other way, or only a very much longer one.
     */
    String tellTooFull() {
        LinkedList<String> full = new LinkedList<>(), each = new LinkedList<>();
        boolean more = false;
        for (Area a : m.areaTree().inOrder()) {
            if (a.level != CrowdLevel.CRITICAL) continue;
            LinkedList<String> from = new LinkedList<>();
            for (String[] r : plan) {
                Area start = m.findArea(r[0]);
                if (start != a
                        && start.evacuating
                        && start.occupancy > 0
                        && !r[1].equals("-")
                        && !from.contains(start.id)
                        && EvacuationPlanner.ids(r[2]).contains(a.id)) from.addLast(start.id);
            }
            if (from.isEmpty()) continue;
            full.addLast(a.id);
            each.addLast("people from " + AutoRules.join(from) + " are led through " + a.id + " (" + a.percent() + "%)");
            if (toldFull.contains(a.id)) continue;
            toldFull.addLast(a.id);
            more = true;
        }
        if (!more) return "";
        m.alert(
                AlertKind.EVACUATION,
                zone(),
                "THE WAY OUT IS TOO FULL: " + String.join("; ", each.toArray(new String[0]))
                        + ". Send staff there, let nobody else in, and open another way if you can");
        return " THE WAY OUT IS TOO FULL at " + AutoRules.join(full) + ": see the alert.";
    }

    /** @return true if people have to leave an area and no unit is there to guide them */
    private boolean alone(Area a) {
        if (a == null || !a.evacuating || a.occupancy == 0 || a.restricted || m.venue().exits.contains(a.id)) return false;
        for (Unit u : m.unitTree().inOrder()) {
            Incident task = u.status == UnitStatus.BUSY ? m.activeIncident(u.id) : null;
            // one with a task elsewhere is leaving, unless it was told to stop
            if (task != null && task.place() != a && m.stopped(task) == null) continue;
            // and whoever called for help guides nobody
            if ((task != null || u.free()) && m.onTheWay.where(u) == a) return false;
        }
        return true;
    }

    // a plan that was sent to every unit sounds as if somebody guided people out everywhere
    private String tellNobodyGuides() {
        LinkedList<Area> alone = new LinkedList<>();
        for (Area a : m.areaTree().inOrder()) if (alone(a)) alone.addLast(a);
        Area[] fullest = alone.toArray(new Area[0]);
        MergeSort.sort(fullest, (a, b) -> b.occupancy - a.occupancy);
        LinkedList<String> ids = new LinkedList<>(), names = new LinkedList<>();
        boolean more = false;
        for (Area a : fullest) {
            more |= !toldAlone.contains(a.id);
            ids.addLast(a.id);
            if (names.size() < 5) names.addLast(a.id + " (" + a.occupancy + " people)");
        }
        toldAlone = ids;
        if (!more) return "";
        int rest = fullest.length - names.size();
        m.alert(
                AlertKind.EVACUATION,
                zone(),
                "NO UNIT IN " + AutoRules.join(names) + (rest == 0 ? "" : " and " + rest + " more area(s)")
                        + " to guide them out: send somebody by radio, or use the loudspeakers");
        return " NO UNIT in " + fullest.length + " area(s) to guide people out: see the plan.";
    }

    // the zone is being evacuated already: the crowds have moved since, so the best ways out may be others now
    private Result planAgain(String there) {
        buildPlan();
        int told = tellUnits();
        String more = tellNoWayOut() + tellTooFull() + tellNobodyGuides() + (told == 0 ? "" : tellSilent());
        if (told > 0)
            m.alert(
                    AlertKind.EVACUATION,
                    zone(),
                    "EVACUATION of " + zone() + ": plan worked out again by " + m.officer() + ", new orders sent to "
                            + told + " unit(s).");
        m.changed();
        return Result.ok("Evacuation of " + zone() + ": plan worked out again, "
                + (told == 0 ? "no unit's orders changed." : "new orders sent to " + told + " unit(s).")
                + there
                + more);
    }

    /**
     * Tells every unit on duty what to do now, unless it was told the same before: units inside a zone get their exit
     * and route, the others are told to keep the exits clear.
     *
     * @return how many units were told
     */
    int tellUnits() {
        int told = 0;
        for (Unit u : m.unitTree().inOrder()) if (tell(u)) told++;
        return told;
    }

    /** Tells a unit on duty what to do now, unless it was told the same before. @return true if it was told */
    boolean tell(Unit u) {
        if (zones.isEmpty() || u.status == UnitStatus.OFF_DUTY) return false;
        String text = order(u);
        if (text.equals(orders.search(u.id))) return false;
        orders.insert(u.id, text);
        m.delivery.tell(u, MessageKind.EVACUATE, null, text);
        return true;
    }

    private static final String GOES_ON = " GOES ON.";

    /** After a restart: a unit has its order on its phone, and is told again only if it is another one now. */
    void toldSoFar(Unit u) {
        String order = m.evacuationOrder(u); // null without an evacuation: else every restart told of one
        if (order == null) return;
        // that a part of it is over is no order: the one from before still holds
        u.stillHolds(new UnitMessage(m.now(), MessageKind.EVACUATE, 0, order), x -> !x.endsWith(GOES_ON), true);
        orders.insert(u.id, order);
    }

    private String away() {
        return m.dangers.none() ? "" : " Keep everyone away from " + m.dangers.list() + ".";
    }

    /** @return what a unit has to do now: guide people out if it is in a zone, otherwise keep the exits clear */
    String order(Unit u) {
        String[] row = planFor(u.area.id);
        String away = away(), out = m.dangers.getOut(u);
        if (!u.area.evacuating || row == null)
            return (out == null ? "" : out + " ") + "EVACUATION of " + zone() + " in progress: keep exits " + exitList()
                    + " clear and do not enter the zone unless sent." + letNobodyIn(u.area) + away;
        if (row[1].equals("-"))
            return "EVACUATE " + zoneOf(u.area) + ": " + row[2] + " for the people in " + u.area.id
                    + ". Call the control room now." + away;
        return "EVACUATE " + zoneOf(u.area) + ": guide everyone from " + u.area.id + " to exit " + row[1] + " via "
                + row[2] + " (" + row[3] + " min). Then report at " + row[1] + "." + away;
    }

    // for whoever stands right in front of a zone
    private String letNobodyIn(Area a) {
        LinkedList<String> in = new LinkedList<>();
        for (Graph.Edge e : m.map().neighbours(m.map().indexOf(a.id))) {
            Area n = m.findArea(m.map().name(e.to));
            if (n.evacuating && !n.restricted) in.addLast(n.id);
        }
        return in.isEmpty() ? "" : " Let nobody into " + AutoRules.join(in) + ".";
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
        for (Zone z : zones) if (one == null || z == one) m.rules.signs.expireAbout(z.name); // "please leave ..."
        m.dangers.over(over(one)); // the alarms that led to it are over as well; what a person marked stays marked
        String blocked = m.dangers.none() ? "" : " Still marked as blocked: " + m.dangers.list() + ".";
        if (one == null || zones.size() == 1) {
            reset();
            markAreas();
            m.delivery.dropFailed(MessageKind.EVACUATE);
            for (Unit u : m.unitTree().inOrder())
                if (u.status != UnitStatus.OFF_DUTY)
                    m.delivery.tell(
                            u,
                            MessageKind.BROADCAST,
                            null,
                            "Evacuation of " + ended + " ENDED by " + officer + ". Resume normal duties." + away());
            m.rules.normalDuties();
        } else {
            zones.remove(one);
            markAreas();
            buildPlan();
            for (Unit u : m.unitTree().inOrder())
                if (u.status != UnitStatus.OFF_DUTY)
                    m.delivery.tell(
                            u,
                            MessageKind.EVACUATE,
                            null,
                            "Evacuation of " + ended + " ended by " + officer + ", but the evacuation of " + zone() + GOES_ON);
            tellUnits();
        }
        m.alert(
                AlertKind.EVACUATION,
                ended,
                "Evacuation of " + ended + " ended by " + officer
                        + (zones.isEmpty() ? "" : "; the evacuation of " + zone() + " goes on"));
        m.dispatch.lookAgain(); // whoever was told to stop before the zone goes on
        m.rules.lost.lookAgain();
        m.rules.flowAgain(); // where it is still too full people are held back again
        String next = m.dispatchWaiting(); // what had to wait because nobody was sent into the zone
        m.changed();
        return Result.ok("Evacuation of " + ended + " ended."
                + (zones.isEmpty() ? "" : " The evacuation of " + zone() + " goes on.") + blocked + next);
    }

    // the areas that are not evacuated any more when one zone, or all of them (null), have ended
    private LinkedList<Area> over(Zone one) {
        LinkedList<Area> over = new LinkedList<>(), goOn = new LinkedList<>();
        for (Zone z : zones) for (Area a : m.zoneAreas(z.name)) (one == null || z == one ? over : goOn).addLast(a);
        for (Area a : goOn) while (over.remove(a)) {}
        return over;
    }

    /**
     * What the end of an evacuation means besides, for the question before it: one press on the wrong button told a scout who
     * was waiting before a fire to go in.
     *
     * @param zoneName a zone, or null for all of them
     * @return the dangers that count as over then, and the units that go on into an area they were stopped before; or ""
     */
    String ifEnded(String zoneName) {
        Zone one = null;
        for (Zone z : zones) if (z.name.equalsIgnoreCase(zoneName)) one = z;
        LinkedList<Area> over = over(one);
        return (m.dangers.ifOver(over) + " " + m.dispatch.goOnInto(m.dangers.safeIfOver(over))).trim();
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
                new EvacuationPlanner(m, m.areaTree(), m.map(), linkInfo, exitFlow, m.venue().exits, m.dangers).plan();
        plan.clear();
        for (String[] r : planner.rows()) plan.addLast(r);
        clear = planner.clearMinutes();
        readPassages();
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
        readPassages();
        return out;
    }

    // adds the plan's rows to out as {area, exit, path, walk, "zone" or "", people, minutes to clear, "alone" or ""}
    private LinkedList<String[]> withZoneMark(LinkedList<String[]> out) {
        for (String[] r : plan) {
            Area a = m.findArea(r[0]);
            out.addLast(new String[] {r[0], r[1], r[2], r[3], a != null && a.evacuating ? "zone" : "", r[4], r[5],
                alone(a) ? "alone" : ""});
        }
        return out;
    }

    /** @see CrowdMonitor#evacuationPlan */
    LinkedList<String> lines() {
        LinkedList<String> out = new LinkedList<>();
        for (String[] r : plan) {
            Area a = m.findArea(r[0]);
            String from = r[0] + (a.evacuating ? " (zone)" : ""), alone = alone(a) ? " - NO UNIT THERE" : "";
            if (r[0].equals(r[1])) out.addLast(r[0] + " is an exit: keep it clear");
            else if (r[1].equals("-")) out.addLast(from + ": " + r[2] + alone);
            else
                out.addLast(from + " -> " + r[1] + " via " + r[2] + " (" + r[3] + " min"
                        + (clear > 0 && !r[5].equals("-") ? ", " + r[4] + " people out in about " + r[5] + " min" : "") + ")"
                        + alone);
        }
        return out;
    }

    /** @return the plan row for an area, or null */
    private String[] planFor(String areaId) {
        for (String[] r : plan) if (r[0].equals(areaId)) return r;
        return null;
    }

    /**
     * @return the exits people are led to, separated by commas. As in the plan none where nobody may go, and one that is
     *         evacuated itself only if there are no others
     */
    String exitList() {
        LinkedList<String> outside = new LinkedList<>(), open = new LinkedList<>();
        for (String e : m.venue().exits) {
            Area a = m.findArea(e);
            if (a != null && a.danger != null) continue;
            open.addLast(e);
            if (a == null || !a.evacuating) outside.addLast(e);
        }
        return AutoRules.join(!outside.isEmpty() ? outside : !open.isEmpty() ? open : m.venue().exits);
    }

    /** @return the exit the people of an area are led to, or null if none is known */
    String exitFor(Area a) {
        String[] row = planFor(a.id);
        return row == null || row[1].equals("-") ? null : row[1];
    }

    /** @return the zones being evacuated, in the order they were added: {zone, ordered by, since} */
    LinkedList<String[]> zoneRows() {
        LinkedList<String[]> out = new LinkedList<>();
        for (Evacuation.Zone z : zones())
            out.addLast(new String[] {
                z.name(), z.by(), z.started() == null ? null : z.started().format(HistoryEntry.FORMAT)
            });
        return out;
    }
}

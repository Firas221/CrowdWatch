package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.ds.MergeSort;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * Read-only views of the monitor: sorted lists, the text summary, the areas of a zone and meeting points.
 * {@link CrowdMonitor} calls these while holding its read lock; nothing here changes state or takes a lock.
 */
final class Views {
    private final CrowdMonitor m;
    private final AVLTree<String, Area> areas;
    private final AVLTree<String, Unit> units;
    private final AVLTree<Integer, Incident> incidents;
    private final ArchiveQueue archive;
    private final Evacuation evacuation;

    Views(
            CrowdMonitor m,
            AVLTree<String, Area> areas,
            AVLTree<String, Unit> units,
            AVLTree<Integer, Incident> incidents,
            ArchiveQueue archive,
            Evacuation evacuation) {
        this.m = m;
        this.areas = areas;
        this.units = units;
        this.incidents = incidents;
        this.archive = archive;
        this.evacuation = evacuation;
    }

    /** @see CrowdMonitor#openIncidentsByPriority() */
    Incident[] openIncidentsByPriority() {
        LinkedList<Incident> open = new LinkedList<>();
        for (Incident i : incidents.inOrder()) if (i.open()) open.addLast(i);
        Incident[] a = open.toArray(new Incident[0]);
        MergeSort.sort(a, (x, y) -> {
            int c = x.priority.compareTo(y.priority);
            return c != 0 ? c : Integer.compare(x.id, y.id);
        });
        return a;
    }

    /** @see CrowdMonitor#incidentsByTime() */
    Incident[] incidentsByTime() {
        Incident[] a = incidents.inOrder().toArray(new Incident[0]);
        // numbers are given in the order of reporting; local times are not in order when the clocks go back
        MergeSort.sort(a, (x, y) -> Integer.compare(x.id, y.id));
        return a;
    }

    /** @see CrowdMonitor#areasByLoad() */
    Area[] areasByLoad() {
        Area[] a = areas.inOrder().toArray(new Area[0]);
        MergeSort.sort(a, (x, y) -> {
            int c = y.level.compareTo(x.level);
            if (c != 0) return c;
            c = Integer.compare(y.percent(), x.percent());
            return c != 0 ? c : x.id.compareTo(y.id);
        });
        return a;
    }

    /** @see CrowdMonitor#unitsSorted() */
    Unit[] unitsSorted() {
        Unit[] a = units.inOrder().toArray(new Unit[0]);
        MergeSort.sort(a, (x, y) -> {
            int c = Boolean.compare(y.call() != null, x.call() != null);
            if (c == 0) c = x.status.compareTo(y.status);
            if (c != 0) return c;
            c = x.area.sector.compareTo(y.area.sector);
            return c != 0 ? c : x.id.compareTo(y.id);
        });
        return a;
    }

    /** @see CrowdMonitor#summary() */
    String summary() {
        int avail = 0, busy = 0, off = 0, open = 0, done = 0, people = 0, cap = 0, hot = 0;
        long total = 0;
        int unreachable = 0, called = 0;
        for (Unit u : units.inOrder()) {
            if (u.call() != null) called++;
            if (u.status == UnitStatus.AVAILABLE) avail++;
            else if (u.status == UnitStatus.BUSY) busy++;
            else if (u.status == UnitStatus.UNREACHABLE) unreachable++;
            else off++;
        }
        for (Incident i : incidents.inOrder()) {
            if (i.open()) open++;
            else {
                done++;
                total += i.minutesOpen(m.now());
            }
        }
        for (Area a : areas.inOrder()) {
            people += a.occupancy;
            cap += a.capacity;
            if (a.level.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0) hot++;
        }
        StringBuilder q = new StringBuilder();
        for (Priority p : Priority.values())
            q.append(q.length() == 0 ? "" : ", ")
                    .append(p)
                    .append(' ')
                    .append(m.queue(p).size());
        return "Venue: " + m.venueName() + "\n"
                + "People on site: " + people + " of " + cap + " capacity ("
                + (cap == 0 ? 0 : Math.round(people * 100.0 / cap)) + "%)\n"
                + "Areas at HIGH or CRITICAL: " + hot + " of " + areas.size() + "\n"
                + "Units: " + units.size() + " (" + avail + " available, " + busy + " busy, " + off + " off duty"
                + (unreachable > 0 ? ", " + unreachable + " UNREACHABLE" : "")
                + (called > 0 ? "; " + called + " CALLED FOR HELP" : "") + ")\n"
                + "Incidents: " + open + " open, " + done + " resolved"
                + (done > 0 ? ", average " + total / done + " min to resolve" : "")
                + (archive.count() > 0 ? ", " + archive.count() + " archived" : "") + "\n"
                + "Waiting queues: " + q + "\n"
                + "Automatic dispatch: "
                + (m.venue() == null || m.venue().autoCategory == null
                        ? "not configured"
                        : m.automation()
                                ? "ON (" + m.venue().autoCategory + " at " + m.venue().autoLevel
                                        + (m.venue().autoOnTrend ? " or TREND" : "") + ")"
                                : "OFF")
                + "\n"
                + "Security officer: " + m.officerStatus() + "; automatic incidents awaiting review: "
                + m.awaitingReview().length
                + (evacuation.zone() == null
                        ? ""
                        : "\nEVACUATION IN PROGRESS: " + evacuation.zone() + " (ordered by "
                                + evacuation.zones().getFirst().by() + " at "
                                + evacuation.zones().getFirst().started().format(HistoryEntry.FORMAT) + ")");
    }

    /** @see CrowdMonitor#outdoorAreas() */
    String[] outdoorAreas() {
        LinkedList<String> out = new LinkedList<>();
        for (Area a : areas.inOrder()) {
            boolean o = m.venue() != null && !m.venue().outdoor.isEmpty()
                    ? m.venue().outdoor.contains(a.id)
                    : a.type.equalsIgnoreCase("COURTYARD")
                            || a.type.equalsIgnoreCase("PLAZA")
                            || a.type.equalsIgnoreCase("ENTRANCE");
            if (o && !a.restricted) out.addLast(a.id);
        }
        return out.toArray(new String[0]);
    }

    /** @see CrowdMonitor#device(Incident) */
    String device(Incident i) {
        if (!i.open()) return "closed";
        if (i.unitId == null)
            return m.nobodySent(i) != null
                    ? "nobody is sent - decide"
                    : Dispatch.heldBack(i) != null ? "waits: nobody is sent there" : "waiting in the " + i.priority + " queue";
        if (i.status == IncidentStatus.ON_SCENE) return "on scene";
        Unit u = m.findUnit(i.unitId);
        if (i.acknowledged == null && u != null && m.phoneSilent(u)) return "phone silent: call " + u.id + " by radio";
        if (m.stopped(i) != null) return "waits before " + i.area.id + (m.undecided(i) ? " - decide" : "");
        if (i.acknowledged != null) return "acknowledged";
        return i.reminders > 0 ? "not acknowledged - reminder sent" : "sent, not yet acknowledged";
    }

    /** @see CrowdMonitor#zoneAreas(String) */
    LinkedList<Area> zoneAreas(String zone) {
        LinkedList<Area> out = new LinkedList<>();
        if (zone == null || zone.isBlank()) return out;
        for (Area a : areas.inOrder())
            if (a.id.equalsIgnoreCase(zone.trim()) || a.sector.equalsIgnoreCase(zone.trim())) out.addLast(a);
        if (out.isEmpty() && m.venue() != null)
            for (String[] z : m.venue().fireZones)
                if (z[0].equalsIgnoreCase(zone.trim()))
                    for (int k = 1; k < z.length; k++) {
                        Area a = areas.search(z[k]);
                        if (a != null && !out.contains(a)) out.addLast(a);
                    }
        return out;
    }

    /** @see CrowdMonitor#fireZoneOf(String) */
    String fireZoneOf(String areaId) {
        if (m.venue() == null) return null;
        for (String[] z : m.venue().fireZones)
            for (int k = 1; k < z.length; k++) if (z[k].equalsIgnoreCase(areaId)) return z[0];
        return null;
    }

    /** @see CrowdMonitor#meetingFor(String) */
    String meetingFor(String areaId) {
        Area a = m.findArea(areaId);
        if (a == null || m.venue() == null) return areaId;
        Graph.Paths p = m.distancesFrom(a.id);
        String best = null;
        int bestD = Graph.INF;
        if (m.venue().meetingPoint != null)
            for (String mp : m.venue().meetingPoint.split("\\s+")) {
                int d = p.distanceTo(mp);
                if (d < bestD && safe(m.findArea(mp))) {
                    bestD = d;
                    best = mp;
                }
            }
        if (best != null) return best;
        if (safe(a)) return a.id;
        // the venue's own places are out of the question: an exit outside the zone, or else the nearest safe area
        for (int pass = 0; pass < 2 && best == null; pass++)
            for (Area b : areas.inOrder()) {
                int d = p.distanceTo(b.id);
                if (d >= bestD || b.restricted || !safe(b) || pass == 0 && !m.venue().exits.contains(b.id)) continue;
                bestD = d;
                best = b.id;
            }
        return best == null ? a.id : best;
    }

    private static boolean safe(Area a) {
        return a != null && !a.evacuating && a.danger == null;
    }

    /** @return open automatic incidents that no officer has reviewed yet, oldest first */
    Incident[] awaitingReview() {
        LinkedList<Incident> out = new LinkedList<>();
        for (Incident i : m.incidents.inOrder()) if (i.automatic && i.reviewedBy == null && i.open()) out.addLast(i);
        return out.toArray(new Incident[0]);
    }
}

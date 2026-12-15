package crowdwatch.fx;

import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.LinkedList;
import crowdwatch.ds.MergeSort;
import crowdwatch.ds.MinHeap;
import crowdwatch.model.*;
import crowdwatch.model.Enums.Priority;

/**
 * The text of the Reports and Data structures screens, made from the monitor. The caller holds the
 * monitor's lock. Kept apart from the JavaFX code so it can be read (and checked) without a window.
 */
final class ScreenTexts {
    private ScreenTexts() {}

    /** Open incidents, highest priority first, then the longest waiting. */
    static String openIncidents(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder();
        for (Incident i : m.openIncidentsByPriority())
            sb.append(String.format(
                    "%-6s %-9s %-34s %-12s %-9s %-6s %4d min%n",
                    i,
                    i.priority,
                    i.category.label,
                    i.area.id,
                    i.status,
                    i.unitId == null ? "-" : i.unitId,
                    i.minutesOpen(m.now())));
        return sb.toString();
    }

    /** Areas, highest level and occupancy first. */
    static String areasByLoad(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder();
        for (Area x : m.areasByLoad())
            sb.append(String.format(
                    "%-12s %-34s %-9s %6d / %-6d %4d%%%n",
                    x.id, x.name, x.level, x.occupancy, x.capacity, x.percent()));
        return sb.toString();
    }

    /** Units by status, sector and ID. */
    static String units(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder();
        for (Unit u : m.unitsSorted())
            sb.append(String.format("%-6s %-24s %-12s %-12s %s%n", u.id, u.name, u.status, u.area.id, u.skillList()));
        return sb.toString();
    }

    /** Every incident in memory, by time reported. */
    static String incidentLog(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder();
        for (Incident i : m.incidentsByTime())
            sb.append(String.format(
                    "%-6s %s  %-34s %-12s %-9s %s%n",
                    i, i.reported.format(HistoryEntry.FORMAT), i.category.label, i.area.id, i.status, i.details));
        return sb.toString();
    }

    /** The unit, area and incident AVL trees with their size, height and rotations. */
    static String avlTrees(CrowdMonitor m) {
        return "Unit AVL tree (size " + m.unitTree().size() + ", height "
                + m.unitTree().height() + ", rotations "
                + m.unitTree().rotations() + ")\n" + m.unitTree().shape()
                + "\nArea AVL tree (size " + m.areaTree().size() + ", height "
                + m.areaTree().height() + ")\n"
                + m.areaTree().shape()
                + "\nIncident AVL tree (size " + m.incidentTree().size() + ", height "
                + m.incidentTree().height()
                + ", rotations " + m.incidentTree().rotations() + ")\n"
                + m.incidentTree().shape();
    }

    /** Distance cache statistics and each area's sampled readings and trend. */
    static String cacheAndTrends(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder("Distance cache (AVL tree of Dijkstra results): hits " + m.cacheHits()
                + ", misses " + m.cacheMisses() + "\n\n");
        sb.append("Sampled readings per area (circular buffer, 60 slots, about one per 10 s)\n");
        for (Area a : m.areaTree().inOrder())
            sb.append(String.format(
                    "  %-12s rate %5d/min  critical in %-7s %s%n",
                    a.id, Math.round(m.ratePerMinute(a)), eta(m.minutesToCritical(a)), a.readings));
        return sb.toString();
    }

    /** The waiting queues, one per priority. */
    static String queues(CrowdMonitor m) {
        StringBuilder sb = new StringBuilder();
        for (Priority p : Priority.values()) sb.append(String.format("%-9s %s%n", p, m.queue(p)));
        return sb + "\nDispatch serves CRITICAL first; inside each level, first in first out.";
    }

    /** The area graph as adjacency lists. */
    static String graph(CrowdMonitor m) {
        return "Adjacency lists (walk minutes)\n" + m.map().adjacencyText();
    }

    /** Every area into a min-heap ordered by occupancy (largest on top), then polled out again. */
    static String heapDemo(CrowdMonitor m) {
        MinHeap<Area> h = new MinHeap<>((a, b) -> Integer.compare(b.percent(), a.percent()));
        StringBuilder sb =
                new StringBuilder("Insert every area into a heap ordered by occupancy % (largest on top):\n");
        for (Area a : m.areaTree().inOrder()) {
            h.insert(a);
            sb.append("  insert ").append(a.id).append(" -> ").append(h).append('\n');
        }
        sb.append("\nPoll order:\n");
        while (!h.isEmpty()) {
            Area a = h.poll();
            sb.append("  ").append(a.id).append(' ').append(a.percent()).append("%\n");
        }
        return sb.toString();
    }

    /** Each step of a merge sort of the areas by occupancy, descending. */
    static String mergeTrace(CrowdMonitor m) {
        Area[] a = m.areaTree().inOrder().toArray(new Area[0]);
        LinkedList<String> trace = new LinkedList<>();
        MergeSort.sort(a, (x, y) -> Integer.compare(y.percent(), x.percent()), trace);
        StringBuilder sb = new StringBuilder("Sorting areas by occupancy % (descending):\n");
        for (String s : trace) sb.append(s).append('\n');
        return sb.toString();
    }

    /** @return minutes as shown in the tables: "-" when not rising, "now", or "N min" */
    static String eta(int min) {
        return min < 0 ? "-" : min == 0 ? "now" : min + " min";
    }
}

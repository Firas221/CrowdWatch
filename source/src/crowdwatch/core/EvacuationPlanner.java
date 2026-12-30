package crowdwatch.core;

import crowdwatch.ds.*;
import crowdwatch.model.*;

/**
 * Works out an evacuation plan for the areas marked as evacuating: an exit and a route for every
 * public area, spread over the exits when their capacities are known. No route leads through a dangerous or blocked place
 * ({@link Dangers}); where there is no other way out the plan says so. It only reads the venue; the
 * monitor holds its lock while a plan is made and keeps the result.
 */
final class EvacuationPlanner {
    private final CrowdMonitor m;
    private final AVLTree<String, Area> areas;
    private final Graph map;
    private final AVLTree<String, int[]> linkInfo;
    private final AVLTree<String, Integer> exitFlow;
    private final LinkedList<String> exits;
    private final Dangers dangers;
    // the plan being made: rows {area, exit, path, walk minutes, people, minutes to clear}
    private final LinkedList<String[]> plan = new LinkedList<>();
    // minutes until the last person of the zone is out
    private int clear;
    // per node of the map, worked out once per plan (one search per area reads them for every link):
    // the area, and how many times slower its crowd makes walking through it
    private Area[] node;
    private int[] slower;
    // whether the link between two nodes is a lift, filled in as the searches meet it: 0 not known yet,
    // 1 no, 2 yes; indexed from * size + to (only for venues of up to LIFT_CACHE_NODES areas)
    private byte[] lift;
    static final int LIFT_CACHE_NODES = 2000;

    EvacuationPlanner(
            CrowdMonitor m,
            AVLTree<String, Area> areas,
            Graph map,
            AVLTree<String, int[]> linkInfo,
            AVLTree<String, Integer> exitFlow,
            LinkedList<String> exits,
            Dangers dangers) {
        this.m = m;
        this.areas = areas;
        this.map = map;
        this.linkInfo = linkInfo;
        this.exitFlow = exitFlow;
        this.exits = exits;
        this.dangers = dangers;
    }

    /** @return the plan's rows, in area order */
    LinkedList<String[]> rows() {
        return plan;
    }

    /** @return minutes until the zone is clear; 0 when exit and link capacities are not known */
    int clearMinutes() {
        return clear;
    }

    /**
     * Works out the evacuation plan: an exit for every public area, by a route that never enters the
     * zone (people inside it may cross it on the way out) or a dangerous or blocked place, never uses a lift and avoids
     * crowded areas.
     * <p>
     * Without layout data each area goes to its nearest exit. When the venue gives exit flows
     * ({@code exitflow:}) or link capacities, the plan also spreads people over the exits: areas are
     * planned largest crowd first, and each takes the exit where its people would be out soonest -
     * walking time plus the time to queue through the exit and through every narrow link on the way,
     * given everyone already sent there. A crowd of more than {@link CrowdMonitor#SPLIT_PEOPLE} people is planned
     * in groups (at most {@link CrowdMonitor#SPLIT_PARTS}), so a large courtyard can empty through several exits
     * at once; its rows are listed biggest group first. The plan then estimates, for every area, how long until its
     * last person is out, and the longest of these is the time to clear the venue.
     * One Dijkstra run per area, O(V (V+E) log V) in total, which is small for a venue.
     * If every exit is inside the zone, exits in the zone are used as a last resort.
     * <p>
     * Read the result with {@link #rows} and {@link #clearMinutes}.
     */
    EvacuationPlanner plan() {
        boolean capacityAware = !exitFlow.isEmpty() || linkInfo.size() > 0;
        Area[] order = areas.inOrder().toArray(new Area[0]);
        MergeSort.sort(
                order,
                (x, y) ->
                        x.occupancy != y.occupancy ? Integer.compare(y.occupancy, x.occupancy) : x.id.compareTo(y.id));
        AVLTree<String, Integer> exitLoad = new AVLTree<>(), linkLoad = new AVLTree<>();
        // area ID -> its rows (a large crowd may be split over several exits)
        AVLTree<String, LinkedList<String[]>> rows = new AVLTree<>();
        AVLTree<String, Boolean> connected = connectedToZone();
        for (Area a : order) {
            if (a.restricted) continue;
            if (!connected.isEmpty() && connected.search(a.id) == null) continue;
            rows.insert(a.id, planArea(a, capacityAware, exitLoad, linkLoad));
        }
        addClearTimes(rows, exitLoad, linkLoad);
        if (!capacityAware) clear = 0;
        return this;
    }

    /**
     * @return the areas connected to the zone: only these are planned, so a separate site (Madinah when
     *     Makkah is evacuated) is not affected
     */
    private AVLTree<String, Boolean> connectedToZone() {
        if (node == null) readNodes();
        AVLTree<String, Boolean> connected = new AVLTree<>();
        for (Area z : areas.inOrder()) {
            if (!z.evacuating) continue;
            Graph.Paths zp = dangers.none() ? m.distancesFrom(z.id) : map.shortestPaths(z.id); // also behind a blocked place
            // by node index (the distances are on the same map), not by a name lookup per area
            for (int i = 0; i < Math.min(node.length, zp.dist.length); i++)
                if (node[i] != null && zp.dist[i] < Graph.INF && connected.search(node[i].id) == null)
                    connected.insert(node[i].id, true);
        }
        return connected;
    }

    /**
     * Plans the way out for one area's crowd and adds its people to the loads of the exits and links it
     * uses. With capacities known, a big crowd is planned in up to {@link CrowdMonitor#SPLIT_PARTS} groups that may
     * take different exits.
     *
     * @return the area's rows {area, exit, path, walk minutes, people, ""}, the biggest group first
     */
    private LinkedList<String[]> planArea(
            Area a, boolean capacityAware, AVLTree<String, Integer> exitLoad, AVLTree<String, Integer> linkLoad) {
        Graph.Paths p = waysOut(a);
        int parts = capacityAware
                ? Math.max(
                        1,
                        Math.min(
                                CrowdMonitor.SPLIT_PARTS,
                                (a.occupancy + CrowdMonitor.SPLIT_PEOPLE - 1) / CrowdMonitor.SPLIT_PEOPLE))
                : 1;
        LinkedList<String[]> mine = new LinkedList<>();
        int left = a.occupancy;
        for (int part = 0; part < parts; part++) {
            int group = part == parts - 1 ? left : a.occupancy / parts;
            left -= group;
            String[] best = bestExit(a, p, group, capacityAware, false, exitLoad, linkLoad);
            if (best == null) {
                mine.addLast(new String[] {a.id, "-", noWay(a), "-", String.valueOf(group + left), "-"});
                break;
            }
            add(exitLoad, best[1], group);
            String prev = null;
            for (String id : p.pathTo(best[1])) {
                if (prev != null) add(linkLoad, CrowdMonitor.linkKey(prev, id), group);
                prev = id;
            }
            String[] same = null;
            for (String[] r : mine) if (r[1].equals(best[1]) && r[2].equals(best[2])) same = r;
            if (same != null) same[4] = String.valueOf(Integer.parseInt(same[4]) + group);
            else {
                best[4] = String.valueOf(group);
                mine.addLast(best);
            }
        }
        // the biggest group first, so the main exit of an area is its first row
        String[][] sorted = mine.toArray(new String[0][]);
        MergeSort.sort(sorted, (x, y) -> Integer.compare(Integer.parseInt(y[4]), Integer.parseInt(x[4])));
        LinkedList<String[]> list = new LinkedList<>();
        for (String[] r : sorted) list.addLast(r);
        return list;
    }

    /**
     * What stands in the plan for an area nobody can be led out of: what is in the way, and whether there is another way
     * through staff-only areas. A person has to decide; the program leads nobody through a fire.
     */
    private String noWay(Area a) {
        String[] through = bestExit(a, waysOut(a, false, true), 0, false, true, null, null);
        boolean itself = through != null && through[1].equals(a.id);
        String danger = through == null ? "" : itself ? dangers.at(a.id).toString() : dangers.on(ids(through[2]), true);
        if (danger.isEmpty()) return "no route to an exit: send staff"; // there is none, or only through the zone
        String[] staff = bestExit(a, waysOut(a, true, false), 0, false, false, null, null);
        return (itself ? "NO OTHER WAY OUT than " : "NO WAY OUT that avoids ") + danger
                + (staff == null ? "" : "; through staff-only areas: " + staff[2]);
    }

    // the areas of a path as it is written, "[A -> B -> C]"
    static LinkedList<String> ids(String path) {
        LinkedList<String> out = new LinkedList<>();
        for (String id : path.replaceAll("[\\[\\]]", "").split(" -> ")) if (!id.isBlank()) out.addLast(id.trim());
        return out;
    }

    private Graph.Paths waysOut(Area a) {
        return waysOut(a, false, false);
    }

    /**
     * @param staffOnly also through staff-only areas
     * @param danger    also through dangerous and blocked places and the zone, to find out what is in the way
     * @return the shortest ways from an area that never enter restricted areas or lifts, nor the zone from outside
     *     it, with crowded areas counted as slower
     */
    private Graph.Paths waysOut(Area a, boolean staffOnly, boolean danger) {
        if (node == null) readNodes();
        boolean inside = a.evacuating;
        return map.shortestPaths(a.id, (u, v, w) -> {
            Area next = node[v];
            if (next.restricted && !staffOnly) return Graph.INF;
            if (!danger && (next.danger != null || dangers.closed(map, u, v))) return Graph.INF;
            if (!danger && next.evacuating && !inside) return Graph.INF;
            if (isLift(u, v)) return Graph.INF; // lifts are never used in an evacuation
            return w * slower[v];
        });
    }

    // looks up each node's area and crowd factor once, instead of on every link of every search
    private void readNodes() {
        int n = map.size();
        node = new Area[n];
        slower = new int[n];
        for (int i = 0; i < n; i++) {
            node[i] = areas.search(map.name(i));
            if (node[i] != null) slower[i] = Routing.congestionFactor(node[i].level);
        }
        if (n <= LIFT_CACHE_NODES) lift = new byte[n * n];
    }

    private boolean isLift(int u, int v) {
        int k = lift == null ? -1 : u * node.length + v;
        if (k >= 0 && lift[k] != 0) return lift[k] == 2;
        int[] li = linkInfo.search(CrowdMonitor.linkKey(map.name(u), map.name(v)));
        boolean yes = li != null && li[1] == 1;
        if (k >= 0) lift[k] = (byte) (yes ? 2 : 1);
        return yes;
    }

    /**
     * @param itself whether an exit that is dangerous itself counts for the people who stand in it
     * @return the row {area, exit, path, walk minutes, "0", ""} of the exit where a group of the area's people gets
     *     out soonest (outside the zone if possible, else any exit), or null if no exit can be reached
     */
    private String[] bestExit(
            Area a,
            Graph.Paths p,
            int group,
            boolean capacityAware,
            boolean itself,
            AVLTree<String, Integer> exitLoad,
            AVLTree<String, Integer> linkLoad) {
        String[] best = null;
        for (int pass = 0; pass < 2 && best == null; pass++) {
            double bestScore = Double.MAX_VALUE;
            for (String e : exits) {
                Area ex = m.findArea(e);
                if (ex == null || (pass == 0 && ex.evacuating)) continue;
                if (ex == a && ex.danger != null && !itself) continue; // it burns: its people leave by another one
                int cost = p.distanceTo(ex.id);
                if (cost >= Graph.INF) continue;
                LinkedList<String> path = p.pathTo(ex.id);
                double score = capacityAware ? cost + queueMinutes(path, ex.id, group, exitLoad, linkLoad) : cost;
                if (score < bestScore) {
                    bestScore = score;
                    best = new String[] {a.id, ex.id, path.toString(), String.valueOf(m.routing.walkMinutes(path)), "0", ""};
                }
            }
        }
        return best;
    }

    /**
     * With everyone's loads known, works out the time until each group's last person is out, and puts the
     * rows into the plan in area order. The time to clear is for the zone being evacuated; other areas
     * only get their way out.
     */
    private void addClearTimes(
            AVLTree<String, LinkedList<String[]>> rows,
            AVLTree<String, Integer> exitLoad,
            AVLTree<String, Integer> linkLoad) {
        for (Area a : areas.inOrder()) {
            LinkedList<String[]> list = rows.search(a.id);
            if (list == null) continue;
            for (String[] r : list) {
                if (!r[1].equals("-")) {
                    int areaClear = (int)
                            Math.ceil(Integer.parseInt(r[3]) + queueMinutes(ids(r[2]), r[1], 0, exitLoad, linkLoad));
                    r[5] = String.valueOf(areaClear);
                    if (a.evacuating) clear = Math.max(clear, areaClear);
                }
                plan.addLast(r);
            }
        }
    }

    /**
     * Minutes spent queueing on the way out: the slowest of the exit and every link with a known
     * capacity on the path, given the people already sent that way plus {@code extra} more.
     */
    private double queueMinutes(
            LinkedList<String> path,
            String exit,
            int extra,
            AVLTree<String, Integer> exitLoad,
            AVLTree<String, Integer> linkLoad) {
        double worst = 0;
        Integer flow = exitFlow.search(exit), load = exitLoad.search(exit);
        if (flow != null && flow > 0) worst = ((load == null ? 0 : load) + extra) / (double) flow;
        String prev = null;
        for (String id : path) {
            if (prev != null) {
                String key = CrowdMonitor.linkKey(prev, id);
                int[] li = linkInfo.search(key);
                if (li != null && li[0] > 0) {
                    Integer l = linkLoad.search(key);
                    worst = Math.max(worst, ((l == null ? 0 : l) + extra) / (double) li[0]);
                }
            }
            prev = id;
        }
        return worst;
    }

    private static void add(AVLTree<String, Integer> t, String key, int n) {
        Integer v = t.search(key);
        t.insert(key, (v == null ? 0 : v) + n);
    }
}

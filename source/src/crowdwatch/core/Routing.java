package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.CrowdLevel;

/**
 * The venue's walking map: areas and links as a graph, the shortest walking times from each area (worked out once
 * and kept until the layout or a danger changes), and routes for the public and for responders. None of them leads through
 * a dangerous or blocked place ({@link Dangers}). The monitor holds its lock around every call; the distance cache has its
 * own lock as well, because readers fill it.
 */
final class Routing {
    private final AVLTree<String, Area> areas;
    // areas and walking links
    private final Graph map = new Graph();
    // area ID -> Dijkstra result from that area; cleared when areas or links change
    private final AVLTree<String, Graph.Paths> distanceCache = new AVLTree<>();
    // set by Dangers itself
    Dangers dangers;
    // distance cache statistics (shown in the GUI and checked by the tests)
    private int cacheHits, cacheMisses;

    Routing(AVLTree<String, Area> areas) {
        this.areas = areas;
    }

    Graph graph() {
        return map;
    }

    int cacheHits() {
        return cacheHits;
    }

    int cacheMisses() {
        return cacheMisses;
    }

    /** Forgets every area and link. */
    void clear() {
        distanceCache.clear();
        map.clear();
    }

    void addArea(String id) {
        map.addNode(id);
        forget();
    }

    /** Forgets the walking times worked out so far. */
    void forget() {
        synchronized (distanceCache) {
            distanceCache.clear();
        }
    }

    /** @return false if an area is unknown, the link exists already, or the time is not positive */
    boolean connect(String a, String b, int walkMinutes) {
        forget();
        return map.connect(a, b, walkMinutes);
    }

    /** @return true if two areas have a direct walking link */
    boolean linked(String a, String b) {
        for (Graph.Edge e : map.neighbours(map.indexOf(a))) if (map.name(e.to).equals(b)) return true;
        return false;
    }

    /**
     * Shortest walking times from one area: the first request runs Dijkstra (O((V+E) log V)) and keeps the result
     * in an AVL tree, later ones are an O(log V) lookup. As on the routes that units are given ({@link #route}), no way leads
     * through a staff-only or a dangerous area; it can be the start or the end of one (a unit may stand in it).
     */
    Graph.Paths distancesFrom(String areaId) {
        synchronized (distanceCache) {
            Graph.Paths p = distanceCache.search(areaId);
            if (p != null) {
                cacheHits++;
                return p;
            }
            cacheMisses++;
            int start = map.indexOf(areaId);
            p = map.shortestPaths(
                    areaId, (u, v, w) -> u != start && noWayThrough(u) || dangers.closed(map, u, v) ? Graph.INF : w);
            distanceCache.insert(areaId, p);
            return p;
        }
    }

    private boolean noWayThrough(int node) {
        Area a = areas.search(map.name(node));
        return a != null && (a.restricted || a.danger != null);
    }

    /** @return the dangerous and blocked places on the way between two areas that would be the shortest, in words, or "" */
    String inTheWay(Area from, Area to) {
        if (dangers.none()) return "";
        Graph.Paths p = map.shortestPaths(from.id, (u, v, w) -> {
            Area next = areas.search(map.name(v));
            return next.restricted && next != to ? Graph.INF : w;
        });
        return dangers.on(p.pathTo(to.id), false);
    }

    /** Cost multiplier for entering an area in crowd-aware routing: LOW x1, MODERATE x2, HIGH x4, CRITICAL x10. */
    static int congestionFactor(CrowdLevel level) {
        return switch (level) {
            case LOW -> 1;
            case MODERATE -> 2;
            case HIGH -> 4;
            case CRITICAL -> 10;
        };
    }

    /**
     * A walking route with Dijkstra. Restricted and dangerous areas are never passed through (unless one is the
     * destination), nor a blocked passage, nor, if asked, an evacuation zone; crowd-aware routes multiply each link by the
     * congestion factor of the area it enters. A fresh Dijkstra each time, because the costs follow live crowd levels.
     */
    CrowdMonitor.Route route(Area from, Area to, boolean avoidCrowds, boolean avoidEvacuation) {
        if (from == null || to == null)
            return new CrowdMonitor.Route(new LinkedList<>(), Graph.INF, Graph.INF, new LinkedList<>());
        Graph.Paths p = map.shortestPaths(from.id, (u, v, w) -> {
            Area next = areas.search(map.name(v));
            if ((next.restricted || next.danger != null || (avoidEvacuation && next.evacuating)) && next != to)
                return Graph.INF;
            if (dangers.closed(map, u, v)) return Graph.INF;
            return avoidCrowds ? w * congestionFactor(next.level) : w;
        });
        LinkedList<String> path = p.pathTo(to.id);
        // the real walk minutes along the path (the Dijkstra cost may be weighted)
        int walk = walkMinutes(path);
        return new CrowdMonitor.Route(path, p.distanceTo(to.id), path.isEmpty() ? Graph.INF : walk, p.visitOrder);
    }

    /** @return real walking minutes along a path of area IDs */
    int walkMinutes(LinkedList<String> path) {
        int walk = 0;
        String prev = null;
        for (String id : path) {
            if (prev != null)
                for (Graph.Edge e : map.neighbours(map.indexOf(prev)))
                    if (map.name(e.to).equals(id)) walk += e.weight;
            prev = id;
        }
        return walk;
    }
}

package crowdwatch.core;

import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The data of the monitored venue and the one lock that guards them: its areas and the ways between them, its units, the
 * incidents and their categories, the clock, the alerts and who is told of a change. {@link CrowdMonitor} adds the rules
 * and everything that can be done; its description says how the lock is used.
 */
public abstract class VenueState {
    /** @param clock time source; {@link Clock#SYSTEM} in the application, a fixed clock in tests */
    VenueState(Clock clock) {
        this.clock = clock;
    }

    // how far back the trend rate looks
    public static final int TREND_WINDOW_MINUTES = 10;
    /** Category code of SOS incidents; built in, so every venue has it. */
    public static final String SOS_CODE = "SOS";

    // time source (fixed in tests)
    final Clock clock;
    // the loaded venue
    VenueProfile venue;
    // occupancy thresholds and density limits, and how a count becomes a level
    final CrowdLevels levels = new CrowdLevels();
    // area ID -> area
    final AVLTree<String, Area> areas = new AVLTree<>();
    // unit ID -> unit
    final AVLTree<String, Unit> units = new AVLTree<>();
    // incident number -> incident (sequential keys, so the AVL balancing matters)
    final AVLTree<Integer, Incident> incidents = new AVLTree<>();
    // category code -> category
    final AVLTree<String, Category> categories = new AVLTree<>();
    // the walking map: areas and links, cached distances, routes
    final Routing routing = new Routing(areas);
    // the newest MAX_ALERTS alerts, newest first
    final AlertLog alerts = new AlertLog();
    // registered output hooks, each called on its own thread, outside this monitor's lock
    final Listeners listeners = new Listeners();
    // readers share it, writers hold it alone
    private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
    private final Hold readHold = new Hold(rw.readLock()), writeHold = new Hold(rw.writeLock());
    // built-in SOS category: CRITICAL, any unit may respond
    final Category sos = new Category(SOS_CODE, "SOS - person in danger", Priority.CRITICAL, null, false);
    // layout: "A|B" (IDs in order) -> {people per minute the link can carry (0 = no limit), 1 if it is a lift}
    final AVLTree<String, int[]> linkInfo = new AVLTree<>();
    // layout: exit area -> people per minute it lets out
    final AVLTree<String, Integer> exitFlow = new AVLTree<>();

    /** A held lock; closing it releases the lock, so it fits a try-with-resources block. */
    public static final class Hold implements AutoCloseable {
        private final Lock lock;

        private Hold(Lock lock) {
            this.lock = lock;
        }
        /** Releases the lock. */
        @Override
        public void close() {
            lock.unlock();
        }
    }

    /** Takes the shared read lock: other readers may run at the same time, writers wait. */
    public Hold read() {
        rw.readLock().lock();
        return readHold;
    }

    /** Takes the read lock if it can be had within so many milliseconds. @return null if not */
    public Hold tryRead(long millis) {
        try {
            return rw.readLock().tryLock(millis, java.util.concurrent.TimeUnit.MILLISECONDS) ? readHold : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Takes the write lock: nothing else runs on the monitor until it is released.
     *
     * @throws IllegalStateException if this thread holds only the read lock, because waiting for
     *         the write lock then would wait for itself forever
     */
    public Hold write() {
        if (rw.getReadHoldCount() > 0 && !rw.isWriteLockedByCurrentThread())
            throw new IllegalStateException("cannot change the monitor while only reading it");
        rw.writeLock().lock();
        return writeHold;
    }

    /** @return true if this thread holds the read or the write lock */
    public boolean heldByThisThread() {
        return rw.isWriteLockedByCurrentThread() || rw.getReadHoldCount() > 0;
    }

    /** @return the current time from the clock */
    public LocalDateTime now() {
        return clock.now();
    }
    /** @return the loaded venue profile */
    public VenueProfile venue() {
        return venue;
    }
    /** @return the venue's name, or "No venue" before one is loaded */
    public String venueName() {
        return venue == null ? "No venue" : venue.name;
    }
    /** @return the three level thresholds in percent (MODERATE, HIGH, CRITICAL) */
    public int[] thresholds() {
        return levels.thresholds();
    }

    /** @return people per square metre at which an area with a known size becomes MODERATE, HIGH and CRITICAL */
    public double[] densityThresholds() {
        return levels.density();
    }
    /** Direct access to the area tree. Hold the monitor's lock while using it. */
    public AVLTree<String, Area> areaTree() {
        return areas;
    }
    /** Direct access to the unit tree. Hold the monitor's lock while using it. */
    public AVLTree<String, Unit> unitTree() {
        return units;
    }
    /** Direct access to the incident tree. Hold the monitor's lock while using it. */
    public AVLTree<Integer, Incident> incidentTree() {
        return incidents;
    }
    /** Direct access to the category tree. Hold the monitor's lock while using it. */
    public AVLTree<String, Category> categoryTree() {
        return categories;
    }
    /** Direct access to the area graph. Hold the monitor's lock while using it. */
    public Graph map() {
        return routing.graph();
    }
    /** @return the newest alerts (at most {@link #MAX_ALERTS}), newest first */
    public LinkedList<Alert> alerts() {
        return alerts.list();
    }
    /** @return how many distance lookups were answered from the cache */
    public int cacheHits() {
        return routing.cacheHits();
    }
    /** @return how many distance lookups needed a new Dijkstra run */
    public int cacheMisses() {
        return routing.cacheMisses();
    }

    /**
     * Shortest walking times from one area to every other area, with caching.
     * <p>
     * The first request for an area runs Dijkstra (O((V+E) log V)) and stores the result in an
     * AVL tree. Later requests for the same area are an O(log V) lookup. The cache is cleared
     * whenever an area or link is added, because the distances may change.
     *
     * @param areaId starting area
     * @return distances and paths from that area
     */
    public Graph.Paths distancesFrom(String areaId) {
        try (Hold lockHeld = read()) {
            return routing.distancesFrom(areaId);
        }
    }

    /** Registers an output hook that is told about every alert and change. */
    public void addListener(MonitorListener l) {
        try (Hold lockHeld = write()) {
            listeners.add(l);
        }
    }
    /** Unregisters an output hook. */
    public void removeListener(MonitorListener l) {
        try (Hold lockHeld = write()) {
            listeners.remove(l);
        }
    }

    /**
     * Tells every listener that something changed (the GUI refreshes).
     * The call is queued for the listener's own thread; if one is already queued, nothing more is added,
     * so a burst of sensor updates causes a single onChange.
     */
    void changed() {
        version.incrementAndGet();
        listeners.changed();
    }

    // grows with every change and every alert, so that whoever saves knows whether there is anything new
    private final java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong();

    /** @return a number that is another one after every change and every alert */
    public long version() {
        return version.get();
    }

    /**
     * Records a new alert at the front of the alert list and queues it for every listener.
     * Only the newest {@link #MAX_ALERTS} alerts are kept.
     * Listeners are called on their own threads, after this method returns, never under the
     * monitor's lock, so a slow listener cannot hold up the monitor.
     */
    void alert(AlertKind kind, String ref, String text) {
        version.incrementAndGet();
        listeners.alert(alerts.add(now(), kind, ref, text));
    }

    /**
     * Adds an area to the tree and the graph. IDs are stored in upper case.
     *
     * @return the new area
     */
    public Area addArea(String id, String name, String sector, String type, int capacity, boolean restricted) {
        try (Hold lockHeld = write()) {
            Area a = new Area(
                    id.trim().toUpperCase(Locale.ROOT),
                    name.trim(),
                    sector.trim(),
                    type.trim().toUpperCase(Locale.ROOT),
                    capacity,
                    restricted);
            areas.insert(a.id, a);
            routing.addArea(a.id);
            return a;
        }
    }

    /**
     * Adds a two-way walking link between two areas and clears the distance cache.
     *
     * @return false if an area is unknown, the link exists already, or the time is not positive
     */
    public boolean connect(String a, String b, int walkMinutes) {
        try (Hold lockHeld = write()) {
            return routing.connect(norm(a), norm(b), walkMinutes);
        }
    }

    /**
     * Adds an incident category. The code is stored in upper case.
     *
     * @return the new category
     */
    public Category addCategory(String code, String label, Priority priority, String skill, boolean personal) {
        try (Hold lockHeld = write()) {
            Category c = new Category(code.trim().toUpperCase(Locale.ROOT), label.trim(), priority, skill, personal);
            categories.insert(c.code, c);
            return c;
        }
    }

    /**
     * @param id area ID (not case-sensitive)
     * @return the area, or null if there is none
     */
    public Area findArea(String id) {
        try (Hold lockHeld = read()) {
            return id == null ? null : areas.search(norm(id));
        }
    }

    /**
     * @param id unit ID (not case-sensitive)
     * @return the unit, or null if there is none
     */
    public Unit findUnit(String id) {
        try (Hold lockHeld = read()) {
            return id == null ? null : units.search(norm(id));
        }
    }
    /**
     * @param id incident number, e.g. 1001
     * @return the incident, or null if there is none
     */
    public Incident findIncident(int id) {
        try (Hold lockHeld = read()) {
            return incidents.search(id);
        }
    }
    /**
     * @param code category code (not case-sensitive)
     * @return the category, or null if there is none
     */
    public Category findCategory(String code) {
        try (Hold lockHeld = read()) {
            if (code == null) return null;
            Category c = categories.search(norm(code));
            return c == null && SOS_CODE.equals(norm(code)) ? sos : c;
        }
    }

    /** @return the open incident assigned to this unit, or null if it has none */
    public Incident activeIncident(String unitId) {
        try (Hold lockHeld = read()) {
            for (Incident i : incidents.inOrder()) if (i.open() && unitId.equals(i.unitId)) return i;
            return null;
        }
    }

    /**
     * The level from people per square metre (LOW if the area's size is not known). Capacity
     * figures are often set for comfort or fire rules; density says directly how tightly people
     * stand, which is what makes a crowd dangerous.
     */
    public CrowdLevel densityLevel(Area a) {
        try (Hold lockHeld = read()) {
            return levels.forDensity(a);
        }
    }

    /**
     * Converts an occupancy percentage to a crowd level using the venue's three thresholds.
     * For the sample airport (60/80/95): below 60 LOW, 60-79 MODERATE, 80-94 HIGH, 95 and above CRITICAL.
     */
    public CrowdLevel levelFor(int percent) {
        try (Hold lockHeld = read()) {
            return levels.forPercent(percent);
        }
    }

    /**
     * @return how fast the area is filling over the last {@link #TREND_WINDOW_MINUTES} minutes, in people per minute
     */
    public double ratePerMinute(Area a) {
        try (Hold lockHeld = read()) {
            return a.ratePerMinute(now(), TREND_WINDOW_MINUTES);
        }
    }

    /**
     * @return predicted minutes until the area reaches CRITICAL at the current rate; 0 if already there, -1 if not rising
     */
    public int minutesToCritical(Area a) {
        try (Hold lockHeld = read()) {
            return a.minutesTo(levels.criticalPercent(a), ratePerMinute(a));
        }
    }

    /** @return the people counted in all areas now */
    public long peopleCounted() {
        try (Hold lockHeld = read()) {
            long n = 0;
            for (Area a : areas.inOrder()) n += a.occupancy;
            return n;
        }
    }

    /** Name used for "outside the venue" in {@link #movePeople}: a gate counter at the venue boundary. */
    public static final String OUTSIDE = "OUTSIDE";

    /** A route between two areas for signage or staff guidance. */
    public static final class Route {
        // area IDs from start to destination; empty if there is no route
        public final LinkedList<String> path;
        // total edge cost used by Dijkstra (weighted by crowd level in crowd-aware mode)
        public final int cost;
        // real walking minutes along the path
        public final int walk;
        // order in which Dijkstra settled the areas
        public final LinkedList<String> visitOrder;

        /** Creates a route result (built by {@link CrowdMonitor#route}). */
        Route(LinkedList<String> path, int cost, int walk, LinkedList<String> visitOrder) {
            this.path = path;
            this.cost = cost;
            this.walk = walk;
            this.visitOrder = visitOrder;
        }

        /** @return true if a route exists */
        public boolean found() {
            return !path.isEmpty();
        }
    }

    /**
     * Cost multiplier for entering an area in crowd-aware routing:
     * LOW x1, MODERATE x2, HIGH x4, CRITICAL x10.
     */
    public int congestionFactor(CrowdLevel level) {
        try (Hold lockHeld = read()) {
            return Routing.congestionFactor(level);
        }
    }

    /**
     * Finds a walking route between two areas with Dijkstra.
     * <p>
     * Restricted areas are never passed through (unless one is the destination). In
     * crowd-aware mode, each link's walk time is multiplied by the congestion factor of the area
     * it enters, so the route goes around HIGH and CRITICAL areas when a reasonable detour exists.
     * This runs a fresh Dijkstra (no cache) because the costs depend on live crowd levels.
     *
     * @param avoidCrowds true for the crowd-aware route, false for the shortest walk
     * @return the route; {@link Route#found()} is false if there is none
     */
    public Route route(String fromId, String toId, boolean avoidCrowds) {
        try (Hold lockHeld = read()) {
            return route(fromId, toId, avoidCrowds, true);
        }
    }

    /**
     * Route with a choice about the evacuation zone: public routes avoid it, while a responder
     * sent to a task inside the zone may pass through it.
     */
    Route route(String fromId, String toId, boolean avoidCrowds, boolean avoidEvacuation) {
        return routing.route(findArea(fromId), findArea(toId), avoidCrowds, avoidEvacuation);
    }

    /** @return the key of a link in {@link #linkInfo}: the two IDs in alphabetical order */
    static String linkKey(String a, String b) {
        String x = norm(a), y = norm(b);
        return x.compareTo(y) <= 0 ? x + "|" + y : y + "|" + x;
    }

    /** @return people per minute a link can carry, 0 if no limit is known */
    public int linkCapacity(String a, String b) {
        try (Hold lockHeld = read()) {
            int[] i = linkInfo.search(linkKey(a, b));
            return i == null ? 0 : i[0];
        }
    }

    /** @return true if a link is a lift (never used in an evacuation) */
    public boolean isLift(String a, String b) {
        try (Hold lockHeld = read()) {
            int[] i = linkInfo.search(linkKey(a, b));
            return i != null && i[1] == 1;
        }
    }

    /** @return people per minute an exit lets out, 0 if not known */
    public int exitFlow(String exitId) {
        try (Hold lockHeld = read()) {
            Integer f = exitFlow.search(norm(exitId));
            return f == null ? 0 : f;
        }
    }

    /**
     * Length check for text typed by users, matching the database column sizes.
     *
     * @return a refusal if the text is longer than {@code max} characters, otherwise null
     */
    static Result tooLong(String field, String text, int max) {
        return text != null && text.trim().length() > max
                ? Result.fail(field + ": too long (" + text.trim().length() + " characters; at most " + max + ").")
                : null;
    }

    // IDs and codes are compared in upper case without surrounding spaces
    static String norm(String s) {
        return s == null ? null : s.trim().toUpperCase(Locale.ROOT);
    }
}

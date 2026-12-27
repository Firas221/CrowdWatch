package crowdwatch.core;

import crowdwatch.util.WallTime;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * The heart of CrowdWatch: holds the venue's data and applies every rule.
 * <p>
 * All input paths (the JavaFX console, the web API, sensor feeds, the database loader) call the
 * public methods of this class, and all output goes through alerts and
 * {@link MonitorListener}s. The class knows nothing about airports or mosques; everything
 * venue-specific comes from a {@link VenueProfile}.
 * <p>
 * <b>Data structures used</b>
 * <ul>
 * <li>AVL trees for areas, units, incidents and categories by ID, and for the distance cache</li>
 * <li>a graph of areas and walking links, searched with Dijkstra</li>
 * <li>one FIFO queue per priority for incidents waiting for a unit</li>
 * <li>linked lists for alerts and listeners</li>
 * <li>merge sort for the reports</li>
 * </ul>
 * <b>Thread safety:</b> every public method that reads or changes data holds this monitor's
 * read/write lock, so feeds and API requests can run on their own threads. Methods that only
 * read take the shared read lock and run side by side; methods that change data take the write
 * lock and run alone. Code that walks the trees directly (through {@link #areaTree()} and
 * similar accessors) must hold the lock too, i.e. use {@code try (var h = monitor.read()) { ... }},
 * or {@link #write()} if it changes anything. Listeners are called on a separate event
 * thread, outside the lock (see {@link MonitorListener}).
 * <p>
 * <b>Why one lock and one entry point:</b> the work itself lives in package-private parts (Dispatch, Occupancy,
 * Evacuation, AutoRules, TimedChecks, VenueLoader and others), but they share the same trees and one action often
 * touches several of them: a count can raise a level, dispatch a unit, hold a flow and draft a sign. Under one lock
 * such an action is atomic, so a screen or an API request never sees half of it and the parts never wait on each
 * other in different orders (no deadlock). That is why callers go through this class, which takes the lock and
 * passes the call on, and why the parts are not reached directly.
 */
public final class CrowdMonitor {
    // rising to this level or above raises a CROWD alert; dropping below it raises an all-clear
    public static final CrowdLevel ALERT_LEVEL = CrowdLevel.HIGH;
    // how far back the trend rate looks
    public static final int TREND_WINDOW_MINUTES = 10;
    // raise a TREND alert if CRITICAL is expected within this many minutes
    public static final int TREND_WARNING_MINUTES = 10;
    /** Number of alerts kept; the oldest is dropped when a new one arrives, so memory and save time stay bounded. */
    public static final int MAX_ALERTS = 1000;
    /** Longest note or reason accepted on resolve and reassign (it is stored in the history). */
    public static final int MAX_NOTE = 300;
    /** Units within this many minutes' walk of an SOS are alerted as possible backup. */
    public static final int SOS_NEARBY_MINUTES = 5;
    /** After a TREND alert, the same area raises no new TREND alert for this many minutes (stops repeated alerts from jumpy sensor counts). */
    public static final int TREND_COOLDOWN_MINUTES = 10;
    /** A level only drops when the occupancy is this many percentage points below its threshold (stops a level flipping at the boundary). */
    public static final int HYSTERESIS_PERCENT = 2;
    /** Archived incidents kept waiting for the database at most; with no database the oldest are dropped. */
    public static final int MAX_PENDING_ARCHIVE = 10_000;
    /** Category code of SOS incidents; built in, so every venue has it. */
    public static final String SOS_CODE = "SOS";

    // time source (fixed in tests)
    private final Clock clock;
    // the loaded venue
    private VenueProfile venue;
    // occupancy thresholds and density limits, and how a count becomes a level
    private final CrowdLevels levels = new CrowdLevels();
    // area ID -> area
    private final AVLTree<String, Area> areas = new AVLTree<>();
    // unit ID -> unit
    private final AVLTree<String, Unit> units = new AVLTree<>();
    // incident number -> incident (sequential keys, so the AVL balancing matters)
    private final AVLTree<Integer, Incident> incidents = new AVLTree<>();
    // category code -> category
    private final AVLTree<String, Category> categories = new AVLTree<>();
    // the walking map: areas and links, cached distances, routes
    private final Routing routing = new Routing(areas);
    // the newest MAX_ALERTS alerts, newest first
    private final AlertLog alerts = new AlertLog();
    // registered output hooks, each called on its own thread, outside this monitor's lock
    private final Listeners listeners = new Listeners();
    // readers share it, writers hold it alone
    private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
    private final Hold readHold = new Hold(rw.readLock()), writeHold = new Hold(rw.writeLock());
    // built-in SOS category: CRITICAL, any unit may respond
    private final Category sos = new Category(SOS_CODE, "SOS - person in danger", Priority.CRITICAL, null, false);
    // automatic dispatch on crowd levels (the officer can switch it off)
    private boolean automation = true;
    // security officer: last name checked in, time of the check-in, time of the last SUPERVISION alert
    private final Supervision supervision = new Supervision();
    // layout: "A|B" (IDs in order) -> {people per minute the link can carry (0 = no limit), 1 if it is a lift}
    private final AVLTree<String, int[]> linkInfo = new AVLTree<>();
    // layout: exit area -> people per minute it lets out
    private final AVLTree<String, Integer> exitFlow = new AVLTree<>();
    // people in and out through the gates, for the count check
    private final GateCounts gates = new GateCounts(this);
    // places nobody is led through: alarms, blocked doors and corridors
    final Dangers dangers = new Dangers(this, routing);
    // which units hear what is sent to their phones
    final Phones phones = new Phones(this);
    final OnTheWay onTheWay = new OnTheWay(this);
    // answers SOS calls
    private final SosResponse sosResponse = new SosResponse(this);
    // the evacuation in progress, if any, and its plan
    private final Evacuation evacuation = new Evacuation(this, linkInfo, exitFlow);
    // builds areas, links and categories from a venue profile, checking the names it uses
    private final VenueLoader loader = new VenueLoader(this, levels, linkInfo, exitFlow);
    // delivery channels for unit messages (radio gateway, console relay), and stand-by
    final UnitDelivery delivery = new UnitDelivery(this);
    // resolved incidents waiting to be written to the archive table by the next save, and how many were archived
    private final ArchiveQueue archive = new ArchiveQueue();
    // read-only views: sorted lists, the summary, zones and meeting points (called under the lock)
    private final Views views = new Views(this, areas, units, incidents, archive, evacuation);
    // the supervision alert, chasing unacknowledged tasks and archiving, run by every tick
    private final TimedChecks timedChecks = new TimedChecks(this, supervision, archive);
    // incidents from report to close: numbers, queues, units, escalation
    private final Dispatch dispatch = new Dispatch(this);
    // what units report from the field and what the control room sends them
    private final UnitReports unitReports = new UnitReports(this);
    // the officer's own actions: check-in, review, messages to all units, count-check reset
    private final OfficerActions officerActions = new OfficerActions(this, supervision, gates);
    // people counts, crowd levels, trend warnings and the automatic dispatch they start
    private final Occupancy occupancy = new Occupancy(this, levels, gates, routing);
    // the further automatic rules (sensor health, follow-ups, flow, lost persons, shifts, signs ...)
    final AutoRules rules = new AutoRules(this);
    // what is held about persons, and erasing it
    final PersonalData personal = new PersonalData(this);
    // the last save and backup, and what is wrong with them (reported by the database)
    private final Storage storage = new Storage(this);
    // runs the automatic checks one by one
    final CheckRunner checks = new CheckRunner(this);
    // what the database keeps beside areas, units and incidents
    private final SavedState saved = new SavedState(this, supervision, evacuation, gates, alerts);

    /** @return what the database keeps beside areas, units and incidents, and puts back */
    public SavedState saved() {
        return saved;
    }

    /**
     * Creates an empty monitor. Call {@link #loadVenue} before using it.
     *
     * @param clock time source; {@link Clock#SYSTEM} in the application, a fixed clock in tests
     */
    public CrowdMonitor(Clock clock) {
        this.clock = clock;
    }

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
    /** @return the waiting queue for one priority level */
    public Queue<Incident> queue(Priority p) {
        return dispatch.queue(p);
    }
    /** @return the newest alerts (at most {@link #MAX_ALERTS}), newest first */
    public LinkedList<Alert> alerts() {
        return alerts.list();
    }
    /** @return the number the next incident will get */
    public int nextIncidentId() {
        return dispatch.nextIncidentId();
    }
    /** Sets the next incident number (used when loading from the database). */
    public void setNextIncidentId(int id) {
        dispatch.setNextIncidentId(id);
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
     * Waits until every queued listener call and unit message has been delivered or has failed (used by the
     * tests and before shutting down). Do not call it while holding the monitor's lock.
     *
     * @param timeoutMillis longest time to wait
     * @return true if everything was delivered in time
     */
    public boolean awaitListeners(long timeoutMillis) {
        long end = System.nanoTime() + timeoutMillis * 1_000_000;
        try {
            // the channels first: what they could not deliver becomes an alert, which the listeners are told
            if (!delivery.awaitIdle(timeoutMillis)) return false;
            EventDispatcher[] queues;
            try (Hold lockHeld = read()) {
                queues = listeners.queues();
            }
            for (EventDispatcher q : queues)
                if (!q.awaitIdle((end - System.nanoTime()) / 1_000_000)) return false;
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Replaces all data with a venue profile.
     * <p>
     * Clears every tree, the graph, the queues, the alerts and the distance cache, then builds
     * areas, links and categories from the profile.
     *
     * @param p    the venue
     * @param seed true to also create the sample units and starting counts from the profile;
     *             false when the database is about to restore its own units and incidents
     */
    public void loadVenue(VenueProfile p, boolean seed) {
        try (Hold lockHeld = write()) {
            reset(p);
            loader.load(p);
            if (seed) {
                alert(AlertKind.SYSTEM, p.code, "Venue loaded: " + p.name);
                for (String[] u : p.units) addUnit(u[0], u[1], u[2], u.length > 3 ? u[3].split(",") : new String[0]);
                for (String[] o : p.occupancy) updateOccupancy(o[0], Integer.parseInt(o[1]), Source.OFFICIAL);
            }
            changed();
        }
    }

    /** Forgets the previous venue: areas, units, incidents, alerts, queues, evacuation, gate counts, automation. */
    private void reset(VenueProfile p) {
        venue = p;
        saved.venueFiles(VenueChange.fingerprint(p));
        levels.setThresholds(p.thresholds);
        areas.clear();
        units.clear();
        incidents.clear();
        categories.clear();
        routing.clear();
        alerts.clear();
        dispatch.reset();
        archive.reset();
        supervision.reset();
        phones.reset();
        onTheWay.reset();
        dangers.reset();
        evacuation.reset();
        rules.reset();
        records.reset();
        gates.reset();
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

    /** @return units on duty at an area, sent there, or busy with a task there */
    public int unitsAt(String areaId) {
        try (Hold lockHeld = read()) {
            Area a = findArea(areaId);
            return a == null ? 0 : rules.staffing.unitsAt(a);
        }
    }

    /** @return how many units an area should have now (0 below HIGH) */
    public int unitsWanted(String areaId) {
        try (Hold lockHeld = read()) {
            Area a = findArea(areaId);
            return a == null ? 0 : rules.staffing.target(a);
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

    /**
     * Adds a response unit at an area. A new unit is free at once, so any waiting incident it
     * can take is dispatched to it.
     *
     * @param skills skills and languages, e.g. "Arabic", "first-aid"
     * @return refused if the ID or name is missing, the ID is taken or longer than 20 characters, or the area is unknown
     */
    public Result addUnit(String id, String name, String areaId, String... skills) {
        try (Hold lockHeld = write()) {
            if (id == null || id.isBlank() || name == null || name.isBlank())
                return Result.fail("Unit ID and name are required.");
            if (tooLong("Unit ID", id, 20) != null) return tooLong("Unit ID", id, 20);
            if (findUnit(id) != null) return Result.fail("Unit " + norm(id) + " already exists.");
            Area a = findArea(areaId);
            if (a == null) return Result.fail("Unknown area: " + areaId);
            Unit u = new Unit(norm(id), name.trim(), a);
            for (String s : skills) if (s != null && !s.isBlank()) u.skills.addLast(s.trim());
            u.history.addLast(new HistoryEntry(now(), "Unit created at " + a.id));
            units.insert(u.id, u);
            String extra = dispatchWaiting();
            changed();
            return Result.ok("Unit " + u.id + " added at " + a.name + "." + extra);
        }
    }

    /**
     * Moves a unit to another area.
     *
     * @param approved supervisor approval; required to enter a restricted area
     * @return refused if the unit or area is unknown, it is already there, the area is restricted
     *         without approval, or the area cannot be reached from where the unit is
     */
    public Result moveUnit(String unitId, String areaId, boolean approved) {
        try (Hold lockHeld = write()) {
            return moveUnit(unitId, areaId, approved ? "supervisor" : null);
        }
    }

    /**
     * Moves a unit; a restricted area needs the name of the person who approved it, which is kept
     * in the unit's history.
     *
     * @param approvedBy who approved entering a restricted area, or null if nobody did
     */
    public Result moveUnit(String unitId, String areaId, String approvedBy) {
        try (Hold lockHeld = write()) {
            return unitReports.move(unitId, areaId, approvedBy);
        }
    }

    // ================================================================ records, scout phones, weather

    /**
     * Shows the control room a visitor's report that was not made an incident by itself, because many came in at the same
     * time. An operator reads it and decides.
     */
    public void visitorReport(Area a, String kind, String details, String contact) {
        try (Hold lockHeld = write()) {
            int open = 0;
            for (Incident i : incidents.inOrder()) if (i.area == a && i.status != IncidentStatus.RESOLVED) open++;
            alert(
                    AlertKind.VISITOR,
                    a.id,
                    "VISITOR REPORT at " + a.id + " (" + kind + "), no unit sent because many reports are coming in; "
                            + open + " incident(s) open there. Report it as an incident if it is another case: " + details
                            + (contact == null || contact.isEmpty() ? "" : " - contact " + contact));
            changed();
        }
    }

    /** Tells every console about something outside the venue's own rules, such as a fault of the server. */
    public void systemAlert(String text) {
        try (Hold lockHeld = write()) {
            alert(AlertKind.SYSTEM, "server", text);
            changed();
        }
    }

    /** Tells the duty officer's phone about urgent alerts nobody dealt with ({@link Notifier}), and what is wrong with it. */
    final DutyPhone dutyPhone = new DutyPhone(this);
    private final CertificateWatch certificate = new CertificateWatch(this);

    /** @param end the last moment of the server's HTTPS certificate, or null without HTTPS */
    public void certificateUntil(LocalDateTime end) {
        try (Hold lockHeld = write()) {
            certificate.until(end);
        }
    }

    /** @return what is wrong with the HTTPS certificate, or null while it is valid for long enough */
    public String certificateProblem() {
        return certificate.problem(now());
    }

    /** @return why urgent alerts do not reach the duty officer's phone, or null while they do */
    public String phoneProblem() {
        return dutyPhone.problem();
    }

    /** Frames, messages and weather (call under the monitor's lock). */
    public final Records records = new Records(this);

    /** @return the outdoor areas: the venue's outdoor: line, else COURTYARD, PLAZA and ENTRANCE areas */
    public String[] outdoorAreas() {
        try (Hold lockHeld = read()) {
            return views.outdoorAreas();
        }
    }

    /** Records temperature (C) and relative humidity (%); alerts when the heat-stress band changes. */
    public Result weather(double tempC, double humidity) {
        try (Hold lockHeld = write()) {
            Result r = records.weather(tempC, humidity, now());
            changed();
            return r;
        }
    }

    /**
     * A text from the control room to one unit (and its radio, if its phone is offline).
     *
     * @param incident the incident it is about, or 0
     */
    public Result messageUnit(String unitId, String text, String by, int incident) {
        try (Hold lockHeld = write()) {
            return unitReports.message(unitId, text, by, incident);
        }
    }

    /**
     * A text (and optionally a photo already stored by the server) from a unit to the control room.
     *
     * @param photo the stored photo's file name, or null
     */
    public Result messageFromUnit(String unitId, String text, int incident, String photo) {
        try (Hold lockHeld = write()) {
            return unitReports.messageFrom(unitId, text, incident, photo);
        }
    }

    /** A unit says where it is now (scout phone): it is moved there unless the area is staff-only. */
    public Result reportPosition(String unitId, String areaId) {
        try (Hold lockHeld = write()) {
            return unitReports.position(unitId, areaId);
        }
    }

    /** A unit starts or ends its duty from its phone. Going off duty with an open task is refused. */
    public Result duty(String unitId, boolean on) {
        try (Hold lockHeld = write()) {
            return unitReports.duty(unitId, on);
        }
    }

    /** The battery level a unit's phone reported; one alert when it drops to 15 % or below. */
    public void battery(String unitId, int percent) {
        try (Hold lockHeld = write()) {
            unitReports.battery(unitId, percent);
        }
    }

    /** @return the texts held about an incident that say who it is about, to erase them (see {@link #erasePersonal}) */
    public PersonalText personalTexts(int id) {
        try (Hold lockHeld = read()) {
            return personal.of(id);
        }
    }

    /**
     * Erases the personal data of an incident held in memory for a request under data-protection law: details,
     * contact, messages, photos and notes, and every other text that repeats them (alerts, histories, the units'
     * inboxes, public messages, handover reports). The database's archive and files are erased by the caller.
     *
     * @return true if the incident was found
     */
    public boolean erasePersonal(int id, String by) {
        return erasePersonal(id, by, personalTexts(id));
    }

    /** {@link #erasePersonal(int, String)} with texts the caller added, for example from the archive. */
    public boolean erasePersonal(int id, String by, PersonalText person) {
        try (Hold lockHeld = write()) {
            boolean found = personal.erase(id, by);
            personal.eraseRepeated(person, id);
            changed();
            return found;
        }
    }

    /**
     * Finds a text in alerts, histories, public messages and handover reports (not in incidents and messages, which can
     * be searched on their own): {where, time, text}.
     */
    public LinkedList<String[]> findText(String text) {
        try (Hold lockHeld = read()) {
            return personal.find(text);
        }
    }

    /** Erases a text, such as a name or a phone number, wherever the monitor holds it. @return how many texts held it */
    public int eraseText(String text, String by) {
        try (Hold lockHeld = write()) {
            int n = personal.eraseText(text);
            if (n > 0) changed();
            return n;
        }
    }

    /**
     * @return a text for places nothing can be erased from later (log files, the audit log): the details and contacts
     *         of incidents are replaced by "(see I1002)"
     */
    public String hidePersonal(String text) {
        try (Hold lockHeld = read()) {
            return personal.hide(text);
        }
    }

    /**
     * Sets a unit AVAILABLE or OFF_DUTY.
     * <p>
     * A unit that is handling an incident cannot change status (it must resolve or reassign it
     * first), and BUSY can only be set by an assignment. A unit that becomes AVAILABLE immediately
     * takes the next waiting incident it is suitable for.
     *
     * @return the outcome, including any incident dispatched from a queue
     */
    public Result setUnitStatus(String unitId, UnitStatus status) {
        try (Hold lockHeld = write()) {
            return unitReports.status(unitId, status);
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
     * Sets the people count of an area, for example from a camera head count or a staff count.
     * <p>
     * The count is sampled into the area's circular buffer (see {@link Area#record}), the level is recomputed
     * (raising a CROWD alert or an all-clear if it crosses HIGH), and the trend is checked.
     *
     * @param count  number of people, must not be negative
     * @param source where the count came from
     * @return the outcome; the message mentions a CROWD or TREND alert if one was raised
     */
    public Result updateOccupancy(String areaId, int count, Source source) {
        try (Hold lockHeld = write()) {
            return occupancy.update(areaId, count, source);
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

    /** Name used for "outside the venue" in {@link #movePeople}: a gate counter at the venue boundary. */
    public static final String OUTSIDE = "OUTSIDE";

    /**
     * People counted walking from one area to another, for example by a door counter between two
     * zones. Both areas change together, so a person is never counted in both (or in neither), as can
     * happen when a counter sends "+1 to B" and "-1 to A" as two separate updates and one is lost.
     * <p>
     * Use {@link #OUTSIDE} as {@code from} for people entering the venue through an outer gate and as
     * {@code to} for people leaving it; these totals feed the count check ({@link #countCheck}).
     * The two areas must have a walking link (or be an exit and OUTSIDE), which catches a counter
     * wired to the wrong pair of areas.
     *
     * @param people how many people crossed, 1 to 10,000
     * @return the outcome; it says so if {@code from} had fewer people than crossed (its count was too low)
     */
    public Result movePeople(String fromId, String toId, int people, Source source) {
        try (Hold lockHeld = write()) {
            return occupancy.move(fromId, toId, people, source);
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

    /**
     * The count check: with gate counting in use (people in and out through {@link #OUTSIDE}), the people
     * the gates say are inside should equal the total of all areas.
     *
     * @return {expected, counted, difference}, or null if gates are not being counted
     */
    public long[] countCheck() {
        try (Hold lockHeld = read()) {
            return gates.check();
        }
    }

    /** After a full recount by hand: the areas' total becomes the starting point for the gate counts again. */
    public Result resetCountCheck(String by) {
        try (Hold lockHeld = write()) {
            return officerActions.resetCountCheck(by);
        }
    }

    /** @return {baseline, in, out, 1 if gate counting is in use} (saved with the database) */
    public long[] gateCounts() {
        try (Hold lockHeld = read()) {
            return new long[] {gates.baseline, gates.in, gates.out, gates.counting ? 1 : 0};
        }
    }

    /**
     * Called by the 15-second check: raises one SENSOR alert when the areas' total and the gate counts
     * have disagreed by more than the venue's {@code reconcile:} percentage (at least 50 people) for
     * {@link #COUNT_MISMATCH_MINUTES} minutes, and one more when they agree again.
     */
    String checkCounts(LocalDateTime t) {
        return gates.watch(t, venue.reconcilePercent);
    }

    /** Minutes the counts must disagree before the control room is told (short spikes while people walk between counters are normal). */
    public static final int COUNT_MISMATCH_MINUTES = 5;

    /**
     * Adds or removes people from the current count, as a turnstile or door counter would.
     * The count never goes below zero.
     *
     * @param delta positive for people entering, negative for people leaving
     */
    public Result adjustOccupancy(String areaId, int delta, Source source) {
        try (Hold lockHeld = write()) {
            return occupancy.adjust(areaId, delta, source);
        }
    }

    /** Records a crowd level observed by staff, without a people count (the original Umra Tech way). */
    public Result recordLevel(String areaId, CrowdLevel level, Source source) {
        try (Hold lockHeld = write()) {
            return occupancy.record(areaId, level, source);
        }
    }

    /**
     * Sets an area's level and raises alerts when it crosses {@link #ALERT_LEVEL}:
     * a CROWD alert when it rises to HIGH or CRITICAL (or from HIGH to CRITICAL),
     * and a CLEARED alert when it drops back below HIGH.
     */
    Result applyLevel(Area a, CrowdLevel level, Source source, String what) {
        return occupancy.apply(a, level, source, what);
    }

    /**
     * Dispatch rule: chooses the best available unit for an incident.
     * <p>
     * Only AVAILABLE units with the required skill that can reach the area are considered.
     * Each gets a score of walking minutes x 10, plus 5 if it does not speak the reporter's
     * language. The lowest score wins, so language decides only between units that are equally
     * close (walk times are whole minutes). Walking times come from the cached Dijkstra result.
     *
     * @param area     where help is needed
     * @param skill    required skill, or null for any unit
     * @param language reporter's language, or null
     * @return the chosen unit, or null if none is suitable
     */
    public Unit bestUnit(Area area, String skill, String language) {
        try (Hold lockHeld = write()) {
            return bestUnit(area, skill, language, null);
        }
    }

    /**
     * {@link #bestUnit(Area, String, String)} that never chooses {@code exclude} (for example the
     * unit that pressed SOS, or the one that just failed to answer).
     */
    Unit bestUnit(Area area, String skill, String language, Unit exclude) {
        return dispatch.bestUnit(area, skill, language, exclude);
    }

    /** {@link #assign} without an alert if the unit does not hear its phone: the caller tells the control room. */
    String assignQuietly(Incident i, Unit u) {
        return dispatch.assign(i, u, false);
    }

    /** See {@link Dispatch#backup}. */
    Unit backup(Incident i, Unit u, String why) {
        return dispatch.backup(i, u, why, false);
    }

    /** The unit to send to an incident, or null; see {@link Dispatch#unitFor}. */
    Unit unitFor(Incident i, String skill, Unit exclude) {
        return dispatch.unitFor(i, skill, exclude);
    }

    /**
     * A unit that a person can send to an incident.
     *
     * @param minutes its walk there around every danger, or -1 if there is no way
     */
    public record Choice(Unit unit, int minutes) {}

    /** @return the free units with the skill an incident needs, the nearest first and those without a way last */
    public LinkedList<Choice> choices(Incident i) {
        try (Hold lockHeld = read()) {
            return dispatch.choices(i);
        }
    }

    /**
     * @return the way for a unit in words, "[A -> B] (4 min)": around every danger and, if possible, around a zone that is
     *     being evacuated; or that there is none and why
     */
    public String way(Area from, Area to) {
        try (Hold lockHeld = read()) {
            return dispatch.way(from, to);
        }
    }

    /** An evacuation or a danger changed: see {@link Dispatch#lookAgain}. */
    void incidentsAgain() {
        dispatch.lookAgain();
    }

    /** After a restart: what units and the control room were told before, as far as it can be worked out. */
    void toldSoFar() {
        for (Incident i : incidents.inOrder()) dispatch.toldSoFar(i);
        rules.lost.toldSoFar();
        rules.holds.toldSoFar();
    }

    /** @return the dangerous and blocked places on the shortest way between two areas, in words, or "" */
    public String inTheWay(Area from, Area to) {
        try (Hold lockHeld = read()) {
            return from == null || to == null ? "" : routing.inTheWay(from, to);
        }
    }

    /** @return true if an evacuation is in progress that people of this area take part in or meet; see {@link Evacuation#affects} */
    boolean affected(Area a) {
        return evacuation.affects(a);
    }

    /** @return true if the plan leads people from a zone out of one area straight into the other; see {@link Evacuation#leads} */
    boolean leads(Area from, Area to) {
        return evacuation.leads(from, to);
    }

    /**
     * @return true if the rules send nobody to an area for a crowd that is expected there, and ask nobody to wait in front of
     *     it: a part of the same site is evacuated, or it is dangerous, or it may be evacuated any moment because of an alarm.
     *     People are held back from an area that is too full all the same ({@link FlowHolds})
     */
    boolean leaving(Area a) {
        return a.keepOut || affected(a) || rules.proposals.alarmIn(a);
    }

    /** Tells a unit what to do in the evacuation in progress, if there is one and it was not told the same before. */
    void tellEvacuation(Unit u) {
        evacuation.tell(u);
    }

    /** An area has become dangerously full: see {@link Evacuation#tellTooFull}. */
    void tooFull() {
        evacuation.tellTooFull();
    }

    /** @return true if a zone of this name is being evacuated */
    boolean evacuates(String zone) {
        for (Evacuation.Zone z : evacuation.zones()) if (z.name().equalsIgnoreCase(zone)) return true;
        return false;
    }

    /** @return " Keep away from ..." with the names of the areas with a danger, for the public, or "" */
    String keepAway() {
        StringBuilder sb = new StringBuilder();
        for (Area a : areas.inOrder())
            if (a.danger != null && !a.restricted) sb.append(sb.length() == 0 ? "" : ", ").append(a.name);
        return sb.length() == 0 ? "" : " Keep away from " + sb + ".";
    }

    /**
     * A danger came or went: units under way, ways out, held-back crowds, meeting points and what waits are looked at again.
     *
     * @param because what changed, for the control room
     * @return text for the answer
     */
    String lookAgain(String because) {
        dispatch.lookAgain();
        String told = evacuation.replan(because);
        rules.flowAgain();
        rules.lost.lookAgain();
        return told + dispatchWaiting();
    }

    /**
     * Marks an area, or the passage from it to a neighbouring area, as blocked: a door that is jammed, a broken lift, a
     * corridor full of smoke. Evacuation plans, public routes and the ways given to units lead around it from now on, and an
     * evacuation in progress is planned again.
     *
     * @param toId      the neighbouring area, if only the passage between the two is blocked; or null or blank
     * @param why       what is wrong, or null
     * @param dangerous true if it is dangerous to go there: the program sends nobody to the area by itself then
     */
    public Result block(String areaId, String toId, String why, boolean dangerous, String by) {
        try (Hold lockHeld = write()) {
            return dangers.mark(areaId, toId, why, dangerous, by);
        }
    }

    /** Opens a place again that an alarm or {@link #block} had marked. */
    public Result unblock(String areaId, String toId, String by) {
        try (Hold lockHeld = write()) {
            return dangers.open(areaId, toId, by);
        }
    }

    /** @return true if the program knows of a dangerous place, not only of a blocked one */
    public boolean knowsDanger() {
        try (Hold lockHeld = read()) {
            return dangers.anywhere();
        }
    }

    /**
     * @return the places nobody is led through, oldest first: {area, other area or "", why, "danger" or "blocked", who marked
     *     it or "" for an alarm, since}
     */
    public LinkedList<String[]> dangers() {
        try (Hold lockHeld = read()) {
            return dangers.rows();
        }
    }

    /** @return in words which units go into an area at once if it is opened again ({@link #unblock}); or "" */
    public String ifOpened(String areaId) {
        try (Hold lockHeld = read()) {
            LinkedList<Area> area = new LinkedList<>();
            if (findArea(areaId) != null) area.addLast(findArea(areaId));
            return dispatch.goOnInto(area);
        }
    }

    /**
     * A sign of everything that is dangerous now. It is another one as soon as there is an alarm, a place is marked or opened, an
     * evacuation starts, grows or ends, or another unit waits before a danger. See {@link #ifStill}.
     */
    public String dangerState() {
        try (Hold lockHeld = read()) {
            StringBuilder sb = new StringBuilder().append(evacuationZone()).append(dangers.state());
            for (Incident i : openIncidentsByPriority()) if (dispatch.stopped(i) != null) sb.append('\n').append(i.unitId).append(i.id);
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /**
     * Whoever says "the danger is over" says it of what they have seen. If a second fire was reported while they were asked, it
     * is not ended with the first.
     *
     * @param seen     what it is about, as it was when the question was asked; null or "" if nobody was asked
     * @param now      says what it is about now, for example {@link #dangerState}
     * @param decision what is done if both are the same
     */
    public Result ifStill(String seen, Supplier<String> now, Supplier<Result> decision) {
        try (Hold lockHeld = write()) {
            return seen == null || seen.isBlank() || seen.equals(now.get())
                    ? decision.get()
                    : Result.fail("NOT DONE: something has changed since you were asked. Look at it, then decide again.");
        }
    }

    /** See {@link Dispatch#goOnInto}. */
    String goOnInto(LinkedList<Area> areas) {
        return dispatch.goOnInto(areas);
    }

    /** @return the exit the people of an area are led to in the evacuation in progress, or null */
    public String exitFor(Area a) {
        try (Hold lockHeld = read()) {
            return evacuation.exitFor(a);
        }
    }

    /**
     * Records a new incident and dispatches it straight away.
     * <p>
     * If a suitable unit is free, the incident is assigned to it. Otherwise it waits at the
     * end of the queue for its priority and a NO_UNIT alert is raised.
     *
     * @param categoryCode category code from the venue profile, e.g. LOST_PERSON
     * @param areaId       where help is needed
     * @param details      description (required for personal-data categories)
     * @param contact      reporter's phone or other contact
     * @param language     reporter's language, or blank
     * @return the outcome: assigned to which unit, or the queue position
     */
    public Result reportIncident(String categoryCode, String areaId, String details, String contact, String language) {
        try (Hold lockHeld = write()) {
            Category c = findCategory(categoryCode);
            if (c == null) return Result.fail("Unknown incident category: " + categoryCode);
            Area a = findArea(areaId);
            if (a == null) return Result.fail("The location is required.");
            if (c.personalData && (details == null || details.isBlank()))
                return Result.fail(c.label + " needs a description.");
            Result tooLong = tooLong("Details", details, 400);
            if (tooLong == null) tooLong = tooLong("Contact", contact, 120);
            if (tooLong == null) tooLong = tooLong("Language", language, 40);
            if (tooLong != null) return tooLong;
            String lang = language == null || language.isBlank() ? null : language.trim();
            Incident i = create(c, a, details, contact, lang);
            String outcome = dispatchNew(i);
            outcome += rules.onReported(i);
            changed();
            return Result.ok(i + " recorded" + outcome);
        }
    }

    /** Creates an incident, gives it the next number and stores it in the incident tree. */
    Incident create(Category c, Area a, String details, String contact, String lang) {
        return dispatch.create(c, a, details, contact, lang);
    }

    /**
     * Sends a new incident to the best unit, or puts it in its priority queue if none is suitable.
     *
     * @return the end of the result sentence: " and assigned to U at AREA." or ". No suitable unit is free, ..."
     */
    String dispatchNew(Incident i) {
        return dispatch.dispatchNew(i);
    }

    /** Links an incident and a unit: the incident becomes ASSIGNED and the unit BUSY. */
    String assign(Incident i, Unit u) {
        return dispatch.assign(i, u, true);
    }

    /** @return what the unit of an incident has to do now: its task, or to stop before the area; see {@link Dispatch#order} */
    String order(Incident i, Unit u) {
        return dispatch.order(i, u);
    }

    /** @return why the unit of an incident was told to stop before its area and waits there, or null if it does not */
    public String stopped(Incident i) {
        try (Hold lockHeld = read()) {
            return dispatch.stopped(i);
        }
    }

    /** @return true if a unit waits before a dangerous area until somebody decides whether it goes in ({@link #decideStopped}) */
    public boolean undecided(Incident i) {
        try (Hold lockHeld = read()) {
            return dispatch.undecided(i);
        }
    }

    /**
     * @return why the program sends nobody to somebody in danger who waits for help, and what the control room has to do; or
     *     null if a unit is on its way or will be sent as soon as one is free
     */
    public String nobodySent(Incident i) {
        try (Hold lockHeld = read()) {
            return dispatch.nobodySent(i);
        }
    }

    /** @return what somebody who goes to an area has to know: that it is not safe or blocked; or "" */
    public String warning(Area a) {
        try (Hold lockHeld = read()) {
            return dispatch.warning(a).trim();
        }
    }

    /** @return true if a radio gateway or other delivery channel is connected */
    boolean hasChannels() {
        return delivery.hasChannels();
    }

    /**
     * Sends a message to a unit: stores it in the unit's inbox (shown on its device) and queues it
     * for every delivery channel. Channels have their own threads, outside the lock; a failure
     * raises a DELIVERY alert.
     */
    void notifyUnit(Unit u, MessageKind kind, Incident i, String text) {
        notifyUnit(u, kind, i, text, i == null ? "" : i.toString());
    }

    /**
     * Sends a message to a unit. {@code about} is what it concerns: if an earlier order of the same kind about the same
     * could not be delivered yet, this one takes its place.
     */
    void notifyUnit(Unit u, MessageKind kind, Incident i, String text, String about) {
        UnitMessage msg = new UnitMessage(now(), kind, i == null ? 0 : i.id, text, i == null ? "" : orderSign(i));
        u.inbox.add(msg);
        phones.sent(u, msg);
        delivery.send(u, msg, about);
    }

    /** @return what the unit has to do in the evacuation in progress, or null if there is none or it is off duty */
    public String evacuationOrder(Unit u) {
        return evacuation.zones().isEmpty() || u.status == UnitStatus.OFF_DUTY ? null : evacuation.order(u);
    }

    /**
     * Registers a delivery channel (radio gateway, console relay) for unit messages.
     * Every open task that has not been acknowledged yet, and every order of an evacuation in progress, is sent to the
     * new channel at once, so what was ordered before the channel was connected (at startup) still reaches the unit.
     */
    public void addChannel(UnitChannel c) {
        try (Hold lockHeld = write()) {
            delivery.add(c);
        }
    }

    /**
     * Stands by while another server may be in charge: the automatic checks ({@link #tick}) stop,
     * feeds drop their readings, and no message goes to the radio gateway, the signs or the
     * notify address. Messages still reach the units' inboxes.
     *
     * @param why shown to feeds whose readings are dropped
     */
    public void standBy(String why) {
        delivery.standBy(why);
    }

    /**
     * Takes charge again after {@link #standBy}: every open task not yet acknowledged, and every order of an evacuation in
     * progress, is sent to the channels again.
     */
    public void takeCharge() {
        try (Hold lockHeld = write()) {
            delivery.takeCharge();
        }
    }

    /** @return why this monitor is standing by, or null while it is in charge */
    public String standingBy() {
        return delivery.standingBy();
    }

    /** Hands a public message (signs, PA) to every delivery channel. */
    void announceToChannels(String text) {
        delivery.announce(text);
    }

    /** Unregisters a delivery channel. */
    public void removeChannel(UnitChannel c) {
        try (Hold lockHeld = write()) {
            delivery.remove(c);
        }
    }

    /**
     * Frees the unit of an incident (back to AVAILABLE) and notes why in its history.
     *
     * @return the freed unit, or null if the incident had none
     */
    Unit release(Incident i, String why) {
        return dispatch.release(i, why);
    }

    /**
     * Marks that the assigned unit has arrived. Only an ASSIGNED incident can go ON_SCENE.
     * The unit's location becomes the incident area.
     */
    public Result confirmOnScene(int id) {
        try (Hold lockHeld = write()) {
            Result r = dispatch.confirmOnScene(id);
            if (r.ok) changed();
            return r;
        }
    }

    /**
     * Closes an incident.
     * <p>
     * The incident leaves its queue if it was waiting. Its unit is now at the incident area,
     * becomes free and takes the next waiting incident, and for personal-data categories the details and contact are replaced
     * by {@link Incident#ERASED}.
     *
     * @param note optional closing note for the history
     */
    public Result resolve(int id, String note) {
        try (Hold lockHeld = write()) {
            Result r = dispatch.resolve(id, note);
            if (r.ok) changed();
            return r;
        }
    }

    /**
     * Hands an open incident to a different available unit that has the required skill.
     * If the incident was waiting it leaves its queue; if it had a unit, that unit becomes free.
     *
     * @param reason why it was reassigned (written to the history)
     */
    public Result reassign(int id, String unitId, String reason) {
        try (Hold lockHeld = write()) {
            Result r = dispatch.reassign(id, unitId, reason);
            if (r.ok) changed();
            return r;
        }
    }

    /**
     * Decides about a unit that was told to stop before a dangerous area and waits there ({@link #stopped}).
     *
     * @param goIn true if it goes in, false if it is called back and the incident waits
     */
    public Result decideStopped(int id, boolean goIn) {
        try (Hold lockHeld = write()) {
            Result r = dispatch.decide(id, goIn);
            if (r.ok) changed();
            return r;
        }
    }

    /**
     * Raises an open incident's priority by one level (LOW -&gt; NORMAL -&gt; HIGH -&gt; CRITICAL).
     * A waiting incident moves to the rear of the higher queue.
     */
    public Result escalate(int id) {
        try (Hold lockHeld = write()) {
            Result r = dispatch.escalate(id);
            if (r.ok) changed();
            return r;
        }
    }

    /**
     * Raises an incident's priority: a waiting incident moves to the rear of the higher queue,
     * an assigned unit is told, and an ESCALATED alert is raised.
     *
     * @param why reason written to the history, or null
     */
    void raise(Incident i, Priority to, String why) {
        dispatch.raise(i, to, why);
    }

    /**
     * Gives waiting incidents to free units, CRITICAL queue first, then HIGH, NORMAL and LOW,
     * first in first out within each queue.
     * <p>
     * After each assignment the scan starts again from the CRITICAL queue, because the unit just
     * used may have been the only one that could serve a higher-priority incident. It stops when a
     * full pass assigns nothing. An incident that no free unit can serve is skipped, so it does not
     * block the ones behind it.
     *
     * @return text describing each assignment made, or an empty string
     */
    public String dispatchWaiting() {
        try (Hold lockHeld = write()) {
            return dispatch.dispatchWaiting();
        }
    }

    /** @return the total number of incidents waiting in all queues */
    public int waitingCount() {
        try (Hold lockHeld = read()) {
            return dispatch.waitingCount();
        }
    }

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

    /** @return open incidents sorted by priority, then oldest first (merge sort, stable) */
    public Incident[] openIncidentsByPriority() {
        try (Hold lockHeld = read()) {
            return views.openIncidentsByPriority();
        }
    }

    /** @return all incidents sorted by time reported (merge sort) */
    public Incident[] incidentsByTime() {
        try (Hold lockHeld = read()) {
            return views.incidentsByTime();
        }
    }

    /** @return areas sorted by level (CRITICAL first), then occupancy %, then ID (merge sort) */
    public Area[] areasByLoad() {
        try (Hold lockHeld = read()) {
            return views.areasByLoad();
        }
    }

    /** @return units sorted by status, then sector, then ID (merge sort) */
    public Unit[] unitsSorted() {
        try (Hold lockHeld = read()) {
            return views.unitsSorted();
        }
    }

    /**
     * @return a short text summary: people on site, hot areas, units, incidents, average time to resolve and queue sizes
     */
    public String summary() {
        try (Hold lockHeld = read()) {
            return views.summary();
        }
    }

    // ================================================================ automation and emergency operations

    /**
     * Switches automatic dispatch on or off (for example during a drill or a planned event the
     * officer wants to handle by hand). Crowd alerts are still raised when it is off.
     */
    public void setAutomation(boolean on) {
        try (Hold lockHeld = write()) {
            if (automation != on)
                alert(
                        AlertKind.SYSTEM,
                        "automation",
                        "Automatic dispatch switched " + (on ? "ON" : "OFF")
                                + (supervision.officer() == null ? "" : " (" + supervision.officer() + ")"));
            automation = on;
            changed();
        }
    }

    // puts automatic dispatch back as it was saved, without an alert
    void setAutomationQuietly(boolean on) {
        automation = on;
    }

    // automation() for the classes that work under the monitor's lock
    boolean automationOn() {
        return automation;
    }

    /** @return true if crowd levels start automatic dispatch */
    public boolean automation() {
        try (Hold lockHeld = read()) {
            return automation;
        }
    }

    /**
     * A security officer confirms they are watching the system. The venue's {@code supervision:}
     * line says how often this is required; if it is missed, the watchdog raises a SUPERVISION alert.
     *
     * @param name officer's name or badge number
     */
    public Result officerCheckIn(String name) {
        try (Hold lockHeld = write()) {
            return officerActions.checkIn(name);
        }
    }

    /** @return the officer's name and how long ago they checked in, or "none checked in" / "OVERDUE" */
    public String officerStatus() {
        try (Hold lockHeld = read()) {
            return supervision.status(now(), supervisionMinutes());
        }
    }

    /** @return true if no officer has checked in for the venue's supervision period */
    public boolean officerOverdue() {
        try (Hold lockHeld = read()) {
            return supervision.overdue(now(), supervisionMinutes());
        }
    }

    /** @return name of the last officer who checked in, or null */
    public String officer() {
        try (Hold lockHeld = read()) {
            return supervision.officer();
        }
    }

    // minutes between required officer check-ins
    int supervisionMinutes() {
        return venue == null ? 15 : venue.supervisionMinutes;
    }

    /** @return open automatic incidents that no officer has reviewed yet, oldest first */
    public Incident[] awaitingReview() {
        try (Hold lockHeld = read()) {
            LinkedList<Incident> out = new LinkedList<>();
            for (Incident i : incidents.inOrder()) if (i.automatic && i.reviewedBy == null && i.open()) out.addLast(i);
            return out.toArray(new Incident[0]);
        }
    }

    /**
     * The officer reviews an automatic incident: either confirms the dispatch, or declares a false
     * alarm, which resolves the incident and frees its unit. A review also counts as a check-in.
     *
     * @param confirmed true to confirm, false for a false alarm
     * @param note      optional remark for the history
     */
    public Result review(int id, String officerName, boolean confirmed, String note) {
        try (Hold lockHeld = write()) {
            return officerActions.review(id, officerName, confirmed, note);
        }
    }

    /**
     * Called when a unit acknowledges its current task on its device (or the control room
     * records a radio acknowledgement). Stops the reminders for that task.
     */
    public Result acknowledge(String unitId) {
        return acknowledge(unitId, null);
    }

    /**
     * As {@link #acknowledge(String)}, but only for the order that the unit has read. A press can arrive minutes late, from a
     * place without a network, when the unit has been told to stop meanwhile.
     *
     * @param read {@link #orderSign} of the order on its screen; null or "" if that is not known
     */
    public Result acknowledge(String unitId, String read) {
        try (Hold lockHeld = write()) {
            return unitReports.acknowledge(unitId, read);
        }
    }

    /** @return a sign of what the unit of an incident was told last about it: another one after every other order and for every unit */
    public String orderSign(Incident i) {
        try (Hold lockHeld = read()) {
            return Integer.toHexString((i.id + " " + i.unitId + " " + dispatch.stopped(i) + " " + i.toldWay).hashCode());
        }
    }

    /**
     * Records that a unit's device asked for its task list (shows the device is online). It only sets
     * the unit's volatile contact time, so it takes the read lock and device polls run side by side.
     */
    public void devicePoll(String unitId) {
        try (Hold lockHeld = read()) {
            Unit u = findUnit(unitId);
            if (u == null) return;
            u.lastContact = now();
            phones.seen(u);
        }
    }

    /** @return true if a unit does not hear what is sent to its phone, unless somebody calls it by radio */
    public boolean phoneSilent(Unit u) {
        try (Hold lockHeld = read()) {
            return phones.silent(u);
        }
    }

    /** @return whole minutes since the unit's phone has asked for what is new, or -1 if it never did */
    public long phoneMinutes(Unit u) {
        return phones.minutes(u);
    }

    /** @return what the assigned unit's device has done with an incident, in words */
    public String device(Incident i) {
        try (Hold lockHeld = read()) {
            return views.device(i);
        }
    }

    /** @return how many units on duty do not hear what is sent to them */
    public int silentPhones() {
        try (Hold lockHeld = read()) {
            return phones.silentCount();
        }
    }

    /**
     * A person on the unit answered (acknowledge, on scene, SOS). An UNREACHABLE unit becomes
     * AVAILABLE again and can take waiting incidents.
     */
    void contact(Unit u) {
        u.lastContact = now();
        if (u.status == UnitStatus.UNREACHABLE) {
            u.status = UnitStatus.AVAILABLE;
            u.history.addLast(new HistoryEntry(now(), "Answered again: AVAILABLE"));
            alert(AlertKind.SYSTEM, u.id, u.id + " is reachable again");
            dispatchWaiting();
        }
    }

    /**
     * Time-based checks, run every 15 seconds by the {@link Watchdog}:
     * <ol>
     * <li>Supervision: if no security officer has checked in within the venue's supervision time,
     *     raise a SUPERVISION alert (repeated once per supervision period until someone checks in).</li>
     * <li>Archive: incidents resolved longer ago than the venue's archive time (24 hours by default)
     *     leave memory and wait for the next save, which writes them to the archive table. This
     *     keeps memory, save time and request times from growing without limit.</li>
     * <li>Acknowledgement: a unit that has not acknowledged its task within the venue's ack time
     *     gets a reminder and a NO_ACK alert is raised. If it stays silent for the same time again,
     *     it is marked UNREACHABLE and the task goes to the next best unit (or back to its queue).</li>
     * </ol>
     * @return short text listing what was done (empty if nothing), for logs and tests
     */
    public String tick() {
        try (Hold lockHeld = write()) {
            if (venue == null || delivery.standingBy() != null) return "";
            LocalDateTime t = now();
            StringBuilder done = new StringBuilder();
            checks.run("minute counts", () -> records.sample(t));
            checks.run("saving", () -> storage.watch(t));
            checks.run("delivery", delivery::watch);
            checks.run("phones", () -> phones.watch(t));
            checks.run("people nobody is sent to", dispatch::tellNobodySent);
            checks.run("the certificate", () -> certificate.check(t));
            timedChecks.run(t, done);
            checks.run("gate counts", () -> done.append(checkCounts(t)));
            rules.tick(t, done);
            checks.run("urgent cases that wait", () -> dispatch.sendToUrgent(done));
            // last, because the rules move units: whoever has come to another place hears what is to be done there
            checks.run("evacuation orders", evacuation::tellUnits);
            checks.run("people who are held back", rules.holds::watch);
            if (done.length() > 0) changed();
            return done.toString().trim();
        } finally {
            checks.done();
        }
    }

    /**
     * The computer was asleep for so long, or the program stood still for another reason: nobody could reach it, and it warned
     * nobody. The phones get time to come back before one counts as silent.
     */
    void slept(long seconds) {
        try (Hold lockHeld = write()) {
            phones.comeBack();
            LocalDateTime from = WallTime.plus(now(), Duration.ofSeconds(-seconds));
            long min = Math.round(seconds / 60.0);
            alert(
                    AlertKind.DELIVERY,
                    "server",
                    "THE SERVER'S COMPUTER SLEPT for " + min + " min, since " + from.format(HistoryEntry.FORMAT)
                            + " (or its clock was put forward): no SOS and no alarm came in, and nobody was warned. Ask your units "
                            + "whether they need help, and switch off that this computer falls asleep");
        }
    }

    /** @return seconds since the automatic checks last ran, or -1 if nobody runs them */
    public long secondsSinceTick() {
        return checks.secondsAgo();
    }

    /**
     * Hands the incidents waiting for the archive to the database and empties the list.
     * Called by {@link crowdwatch.db.Database#save} while it holds the monitor's lock.
     */
    public LinkedList<Incident> takeArchive() {
        try (Hold lockHeld = write()) {
            return archive.take();
        }
    }

    /** Puts incidents back in the archive queue after a failed save, so they are written next time. */
    public void returnArchive(LinkedList<Incident> list) {
        try (Hold lockHeld = write()) {
            archive.giveBack(list);
        }
    }

    /** @return number of incidents archived since the venue was created */
    public int archivedCount() {
        try (Hold lockHeld = read()) {
            return archive.count();
        }
    }

    /** Sets the archived count (used when loading from the database). */
    public void setArchivedCount(int n) {
        try (Hold lockHeld = write()) {
            archive.setCount(n);
        }
    }

    /**
     * SOS: someone is in danger. Creates a CRITICAL incident (built-in category SOS) and:
     * <ol>
     * <li>sends the nearest available unit (never the unit that raised the SOS);</li>
     * <li>if no unit is free, takes the nearest unit away from a NORMAL or LOW task, which goes
     *     back to its queue;</li>
     * <li>alerts every other unit within {@link #SOS_NEARBY_MINUTES} minutes' walk as backup;</li>
     * <li>raises an SOS alert for the control room.</li>
     * </ol>
     *
     * @param areaId     where help is needed; may be blank when {@code fromUnit} is given (its area is used)
     * @param fromUnit   ID of the unit that pressed SOS on its device, or null if reported otherwise
     * @param text       short description, may be empty
     */
    public Result sos(String areaId, String fromUnit, String text) {
        try (Hold lockHeld = write()) {
            return sosResponse.raise(areaId, fromUnit, text);
        }
    }

    /**
     * Starts an evacuation of a zone: one area (by ID), a whole sector or a fire zone (by name). While an evacuation is in
     * progress it is extended to the zone; for a zone that is being evacuated already the plan is worked out again.
     * <p>
     * The zone's areas are marked as evacuating, so public routes avoid them. An evacuation plan
     * is worked out for every public area: the nearest exit (from the venue's {@code exit:} line)
     * that is outside the zone, by a crowd-aware route that does not pass through the zone (people
     * inside the zone may cross it on their way out). Units inside the zone are told which exit to
     * guide people to; every other unit is told to keep the exits clear and stay out of the zone.
     *
     * @param zone      area ID or sector name
     * @param orderedBy officer's name (counts as a check-in)
     */
    public Result evacuate(String zone, String orderedBy) {
        return evacuate(zone, orderedBy, null);
    }

    /**
     * Like {@link #evacuate(String, String)}, and says where the danger is.
     *
     * @param dangerAt the area nobody is led through, as after {@link #block}; or null or blank if that is not known, then the
     *                 officer is told that the ways out may lead through it
     */
    public Result evacuate(String zone, String orderedBy, String dangerAt) {
        try (Hold lockHeld = write()) {
            return evacuation.start(zone, orderedBy, dangerAt);
        }
    }

    /** Ends the evacuation of every zone: areas are open again and every unit is told. */
    public Result endEvacuation(String by) {
        return endEvacuation(by, null);
    }

    /** Ends the evacuation of one zone; the others go on, and every unit is told so. Null or blank ends all. */
    public Result endEvacuation(String by, String zone) {
        try (Hold lockHeld = write()) {
            return evacuation.end(by, zone);
        }
    }

    /** @return in words what the end of an evacuation (null: of every zone) means besides; see {@link Evacuation#ifEnded} */
    public String ifEvacuationEnded(String zone) {
        try (Hold lockHeld = read()) {
            return evacuation.ifEnded(zone);
        }
    }

    /** @return the zones being evacuated, in the order they were added: {zone, ordered by, since} */
    public LinkedList<String[]> evacuationZones() {
        try (Hold lockHeld = read()) {
            LinkedList<String[]> out = new LinkedList<>();
            for (Evacuation.Zone z : evacuation.zones())
                out.addLast(new String[] {
                    z.name(), z.by(), z.started() == null ? null : z.started().format(HistoryEntry.FORMAT)
                });
            return out;
        }
    }

    /** A crowd is split for the evacuation plan in groups of about this many people ... */
    public static final int SPLIT_PEOPLE = 5000;
    /** ... into at most this many groups, each of which may use a different exit. */
    public static final int SPLIT_PARTS = 4;

    /**
     * The evacuation plan as rows {area, exit, path, walk minutes, "zone" or ""}: the current plan, or a preview of the
     * plan if {@code zone} were evacuated too (worked out exactly as {@link #evacuate} would, without marking anything or
     * telling any unit).
     *
     * @param zone area ID, sector or fire zone to preview; null or blank for the evacuation in progress
     * @return the rows; empty if no exits are defined or the zone is unknown
     */
    public LinkedList<String[]> evacuationRows(String zone) {
        try (Hold lockHeld = write()) {
            return evacuation.rows(zone);
        }
    }

    /** @return real walking minutes along a path of area IDs */
    int walkMinutes(LinkedList<String> path) {
        return routing.walkMinutes(path);
    }

    /** @return when the officer last checked in, or null */
    public LocalDateTime officerCheckInTime() {
        try (Hold lockHeld = read()) {
            return supervision.checkInTime();
        }
    }

    /** @return who ordered the current evacuation (its first zone), or null */
    public String evacuationBy() {
        try (Hold lockHeld = read()) {
            return evacuation.zones().isEmpty() ? null : evacuation.zones().getFirst().by();
        }
    }

    /** @return when the current evacuation started, or null */
    public LocalDateTime evacuationStarted() {
        try (Hold lockHeld = read()) {
            return evacuation.zones().isEmpty() ? null : evacuation.zones().getFirst().started();
        }
    }


    /** @return the zone being evacuated ("GATE-A + Landside" if there are several), or null if none */
    public String evacuationZone() {
        try (Hold lockHeld = read()) {
            return evacuation.zone();
        }
    }

    /**
     * @return the current evacuation plan as text lines "AREA -&gt; EXIT via [path] (N min)";
     *         empty when no evacuation is in progress
     */
    public LinkedList<String> evacuationPlan() {
        try (Hold lockHeld = read()) {
            return evacuation.lines();
        }
    }

    /**
     * Sends a message to every unit on duty (for example "Gates C1-C4 closed, redirect to C5").
     *
     * @param by officer's name (counts as a check-in)
     */
    public Result broadcast(String text, String by) {
        try (Hold lockHeld = write()) {
            return officerActions.broadcast(text, by);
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

    /** @return the areas of a zone: the area with that ID, or every area of the sector with that name */
    public LinkedList<Area> zoneAreas(String zone) {
        try (Hold lockHeld = read()) {
            return views.zoneAreas(zone);
        }
    }

    /** @return the name of the fire zone an area belongs to, or null */
    public String fireZoneOf(String areaId) {
        try (Hold lockHeld = read()) {
            return views.fireZoneOf(areaId);
        }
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

    /** @return estimated minutes until everyone is out, for the current evacuation plan (0 if not known) */
    public int evacuationClearMinutes() {
        try (Hold lockHeld = read()) {
            return evacuation.clear;
        }
    }

    /** @return true if the venue has exit flows or link capacities, so clearing times can be estimated */
    public boolean evacuationClearMinutesKnown() {
        try (Hold lockHeld = read()) {
            return !exitFlow.isEmpty() || linkInfo.size() > 0;
        }
    }

    /** @return the built-in SOS category */
    Category sosCategory() {
        return sos;
    }

    /** @return the walking minutes along a path (package use) */
    int walk(LinkedList<String> path) {
        return walkMinutes(path);
    }

    /** @return the venue's exits separated by commas (package use) */
    String exits() {
        return evacuation.exitList();
    }

    /** The monitor is saved every so many seconds from now on (0: no more); if the saves stop, the consoles are told. */
    public void expectSaves(int seconds) {
        try (Hold lockHeld = write()) {
            storage.expectSaves(seconds, now());
        }
    }

    /** The database tells how a save went: {@code problem} is null when it worked, otherwise why it did not. */
    public void noteSave(String problem) {
        try (Hold lockHeld = write()) {
            storage.saved(now(), problem);
        }
    }

    /** The database tells that some stored texts could not be decrypted and are shown as unreadable. */
    public void noteUnreadable(int texts) {
        try (Hold lockHeld = write()) {
            alert(
                    AlertKind.SYSTEM,
                    "storage",
                    texts + " stored text(s) could not be read back and are shown as unreadable; everything else was loaded");
        }
    }

    /** The database tells how the day's backup went: the folder it is in, or why there is none. */
    public void noteBackup(String folder, String problem) {
        try (Hold lockHeld = write()) {
            storage.backedUp(now(), folder, problem);
        }
    }

    /** The database tells how copying the backup to the second folder went; {@code problem} is null when it worked. */
    public void noteBackupCopy(String problem) {
        try (Hold lockHeld = write()) {
            storage.copied(now(), problem);
        }
    }

    /** @return when the database last saved, or null if never in this run */
    public LocalDateTime lastSaved() {
        try (Hold lockHeld = read()) {
            return storage.lastSaved;
        }
    }

    /** @return since when and why changes are not being saved, or null while saving works */
    public String saveProblem() {
        try (Hold lockHeld = read()) {
            return storage.saveProblem();
        }
    }

    /** @return why there is no backup of today, or no second copy of it, or null */
    public String backupProblem() {
        try (Hold lockHeld = read()) {
            return storage.backupProblem();
        }
    }

    /** @return the newest database backup folder, or null */
    public String lastBackup() {
        try (Hold lockHeld = read()) {
            return storage.lastBackup;
        }
    }

    // ================================================================ further automation (see AutoRules)

    /** A lost person was found: the lookout stops and the person is brought to the meeting point. */
    public Result found(int id, String areaId, String by) {
        try (Hold lockHeld = write()) {
            return rules.found(id, areaId, by);
        }
    }
    /** Someone found an unaccompanied person: a unit looks after them and open lost cases are listed for matching. */
    public Result foundPerson(String areaId, String details, String contact, String by) {
        try (Hold lockHeld = write()) {
            return rules.foundPerson(areaId, details, contact, by);
        }
    }
    /** A fire or other alarm panel reports an alarm in an area. */
    public Result alarm(String areaId, String what) {
        try (Hold lockHeld = write()) {
            return rules.alarm(areaId, what);
        }
    }
    /** The officer starts or dismisses the proposed evacuation; with several proposed, the zone must be named. */
    public Result decideProposal(boolean start, String by) {
        return decideProposal(start, by, null);
    }

    /** The officer starts or dismisses the proposed evacuation of a zone. */
    public Result decideProposal(boolean start, String by, String zone) {
        try (Hold lockHeld = write()) {
            return rules.decideProposal(start, by, zone);
        }
    }
    /** The officer approves or rejects a drafted public announcement. */
    public Result decideAnnouncement(int id, boolean approve, String by) {
        try (Hold lockHeld = write()) {
            return rules.decideAnnouncement(id, approve, by);
        }
    }
    /** The officer sends a public announcement of their own (signs, PA). */
    public Result announce(String text, String by) {
        try (Hold lockHeld = write()) {
            return rules.announce(text, by);
        }
    }
    /** @return the oldest evacuation proposal, as in {@link #proposals}, or null if none */
    public String[] proposal() {
        LinkedList<String[]> all = proposals();
        return all.isEmpty() ? null : all.getFirst();
    }

    /** @return the evacuations proposed and not decided on yet, oldest first: {zone, reason, time, what it means to dismiss it} */
    public LinkedList<String[]> proposals() {
        try (Hold lockHeld = read()) {
            return rules.proposals.all();
        }
    }
    /** @return drafted announcements waiting for a decision, oldest first */
    public AutoRules.Announcement[] pendingAnnouncements() {
        try (Hold lockHeld = read()) {
            return rules.pending();
        }
    }
    /** @return every announcement still in memory (newest first) */
    public LinkedList<AutoRules.Announcement> announcements() {
        try (Hold lockHeld = read()) {
            return rules.announcements();
        }
    }
    /** @return open lost-person cases, oldest first */
    public Incident[] lostCases() {
        try (Hold lockHeld = read()) {
            return rules.lostCases();
        }
    }
    /** @return the areas searched for a lost-person case (within its search radius of where the person was last seen) */
    public LinkedList<String> searchAreas(Incident i) {
        try (Hold lockHeld = read()) {
            return rules.searchAreas(i);
        }
    }
    /** @return the handover report for the shift now, as text */
    public String handoverReport() {
        try (Hold lockHeld = write()) {
            return rules.handoverReport();
        }
    }
    /** @return the reports written at shift changes, newest first, as {time, text} */
    public LinkedList<String[]> handovers() {
        try (Hold lockHeld = write()) {
            return rules.handovers();
        }
    }
    /** Folder where handover reports are written as text files (null: memory only). */
    public void setReportFolder(java.nio.file.Path folder) {
        try (Hold lockHeld = write()) {
            rules.handover.folder = folder;
        }
    }
    /** @return names of the scheduled events whose preparation or peak is running now */
    public LinkedList<String> activeEvents() {
        try (Hold lockHeld = read()) {
            return rules.activeEvents();
        }
    }
    /** @return the venue's meeting point for found persons, or null */
    public String meetingPoint() {
        try (Hold lockHeld = read()) {
            return venue == null ? null : venue.meetingPoint;
        }
    }

    /**
     * @return the meeting point for a found person last seen at {@code areaId}: the nearest of the venue's
     *         meeting points that can be reached from there (each site, such as Makkah and Madinah, has its
     *         own), or the area itself if none can be reached
     */
    public String meetingFor(String areaId) {
        try (Hold lockHeld = read()) {
            return views.meetingFor(areaId);
        }
    }
}

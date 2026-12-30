package crowdwatch.net;

import crowdwatch.util.Json;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.core.VenueProfile;
import crowdwatch.util.WallTime;
import java.util.Locale;

import static crowdwatch.net.ApiServer.err;
import static crowdwatch.net.ApiServer.toList;

/**
 * The JSON (and text) views of the monitor that the API serves: areas, incidents, units, the venue,
 * evacuation, health and so on. Each is built while the caller holds the monitor's lock; this class
 * only reads.
 */
final class ApiViews {
    private final CrowdMonitor m;
    private final ApiServer server;

    ApiViews(CrowdMonitor m, ApiServer server) {
        this.m = m;
        this.server = server;
    }

    /** @return JSON array of areas (busiest first) with level, trend rate and minutes to CRITICAL */
    String areas() {
        Json j = new Json().array();
        for (Area a : m.areasByLoad()) {
            j.object()
                    .put("id", a.id)
                    .put("name", a.name)
                    .put("sector", a.sector)
                    .put("type", a.type)
                    .put("occupancy", a.occupancy)
                    .put("capacity", a.capacity)
                    .put("percent", a.percent())
                    .put("level", a.level.name())
                    .put("ratePerMinute", Math.round(m.ratePerMinute(a)))
                    .put("minutesToCritical", m.minutesToCritical(a))
                    .put("restricted", a.restricted)
                    .put("evacuating", a.evacuating)
                    .put("danger", a.danger)
                    .put("keepOut", a.keepOut)
                    .put("stale", a.staleSince != null)
                    .put("suspect", a.suspect)
                    .put("flowHeld", a.flowHeld)
                    .put("eventOffset", a.thresholdOffset)
                    .put("size", Math.round(a.sizeM2))
                    .put("density", Math.round(a.density() * 10) / 10.0)
                    .put("densityLevel", m.densityLevel(a).name())
                    .put("camera", m.venue() == null ? null : m.venue().cameraOf(a.id))
                    .put("unitsHere", m.unitsAt(a.id))
                    .put("unitsWanted", m.unitsWanted(a.id))
                    .array("links");
            for (crowdwatch.ds.Graph.Edge e : m.map().neighbours(m.map().indexOf(a.id)))
                j.value(m.map().name(e.to));
            j.end().end();
        }
        return j.end().toString();
    }

    /** @return JSON array of open incidents by priority */
    String incidents() {
        Json j = new Json().array();
        for (Incident i : m.openIncidentsByPriority())
            j.object()
                    .put("id", i.id)
                    .put("category", i.category.code)
                    .put("priority", i.priority.name())
                    .put("area", i.area.id)
                    .put("status", i.status.name())
                    .put("unit", i.unitId)
                    .put("minutesOpen", i.minutesOpen(m.now()))
                    .put("label", i.category.label)
                    .put("reported", i.reported.format(HistoryEntry.FORMAT))
                    .put("automatic", i.automatic)
                    .put("review", i.automatic && i.reviewedBy == null)
                    .put("device", m.device(i))
                    .put("stopped", m.stopped(i))
                    .put("nobody", m.nobodySent(i))
                    .put("undecided", m.undecided(i))
                    .put("acknowledged", i.acknowledged != null || i.status == IncidentStatus.ON_SCENE)
                    .put("reminders", i.reminders)
                    .put("lost", i.lostCase())
                    .put("found", i.foundWhere)
                    .put("itself", perhapsItself(i))
                    .put("call", m.isOpenCall(i))
                    .end();
        return j.end().toString();
    }

    // the unit that was sent and stood there already may be the one who needs help; a visitor who calls is none of them
    private String perhapsItself(Incident i) {
        Unit u = i.details.startsWith(VisitorReports.MARK) ? null : m.thereAlready(i);
        return u == null ? null : u.id;
    }

    /** @return true if a unit's device has been in contact within the last 30 seconds */
    private boolean online(Unit u) {
        return u.phoneSeen != null
                && WallTime.between(u.phoneSeen, m.now()).getSeconds()
                        < crowdwatch.core.ConsoleRelay.DEVICE_ONLINE_SECONDS;
    }

    /**
     * Everything the console's overview needs in one reply: people and capacity, areas per level,
     * open incidents per priority, units per status and devices online, officer, automation,
     * dispatches awaiting review, evacuation and the archive count.
     */
    String overview() {
        VenueProfile v = m.venue();
        String rule = v == null || v.autoCategory == null
                ? null
                : v.autoCategory + " at " + v.autoLevel + (v.autoOnTrend ? " or TREND" : "");
        Json j = new Json()
                .object()
                .put("venue", m.venueName())
                .put("code", v == null ? "" : v.code)
                .put("now", m.now().toLocalTime().withNano(0).toString());
        areaCounts(j);
        incidentCounts(j);
        unitCounts(j);
        return j.put("review", m.awaitingReview().length)
                .put("automation", m.automation())
                .put("autoRule", rule)
                .put("officer", m.officer())
                .put("officerStatus", m.officerStatus())
                .put("overdue", m.officerOverdue())
                .put("evacuation", m.evacuationZone())
                .raw("evacuations", evacuations())
                .put("ifEnded", m.ifEvacuationEnded(null))
                .raw("dangers", dangers(true))
                .put("dangerState", m.dangerState())
                .put("archived", m.archivedCount())
                .raw("proposals", proposals())
                // the oldest one, for programs written when there was only one
                .raw("proposal", m.proposal() == null ? "null" : three(m.proposal(), "zone", "reason", "time"))
                .put("notSaved", m.saveProblem())
                .put("noBackup", m.backupProblem())
                .put("paused", server.pausedWhy())
                .put("mayGoOn", server.mayGoOn())
                // where the pages can go on when this server does not answer any more
                .put("standby", server.standbyPeer())
                // another one after a restart with a changed venue file: the page then loads areas and drawing again
                .put("layout", m.saved().venueFiles() == null ? "" : m.saved().venueFiles().split(" ")[0])
                .put("signs", m.pendingAnnouncements().length)
                .put("stale", staleCount())
                .put("lost", missingCount())
                .array("events")
                .values(m.activeEvents())
                .end()
                .raw("countCheck", countCheckJson())
                .put("drill", server.drill())
                .raw("heat", heatJson())
                .put(
                        "sites",
                        server.dataFolder() != null
                                && java.nio.file.Files.exists(
                                        server.dataFolder().resolve("sites.txt")))
                .end()
                .toString();
    }

    /**
     * What a console shows and sounds while nobody is signed in to it: that there is an SOS, an alarm to decide on or an
     * evacuation, and where. Nothing that somebody typed and no names: anybody may be standing in front of it.
     */
    String watch() {
        Json j = new Json()
                .object()
                .put("venue", m.venueName())
                .put("now", m.now().toLocalTime().withNano(0).toString())
                .array("open");
        for (Incident i : m.openIncidentsByPriority())
            if (i.category.code.equals("SOS"))
                urgent(j, "SOS", i.area.id + " - " + i.area.name, i.reported.format(HistoryEntry.FORMAT));
        for (String[] p : m.proposals()) urgent(j, "PROPOSAL", p[0], p[2]);
        for (String[] z : m.evacuationZones()) urgent(j, "EVACUATION", z[0], z[2]);
        j.end().array("alerts");
        int n = 0;
        for (Alert a : m.alerts()) {
            if (n++ == 50) break;
            j.object()
                    .put("time", a.time.toString())
                    .put("kind", a.kind.name())
                    .put("ref", a.ref)
                    .end();
        }
        return j.end().end().toString();
    }

    private static void urgent(Json j, String kind, String where, String since) {
        j.object().put("kind", kind).put("where", where).put("since", since).end();
    }

    /**
     * @param toDecide true for the consoles, which can open a place again: "ifOpened" says which units go in at once then
     * @return the places nobody is led through as a JSON array, the newest first; see {@link CrowdMonitor#dangers}
     */
    private String dangers(boolean toDecide) {
        Json j = new Json().array();
        String[][] all = m.dangers().toArray(new String[0][]);
        for (int k = all.length - 1; k >= 0; k--) {
            j.object()
                    .put("area", all[k][0])
                    .put("to", all[k][1])
                    .put("why", all[k][2])
                    .put("danger", all[k][3].equals("danger"))
                    .put("by", all[k][4])
                    .put("since", all[k][5]);
            if (toDecide) j.put("ifOpened", all[k][1].isEmpty() ? m.ifOpened(all[k][0]) : "").put("inside", all[k][6]);
            j.end();
        }
        return j.end().toString();
    }

    /** @return the weather and heat stress as JSON, or null without a recent reading */
    private String heatJson() {
        double[] w = m.records.weatherNow(m.now());
        if (w == null) return "null";
        return new Json()
                .object()
                .put("temp", Math.round(w[0] * 10) / 10.0)
                .put("humidity", Math.round(w[1]))
                .put("index", Math.round(w[2]))
                .put("band", m.records.heatBandNow(m.now()))
                .array("outdoor")
                .values(toList(m.outdoorAreas()))
                .end()
                .end()
                .toString();
    }

    /** @return the count check as JSON {expected, counted, difference, ok}, or null if gates are not counted */
    private String countCheckJson() {
        long[] c = m.countCheck();
        if (c == null) return "null";
        long allowed = Math.max(50, Math.abs(c[0]) * Math.max(0, m.venue().reconcilePercent) / 100);
        return new Json()
                .object()
                .put("expected", c[0])
                .put("counted", c[1])
                .put("difference", c[2])
                .put("ok", m.venue().reconcilePercent <= 0 || Math.abs(c[2]) <= allowed)
                .end()
                .toString();
    }

    /** @return JSON array of units with status, current task and whether the device is online */
    String units() {
        Json j = new Json().array();
        for (Unit u : m.unitsSorted()) {
            Incident t = m.activeIncident(u.id), call = u.call();
            j.object()
                    .put("id", u.id)
                    .put("name", u.name)
                    .put("area", u.area.id)
                    .put("sector", u.area.sector)
                    .put("status", u.status.name())
                    .put("call", call == null ? 0 : call.id)
                    .put("skills", u.skillList())
                    .put("online", online(u))
                    .put("silent", m.phoneSilent(u))
                    .put("silentMinutes", m.phoneMinutes(u))
                    .put("battery", u.battery)
                    .put("shift", u.shift)
                    .put("staged", u.stagedFor)
                    .put("reinforcing", u.reinforcing)
                    .put("home", u.home)
                    .put("lastContact", u.lastContact == null ? null : u.lastContact.format(HistoryEntry.FORMAT));
            if (t == null) j.raw("task", "null");
            else
                j.object("task")
                        .put("id", t.id)
                        .put("label", t.category.label)
                        .put("area", t.area.id)
                        .put("priority", t.priority.name())
                        .put("device", m.device(t))
                        .end();
            j.end();
        }
        return j.end().toString();
    }

    /** @return one incident with its details, unit route and history; {"ok":false} if it is not in memory */
    String incident(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return err("no incident I" + id + " in memory (it may be archived)");
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        String route = u == null ? "-" : u.area == i.area ? "the unit is there" : m.way(u.area, i.area);
        Json j = new Json()
                .object()
                .put("ok", true)
                .put("id", i.id)
                .put("category", i.category.code)
                .put("label", i.category.label)
                .put("priority", i.priority.name())
                .put("area", i.area.id)
                .put("areaName", i.area.name)
                .put("status", i.status.name())
                .put("unit", i.unitId)
                .put("reported", i.reported.format(HistoryEntry.FORMAT))
                .put("details", i.details)
                .put("contact", i.contact)
                .put("language", i.language)
                .put("automatic", i.automatic)
                .put("reviewedBy", i.reviewedBy)
                .put("open", i.open())
                .put("device", m.device(i))
                .put("stopped", m.stopped(i))
                .put("nobody", m.nobodySent(i))
                .put("askCaller", m.mayBeOwnCall(i))
                .put("caller", m.sosCaller(i) == null ? null : m.sosCaller(i).id)
                .put("route", route)
                .put("lost", i.lostCase())
                .put("foundWhere", i.foundWhere)
                .put("foundBy", i.foundBy)
                .array("search")
                .values(m.searchAreas(i))
                .end()
                .put("meeting", m.meetingFor(i.area.id))
                .raw("free", freeUnits(i))
                .array("history");
        for (HistoryEntry e : i.history)
            j.object()
                    .put("t", e.time.format(HistoryEntry.FORMAT))
                    .put("text", e.text)
                    .end();
        return j.end().end().toString();
    }

    /** @return the free units that a person can send to an incident, nearest first; "min" is -1 if there is no way there */
    private String freeUnits(Incident i) {
        Json j = new Json().array();
        if (i.open())
            for (CrowdMonitor.Choice c : m.choices(i))
                j.object()
                        .put("id", c.unit().id)
                        .put("name", c.unit().name)
                        .put("area", c.unit().area.id)
                        .put("min", c.minutes())
                        .end();
        return j.end().toString();
    }

    // overview: people, capacity, and areas per level
    private void areaCounts(Json j) {
        int people = 0, cap = 0;
        int[] lv = new int[4];
        for (Area a : m.areaTree().inOrder()) {
            people += a.occupancy;
            cap += a.capacity;
            lv[a.level.ordinal()]++;
        }
        j.put("people", people)
                .put("capacity", cap)
                .put("areas", m.areaTree().size())
                .object("levels")
                .put("LOW", lv[0])
                .put("MODERATE", lv[1])
                .put("HIGH", lv[2])
                .put("CRITICAL", lv[3])
                .end();
    }

    // overview: open incidents per priority, waiting and not acknowledged
    private void incidentCounts(Json j) {
        int open = 0, unack = 0;
        int[] pr = new int[4];
        for (Incident i : m.openIncidentsByPriority()) {
            open++;
            pr[i.priority.ordinal()]++;
            if (i.status == IncidentStatus.ASSIGNED && i.acknowledged == null) unack++;
        }
        j.object("incidents")
                .put("open", open)
                .put("CRITICAL", pr[0])
                .put("HIGH", pr[1])
                .put("NORMAL", pr[2])
                .put("LOW", pr[3])
                .put("waiting", m.waitingCount())
                .put("unacknowledged", unack)
                .end();
    }

    // overview: units per status and devices online
    private void unitCounts(Json j) {
        int online = 0, free = 0;
        int[] us = new int[4];
        for (Unit u : m.unitTree().inOrder()) {
            us[u.status.ordinal()]++;
            if (u.free()) free++;
            if (online(u)) online++;
        }
        j.object("units")
                .put("total", m.unitTree().size())
                .put("AVAILABLE", free)
                .put("calledForHelp", us[0] - free)
                .put("BUSY", us[1])
                .put("OFF_DUTY", us[2])
                .put("UNREACHABLE", us[3])
                .put("online", online)
                .put("silent", m.silentPhones())
                .end();
    }

    /** @return the venue's settings, categories, sectors and areas (for forms and the settings view) */
    String venue() {
        VenueProfile v = m.venue();
        int[] t = m.thresholds();
        Json j = new Json()
                .object()
                .put("name", v.name)
                .put("code", v.code)
                .array("thresholds")
                .value(t[0])
                .value(t[1])
                .value(t[2])
                .end();
        if (v.autoCategory == null) j.raw("auto", "null");
        else
            j.object("auto")
                    .put("category", v.autoCategory)
                    .put("level", v.autoLevel)
                    .put("trend", v.autoOnTrend)
                    .end();
        j.put("supervisionMinutes", v.supervisionMinutes)
                .put("ackMinutes", v.ackMinutes)
                .put("archiveMinutes", v.archiveMinutes)
                .put("gateway", v.gateway != null)
                .put("automation", m.automation())
                .array("exits")
                .values(v.exits)
                .end();
        layout(j, v);
        rules(j, v);
        return j.end().toString();
    }

    // venue: categories, sectors, areas and fire zones
    private void layout(Json j, VenueProfile v) {
        j.array("categories");
        for (Category c : m.categoryTree().inOrder())
            j.object()
                    .put("code", c.code)
                    .put("label", c.label)
                    .put("priority", c.priority.name())
                    .put("skill", c.skill)
                    .end();
        crowdwatch.ds.LinkedList<String> sectors = new crowdwatch.ds.LinkedList<>(),
                ids = new crowdwatch.ds.LinkedList<>();
        for (Area a : m.areaTree().inOrder()) {
            ids.addLast(a.id);
            if (!sectors.contains(a.sector)) sectors.addLast(a.sector);
        }
        j.end()
                .array("sectors")
                .values(sectors)
                .end()
                .array("areas")
                .values(ids)
                .end()
                .array("fireZones");
        for (String[] z : v.fireZones) j.value(z[0]);
        j.end();
    }

    // venue: the automatic rules' settings, the scheduled events and the shift changes
    private void rules(Json j, VenueProfile v) {
        j.object("rules")
                .put("stale", v.staleMinutes)
                .put("jump", v.jumpPercent)
                .put("onscene", v.onSceneMinutes)
                .put("autoclose", v.autoCloseMinutes)
                .put("maxwait", v.maxWaitMinutes)
                .put("preposition", v.prepositionMinutes)
                .put("holdflow", v.holdFlow)
                .put("cover", v.coverSectors)
                .put("propose", v.proposeMinutes)
                .put("signs", v.signs)
                .put("reinforceHigh", v.reinforceHigh)
                .put("reinforceCritical", v.reinforceCritical)
                .put("reinforceHold", v.reinforceHold)
                .put("reinforceMax", v.reinforceMax)
                .array("reinforceSkills")
                .values(v.reinforceSkills)
                .end()
                .put("meeting", v.meetingPoint)
                .put("lostRadius", v.lostRadius)
                .put("lostWiden", v.lostWiden)
                .array("events");
        for (String[] e : v.events)
            j.object()
                    .put("time", e[0])
                    .raw("minutes", e[1])
                    .put("zone", e[2])
                    .put("name", e[3])
                    .end();
        j.end().array("shifts").values(v.shiftChanges).end().end();
    }

    /** @return the sampled readings of one area: seconds ago and people counted */
    String readings(String id) {
        Area a = m.findArea(id);
        if (a == null) return err("unknown area " + id);
        Json j = new Json()
                .object()
                .put("ok", true)
                .put("area", a.id)
                .put("capacity", a.capacity)
                .array("readings");
        for (int k = 0; k < a.readings.size(); k++) {
            Reading r = a.readings.get(k);
            j.object()
                    .put("s", WallTime.between(r.time, m.now()).getSeconds())
                    .put("n", r.occupancy)
                    .end();
        }
        return j.end().end().toString();
    }

    /**
     * @return the evacuation in progress with its plan or, with a zone, a preview of the plan if that zone were evacuated
     *         too
     */
    String evacuation(String zone) {
        boolean preview = zone != null && !zone.isBlank();
        Json j = new Json()
                .object()
                .put("active", m.evacuationZone())
                .raw("zones", threes(m.evacuationZones(), "zone", "by", "since"))
                .put("preview", preview)
                .put("zone", preview ? zone : m.evacuationZone())
                .array("rows");
        int clear = 0;
        for (String[] r : m.evacuationRows(zone)) {
            if ("zone".equals(r[4]) && r[6] != null && r[6].matches("\\d+")) clear = Math.max(clear, Integer.parseInt(r[6]));
            j.object()
                    .put("from", r[0])
                    .put("exit", r[1])
                    .put("path", r[2])
                    .put("min", r[3])
                    .put("inZone", "zone".equals(r[4]))
                    .put("people", r[5])
                    .put("clear", r[6])
                    .put("alone", "alone".equals(r[7]))
                    .end();
        }
        return j.end()
                .put("clearMinutes", m.evacuationClearMinutesKnown() ? clear : 0)
                .end()
                .toString();
    }

    /**
     * @return the venue layout as JSON: the names of its places, links with capacity and lifts, drawing size, each area's
     *         position and crowd level, exits with their flow, fire zones; "map" is false, and there are only the names and
     *         links, when the venue has no layout
     */
    String layout() {
        VenueProfile v = m.venue();
        boolean map = v != null && !v.positions.isEmpty();
        Json j = new Json().object().put("map", map).array("places");
        for (Area a : m.areaTree().inOrder()) if (!a.restricted) j.value(a.id);
        j.end().array("staffOnly");
        for (Area a : m.areaTree().inOrder()) if (a.restricted) j.value(a.id);
        j.end();
        j.array("links");
        if (v != null)
            for (String[] l : v.links)
                j.object()
                        .put("a", l[0].toUpperCase(Locale.ROOT))
                        .put("b", l[1].toUpperCase(Locale.ROOT))
                        .put("capacity", m.linkCapacity(l[0], l[1]))
                        .put("lift", m.isLift(l[0], l[1]))
                        .put("blocked", blocked(l[0], l[1]))
                        .end();
        j.end();
        if (!map) return j.end().toString();
        j
                .put("image", v.mapFile != null && v.mapBytes() != null)
                .put("w", v.mapWidth)
                .put("h", v.mapHeight)
                .put("scale", v.scale)
                .array("areas");
        for (String[] p : v.positions) {
            Area a = m.findArea(p[0]);
            if (a == null) continue;
            String shape = v.shapeOf(a.id);
            j.object().put("id", a.id);
            if (shape != null) j.raw("shape", "[" + shape.trim().replace(' ', ',') + "]");
            j.raw("x", p[1])
                    .raw("y", p[2])
                    .raw("w", p[3])
                    .raw("h", p[4])
                    .put("level", a.level.name())
                    .put("pct", a.percent())
                    .put("restricted", a.restricted)
                    .put("evacuating", a.evacuating)
                    .put("danger", a.danger)
                    .put("exit", v.exits.contains(a.id))
                    .put("flow", m.exitFlow(a.id))
                    .put("zone", m.fireZoneOf(a.id))
                    .end();
        }
        j.end().array("zones");
        for (String[] z : v.fireZones) j.value(z[0]);
        return j.end().end().toString();
    }

    // whether the passage between two areas is marked as blocked
    private boolean blocked(String a, String b) {
        for (String[] d : m.dangers())
            if (d[0].equalsIgnoreCase(a) && d[1].equalsIgnoreCase(b) || d[0].equalsIgnoreCase(b) && d[1].equalsIgnoreCase(a))
                return true;
        return false;
    }

    /**
     * Everything a unit's device needs: the unit, its current task with the walking route,
     * its newest messages first, and if an evacuation is in progress its zone and what the unit has to do in it.
     * Also records that the device is online.
     *
     * @return JSON; {"ok":false,...} if the unit is unknown
     */
    String unit(String id) {
        Unit u = m.findUnit(id);
        if (u == null) return err("unknown unit " + id);
        m.devicePoll(u.id);
        Json j = new Json()
                .object()
                .put("ok", true)
                .put("id", u.id)
                .put("name", u.name)
                .put("status", u.status.name())
                .put("area", u.area.id);
        Incident t = m.activeIncident(u.id);
        task(j, u, t);
        inboxAndLookouts(j, u);
        return j.put("lostTask", t != null && t.lostCase() && t.foundAt == null)
                .put("evacuation", m.evacuationZone())
                .put("order", m.evacuationOrder(u))
                .put("leave", m.getOut(u))
                .put("call", m.helpFor(u))
                .put("brings", m.brings(u))
                .raw("dangers", dangers(false))
                .put("standby", server.standbyPeer())
                .end()
                .toString();
    }

    // the unit's open task with the route from where it is and what it has to know about the place, or null. "stop" says why it
    // was told to stop before the area; then there is no route
    private void task(Json j, Unit u, Incident t) {
        if (t == null) {
            j.raw("task", "null");
            return;
        }
        String stop = m.stopped(t);
        j.object("task")
                .put("id", t.id)
                .put("category", t.category.code)
                .put("label", t.category.label)
                .put("priority", t.priority.name())
                .put("status", t.status.name())
                .put("area", t.place().id)
                .put("areaName", t.place().name)
                .put("found", m.foundNow(t))
                .put("details", t.details)
                .put("acknowledged", t.acknowledged != null)
                .put("sign", m.orderSign(t))
                .put("route", stop == null ? m.way(u.area, t.place()) : "")
                .put("stop", stop)
                .put("go", m.goesOn(t).trim())
                .put("warning", m.warning(t.place()))
                .end();
    }

    // the unit's messages (newest first) and the lost persons still being looked for
    private void inboxAndLookouts(Json j, Unit u) {
        j.array("messages");
        for (int k = u.inbox.size() - 1; k >= 0; k--) {
            UnitMessage msg = u.inbox.get(k);
            j.object()
                    .put("time", msg.time.toString())
                    .put("kind", msg.kind.name())
                    .put("incident", msg.incidentId)
                    .put("text", msg.text)
                    .end();
        }
        j.end().array("lookouts");
        for (Incident l : m.lostCases()) {
            if (l.foundAt != null) continue;
            j.object()
                    .put("id", l.id)
                    .put("details", l.details)
                    .put("area", l.area.id)
                    .put("minutes", l.minutesOpen(m.now()))
                    .end();
        }
        j.end();
    }

    /** @return the zones that are evacuated; "ifEnded" says what the end of one means besides */
    private String evacuations() {
        Json j = new Json().array();
        for (String[] z : m.evacuationZones())
            j.object()
                    .put("zone", z[0])
                    .put("by", z[1])
                    .put("since", z[2])
                    .put("ifEnded", m.ifEvacuationEnded(z[0]))
                    .end();
        return j.end().toString();
    }

    /** @return the evacuations that are proposed; "ifDismissed" says what it means to dismiss one */
    private String proposals() {
        Json j = new Json().array();
        for (String[] p : m.proposals())
            j.object()
                    .put("zone", p[0])
                    .put("reason", p[1])
                    .put("time", p[2])
                    .put("ifDismissed", p[3])
                    .end();
        return j.end().toString();
    }

    /** @return rows of three texts as a JSON array of objects with these names */
    private static String threes(LinkedList<String[]> rows, String a, String b, String c) {
        Json j = new Json().array();
        for (String[] r : rows) j.raw(three(r, a, b, c));
        return j.end().toString();
    }

    private static String three(String[] r, String a, String b, String c) {
        return new Json().object().put(a, r[0]).put(b, r[1]).put(c, r[2]).end().toString();
    }

    /** @return number of areas whose sensor data is stale or suspect */
    int staleCount() {
        int n = 0;
        for (Area a : m.areaTree().inOrder()) if (a.staleSince != null || a.suspect != null) n++;
        return n;
    }

    /** @return open lost-person cases where the person is still missing */
    private int missingCount() {
        int n = 0;
        for (Incident i : m.lostCases()) if (i.foundAt == null) n++;
        return n;
    }

    /** @return open lost-person cases with their search areas and found state */
    String lost() {
        Json j = new Json().array();
        for (Incident i : m.lostCases())
            j.object()
                    .put("id", i.id)
                    .put("details", i.details)
                    .put("area", i.area.id)
                    .put("areaName", i.area.name)
                    .put("priority", i.priority.name())
                    .put("status", i.status.name())
                    .put("unit", i.unitId)
                    .put("minutes", i.minutesOpen(m.now()))
                    .put("reported", i.reported.format(HistoryEntry.FORMAT))
                    .put("contact", i.contact)
                    .put("language", i.language)
                    .put("found", i.foundAt != null)
                    .put("foundWhere", i.foundWhere)
                    .put("foundBy", i.foundBy)
                    .array("search")
                    .values(m.searchAreas(i))
                    .end()
                    .put("radius", i.searchMinutes)
                    .put("meeting", m.meetingFor(i.area.id))
                    .end();
        return j.end().toString();
    }

    /** @return public messages: drafts awaiting a decision first, then the latest decided ones */
    String announcements() {
        Json j = new Json().array();
        int k = 0;
        for (crowdwatch.core.AutoRules.Announcement a : m.announcements()) {
            if (k++ == 30) break;
            j.object()
                    .put("id", a.id)
                    .put("time", a.time.format(HistoryEntry.FORMAT))
                    .put("ref", a.ref)
                    .put("text", a.text)
                    .put("status", a.status)
                    .put("by", a.decidedBy)
                    .end();
        }
        return j.end().toString();
    }

    /** @return JSON for the control room: automation, officer, incidents awaiting review, evacuation and its plan */
    String status() {
        Json j = new Json()
                .object()
                .put("automation", m.automation())
                .put("officer", m.officerStatus())
                .put("overdue", m.officerOverdue())
                .array("review");
        for (Incident i : m.awaitingReview())
            j.object()
                    .put("id", i.id)
                    .put("area", i.area.id)
                    .put("details", i.details)
                    .put("unit", i.unitId)
                    .end();
        return j.end()
                .put("evacuation", m.evacuationZone())
                .put("ifEnded", m.ifEvacuationEnded(null))
                .raw("dangers", dangers(true))
                .put("dangerState", m.dangerState())
                .raw("proposals", proposals())
                .put("notSaved", m.saveProblem())
                .array("plan")
                .values(m.evacuationPlan())
                .end()
                .end()
                .toString();
    }

    /** @return JSON array of the 50 newest alerts */
    String alerts() {
        Json j = new Json().array();
        int n = 0;
        for (Alert a : m.alerts()) {
            if (n++ == 50) break;
            j.object()
                    .put("time", a.time.toString())
                    .put("kind", a.kind.name())
                    .put("ref", a.ref)
                    .put("text", a.text)
                    .end();
        }
        return j.end().toString();
    }

    /**
     * @param q parameters from, to and avoid (avoid=0 gives the shortest walk; anything else the crowd-aware route)
     * @return JSON with found, walkMinutes and path; if there is none because of a danger, "why" says what is in the way
     */
    String route(AVLTree<String, String> q) {
        CrowdMonitor.Route r = m.route(q.search("from"), q.search("to"), !"0".equals(q.search("avoid")));
        return new Json()
                .object()
                .put("found", r.found())
                .put("walkMinutes", r.found() ? r.walk : -1)
                .put("why", r.found() ? "" : m.inTheWay(m.findArea(q.search("from")), m.findArea(q.search("to"))))
                .array("path")
                .values(r.path)
                .end()
                .end()
                .toString();
    }
}

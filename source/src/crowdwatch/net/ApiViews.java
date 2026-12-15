package crowdwatch.net;

import java.nio.charset.StandardCharsets;
import crowdwatch.core.CrowdMonitor;
import crowdwatch.core.Result;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.core.VenueProfile;

import static crowdwatch.net.ApiServer.deviceText;
import static crowdwatch.net.ApiServer.err;
import static crowdwatch.net.ApiServer.list;
import static crowdwatch.net.ApiServer.str;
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
        StringBuilder sb = new StringBuilder("[");
        for (Area a : m.areasByLoad()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(str(a.id))
                    .append(",\"name\":")
                    .append(str(a.name))
                    .append(",\"sector\":")
                    .append(str(a.sector))
                    .append(",\"type\":")
                    .append(str(a.type))
                    .append(",\"occupancy\":")
                    .append(a.occupancy)
                    .append(",\"capacity\":")
                    .append(a.capacity)
                    .append(",\"percent\":")
                    .append(a.percent())
                    .append(",\"level\":")
                    .append(str(a.level.name()))
                    .append(",\"ratePerMinute\":")
                    .append(Math.round(m.ratePerMinute(a)))
                    .append(",\"minutesToCritical\":")
                    .append(m.minutesToCritical(a))
                    .append(",\"restricted\":")
                    .append(a.restricted)
                    .append(",\"evacuating\":")
                    .append(a.evacuating)
                    .append(",\"stale\":")
                    .append(a.staleSince != null)
                    .append(",\"suspect\":")
                    .append(str(a.suspect))
                    .append(",\"flowHeld\":")
                    .append(a.flowHeld)
                    .append(",\"eventOffset\":")
                    .append(a.thresholdOffset)
                    .append(",\"size\":")
                    .append(Math.round(a.sizeM2))
                    .append(",\"density\":")
                    .append(Math.round(a.density() * 10) / 10.0)
                    .append(",\"densityLevel\":")
                    .append(str(m.densityLevel(a).name()))
                    .append(",\"camera\":")
                    .append(str(m.venue() == null ? null : m.venue().cameraOf(a.id)))
                    .append(",\"unitsHere\":")
                    .append(crowdwatch.core.AutoRulesProbe.unitsAt(m, a.id))
                    .append(",\"unitsWanted\":")
                    .append(crowdwatch.core.AutoRulesProbe.target(m, a.id))
                    .append(",\"links\":[");
            int k = 0;
            for (crowdwatch.ds.Graph.Edge e : m.map().neighbours(m.map().indexOf(a.id)))
                sb.append(k++ > 0 ? "," : "").append(str(m.map().name(e.to)));
            sb.append("]}");
        }
        return sb.append(']').toString();
    }

    /** @return JSON array of open incidents by priority */
    String incidents() {
        StringBuilder sb = new StringBuilder("[");
        for (Incident i : m.openIncidentsByPriority()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(i.id)
                    .append(",\"category\":")
                    .append(str(i.category.code))
                    .append(",\"priority\":")
                    .append(str(i.priority.name()))
                    .append(",\"area\":")
                    .append(str(i.area.id))
                    .append(",\"status\":")
                    .append(str(i.status.name()))
                    .append(",\"unit\":")
                    .append(i.unitId == null ? "null" : str(i.unitId))
                    .append(",\"minutesOpen\":")
                    .append(i.minutesOpen(m.now()))
                    .append(",\"label\":")
                    .append(str(i.category.label))
                    .append(",\"reported\":")
                    .append(str(i.reported.format(HistoryEntry.FORMAT)))
                    .append(",\"automatic\":")
                    .append(i.automatic)
                    .append(",\"review\":")
                    .append(i.automatic && i.reviewedBy == null)
                    .append(",\"device\":")
                    .append(str(deviceText(i)))
                    .append(",\"acknowledged\":")
                    .append(i.acknowledged != null || i.status == IncidentStatus.ON_SCENE)
                    .append(",\"reminders\":")
                    .append(i.reminders)
                    .append(",\"lost\":")
                    .append(i.lostCase())
                    .append(",\"found\":")
                    .append(str(i.foundWhere))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return true if a unit's device has been in contact within the last 30 seconds */
    private boolean online(Unit u) {
        return u.lastContact != null
                && java.time.Duration.between(u.lastContact, m.now()).getSeconds()
                        < crowdwatch.core.ConsoleRelay.DEVICE_ONLINE_SECONDS;
    }

    /**
     * Everything the console's overview needs in one reply: people and capacity, areas per level,
     * open incidents per priority, units per status and devices online, officer, automation,
     * dispatches awaiting review, evacuation and the archive count.
     */
    String overview() {
        int people = 0, cap = 0, open = 0, waiting = m.waitingCount(), unack = 0, online = 0;
        int[] lv = new int[4], pr = new int[4], us = new int[4];
        for (Area a : m.areaTree().inOrder()) {
            people += a.occupancy;
            cap += a.capacity;
            lv[a.level.ordinal()]++;
        }
        for (Incident i : m.openIncidentsByPriority()) {
            open++;
            pr[i.priority.ordinal()]++;
            if (i.status == IncidentStatus.ASSIGNED && i.acknowledged == null) unack++;
        }
        for (Unit u : m.unitTree().inOrder()) {
            us[u.status.ordinal()]++;
            if (online(u)) online++;
        }
        VenueProfile v = m.venue();
        String rule = v == null || v.autoCategory == null
                ? null
                : v.autoCategory + " at " + v.autoLevel + (v.autoOnTrend ? " or TREND" : "");
        return "{\"venue\":" + str(m.venueName()) + ",\"code\":" + str(v == null ? "" : v.code) + ",\"now\":"
                + str(m.now().toLocalTime().withNano(0).toString())
                + ",\"people\":" + people + ",\"capacity\":" + cap + ",\"areas\":"
                + m.areaTree().size()
                + ",\"levels\":{\"LOW\":" + lv[0] + ",\"MODERATE\":" + lv[1] + ",\"HIGH\":" + lv[2] + ",\"CRITICAL\":"
                + lv[3] + "}"
                + ",\"incidents\":{\"open\":" + open + ",\"CRITICAL\":" + pr[0] + ",\"HIGH\":" + pr[1] + ",\"NORMAL\":"
                + pr[2] + ",\"LOW\":" + pr[3]
                + ",\"waiting\":" + waiting + ",\"unacknowledged\":" + unack + "}"
                + ",\"units\":{\"total\":" + m.unitTree().size() + ",\"AVAILABLE\":" + us[0] + ",\"BUSY\":" + us[1]
                + ",\"OFF_DUTY\":" + us[2] + ",\"UNREACHABLE\":" + us[3] + ",\"online\":" + online + "}"
                + ",\"review\":" + m.awaitingReview().length + ",\"automation\":" + m.automation() + ",\"autoRule\":"
                + str(rule)
                + ",\"officer\":" + str(m.officer()) + ",\"officerStatus\":" + str(m.officerStatus()) + ",\"overdue\":"
                + (m.officer() == null || m.officerStatus().contains("OVERDUE"))
                + ",\"evacuation\":" + str(m.evacuationZone()) + ",\"archived\":" + m.archivedCount()
                + ",\"proposal\":" + proposalJson() + ",\"signs\":" + m.pendingAnnouncements().length + ",\"stale\":"
                + staleCount()
                + ",\"lost\":" + missingCount() + ",\"events\":" + list(m.activeEvents()) + ",\"countCheck\":"
                + countCheckJson()
                + ",\"drill\":" + server.drill() + ",\"heat\":" + heatJson() + ",\"sites\":"
                + (server.dataFolder() != null
                        && java.nio.file.Files.exists(server.dataFolder().resolve("sites.txt"))) + "}";
    }

    /** @return the weather and heat stress as JSON, or null without a recent reading */
    private String heatJson() {
        double[] w = m.records.weatherNow(m.now());
        if (w == null) return "null";
        return "{\"temp\":" + Math.round(w[0] * 10) / 10.0 + ",\"humidity\":" + Math.round(w[1]) + ",\"index\":"
                + Math.round(w[2]) + ",\"band\":" + str(m.records.heatBandNow(m.now())) + ",\"outdoor\":"
                + list(toList(m.outdoorAreas())) + "}";
    }

    /** @return the count check as JSON {expected, counted, difference, ok}, or null if gates are not counted */
    private String countCheckJson() {
        long[] c = m.countCheck();
        if (c == null) return "null";
        long allowed = Math.max(50, Math.abs(c[0]) * Math.max(0, m.venue().reconcilePercent) / 100);
        return "{\"expected\":" + c[0] + ",\"counted\":" + c[1] + ",\"difference\":" + c[2] + ",\"ok\":"
                + (m.venue().reconcilePercent <= 0 || Math.abs(c[2]) <= allowed) + "}";
    }

    /** @return JSON array of units with status, current task and whether the device is online */
    String units() {
        StringBuilder sb = new StringBuilder("[");
        for (Unit u : m.unitsSorted()) {
            if (sb.length() > 1) sb.append(',');
            Incident t = m.activeIncident(u.id);
            sb.append("{\"id\":")
                    .append(str(u.id))
                    .append(",\"name\":")
                    .append(str(u.name))
                    .append(",\"area\":")
                    .append(str(u.area.id))
                    .append(",\"sector\":")
                    .append(str(u.area.sector))
                    .append(",\"status\":")
                    .append(str(u.status.name()))
                    .append(",\"skills\":")
                    .append(str(u.skillList()))
                    .append(",\"online\":")
                    .append(online(u))
                    .append(",\"battery\":")
                    .append(u.battery)
                    .append(",\"shift\":")
                    .append(str(u.shift))
                    .append(",\"staged\":")
                    .append(str(u.stagedFor))
                    .append(",\"reinforcing\":")
                    .append(str(u.reinforcing))
                    .append(",\"home\":")
                    .append(str(u.home))
                    .append(",\"lastContact\":")
                    .append(u.lastContact == null ? "null" : str(u.lastContact.format(HistoryEntry.FORMAT)))
                    .append(",\"task\":")
                    .append(
                            t == null
                                    ? "null"
                                    : "{\"id\":" + t.id + ",\"label\":" + str(t.category.label) + ",\"area\":"
                                            + str(t.area.id) + ",\"priority\":" + str(t.priority.name())
                                            + ",\"device\":" + str(deviceText(t)) + "}")
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return one incident with its details, unit route and history; {"ok":false} if it is not in memory */
    String incident(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return err("no incident I" + id + " in memory (it may be archived)");
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        String route = "-";
        if (u != null) {
            CrowdMonitor.Route r = m.responderRoute(u.area.id, i.area.id);
            route = u.area == i.area
                    ? "the unit is there"
                    : r.found() ? r.path + " (" + r.walk + " min)" : "no route - ask the control room";
        }
        StringBuilder h = new StringBuilder("[");
        for (HistoryEntry e : i.history)
            h.append(h.length() > 1 ? "," : "")
                    .append("{\"t\":")
                    .append(str(e.time.format(HistoryEntry.FORMAT)))
                    .append(",\"text\":")
                    .append(str(e.text))
                    .append('}');
        return "{\"ok\":true,\"id\":" + i.id + ",\"category\":" + str(i.category.code) + ",\"label\":"
                + str(i.category.label) + ",\"priority\":" + str(i.priority.name())
                + ",\"area\":" + str(i.area.id) + ",\"areaName\":" + str(i.area.name) + ",\"status\":"
                + str(i.status.name()) + ",\"unit\":" + str(i.unitId)
                + ",\"reported\":" + str(i.reported.format(HistoryEntry.FORMAT)) + ",\"details\":" + str(i.details)
                + ",\"contact\":" + str(i.contact)
                + ",\"language\":" + str(i.language) + ",\"automatic\":" + i.automatic + ",\"reviewedBy\":"
                + str(i.reviewedBy) + ",\"open\":" + i.open()
                + ",\"device\":" + str(deviceText(i)) + ",\"route\":" + str(route)
                + ",\"lost\":" + i.lostCase() + ",\"foundWhere\":" + str(i.foundWhere) + ",\"foundBy\":"
                + str(i.foundBy) + ",\"search\":" + list(m.searchAreas(i))
                + ",\"meeting\":" + str(m.meetingFor(i.area.id)) + ",\"history\":" + h + "]}";
    }

    /** @return the venue's settings, categories, sectors and areas (for forms and the settings view) */
    String venue() {
        VenueProfile v = m.venue();
        int[] t = m.thresholds();
        StringBuilder cats = new StringBuilder("["),
                sectors = new StringBuilder("["),
                ids = new StringBuilder("["),
                exits = new StringBuilder("[");
        for (Category c : m.categoryTree().inOrder())
            cats.append(cats.length() > 1 ? "," : "")
                    .append("{\"code\":")
                    .append(str(c.code))
                    .append(",\"label\":")
                    .append(str(c.label))
                    .append(",\"priority\":")
                    .append(str(c.priority.name()))
                    .append(",\"skill\":")
                    .append(str(c.skill))
                    .append('}');
        crowdwatch.ds.LinkedList<String> seen = new crowdwatch.ds.LinkedList<>();
        for (Area a : m.areaTree().inOrder()) {
            ids.append(ids.length() > 1 ? "," : "").append(str(a.id));
            if (!seen.contains(a.sector)) {
                seen.addLast(a.sector);
                sectors.append(sectors.length() > 1 ? "," : "").append(str(a.sector));
            }
        }
        for (String e : v.exits) exits.append(exits.length() > 1 ? "," : "").append(str(e));
        return "{\"name\":" + str(v.name) + ",\"code\":" + str(v.code) + ",\"thresholds\":[" + t[0] + "," + t[1] + ","
                + t[2] + "]"
                + ",\"auto\":"
                + (v.autoCategory == null
                        ? "null"
                        : "{\"category\":" + str(v.autoCategory) + ",\"level\":" + str(v.autoLevel) + ",\"trend\":"
                                + v.autoOnTrend + "}")
                + ",\"supervisionMinutes\":" + v.supervisionMinutes + ",\"ackMinutes\":" + v.ackMinutes
                + ",\"archiveMinutes\":" + v.archiveMinutes
                + ",\"gateway\":" + (v.gateway != null) + ",\"automation\":" + m.automation()
                + ",\"exits\":" + exits + "],\"categories\":" + cats + "],\"sectors\":" + sectors + "],\"areas\":" + ids
                + "],\"fireZones\":" + fireZoneList(v)
                + ",\"rules\":{\"stale\":" + v.staleMinutes + ",\"jump\":" + v.jumpPercent + ",\"onscene\":"
                + v.onSceneMinutes + ",\"autoclose\":" + v.autoCloseMinutes
                + ",\"maxwait\":" + v.maxWaitMinutes + ",\"preposition\":" + v.prepositionMinutes + ",\"holdflow\":"
                + v.holdFlow + ",\"cover\":" + v.coverSectors
                + ",\"propose\":" + v.proposeMinutes + ",\"signs\":" + v.signs + ",\"reinforceHigh\":" + v.reinforceHigh
                + ",\"reinforceCritical\":" + v.reinforceCritical
                + ",\"reinforceHold\":" + v.reinforceHold + ",\"reinforceMax\":" + v.reinforceMax
                + ",\"reinforceSkills\":" + list(v.reinforceSkills) + ",\"meeting\":" + str(v.meetingPoint)
                + ",\"lostRadius\":" + v.lostRadius + ",\"lostWiden\":" + v.lostWiden
                + ",\"events\":" + eventsJson(v) + ",\"shifts\":" + list(v.shiftChanges) + "}}";
    }

    /** @return names of the venue's fire zones as a JSON array */
    private static String fireZoneList(VenueProfile v) {
        StringBuilder sb = new StringBuilder("[");
        for (String[] z : v.fireZones) sb.append(sb.length() > 1 ? "," : "").append(str(z[0]));
        return sb.append(']').toString();
    }

    /** @return the venue's scheduled events as JSON */
    private static String eventsJson(VenueProfile v) {
        StringBuilder sb = new StringBuilder("[");
        for (String[] e : v.events)
            sb.append(sb.length() > 1 ? "," : "")
                    .append("{\"time\":")
                    .append(str(e[0]))
                    .append(",\"minutes\":")
                    .append(e[1])
                    .append(",\"zone\":")
                    .append(str(e[2]))
                    .append(",\"name\":")
                    .append(str(e[3]))
                    .append('}');
        return sb.append(']').toString();
    }

    /** @return the sampled readings of one area: seconds ago and people counted */
    String readings(String id) {
        Area a = m.findArea(id);
        if (a == null) return err("unknown area " + id);
        StringBuilder sb = new StringBuilder(
                "{\"ok\":true,\"area\":" + str(a.id) + ",\"capacity\":" + a.capacity + ",\"readings\":[");
        for (int k = 0; k < a.readings.size(); k++) {
            Reading r = a.readings.get(k);
            sb.append(k > 0 ? "," : "")
                    .append("{\"s\":")
                    .append(java.time.Duration.between(r.time, m.now()).getSeconds())
                    .append(",\"n\":")
                    .append(r.occupancy)
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    /** @return the evacuation in progress with its plan, or a preview of the plan for {@code zone} */
    String evacuation(String zone) {
        StringBuilder sb = new StringBuilder("{\"active\":" + str(m.evacuationZone()) + ",\"zone\":"
                + str(m.evacuationZone() != null ? m.evacuationZone() : zone) + ",\"rows\":[");
        int k = 0;
        for (String[] r : m.evacuationRows(zone)) {
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"from\":")
                    .append(str(r[0]))
                    .append(",\"exit\":")
                    .append(str(r[1]))
                    .append(",\"path\":")
                    .append(str(r[2]))
                    .append(",\"min\":")
                    .append(str(r[3]))
                    .append(",\"inZone\":")
                    .append("zone".equals(r[4]))
                    .append(",\"people\":")
                    .append(str(r[5]))
                    .append(",\"clear\":")
                    .append(str(r[6]))
                    .append('}');
        }
        return sb.append("],\"clearMinutes\":")
                .append(clearAfter(zone))
                .append('}')
                .toString();
    }

    /** @return estimated minutes to clear for the plan just listed (the live one, or the preview worked out by evacuationRows) */
    private int clearAfter(String zone) {
        int worst = 0;
        for (String[] r : m.evacuationRows(zone))
            if ("zone".equals(r[4]) && r[6] != null && r[6].matches("\\d+") && m.evacuationClearMinutesKnown())
                worst = Math.max(worst, Integer.parseInt(r[6]));
        return worst;
    }

    /**
     * @return the venue layout as JSON: drawing size, each area's position and crowd level, exits with their
     *         flow, links with capacity and lifts, fire zones; "map" is false when the venue has no layout
     */
    String layout() {
        VenueProfile v = m.venue();
        if (v == null || v.positions.isEmpty()) return "{\"map\":false}";
        StringBuilder sb = new StringBuilder("{\"map\":true,\"image\":")
                .append(v.mapFile != null && v.mapBytes() != null)
                .append(",\"w\":")
                .append(v.mapWidth)
                .append(",\"h\":")
                .append(v.mapHeight)
                .append(",\"scale\":")
                .append(v.scale)
                .append(",\"areas\":[");
        int k = 0;
        for (String[] p : v.positions) {
            Area a = m.findArea(p[0]);
            if (a == null) continue;
            String shape = v.shapeOf(a.id);
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(str(a.id))
                    .append(shape == null ? "" : ",\"shape\":[" + shape.trim().replace(' ', ',') + "]")
                    .append(",\"x\":")
                    .append(p[1])
                    .append(",\"y\":")
                    .append(p[2])
                    .append(",\"w\":")
                    .append(p[3])
                    .append(",\"h\":")
                    .append(p[4])
                    .append(",\"level\":")
                    .append(str(a.level.name()))
                    .append(",\"pct\":")
                    .append(a.percent())
                    .append(",\"restricted\":")
                    .append(a.restricted)
                    .append(",\"evacuating\":")
                    .append(a.evacuating)
                    .append(",\"exit\":")
                    .append(v.exits.contains(a.id))
                    .append(",\"flow\":")
                    .append(m.exitFlow(a.id))
                    .append(",\"zone\":")
                    .append(str(m.fireZoneOf(a.id)))
                    .append('}');
        }
        sb.append("],\"links\":[");
        k = 0;
        for (String[] l : v.links) {
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"a\":")
                    .append(str(l[0].toUpperCase()))
                    .append(",\"b\":")
                    .append(str(l[1].toUpperCase()))
                    .append(",\"capacity\":")
                    .append(m.linkCapacity(l[0], l[1]))
                    .append(",\"lift\":")
                    .append(m.isLift(l[0], l[1]))
                    .append('}');
        }
        sb.append("],\"zones\":[");
        k = 0;
        for (String[] z : v.fireZones) sb.append(k++ > 0 ? "," : "").append(str(z[0]));
        return sb.append("]}").toString();
    }

    /**
     * Everything a unit's device needs: the unit, its current task with the walking route,
     * its newest messages first, and the evacuation zone if one is in progress.
     * Also records that the device is online.
     *
     * @return JSON; {"ok":false,...} if the unit is unknown
     */
    String unit(String id) {
        Unit u = m.findUnit(id);
        if (u == null) return err("unknown unit " + id);
        m.devicePoll(u.id);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"id\":")
                .append(str(u.id))
                .append(",\"name\":")
                .append(str(u.name))
                .append(",\"status\":")
                .append(str(u.status.name()))
                .append(",\"area\":")
                .append(str(u.area.id))
                .append(",\"task\":");
        Incident t = m.activeIncident(u.id);
        if (t == null) sb.append("null");
        else {
            CrowdMonitor.Route r = m.responderRoute(u.area.id, t.area.id);
            String way = u.area == t.area
                    ? "you are there"
                    : r.found() ? r.path + " (" + r.walk + " min)" : "ask the control room";
            sb.append("{\"id\":")
                    .append(t.id)
                    .append(",\"category\":")
                    .append(str(t.category.code))
                    .append(",\"label\":")
                    .append(str(t.category.label))
                    .append(",\"priority\":")
                    .append(str(t.priority.name()))
                    .append(",\"status\":")
                    .append(str(t.status.name()))
                    .append(",\"area\":")
                    .append(str(t.area.id))
                    .append(",\"areaName\":")
                    .append(str(t.area.name))
                    .append(",\"details\":")
                    .append(str(t.details))
                    .append(",\"acknowledged\":")
                    .append(t.acknowledged != null)
                    .append(",\"route\":")
                    .append(str(way))
                    .append('}');
        }
        sb.append(",\"messages\":[");
        for (int k = u.inbox.size() - 1; k >= 0; k--) {
            UnitMessage msg = u.inbox.get(k);
            if (k < u.inbox.size() - 1) sb.append(',');
            sb.append("{\"time\":")
                    .append(str(msg.time.toString()))
                    .append(",\"kind\":")
                    .append(str(msg.kind.name()))
                    .append(",\"incident\":")
                    .append(msg.incidentId)
                    .append(",\"text\":")
                    .append(str(msg.text))
                    .append('}');
        }
        sb.append("],\"lookouts\":[");
        int k = 0;
        for (Incident l : m.lostCases()) {
            if (l.foundAt != null) continue;
            sb.append(k++ > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(l.id)
                    .append(",\"details\":")
                    .append(str(l.details))
                    .append(",\"area\":")
                    .append(str(l.area.id))
                    .append(",\"minutes\":")
                    .append(l.minutesOpen(m.now()))
                    .append('}');
        }
        if (t != null) sb.append("],\"lostTask\":").append(t.lostCase() && t.foundAt == null);
        else sb.append("],\"lostTask\":false");
        return sb.append(",\"evacuation\":")
                .append(str(m.evacuationZone()))
                .append('}')
                .toString();
    }

    /** @return the evacuation proposal as JSON, or null */
    private String proposalJson() {
        String[] p = m.proposal();
        return p == null
                ? "null"
                : "{\"zone\":" + str(p[0]) + ",\"reason\":" + str(p[1]) + ",\"time\":" + str(p[2]) + "}";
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
        StringBuilder sb = new StringBuilder("[");
        for (Incident i : m.lostCases()) {
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(i.id)
                    .append(",\"details\":")
                    .append(str(i.details))
                    .append(",\"area\":")
                    .append(str(i.area.id))
                    .append(",\"areaName\":")
                    .append(str(i.area.name))
                    .append(",\"priority\":")
                    .append(str(i.priority.name()))
                    .append(",\"status\":")
                    .append(str(i.status.name()))
                    .append(",\"unit\":")
                    .append(str(i.unitId))
                    .append(",\"minutes\":")
                    .append(i.minutesOpen(m.now()))
                    .append(",\"reported\":")
                    .append(str(i.reported.format(HistoryEntry.FORMAT)))
                    .append(",\"contact\":")
                    .append(str(i.contact))
                    .append(",\"language\":")
                    .append(str(i.language))
                    .append(",\"found\":")
                    .append(i.foundAt != null)
                    .append(",\"foundWhere\":")
                    .append(str(i.foundWhere))
                    .append(",\"foundBy\":")
                    .append(str(i.foundBy))
                    .append(",\"search\":")
                    .append(list(m.searchAreas(i)))
                    .append(",\"radius\":")
                    .append(i.searchMinutes)
                    .append(",\"meeting\":")
                    .append(str(m.meetingFor(i.area.id)))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return public messages: drafts awaiting a decision first, then the latest decided ones */
    String announcements() {
        StringBuilder sb = new StringBuilder("[");
        int k = 0;
        for (crowdwatch.core.AutoRules.Announcement a : m.announcements()) {
            if (k++ == 30) break;
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"id\":")
                    .append(a.id)
                    .append(",\"time\":")
                    .append(str(a.time.format(HistoryEntry.FORMAT)))
                    .append(",\"ref\":")
                    .append(str(a.ref))
                    .append(",\"text\":")
                    .append(str(a.text))
                    .append(",\"status\":")
                    .append(str(a.status))
                    .append(",\"by\":")
                    .append(str(a.decidedBy))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** @return JSON for the control room: automation, officer, incidents awaiting review, evacuation and its plan */
    String status() {
        StringBuilder sb = new StringBuilder("{\"automation\":")
                .append(m.automation())
                .append(",\"officer\":")
                .append(str(m.officerStatus()))
                .append(",\"overdue\":")
                .append(m.officerStatus().contains("OVERDUE") || m.officer() == null)
                .append(",\"review\":[");
        Incident[] rv = m.awaitingReview();
        for (int k = 0; k < rv.length; k++)
            sb.append(k > 0 ? "," : "")
                    .append("{\"id\":")
                    .append(rv[k].id)
                    .append(",\"area\":")
                    .append(str(rv[k].area.id))
                    .append(",\"details\":")
                    .append(str(rv[k].details))
                    .append(",\"unit\":")
                    .append(rv[k].unitId == null ? "null" : str(rv[k].unitId))
                    .append('}');
        sb.append("],\"evacuation\":").append(str(m.evacuationZone())).append(",\"plan\":[");
        int k = 0;
        for (String line : m.evacuationPlan()) sb.append(k++ > 0 ? "," : "").append(str(line));
        return sb.append("]}").toString();
    }

    /** @return JSON array of the 50 newest alerts */
    String alerts() {
        StringBuilder sb = new StringBuilder("[");
        int n = 0;
        for (Alert a : m.alerts()) {
            if (n++ == 50) break;
            if (sb.length() > 1) sb.append(',');
            sb.append("{\"time\":")
                    .append(str(a.time.toString()))
                    .append(",\"kind\":")
                    .append(str(a.kind.name()))
                    .append(",\"ref\":")
                    .append(str(a.ref))
                    .append(",\"text\":")
                    .append(str(a.text))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /**
     * @param q parameters from, to and avoid (avoid=0 gives the shortest walk; anything else the crowd-aware route)
     * @return JSON with found, walkMinutes and path
     */
    String route(AVLTree<String, String> q) {
        CrowdMonitor.Route r = m.route(q.search("from"), q.search("to"), !"0".equals(q.search("avoid")));
        StringBuilder sb = new StringBuilder("{\"found\":")
                .append(r.found())
                .append(",\"walkMinutes\":")
                .append(r.found() ? r.walk : -1)
                .append(",\"path\":[");
        int i = 0;
        for (String s : r.path) sb.append(i++ > 0 ? "," : "").append(str(s));
        return sb.append("]}").toString();
    }
}

package crowdwatch.core;

import static crowdwatch.core.CrowdMonitor.ALERT_LEVEL;
import static crowdwatch.core.CrowdMonitor.HYSTERESIS_PERCENT;
import static crowdwatch.core.CrowdMonitor.TREND_COOLDOWN_MINUTES;
import static crowdwatch.core.CrowdMonitor.TREND_WARNING_MINUTES;

import crowdwatch.model.Area;
import crowdwatch.model.Category;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * The people in each area and what follows from them: counts set, adjusted or carried between areas and through
 * the gates, the crowd level with its hysteresis, CROWD and CLEARED alerts, the trend warning, and the automatic
 * incident a crowded area starts. The monitor holds its lock around every call.
 */
final class Occupancy {
    private final CrowdMonitor m;
    private final CrowdLevels levels;
    private final GateCounts gates;
    private final Routing routing;

    Occupancy(CrowdMonitor m, CrowdLevels levels, GateCounts gates, Routing routing) {
        this.m = m;
        this.levels = levels;
        this.gates = gates;
        this.routing = routing;
    }

    /**
     * The new level for an area's count, with hysteresis: a level only drops once the occupancy is at least {@link
     * CrowdMonitor#HYSTERESIS_PERCENT} points below the threshold of the current level, so a count hovering around
     * 80% does not flip HIGH / MODERATE (and raise alerts) on every reading. Rising is immediate.
     */
    private CrowdLevel levelWithHysteresis(Area a) {
        return levels.next(a, HYSTERESIS_PERCENT);
    }

    /** Sets an area's people count: see {@link CrowdMonitor#updateOccupancy}. */
    Result update(String areaId, int count, Source source) {
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (count < 0) return Result.fail("Occupancy cannot be negative.");
        int before = a.occupancy;
        LocalDateTime previous = a.updated;
        a.occupancy = count;
        a.record(m.now(), count);
        Result r = apply(
                a,
                levelWithHysteresis(a),
                source,
                a.id + " occupancy " + count + "/" + a.capacity + " (" + a.percent() + "%)");
        m.rules.onReading(a, before, previous, count, source);
        String trend = checkTrend(a);
        return trend == null ? r : Result.ok(r.message + trend);
    }

    /**
     * Trend warning: raises one TREND alert when an area that is not yet CRITICAL is expected to
     * reach CRITICAL within {@link CrowdMonitor#TREND_WARNING_MINUTES} minutes.
     * The {@code trendWarned} flag stops the same warning repeating on every reading; it is reset
     * as soon as the area is no longer rising towards CRITICAL.
     *
     * If the venue's {@code auto:} line ends with "trend", the warning also starts automatic dispatch.
     * After a TREND alert the area is quiet for {@link CrowdMonitor#TREND_COOLDOWN_MINUTES} minutes, even if the
     * rise stops and starts again (sensor counts often jump up and down).
     *
     * @return text describing the new TREND alert (and any automatic dispatch), or null if none was raised
     */
    private String checkTrend(Area a) {
        int eta = m.minutesToCritical(a);
        boolean soon = a.level != CrowdLevel.CRITICAL && eta > 0 && eta <= TREND_WARNING_MINUTES;
        if (!soon) {
            a.trendWarned = false;
            return null;
        }
        if (a.trendWarned) return null;
        a.trendWarned = true;
        if (a.lastTrendAlert != null
                && WallTime.between(a.lastTrendAlert, m.now()).toMinutes() < TREND_COOLDOWN_MINUTES) return null;
        a.lastTrendAlert = m.now();
        m.alert(
                AlertKind.TREND,
                a.id,
                a.name + " rising " + Math.round(m.ratePerMinute(a)) + " people/min - CRITICAL expected in about " + eta
                        + " min");
        String auto = m.venue() != null && m.venue().autoOnTrend ? autoDispatch(a, true) : "";
        m.changed();
        return " TREND: " + a.name + " expected CRITICAL in about " + eta + " min." + auto;
    }

    /**
     * Automatic dispatch: when an area reaches the venue's {@code auto:} level (or gets a TREND
     * warning, if configured), reports the venue's crowd category there and sends the nearest
     * suitable unit, exactly as if a person had reported it.
     * <p>
     * Only one automatic incident per area is open at a time; while it is open, further readings
     * do not create new ones, and reaching CRITICAL raises its priority to CRITICAL instead.
     * The incident stays open when the area calms down: a security officer reviews it and closes it.
     *
     * @param trend true if called because of a TREND warning
     * @return text describing what was done, or an empty string
     */
    private String autoDispatch(Area a, boolean trend) {
        if (!m.automation || m.venue() == null || m.venue().autoCategory == null || a.restricted) return "";
        if (a.evacuating || a.keepOut) return ""; // people leave from there; nobody is sent to manage a queue
        if (!trend && a.level.compareTo(CrowdLevel.valueOf(m.venue().autoLevel)) < 0) return "";
        Incident open = a.autoIncident == 0 ? null : m.findIncident(a.autoIncident);
        if (open != null && open.open()) {
            if (a.level == CrowdLevel.CRITICAL && open.priority != Priority.CRITICAL) {
                m.dispatch.raise(open, Priority.CRITICAL, a.id + " reached CRITICAL");
                return " AUTO: " + open + " raised to CRITICAL.";
            }
            return "";
        }
        Category c = m.findCategory(m.venue().autoCategory);
        String why =
                trend ? "rising fast, CRITICAL expected in about " + m.minutesToCritical(a) + " min" : a.level.name();
        Incident i = m.dispatch.create(c, a, "Automatic: " + a.name + " at " + a.percent() + "% (" + why + ")", "", null);
        i.automatic = true;
        if (a.level == CrowdLevel.CRITICAL) i.priority = Priority.CRITICAL;
        a.autoIncident = i.id;
        String outcome = m.dispatch.dispatchNew(i);
        m.alert(
                AlertKind.AUTO_DISPATCH,
                i.toString(),
                "Automatic " + c.label + " at " + a.id + " (" + why + "): " + i + " "
                        + (outcome.startsWith(" and ") ? outcome.substring(5) : outcome.substring(2))
                        + " Officer review needed.");
        return " AUTO: " + i + outcome;
    }

    /** People walking between two areas, or in or out through a gate: see {@link CrowdMonitor#movePeople}. */
    Result move(String fromId, String toId, int people, Source source) {
        boolean fromOut = CrowdMonitor.OUTSIDE.equalsIgnoreCase(fromId == null ? "" : fromId.trim()),
                toOut = CrowdMonitor.OUTSIDE.equalsIgnoreCase(toId == null ? "" : toId.trim());
        if (people <= 0 || people > 10_000) return Result.fail("The number of people must be 1 to 10,000.");
        if (fromOut && toOut) return Result.fail("Choose at least one area.");
        Area from = fromOut ? null : m.findArea(fromId), to = toOut ? null : m.findArea(toId);
        if (!fromOut && from == null) return Result.fail("Unknown area: " + fromId);
        if (!toOut && to == null) return Result.fail("Unknown area: " + toId);
        if (from == to) return Result.fail("From and to are the same area.");
        if (from != null && to != null && !linked(from.id, to.id))
            return Result.fail(
                    from.id + " and " + to.id + " have no walking link: check which areas this counter is between.");
        if ((fromOut && !m.venue().exits.contains(to.id))
                || (toOut && !m.venue().exits.contains(from.id)))
            return Result.fail((fromOut ? to.id : from.id)
                    + " is not an exit: people can only enter or leave the venue through an exit area.");
        String note = "";
        // the first gate count starts the check from the people already counted inside
        if (fromOut || toOut) gates.startIfNeeded();
        if (from != null) {
            if (from.occupancy < people)
                note = " " + from.id + " had only " + from.occupancy
                        + " counted, so its count was too low: recount it.";
            update(from.id, Math.max(0, from.occupancy - people), source);
        } else gates.entered(people);
        if (to != null) update(to.id, to.occupancy + people, source);
        else gates.left(people);
        m.changed();
        return Result.ok(people + " moved "
                + (fromOut ? "in through " + to.id : toOut ? "out through " + from.id : from.id + " -> " + to.id)
                + "." + note);
    }

    /** @return true if two areas have a direct walking link */
    private boolean linked(String a, String b) {
        return routing.linked(a, b);
    }

    /** Adds or removes people, as a door counter would: see {@link CrowdMonitor#adjustOccupancy}. */
    Result adjust(String areaId, int delta, Source source) {
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        return update(a.id, Math.max(0, a.occupancy + delta), source);
    }

    /** A crowd level observed by staff, without a count: see {@link CrowdMonitor#recordLevel}. */
    Result record(String areaId, CrowdLevel level, Source source) {
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (level == null) return Result.fail("Choose a crowd level.");
        return apply(a, level, source, a.id + " observed " + level);
    }

    /**
     * Sets an area's level and raises alerts when it crosses {@link CrowdMonitor#ALERT_LEVEL}: a CROWD alert when
     * it rises to HIGH or CRITICAL (or from HIGH to CRITICAL), and a CLEARED alert when it drops back below HIGH.
     */
    Result apply(Area a, CrowdLevel level, Source source, String what) {
        CrowdLevel before = a.level;
        a.level = level;
        a.source = source;
        a.updated = m.now();
        if (level.compareTo(ALERT_LEVEL) < 0) {
            if (a.belowHighSince == null) a.belowHighSince = m.now();
        } else a.belowHighSince = null;
        if (level == CrowdLevel.CRITICAL) {
            if (a.criticalSince == null) a.criticalSince = m.now();
        } else a.criticalSince = null;
        String note = "";
        if (level.compareTo(ALERT_LEVEL) >= 0 && level.compareTo(before) > 0) {
            note = " ALERT: " + a.name + " is " + level + ".";
            m.alert(
                    AlertKind.CROWD,
                    a.id,
                    a.name + " (" + a.sector + ") reached " + level + " - " + a.percent() + "% via " + source);
        } else if (level.compareTo(ALERT_LEVEL) < 0 && before.compareTo(ALERT_LEVEL) >= 0) {
            m.alert(AlertKind.CLEARED, a.id, a.name + " back to " + level);
            Incident auto = a.autoIncident == 0 ? null : m.findIncident(a.autoIncident);
            if (auto != null && auto.open())
                auto.history.addLast(
                        new HistoryEntry(m.now(), a.id + " back to " + level + "; officer to confirm and close"));
        }
        if (level.compareTo(before) > 0) note += autoDispatch(a, false);
        note += m.rules.onLevel(a, before, level);
        m.changed();
        return Result.ok("Recorded " + what + "." + note);
    }
}

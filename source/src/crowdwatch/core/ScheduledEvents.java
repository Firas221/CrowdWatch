package crowdwatch.core;

import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.Enums.Source;
import crowdwatch.model.Unit;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * Scheduled peaks (the venue's {@code event:} lines), every day: from the lead time before the start until the end, the
 * zone's levels start earlier and free units are sent ahead. A peak belongs to the day it starts on, and may be prepared
 * the evening before or end after midnight. Peaks start only while automatic dispatch is on; they always end. The
 * monitor holds its lock around every call.
 */
final class ScheduledEvents {
    private final CrowdMonitor m;
    private final Staffing staffing;
    // for each event line, the day of the peak that is running, or null
    private LocalDate[] running = {};

    ScheduledEvents(CrowdMonitor m, Staffing staffing) {
        this.m = m;
        this.staffing = staffing;
    }

    /** One event line of the venue file. */
    private record Event(int index, LocalTime at, int minutes, String zone, String name) {
        LocalDateTime start(LocalDate day) {
            return LocalDateTime.of(day, at);
        }

        LocalDateTime end(LocalDate day) {
            return start(day).plusMinutes(minutes);
        }
    }

    /** Forgets which peaks are running (a new venue was loaded). */
    void reset() {
        running = new LocalDate[m.venue().events.size()];
    }

    private LinkedList<Event> events() {
        LinkedList<Event> out = new LinkedList<>();
        for (String[] e : m.venue().events)
            out.addLast(new Event(out.size(), LocalTime.parse(e[0]), Integer.parseInt(e[1]), e[2], e[3]));
        return out;
    }

    // the day of the peak whose preparation or peak covers t, or null
    private LocalDate dayAt(Event e, LocalDateTime t) {
        for (int k = -1; k <= 1; k++) {
            LocalDate day = t.toLocalDate().plusDays(k);
            if (!t.isBefore(e.start(day).minusMinutes(m.venue().eventLead)) && t.isBefore(e.end(day))) return day;
        }
        return null;
    }

    /** Ends peaks that are over and, if {@code start} is true, begins the ones that are due. */
    void tick(LocalDateTime t, boolean start, StringBuilder done) {
        for (Event e : events()) {
            LocalDate day = dayAt(e, t), now = running[e.index];
            if (now != null && !now.equals(day)) end(e, done);
            if (start && day != null && running[e.index] == null) begin(e, day, done);
        }
    }

    private void begin(Event e, LocalDate day, StringBuilder done) {
        running[e.index] = day;
        LinkedList<Area> zone = m.zoneAreas(e.zone);
        applyOffsets(zone, " event thresholds");
        int placed = 0;
        for (Area a : zone) {
            if (a.restricted || a.danger != null || m.dangers.leaving(a) || staffing.hasUnit(a)) continue;
            // a unit already standing in the zone covers its own area: it is not moved
            Unit u = staffing.freeUnitFor(a, zone);
            if (u == null) break;
            staffing.stage(
                    u, a, "MOVE TO " + a.id + " for " + e.name + " at " + e.at + ": be in position before the peak.");
            placed++;
        }
        m.alert(
                AlertKind.EVENT,
                e.zone,
                "Peak expected: " + e.name + " at " + e.at + " in " + e.zone + ". Levels there start "
                        + m.venue().eventOffset + " points earlier until " + e.end(day).toLocalTime() + "; " + placed
                        + " unit(s) sent ahead");
        done.append("EVENT ").append(e.name).append(' ');
    }

    private void end(Event e, StringBuilder done) {
        running[e.index] = null;
        applyOffsets(m.zoneAreas(e.zone), " normal thresholds");
        m.alert(AlertKind.EVENT, e.zone, e.name + " over: normal levels again in " + e.zone);
        done.append("EVENT_END ").append(e.name).append(' ');
    }

    // an area keeps its lower thresholds until the last peak that covers it is over
    private void applyOffsets(LinkedList<Area> areas, String what) {
        for (Area a : areas) {
            boolean covered = false;
            for (Event e : events()) covered |= running[e.index] != null && m.zoneAreas(e.zone).contains(a);
            a.thresholdOffset = covered ? m.venue().eventOffset : 0;
            m.occupancy.apply(a, levelNow(a), a.source == null ? Source.OFFICIAL : a.source, a.id + what);
        }
    }

    /** @return the level the area should have now (thresholds and event offset applied, no hysteresis) */
    CrowdLevel levelNow(Area a) {
        CrowdLevel byPercent = m.levelFor(a.percent() + a.thresholdOffset), byDensity = m.densityLevel(a);
        return byDensity.compareTo(byPercent) > 0 ? byDensity : byPercent;
    }

    /** @return the peaks whose preparation or peak covers now, for the consoles */
    LinkedList<String> active() {
        LinkedList<String> out = new LinkedList<>();
        if (m.venue() != null)
            for (Event e : events())
                if (dayAt(e, m.now()) != null) out.addLast(e.name + " at " + e.at + " (" + e.zone + ")");
        return out;
    }
}

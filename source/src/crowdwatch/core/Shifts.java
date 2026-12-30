package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.model.Enums.*;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Unit;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * Shifts: units go off and on duty with their working hours (a busy unit after its task), and the handover report
 * is written at every shift change. Runs whether or not automatic dispatch is on. The monitor holds its lock around
 * every call.
 */
final class Shifts {
    private final CrowdMonitor m;
    private final HandoverReport report;
    // "date time" of shift changes already handled
    private final AVLTree<String, String> shiftsDone = new AVLTree<>();

    Shifts(CrowdMonitor m, HandoverReport report) {
        this.m = m;
        this.report = report;
    }

    /** Forgets which shift changes were handled (a new venue was loaded). */
    void reset() {
        shiftsDone.clear();
    }

    /** Puts units on and off duty with their working hours and writes a handover report at shift changes. */
    void tick(LocalDateTime t, StringBuilder done) {
        LocalTime now = t.toLocalTime();
        for (String[] row : m.venue().units) {
            if (row.length < 5 || row[4].isBlank()) continue;
            Unit u = m.findUnit(row[0]);
            if (u == null) continue;
            u.shift = row[4].trim();
            followShift(u, inShift(u.shift, now), t, done);
        }
        shiftChanges(t, done);
    }

    // signs a unit off when its shift is over (after its task if busy) and on again when it starts
    private void followShift(Unit u, boolean on, LocalDateTime t, StringBuilder done) {
        if (!on && needed(m, u)) return;
        if (!on && u.status == UnitStatus.AVAILABLE) {
            u.status = UnitStatus.OFF_DUTY;
            u.shiftOff = true;
            u.stagedFor = null;
            u.history.addLast(new HistoryEntry(t, "Shift " + u.shift + " over: OFF_DUTY"));
            m.delivery.tell(
                    u,
                    MessageKind.SHIFT,
                    null,
                    "Your shift (" + u.shift + ") is over. Thank you - you are signed off.");
            m.alert(AlertKind.SHIFT, u.id, u.id + " signed off: shift " + u.shift + " over");
            done.append("OFF ").append(u.id).append(' ');
        } else if (!on && u.status == UnitStatus.BUSY && !u.offAfterTask) {
            u.offAfterTask = true;
            m.delivery.tell(
                    u,
                    MessageKind.SHIFT,
                    null,
                    "Your shift (" + u.shift + ") is over: finish your current task, then you will be signed off.");
            done.append("OFF_AFTER_TASK ").append(u.id).append(' ');
        } else if (on && u.status == UnitStatus.OFF_DUTY && u.shiftOff) {
            u.shiftOff = false;
            u.status = UnitStatus.AVAILABLE;
            u.history.addLast(new HistoryEntry(t, "Shift " + u.shift + " started: AVAILABLE"));
            m.delivery.tell(
                    u,
                    MessageKind.SHIFT,
                    null,
                    "Your shift (" + u.shift + ") has started. "
                            + (Dispatch.unsafe(u.area) == null
                                    ? "You are on duty at " + u.area.id + "."
                                    : "DO NOT GO INTO " + u.area.id + " if you are not there yet: " + Dispatch.unsafe(u.area)
                                            + ". Tell the control room where you are."));
            m.alert(AlertKind.SHIFT, u.id, u.id + " on duty: shift " + u.shift);
            m.evacuation.tell(u);
            m.dispatchWaiting();
            done.append("ON ").append(u.id).append(' ');
        } else if (on && u.offAfterTask) u.offAfterTask = false;
    }

    /**
     * @return true if a unit is not signed off although its shift is over: in the middle of an evacuation, while it waits for help
     *     itself, and as long as nobody has heard that it is out of a dangerous place
     */
    static boolean needed(CrowdMonitor m, Unit u) {
        return m.evacuation.affects(u.area) || u.call() != null || m.dangers.getOut(u) != null;
    }

    // at each shift change (once, within 30 minutes after its time) the handover report is written
    private void shiftChanges(LocalDateTime t, StringBuilder done) {
        for (String s : m.venue().shiftChanges) {
            LocalDateTime at = LocalDateTime.of(t.toLocalDate(), LocalTime.parse(s));
            String key = t.toLocalDate() + " " + s;
            // handle a change once, within 30 minutes after its time (not again after a restart later in the day)
            if (t.isBefore(at) || WallTime.between(at, t).toMinutes() > 30 || shiftsDone.search(key) != null) continue;
            shiftsDone.insert(key, "done");
            String file = report.atShiftChange(t);
            m.alert(
                    AlertKind.SHIFT,
                    "handover",
                    "Shift change " + s + ": handover report ready" + (file == null ? "" : " (" + file + ")"));
            done.append("HANDOVER ").append(s).append(' ');
        }
    }

    /** @return true if a time is inside "HH:MM-HH:MM" (a shift may run past midnight) */
    static boolean inShift(String shift, LocalTime t) {
        try {
            String[] p = shift.split("-");
            LocalTime a = LocalTime.parse(VenueProfile.time(p[0])), b = LocalTime.parse(VenueProfile.time(p[1]));
            return a.isBefore(b) ? !t.isBefore(a) && t.isBefore(b) : !t.isBefore(a) || t.isBefore(b);
        } catch (RuntimeException e) {
            return true; // a shift we cannot read never signs a unit off
        }
    }
}

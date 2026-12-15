package crowdwatch.core;

import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * Answers an SOS: sends the nearest free unit (or takes one off a lower-priority task) and alerts the
 * units close by as backup. The monitor calls it with its write lock held.
 */
final class SosResponse {
    private final CrowdMonitor m;

    SosResponse(CrowdMonitor m) {
        this.m = m;
    }

    /** @see CrowdMonitor#sos */
    Result raise(String areaId, String fromUnit, String text) {
        Unit reporter = null;
        if (fromUnit != null && !fromUnit.isBlank()) {
            reporter = m.findUnit(fromUnit);
            if (reporter == null) return Result.fail("No unit " + fromUnit + ".");
            m.contact(reporter);
        }
        Area a = (areaId == null || areaId.isBlank()) && reporter != null ? reporter.area : m.findArea(areaId);
        if (a == null) return Result.fail("The SOS location is required.");
        if (CrowdMonitor.tooLong("SOS text", text, 300) != null) return CrowdMonitor.tooLong("SOS text", text, 300);
        String what = "SOS" + (reporter != null ? " from unit " + reporter.id : "")
                + (text == null || text.isBlank() ? "" : ": " + text.trim());
        Incident i = m.create(m.sosCategory(), a, what, "", null);
        Unit u = m.bestUnit(a, null, null, reporter);
        String how = "";
        if (u == null) {
            u = preempt(a, reporter, i);
            if (u != null) how = " (taken from a lower-priority task)";
        }
        String outcome;
        if (u != null) {
            m.assign(i, u);
            outcome = "assigned to " + u.id + how;
        } else {
            m.queue(Priority.CRITICAL).enqueue(i);
            i.history.addLast(new HistoryEntry(m.now(), "No unit could be sent: first in the CRITICAL queue"));
            outcome = "NO UNIT AVAILABLE - waiting in the CRITICAL queue";
        }
        int nearby = alertNearby(a, i, what, u, reporter);
        m.alert(
                AlertKind.SOS,
                i.toString(),
                what + " at " + a.name + ": " + outcome + "; " + nearby + " nearby unit(s) alerted");
        m.changed();
        return Result.ok(i + " SOS at " + a.id + ": " + outcome + ". " + nearby + " nearby unit(s) alerted.");
    }

    // tells every other unit on duty within SOS_NEARBY_MINUTES' walk; returns how many
    private int alertNearby(Area a, Incident i, String what, Unit sent, Unit reporter) {
        Graph.Paths p = m.distancesFrom(a.id);
        int nearby = 0;
        for (Unit o : m.unitTree().inOrder()) {
            if (o == sent || o == reporter || o.status == UnitStatus.OFF_DUTY) continue;
            int d = p.distanceTo(o.area.id);
            if (d > CrowdMonitor.SOS_NEARBY_MINUTES) continue;
            m.notifyUnit(
                    o,
                    MessageKind.SOS_NEARBY,
                    i,
                    "SOS NEARBY at " + a.id + " (" + a.name + "), " + d + " min from you: " + what
                            + ". Assist if you can and tell the control room.");
            nearby++;
        }
        return nearby;
    }

    /**
     * Frees the nearest unit that is busy with a NORMAL or LOW incident so it can answer an SOS.
     * That incident goes back to the rear of its own queue, and the unit is told to stand down.
     *
     * @return the freed unit, or null if none could be taken
     */
    private Unit preempt(Area a, Unit exclude, Incident sosIncident) {
        Graph.Paths p = m.distancesFrom(a.id);
        Unit best = null;
        Incident bestTask = null;
        int bestD = Graph.INF;
        for (Unit u : m.unitTree().inOrder()) {
            if (u == exclude || u.status != UnitStatus.BUSY) continue;
            Incident task = m.activeIncident(u.id);
            if (task == null || task.priority.compareTo(Priority.NORMAL) < 0) continue;
            int d = p.distanceTo(u.area.id);
            if (d < bestD) {
                bestD = d;
                best = u;
                bestTask = task;
            }
        }
        if (best == null) return null;
        m.release(bestTask, "Pulled away for SOS " + sosIncident);
        bestTask.unitId = null;
        bestTask.onScene = null;
        bestTask.status = IncidentStatus.WAITING;
        m.queue(bestTask.priority).enqueue(bestTask);
        bestTask.history.addLast(
                new HistoryEntry(m.now(), best.id + " was pulled away for SOS " + sosIncident + "; waiting again"));
        return best;
    }
}

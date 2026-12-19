package crowdwatch.core;

import crowdwatch.ds.Graph;
import crowdwatch.ds.Queue;
import crowdwatch.model.Area;
import crowdwatch.model.Category;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.IncidentStatus;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.Priority;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;

/**
 * An incident's life from report to close: its number, the nearest suitable unit or a place in its priority
 * queue, the task sent to the unit, arrival, escalation, hand-over and closing, and the waiting queues served
 * CRITICAL first. The monitor holds its lock around every call and tells its listeners afterwards.
 */
final class Dispatch {
    private final CrowdMonitor m;
    // waiting incidents, one queue per priority, indexed by Priority.ordinal()
    private final Queue<Incident>[] queues = newQueues();
    // number given to the next reported incident
    private int nextIncidentId = 1001;

    Dispatch(CrowdMonitor m) {
        this.m = m;
    }

    /** Creates one empty queue for each priority level. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Queue<Incident>[] newQueues() {
        Queue<Incident>[] q = (Queue<Incident>[]) new Queue[Priority.values().length];
        for (int i = 0; i < q.length; i++) q[i] = new Queue<>();
        return q;
    }

    /** Empties the queues and starts numbering at 1001 again (a new venue). */
    void reset() {
        for (Queue<Incident> q : queues) q.clear();
        nextIncidentId = 1001;
    }

    int nextIncidentId() {
        return nextIncidentId;
    }

    void setNextIncidentId(int id) {
        nextIncidentId = id;
    }

    Queue<Incident> queue(Priority p) {
        return queues[p.ordinal()];
    }

    /** @return the total number of incidents waiting in all queues */
    int waitingCount() {
        int n = 0;
        for (Queue<Incident> q : queues) n += q.size();
        return n;
    }

    /**
     * The nearest available unit with the skill, preferring one that speaks the language when two are equally
     * close; never {@code exclude}.
     *
     * @return the unit, or null if none is suitable
     */
    Unit bestUnit(Area area, String skill, String language, Unit exclude) {
        Graph.Paths p = m.distancesFrom(area.id);
        Unit best = null;
        long bestScore = Long.MAX_VALUE;
        for (Unit u : m.unitTree().inOrder()) {
            if (u == exclude || u.status != UnitStatus.AVAILABLE || !u.has(skill)) continue;
            int d = p.distanceTo(u.area.id);
            if (d >= Graph.INF) continue;
            // the language penalty (5) is half a minute, so a nearer unit always wins
            long score = d * 10L + (language != null && !u.has(language) ? 5 : 0);
            if (score < bestScore) {
                bestScore = score;
                best = u;
            }
        }
        return best;
    }

    /** Creates an incident, gives it the next number and stores it in the incident tree. */
    Incident create(Category c, Area a, String details, String contact, String lang) {
        Incident i = new Incident(
                nextIncidentId++,
                c,
                c.priority,
                a,
                details == null ? "" : details.trim(),
                contact == null ? "" : contact.trim(),
                lang,
                m.now());
        i.history.addLast(new HistoryEntry(m.now(), c.label + " reported at " + a.id + " (" + c.priority + ")"));
        m.incidentTree().insert(i.id, i);
        return i;
    }

    /**
     * Sends a new incident to the best unit, or puts it in its priority queue if none is suitable.
     *
     * @return the end of the result sentence: " and assigned to U at AREA." or ". No suitable unit is free, ..."
     */
    String dispatchNew(Incident i) {
        Unit u = bestUnit(i.area, i.category.skill, i.language, null);
        if (u != null) {
            assign(i, u);
            return " and assigned to " + u.id + " at " + u.area.id + ".";
        }
        queue(i.priority).enqueue(i);
        i.history.addLast(new HistoryEntry(m.now(), "No suitable unit free: queued at " + i.priority));
        m.alert(
                AlertKind.NO_UNIT,
                i.toString(),
                i + " " + i.category.label + " at " + i.area.id + " waiting (" + i.priority + " queue, position "
                        + queue(i.priority).size() + ")");
        return ". No suitable unit is free, so it waits in the " + i.priority + " queue (position "
                + queue(i.priority).size() + ").";
    }

    /** Links an incident and a unit: the incident becomes ASSIGNED and the unit BUSY. */
    void assign(Incident i, Unit u) {
        u.stagedFor = null;
        if (u.reinforcing != null && !u.reinforcing.equals(i.area.id)) {
            u.reinforcing = null;
            u.home = null;
        } // it leaves for another task
        i.status = IncidentStatus.ASSIGNED;
        i.unitId = u.id;
        u.status = UnitStatus.BUSY;
        i.history.addLast(new HistoryEntry(m.now(), "Assigned to " + u.id));
        u.history.addLast(new HistoryEntry(m.now(), "Assigned " + i + " " + i.category.label + " at " + i.area.id));
        i.notified = m.now();
        i.acknowledged = null;
        i.reminders = 0;
        m.notifyUnit(u, i.category == m.sosCategory() ? MessageKind.SOS : MessageKind.TASK, i, taskText(i, u));
        i.history.addLast(new HistoryEntry(
                m.now(), "Task sent to " + u.id + "'s device" + (m.hasChannels() ? " and radio" : "")));
    }

    /**
     * The task as it is shown on the unit's device or read out on the radio: incident, priority, place, walking
     * route from where the unit is, and details.
     */
    String taskText(Incident i, Unit u) {
        CrowdMonitor.Route r = m.route(u.area.id, i.area.id, false, false);
        String way = u.area == i.area
                ? "you are there"
                : r.found() ? r.path + " (" + r.walk + " min)" : "no public route, ask the control room";
        return (i.category == m.sosCategory() ? "SOS " : "TASK ") + i + " " + i.priority + ": " + i.category.label
                + " at " + i.area.id + " (" + i.area.name + "). Route: " + way + "."
                + (i.details.isEmpty() ? "" : " Details: " + i.details + ".")
                + " Acknowledge on your device or by radio.";
    }

    /**
     * Frees the unit of an incident (back to AVAILABLE) and notes why in its history.
     *
     * @return the freed unit, or null if the incident had none
     */
    Unit release(Incident i, String why) {
        if (i.unitId == null) return null;
        Unit u = m.findUnit(i.unitId);
        if (u != null) {
            u.status = UnitStatus.AVAILABLE;
            if (u.offAfterTask) { // the shift ended during the task
                u.offAfterTask = false;
                u.shiftOff = true;
                u.status = UnitStatus.OFF_DUTY;
                u.history.addLast(new HistoryEntry(m.now(), "Shift over: OFF_DUTY after " + i));
            }
            u.history.addLast(new HistoryEntry(m.now(), why + " (" + i + ")"));
            boolean done = why.equals("Resolved");
            m.notifyUnit(
                    u,
                    done ? MessageKind.RELEASED : MessageKind.CANCELLED,
                    i,
                    done
                            ? i + " closed. You are free for the next task."
                            : "STAND DOWN from " + i + ": " + why + ". Wait for your next task.");
        }
        return u;
    }

    /**
     * Moves an incident's unit to the incident area, because that is where it now is. Without this, later
     * "nearest unit" decisions would use the unit's old area.
     */
    private void arrive(Incident i) {
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        if (u == null || u.area == i.area) return;
        u.history.addLast(new HistoryEntry(m.now(), "Arrived at " + i.area.id + " from " + u.area.id + " for " + i));
        u.area = i.area;
    }

    /** The assigned unit has arrived: only an ASSIGNED incident can go ON_SCENE; the unit is now at its area. */
    Result confirmOnScene(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (i.status != IncidentStatus.ASSIGNED)
            return Result.fail(i + " is " + i.status + "; only an ASSIGNED incident can be marked on scene.");
        i.status = IncidentStatus.ON_SCENE;
        i.onScene = m.now();
        i.history.addLast(new HistoryEntry(m.now(), i.unitId + " on scene"));
        if (i.acknowledged == null) i.acknowledged = m.now();
        Unit su = m.findUnit(i.unitId);
        if (su != null) m.contact(su);
        arrive(i);
        return Result.ok(i.unitId + " is on scene at " + i + ".");
    }

    /**
     * Closes an incident: it leaves its queue if it was waiting, its unit is at the incident area and free for the
     * next waiting incident, and for personal-data categories the details and contact are erased.
     */
    Result resolve(int id, String note) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is already resolved.");
        Result tooLong = CrowdMonitor.tooLong("Note", note, CrowdMonitor.MAX_NOTE);
        if (tooLong != null) return tooLong;
        if (i.status == IncidentStatus.WAITING) queue(i.priority).remove(i);
        i.status = IncidentStatus.RESOLVED;
        i.resolved = m.now();
        if (i.category.personalData) {
            i.details = Incident.ERASED;
            i.contact = Incident.ERASED;
        }
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Resolved after " + i.minutesOpen(m.now()) + " min"
                        + (note == null || note.isBlank() ? "" : ": " + note.trim())
                        + (i.category.personalData ? "; personal data erased" : "")));
        arrive(i);
        release(i, "Resolved");
        String extra = dispatchWaiting();
        return Result.ok(i + " resolved after " + i.minutesOpen(m.now()) + " min."
                + (i.category.personalData ? " Personal data erased." : "") + extra);
    }

    /**
     * Hands an open incident to a different available unit that has the required skill. If the incident was
     * waiting it leaves its queue; if it had a unit, that unit becomes free.
     */
    Result reassign(int id, String unitId, String reason) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is resolved.");
        Unit nu = m.findUnit(unitId);
        if (nu == null) return Result.fail("No unit " + unitId + ".");
        Result tooLong = CrowdMonitor.tooLong("Reason", reason, CrowdMonitor.MAX_NOTE);
        if (tooLong != null) return tooLong;
        if (nu.status != UnitStatus.AVAILABLE) return Result.fail("Unit " + nu.id + " is not available.");
        if (!nu.has(i.category.skill))
            return Result.fail("Unit " + nu.id + " lacks the skill '" + i.category.skill + "'.");
        String old = i.unitId;
        if (old == null) queue(i.priority).remove(i);
        else release(i, "Handed over");
        i.onScene = null;
        assign(i, nu);
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Reassigned " + (old == null ? "from queue" : old) + " -> " + nu.id + ": "
                        + (reason == null || reason.isBlank() ? "no reason given" : reason.trim())));
        String extra = dispatchWaiting();
        return Result.ok(
                i + " reassigned " + (old == null ? "from the queue" : "from " + old) + " to " + nu.id + "." + extra);
    }

    /** Raises an open incident's priority by one level (LOW -&gt; NORMAL -&gt; HIGH -&gt; CRITICAL). */
    Result escalate(int id) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is resolved.");
        if (i.priority == Priority.CRITICAL) return Result.fail(i + " is already CRITICAL.");
        Priority from = i.priority;
        // enum order is CRITICAL, HIGH, NORMAL, LOW, so one level up is ordinal - 1
        Priority to = Priority.values()[from.ordinal() - 1];
        raise(i, to, null);
        return Result.ok(i + " escalated from " + from + " to " + to + ".");
    }

    /**
     * Raises an incident's priority: a waiting incident moves to the rear of the higher queue, an assigned unit is
     * told, and an ESCALATED alert is raised.
     *
     * @param why reason written to the history, or null
     */
    void raise(Incident i, Priority to, String why) {
        Priority from = i.priority;
        if (i.status == IncidentStatus.WAITING) {
            queue(from).remove(i);
            queue(to).enqueue(i);
        }
        i.priority = to;
        i.history.addLast(
                new HistoryEntry(m.now(), "Escalated " + from + " -> " + to + (why == null ? "" : ": " + why)));
        m.alert(AlertKind.ESCALATED, i.toString(), i + " escalated to " + to + (why == null ? "" : " (" + why + ")"));
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        if (u != null)
            m.notifyUnit(
                    u,
                    MessageKind.TASK,
                    i,
                    "PRIORITY RAISED to " + to + " for " + i + " at " + i.area.id + (why == null ? "" : ": " + why)
                            + ".");
    }

    /**
     * Gives waiting incidents to free units, CRITICAL queue first, then HIGH, NORMAL and LOW, first in first out
     * within each queue. After each assignment the scan starts again from CRITICAL, because the unit just used may
     * have been the only one for a higher-priority incident; it stops when a full pass assigns nothing. An incident
     * no free unit can serve is skipped, so it does not block the ones behind it.
     *
     * @return text describing each assignment made, or an empty string
     */
    String dispatchWaiting() {
        StringBuilder sb = new StringBuilder();
        boolean progress = true;
        while (progress) {
            progress = false;
            for (Queue<Incident> q : queues) {
                for (Incident i : q) {
                    Unit u = bestUnit(i.area, i.category.skill, i.language, null);
                    if (u == null) continue;
                    q.remove(i);
                    assign(i, u);
                    sb.append(" Next from queue: ")
                            .append(i)
                            .append(" -> ")
                            .append(u.id)
                            .append('.');
                    progress = true;
                    // the queue was changed while iterating it, so stop and rescan from CRITICAL
                    break;
                }
                if (progress) break;
            }
        }
        return sb.toString();
    }
}

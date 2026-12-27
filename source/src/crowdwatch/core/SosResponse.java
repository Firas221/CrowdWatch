package crowdwatch.core;

import crowdwatch.ds.*;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * Answers an SOS: sends the nearest free unit (or takes one off a lower-priority task) and alerts the
 * units close by as backup. From a burning area that is being evacuated the control room gets the call, and nobody is told
 * to go in ({@link Dispatch#heldBack}). The monitor calls it with its write lock held.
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
        }
        Area a = (areaId == null || areaId.isBlank()) && reporter != null ? reporter.area : m.findArea(areaId);
        if (a == null) return Result.fail("The SOS location is required.");
        if (CrowdMonitor.tooLong("SOS text", text, 300) != null) return CrowdMonitor.tooLong("SOS text", text, 300);
        String what = (reporter != null ? FROM + reporter.id : "SOS") + (text == null || text.isBlank() ? "" : ": " + text.trim());
        Incident i = m.dispatch.create(m.sos, a, what, "", null);
        if (reporter != null) {
            reporter.called(i); // before it counts as reachable again, or it would get the task it did not answer
            m.phones.contact(reporter);
        }
        Unit u = m.dispatch.unitFor(i, null, reporter);
        String how = "", held = u == null ? Dispatch.heldBack(i) : null;
        Unit nearer = held != null ? null : preempt(a, reporter, i, u);
        if (nearer != null) {
            u = nearer;
            how = " (taken from a lower-priority task)";
        }
        String outcome;
        if (u != null) {
            String call = m.dispatch.assign(i, u, false);
            outcome = "assigned to " + u.id + how + (call.isEmpty() ? "" : ". " + call);
        } else {
            m.queue(Priority.CRITICAL).enqueue(i);
            i.toldNobody = held != null;
            i.history.addLast(new HistoryEntry(
                    m.now(), held != null ? "Nobody is sent: " + held : "No unit could be sent: waiting in the CRITICAL queue"));
            outcome = held != null
                    ? "NOBODY IS SENT, " + held + ". Tell the emergency services, or choose a unit yourself"
                    : "NO UNIT AVAILABLE - waiting in the CRITICAL queue";
        }
        // where nobody is sent only those are told who stand there already
        int nearby = alertNearby(a, i, what, u, reporter, held != null ? 0 : CrowdMonitor.SOS_NEARBY_MINUTES);
        Incident left = reporter == null ? null : m.activeIncident(reporter.id);
        m.alert(
                AlertKind.SOS,
                i.toString(),
                what + " at " + a.name + ": " + outcome + "; " + nearby + " nearby unit(s) alerted"
                        + (left == null
                                ? ""
                                : ". " + reporter.id + " HAS " + left + " (" + left.category.label + " at " + left.area.id
                                        + "): does somebody else have to do it?"));
        m.changed();
        return Result.ok(i + " SOS at " + a.id + ": " + outcome + ". " + nearby + " nearby unit(s) alerted.");
    }

    private static final String FROM = "SOS from unit ";

    /**
     * After a restart: whoever called for help still waits for it, so that they get nothing else to do and are not sent to
     * their own SOS. The control room would read that somebody is on the way, and nobody would come.
     */
    void restore(Incident i) {
        if (!i.open() || !i.category.code.equals(CrowdMonitor.SOS_CODE) || !i.details.startsWith(FROM)) return;
        int end = i.details.indexOf(": ");
        Unit u = m.findUnit(i.details.substring(FROM.length(), end < 0 ? i.details.length() : end));
        if (u != null) u.called(i);
    }

    /** An SOS was closed: whoever sent it with their own phone has to know that nobody comes any more. */
    void closed(Incident i) {
        if (!i.category.code.equals(CrowdMonitor.SOS_CODE)) return;
        for (Unit u : m.unitTree().inOrder())
            if (u.sent(i))
                m.delivery.tell(
                        u, MessageKind.MESSAGE, i, "Your SOS " + i + " is closed. If you still need help, press SOS again.");
    }

    /** @return what a unit that called for help itself has to know: whether somebody comes; or null if it did not call */
    String comes(Unit u) {
        Incident i = u.call();
        if (i == null) return null;
        String who = i.unitId;
        return "You called for help (" + i + "): "
                + (who == null
                        ? "nobody is on the way yet, the control room sees it"
                        : i.status == IncidentStatus.ON_SCENE
                                ? who + " is there"
                                : m.dispatch.stopped(i) != null
                                        ? who + " had to stop before the danger, the control room decides"
                                        : who + (i.acknowledged != null ? " is on the way" : " was told to come and has not answered yet"))
                + ". You get no other task until this SOS is closed.";
    }

    /** So many minutes are worth more than a task that can wait. */
    private static final int SOONER = 5;

    // tells every other unit on duty within so many minutes' walk; returns how many
    private int alertNearby(Area a, Incident i, String what, Unit sent, Unit reporter, int minutes) {
        Graph.Paths p = m.distancesFrom(a.id);
        int nearby = 0;
        for (Unit o : m.unitTree().inOrder()) {
            if (o == sent || o == reporter || o.status == UnitStatus.OFF_DUTY) continue;
            int d = m.onTheWay.minutes(o, p);
            if (d > minutes) continue;
            UnitMessage last = o.inbox.last();
            if (last != null && last.incidentId == i.id && last.kind == MessageKind.BACKUP) continue; // it is on its way
            m.delivery.tell(
                    o,
                    MessageKind.SOS_NEARBY,
                    i,
                    "SOS NEARBY at " + a.id + " (" + a.name + "), " + d + " min from you: " + what
                            + (!a.keepOut
                                    ? ". Assist if you can and tell the control room."
                                    : ". Do not put yourself at risk; tell the control room what you see."));
            nearby++;
        }
        return nearby;
    }

    /**
     * Frees the nearest unit that is busy with a NORMAL or LOW incident so it can answer an SOS: if no unit is free, or if
     * one that has not begun yet can be there {@link #SOONER} minutes before the nearest free one.
     * That incident goes back to the rear of its own queue, and the unit is told to stand down.
     *
     * @param free the nearest free unit, or null if there is none
     * @return the freed unit, or null if none could be taken or it would not help
     */
    private Unit preempt(Area a, Unit exclude, Incident sosIncident, Unit free) {
        Graph.Paths p = m.distancesFrom(a.id);
        Unit best = null;
        Incident bestTask = null;
        int bestD = free == null ? Graph.INF : m.onTheWay.minutes(free, p) + m.phones.delay(free) - SOONER + 1;
        for (Unit u : m.unitTree().inOrder()) {
            if (u == exclude || u.status != UnitStatus.BUSY || u.call() != null) continue;
            Incident task = m.activeIncident(u.id);
            if (task == null || task.priority.compareTo(Priority.NORMAL) < 0) continue;
            if (free != null && task.status == IncidentStatus.ON_SCENE) continue; // somebody has its attention
            int d = m.onTheWay.minutes(u, p);
            if (d >= Graph.INF) continue;
            d += m.phones.delay(u);
            if (d < bestD) {
                bestD = d;
                best = u;
                bestTask = task;
            }
        }
        if (best == null) return null;
        m.dispatch.release(bestTask, "Pulled away for SOS " + sosIncident);
        bestTask.unitId = null;
        bestTask.onScene = null;
        bestTask.status = IncidentStatus.WAITING;
        m.queue(bestTask.priority).enqueue(bestTask);
        bestTask.history.addLast(
                new HistoryEntry(m.now(), best.id + " was pulled away for SOS " + sosIncident + "; waiting again"));
        return best;
    }
}

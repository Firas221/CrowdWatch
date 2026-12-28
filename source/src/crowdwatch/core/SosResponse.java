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

    /**
     * @param byRadio true if the control room writes down what the unit has said: its phone was not heard then
     * @see CrowdMonitor#sos
     */
    Result raise(String areaId, String fromUnit, String text, boolean byRadio) {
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
        String left = "";
        if (reporter != null) {
            left = leaves(reporter);
            reporter.called(i); // before it counts as reachable again, or it would get the task it did not answer
            if (!byRadio) m.phones.contact(reporter);
        }
        String outcome = send(i, reporter);
        Unit u = i.unitId == null ? null : m.findUnit(i.unitId);
        String self = perhapsItself(i);
        // where nobody is sent only those are told who stand there already
        int nearby = alertNearby(a, i, what, u, reporter, i.toldNobody ? 0 : CrowdMonitor.SOS_NEARBY_MINUTES);
        m.alert(
                AlertKind.SOS,
                i.toString(),
                what + " at " + a.name + ": " + outcome + "; " + nearby + " nearby unit(s) alerted" + self + left);
        m.changed();
        return Result.ok(i + " SOS at " + a.id + ": " + outcome + ". " + nearby + " nearby unit(s) alerted" + self + ".");
    }

    /**
     * @return true if one of the units may need this help itself: an SOS, or a case about somebody in danger that the control
     *     room typed in; not the look at what an alarm is about, a crowd that was counted or a lost person
     */
    static boolean mayBeOwn(Incident i) {
        return !Proposals.checksAlarm(i)
                && !i.automatic
                && !i.lostCase()
                && (isSos(i) || i.priority == Priority.CRITICAL || Dispatch.cannotLeaveAlone(i.category));
    }

    private static boolean isSos(Incident i) {
        return i.category.code.equals(CrowdMonitor.SOS_CODE);
    }

    /** @return the unit that was sent and stood there already, and may be the one who needs help; or null */
    Unit thereAlready(Incident i) {
        if (i.status != IncidentStatus.ASSIGNED || !Dispatch.THERE.equals(i.toldWay) || !mayBeOwn(i)) return null;
        return callerOf(i) == null ? m.findUnit(i.unitId) : null;
    }

    /** @return whoever stands there is the nearest, and perhaps the one who called: only a person can know that. "" if not so */
    String perhapsItself(Incident i) {
        Unit u = thereAlready(i);
        return u == null ? "" : ". " + u.id + " is there already: if it called for help itself, say so in " + i;
    }

    // sends whoever can be there first, but never whoever called; returns in words who goes, or why nobody does
    private String send(Incident i, Unit reporter) {
        Unit u = m.dispatch.unitFor(i, i.category.skill, reporter);
        String how = "", held = u == null ? Dispatch.heldBack(i) : null;
        Unit nearer = held != null ? null : preempt(i.area, reporter, i, u);
        if (nearer != null) {
            u = nearer;
            how = " (taken from a lower-priority task)";
        }
        if (u != null) {
            String call = m.dispatch.assign(i, u, false);
            return "assigned to " + u.id + how + (call.isEmpty() ? "" : ". " + call);
        }
        m.queue(i.priority).enqueue(i);
        i.toldNobody = held != null;
        i.history.addLast(new HistoryEntry(
                m.now(), held != null ? "Nobody is sent: " + held : "No unit could be sent: waiting in the CRITICAL queue"));
        return held != null
                ? "NOBODY IS SENT, " + held + ". Tell the emergency services, or choose a unit yourself"
                : "NO UNIT AVAILABLE - waiting in the CRITICAL queue";
    }

    // what somebody else has to do now, because this unit cannot any more
    private String leaves(Unit u) {
        Incident task = m.activeIncident(u.id);
        String passages = m.rules.keptBackBy(u);
        String has = task == null
                ? "."
                : ". " + u.id + " HAS " + task + " (" + task.category.label + " at " + task.area.id
                        + "): does somebody else have to do it?";
        return passages.isEmpty()
                ? task == null ? "" : has
                : has + " " + u.id + " KEPT PEOPLE BACK FROM " + passages + ": send somebody else there";
    }

    /**
     * It turns out who called for help: a unit that had said it by radio, and nobody had written down which; perhaps the control
     * room had not typed in an SOS, but a medical case. If it was sent to itself, somebody else goes now.
     *
     * @see CrowdMonitor#sosCaller
     */
    Result caller(int id, String unitId) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.open()) return Result.fail(i + " is resolved.");
        if (!mayBeOwn(i)) return Result.fail(i + " (" + i.category.label + ") is not a call for help.");
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        Unit known = callerOf(i);
        if (known != null) return Result.fail(known.id + " called for " + i + " itself.");
        boolean itself = u.id.equals(i.unitId);
        String left = itself ? "" : leaves(u);
        i.details = FROM + u.id + (isSos(i) ? i.details.replaceFirst("^SOS", "") : i.details.isEmpty() ? "" : ": " + i.details);
        u.called(i);
        i.history.addLast(new HistoryEntry(m.now(), u.id + " itself called for help"));
        String now = "";
        if (!itself && i.priority != Priority.CRITICAL) m.dispatch.raise(i, Priority.CRITICAL, u.id + " needs help itself");
        if (itself) {
            i.priority = Priority.CRITICAL;
            m.dispatch.release(i, "Called for this help itself", false);
            i.unitId = null;
            i.onScene = null;
            i.status = IncidentStatus.WAITING;
            now = ": " + send(i, u);
            m.delivery.tell(u, MessageKind.CANCELLED, i, "STAND DOWN from " + i + ". " + comes(u));
        }
        m.alert(AlertKind.SOS, i.toString(), i + " at " + i.area.name + ": " + u.id + " itself called for help" + now + left);
        m.changed();
        return Result.ok(u.id + " itself called for " + i + now + ". It gets nothing else to do until that " + kind(i) + " is closed.");
    }

    /** @return what a call for help is named in a sentence: "SOS", or "case" if it was typed in as something else */
    static String kind(Incident i) {
        return isSos(i) ? "SOS" : "case";
    }

    /** @return the unit that called for this help itself, or null if it was somebody else, or is not known */
    Unit callerOf(Incident i) {
        for (Unit u : m.unitTree().inOrder()) if (u.sent(i)) return u;
        return null;
    }

    private static final String FROM = "SOS from unit ";

    /**
     * After a restart: whoever called for help still waits for it, so that they get nothing else to do and are not sent to
     * their own SOS. The control room would read that somebody is on the way, and nobody would come.
     */
    void restore(Incident i) {
        if (!i.open() || !i.details.startsWith(FROM)) return;
        int end = i.details.indexOf(": ");
        Unit u = m.findUnit(i.details.substring(FROM.length(), end < 0 ? i.details.length() : end));
        if (u != null) u.called(i);
    }

    /** An SOS was closed: whoever called for help with it has to know that nobody comes any more. */
    void closed(Incident i) {
        for (Unit u : m.unitTree().inOrder())
            if (u.sent(i))
                m.delivery.tell(
                        u,
                        MessageKind.MESSAGE,
                        i,
                        "Your " + kind(i) + " " + i + " is closed. If you still need help, press SOS" + (isSos(i) ? " again." : "."));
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
                + ". You get no other task until this " + kind(i) + " is closed.";
    }

    /** So many minutes are worth more than a task that can wait. */
    private static final int SOONER = 5;

    // tells every other unit on duty within so many minutes' walk; returns how many
    private int alertNearby(Area a, Incident i, String what, Unit sent, Unit reporter, int minutes) {
        Graph.Paths p = m.distancesFrom(a.id);
        int nearby = 0;
        for (Unit o : m.unitTree().inOrder()) {
            if (o == sent || o == reporter || o.status == UnitStatus.OFF_DUTY || o.call() != null) continue;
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
            if (u == exclude || u.status != UnitStatus.BUSY || u.call() != null || !u.has(sosIncident.category.skill)) continue;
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

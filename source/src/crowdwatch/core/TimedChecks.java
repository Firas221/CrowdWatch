package crowdwatch.core;

import java.time.Duration;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;
import crowdwatch.model.Enums.*;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * The monitor's own time-based checks, run by every {@link CrowdMonitor#tick} in this order: the SUPERVISION alert
 * when no officer has checked in, chasing tasks that were not acknowledged (a reminder, unless the unit's phone is silent,
 * then UNREACHABLE and the task goes on), and archiving incidents resolved longer ago than the archive time. Called under the
 * monitor's lock.
 */
final class TimedChecks {
    private final CrowdMonitor m;
    private final Supervision supervision;
    private final ArchiveQueue archive;

    TimedChecks(CrowdMonitor m, Supervision supervision, ArchiveQueue archive) {
        this.m = m;
        this.supervision = supervision;
        this.archive = archive;
    }

    /** Runs the three checks at time t. */
    void run(LocalDateTime t, StringBuilder done) {
        m.checks.run("the officer's check-in", () -> supervision(t, done));
        m.checks.run("tasks not acknowledged", () -> chaseAcknowledgements(t, done));
        m.checks.run("closed incidents", () -> archiveResolved(t, done));
    }

    /** A SUPERVISION alert when no officer has checked in for the supervision time (once per period). */
    private void supervision(LocalDateTime t, StringBuilder done) {
        if (supervision.alertDue(t, m.supervisionMinutes())) {
            LocalDateTime officerCheckIn = supervision.checkInTime();
            int waiting = m.awaitingReview().length;
            m.alert(
                    AlertKind.SUPERVISION,
                    "officer",
                    (officerCheckIn == null
                                    ? "No security officer has checked in"
                                    : "The security officer on watch (" + supervision.officer()
                                            + ") has not checked in for "
                                            + WallTime.between(officerCheckIn, t)
                                                    .toMinutes() + " min")
                            + (waiting > 0 ? "; " + waiting + " automatic incident(s) await review" : "")
                            + ". An officer must check in now.");
            done.append("SUPERVISION ");
        }
    }

    /** Tasks not acknowledged in time: a reminder first, then the unit is marked UNREACHABLE. */
    private void chaseAcknowledgements(LocalDateTime t, StringBuilder done) {
        long ackSeconds = (m.venue().ackMinutes) * 60L;
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.ASSIGNED || i.acknowledged != null || i.notified == null) continue;
            if (WallTime.between(i.notified, t).getSeconds() < ackSeconds) continue;
            Unit u = m.findUnit(i.unitId);
            if (u == null) continue;
            // a phone that is silent does not hear a reminder either
            if (i.reminders == 0 && !m.phones.silent(u)) remindUnacknowledged(i, u, t, done);
            else markUnreachable(i, u, t, done);
        }
    }

    /** First miss: the task is sent again as a reminder. */
    private void remindUnacknowledged(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        i.reminders = 1;
        i.notified = t;
        m.delivery.tell(u, MessageKind.REMINDER, i, "REMINDER - not acknowledged: " + m.dispatch.order(i, u));
        i.history.addLast(new HistoryEntry(
                t, "No acknowledgement from " + u.id + " after " + m.venue().ackMinutes + " min: reminder sent"));
        m.alert(
                AlertKind.NO_ACK,
                i.toString(),
                u.id + " has not acknowledged " + i + " at " + i.area.id + " - reminder sent; call the unit by radio");
        done.append("REMINDER ").append(i).append(' ');
    }

    /** Second miss: the unit is UNREACHABLE and the task goes to the next best unit, or back to its queue. */
    private void markUnreachable(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        boolean stopped = m.stopped(i) != null;
        m.dispatch.release(i, "No answer");
        u.status = UnitStatus.UNREACHABLE;
        u.history.addLast(new HistoryEntry(t, "Marked UNREACHABLE: did not acknowledge " + i));
        i.unitId = null;
        i.onScene = null;
        i.status = IncidentStatus.WAITING;
        String how = i.reminders == 0 ? " and its phone is silent" : " twice";
        Unit next = m.dispatch.unitFor(i, i.category.skill, u);
        i.history.addLast(new HistoryEntry(
                t,
                u.id + " did not answer" + how + ": marked UNREACHABLE, "
                        + (next == null ? "the task waits again" : "task reassigned")));
        String where, held = Dispatch.heldBack(i);
        if (next != null) {
            String call = m.dispatch.assign(i, next, true);
            where = "reassigned to " + next.id + (call.isEmpty() ? "" : ". " + call);
        } else {
            m.queue(i.priority).enqueue(i);
            where = held == null
                    ? "no other unit free, waiting in the " + i.priority + " queue"
                    : "nobody else is sent: " + held + ". " + Dispatch.instead(i);
            i.toldNobody = held != null;
        }
        // nobody knows whether it has read that it is to stop
        if (stopped)
            where += ". " + u.id + " MAY BE IN " + i.area.id + ": call it by radio, and tell the emergency services if it does not "
                    + "answer";
        m.alert(
                stopped ? AlertKind.EVACUATION : AlertKind.NO_ACK,
                i.toString(),
                u.id + " did not answer " + i + how + ": marked UNREACHABLE, " + where);
        done.append("REASSIGNED ").append(i).append(' ');
    }

    /** Incidents resolved longer ago than the archive time leave memory for the next save. */
    private void archiveResolved(LocalDateTime t, StringBuilder done) {
        int moved = 0;
        long archiveSeconds = m.venue().archiveMinutes * 60L;
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.open()
                    || i.resolved == null
                    || WallTime.between(i.resolved, t).getSeconds() < archiveSeconds) continue;
            m.incidentTree().delete(i.id);
            archive.add(i);
            moved++;
        }
        archive.trim();
        if (moved > 0) done.append("ARCHIVED ").append(moved).append(' ');
    }

    /** The computer was asleep, or the program stood still for another reason ({@link CrowdMonitor#slept}). */
    void slept(long seconds) {
        m.phones.comeBack();
        LocalDateTime from = WallTime.plus(m.now(), Duration.ofSeconds(-seconds));
        long min = Math.round(seconds / 60.0);
        m.alert(
                AlertKind.DELIVERY,
                "server",
                "THE SERVER'S COMPUTER SLEPT for " + min + " min, since " + from.format(HistoryEntry.FORMAT)
                        + " (or its clock was put forward): no SOS and no alarm came in, and nobody was warned. Ask your units "
                        + "whether they need help, and switch off that this computer falls asleep");
    }
}

package crowdwatch.core;

import java.util.function.Supplier;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * The security officer's own actions: checking in, reviewing automatic incidents, a message to all units and
 * resetting the count check. {@link CrowdMonitor} calls these while holding its write lock.
 */
final class OfficerActions {
    private final CrowdMonitor m;
    private final Supervision supervision;
    private final GateCounts gates;

    OfficerActions(CrowdMonitor m, Supervision supervision, GateCounts gates) {
        this.m = m;
        this.supervision = supervision;
        this.gates = gates;
    }

    /** See {@link CrowdMonitor#officerCheckIn}. */
    Result checkIn(String name) {
        if (name == null || name.isBlank()) return Result.fail("Officer name is required.");
        if (CrowdMonitor.tooLong("Officer name", name, 40) != null)
            return CrowdMonitor.tooLong("Officer name", name, 40);
        supervision.checkIn(name.trim(), m.now());
        m.changed();
        int waiting = m.awaitingReview().length;
        return Result.ok(supervision.officer() + " checked in at "
                + supervision.checkInTime().format(HistoryEntry.FORMAT)
                + ". Next check-in due within " + m.supervisionMinutes() + " min."
                + (waiting > 0 ? " " + waiting + " automatic incident(s) await your review." : ""));
    }

    /** See {@link CrowdMonitor#review}. */
    Result review(int id, String officerName, boolean confirmed, String note) {
        Incident i = m.findIncident(id);
        if (i == null) return Result.fail("No incident I" + id + ".");
        if (!i.automatic) return Result.fail(i + " was reported by a person; only automatic incidents need review.");
        if (i.reviewedBy != null) return Result.fail(i + " was already reviewed by " + i.reviewedBy + ".");
        Result in = m.officerCheckIn(officerName);
        if (!in.ok) return in;
        if (CrowdMonitor.tooLong("Note", note, 200) != null) return CrowdMonitor.tooLong("Note", note, 200);
        i.reviewedBy = supervision.officer();
        String extra = note == null || note.isBlank() ? "" : ": " + note.trim();
        i.history.addLast(new HistoryEntry(
                m.now(),
                "Reviewed by " + supervision.officer() + " - " + (confirmed ? "dispatch confirmed" : "false alarm")
                        + extra));
        if (!confirmed) return m.resolve(id, "False alarm (" + supervision.officer() + ")" + extra);
        m.changed();
        return Result.ok(i + " confirmed by " + supervision.officer() + ".");
    }

    /** See {@link CrowdMonitor#broadcast}. */
    Result broadcast(String text, String by) {
        if (text == null || text.isBlank()) return Result.fail("Message text is required.");
        if (CrowdMonitor.tooLong("Message", text, 300) != null) return CrowdMonitor.tooLong("Message", text, 300);
        Result in = m.officerCheckIn(by);
        return in.ok ? toAll(text, supervision.officer()) : in;
    }

    /** See {@link CrowdMonitor#drillMessage}. */
    Result toAll(String text, String from) {
        int n = 0;
        for (Unit u : m.unitTree().inOrder())
            if (u.status != UnitStatus.OFF_DUTY) {
                m.delivery.tell(u, MessageKind.BROADCAST, null, "FROM CONTROL (" + from + "): " + text.trim());
                n++;
            }
        m.alert(AlertKind.BROADCAST, "all", from + " to all units: " + text.trim());
        m.changed();
        return Result.ok("Message sent to " + n + " unit(s)." + m.phones.callAll());
    }

    /** See {@link CrowdMonitor#resetCountCheck}. */
    Result resetCountCheck(String by) {
        Result in = m.officerCheckIn(by);
        if (!in.ok) return in;
        gates.restart();
        m.alert(
                AlertKind.SENSOR,
                "count",
                "Count check reset by " + supervision.officer() + " at " + gates.baseline + " people on site");
        m.changed();
        return Result.ok("Count check reset: " + gates.baseline + " people on site is the new starting point.");
    }

    /** @return a sign of everything that is dangerous now ({@link CrowdMonitor#dangerState}) */
    String dangerState() {
        StringBuilder sb = new StringBuilder().append(m.evacuationZone()).append(m.dangers.state());
        for (Incident i : m.openIncidentsByPriority()) if (m.dispatch.stopped(i) != null) sb.append('\n').append(i.unitId).append(i.id);
        return Integer.toHexString(sb.toString().hashCode());
    }

    /** Does what somebody decided only if what they were asked about is still the same ({@link CrowdMonitor#ifStill}). */
    Result ifStill(String seen, Supplier<String> now, Supplier<Result> decision) {
        return seen == null || seen.isBlank() || seen.equals(now.get())
                ? decision.get()
                : Result.fail("NOT DONE: something has changed since you were asked. Look at it, then decide again.");
    }

    /** Switches automatic dispatch on or off. */
    void automation(boolean on) {
        if (m.automation != on)
            m.alert(
                    AlertKind.SYSTEM,
                    "automation",
                    "Automatic dispatch switched " + (on ? "ON" : "OFF")
                            + (supervision.officer() == null ? "" : " (" + supervision.officer() + ")"));
        m.automation = on;
        m.changed();
    }
}

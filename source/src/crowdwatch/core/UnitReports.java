package crowdwatch.core;

import crowdwatch.ds.Graph;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.MessageKind;
import crowdwatch.model.Enums.UnitStatus;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.model.Unit;

/**
 * A unit's side of things: messages from the control room and from the unit, its reported position, duty from
 * its phone, its battery, and its status set by hand. The monitor holds its lock around every call.
 */
final class UnitReports {
    private final CrowdMonitor m;

    UnitReports(CrowdMonitor m) {
        this.m = m;
    }

    /** See {@link CrowdMonitor#messageUnit}. */
    Result message(String unitId, String text, String by, int incident) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        if (text == null || text.isBlank()) return Result.fail("Message text is required.");
        if (CrowdMonitor.tooLong("Message", text, 300) != null) return CrowdMonitor.tooLong("Message", text, 300);
        String who = by == null || by.isBlank() ? "control" : by.trim();
        m.records.addMessage(m.now(), u.id, false, who, incident, text.trim(), null);
        m.delivery.tell(
                u,
                MessageKind.MESSAGE,
                incident > 0 ? m.findIncident(incident) : null,
                "FROM CONTROL (" + who + "): " + text.trim());
        m.changed();
        return Result.ok("Message sent to " + u.id + ".");
    }

    /** See {@link CrowdMonitor#messageFromUnit}. */
    Result messageFrom(String unitId, String text, int incident, String photo) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        if ((text == null || text.isBlank()) && photo == null) return Result.fail("Write a message or add a photo.");
        if (text != null && CrowdMonitor.tooLong("Message", text, 500) != null)
            return CrowdMonitor.tooLong("Message", text, 500);
        m.devicePoll(u.id);
        Records.Message msg =
                m.records.addMessage(m.now(), u.id, true, u.id, incident, text == null ? "" : text.trim(), photo);
        m.alert(
                AlertKind.MESSAGE,
                u.id,
                u.id + (incident > 0 ? " about I" + incident : "") + ": " + (msg.text.isEmpty() ? "" : msg.text)
                        + (photo != null ? " [photo]" : ""));
        m.changed();
        return Result.ok("Message sent to the control room.");
    }

    /** See {@link CrowdMonitor#reportPosition}. */
    Result position(String unitId, String areaId) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (a == u.area) {
            m.onTheWay.at(u, a);
            isSomewhereElse(u);
            return Result.ok(u.id + " is at " + a.id + "." + getOut(u));
        }
        if (a.restricted) return Result.fail(a.name + " is staff-only: ask the control room to approve the move.");
        String from = u.area.id;
        u.area = a;
        m.onTheWay.at(u, a);
        u.history.addLast(new HistoryEntry(m.now(), "Reported its position: " + from + " -> " + a.id));
        isSomewhereElse(u);
        m.devicePoll(u.id);
        m.changed();
        return Result.ok(u.id + " is now at " + a.id + "." + getOut(u));
    }

    // In a zone a unit has other orders than outside, and so it has in a dangerous place or in front of one. Whoever has got out of
    // a fire is not led back into it by the task there
    private void isSomewhereElse(Unit u) {
        m.rules.lost.isAt(u);
        m.dispatch.lookAgain();
        m.evacuation.tell(u);
        m.rules.flowAgain();
    }

    // whoever is put into a dangerous place, or says to be in one, was told to get out: the answer says so
    private String getOut(Unit u) {
        String order = m.dangers.getOut(u);
        return order == null ? "" : " " + order;
    }

    /** See {@link CrowdMonitor#duty}. */
    Result duty(String unitId, boolean on) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        if (!on && m.activeIncident(u.id) != null)
            return Result.fail(u.id + " still has " + m.activeIncident(u.id) + ": finish or hand it over first.");
        m.devicePoll(u.id);
        Result r = status(u.id, on ? UnitStatus.AVAILABLE : UnitStatus.OFF_DUTY);
        if (r.ok) u.history.addLast(new HistoryEntry(m.now(), on ? "Started duty (phone)" : "Ended duty (phone)"));
        return r;
    }

    /** See {@link CrowdMonitor#battery}. */
    void battery(String unitId, int percent) {
        Unit u = m.findUnit(unitId);
        if (u == null || percent < 0 || percent > 100) return;
        u.battery = percent;
        if (percent <= 15 && !u.batteryWarned) {
            u.batteryWarned = true;
            m.alert(
                    AlertKind.BATTERY,
                    u.id,
                    u.id + " phone battery at " + percent
                            + "%: it may stop receiving tasks - send a charger or use the radio");
        } else if (percent >= 30) u.batteryWarned = false;
    }

    /** See {@link CrowdMonitor#setUnitStatus}. */
    Result status(String unitId, UnitStatus status) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        if (u.status == status) return Result.fail("Unit " + u.id + " is already " + status + ".");
        if (m.activeIncident(u.id) != null)
            return Result.fail(
                    "Unit " + u.id + " is handling " + m.activeIncident(u.id) + "; resolve or reassign it first.");
        if (status == UnitStatus.BUSY) return Result.fail("A unit becomes BUSY only through an assignment.");
        u.status = status;
        u.history.addLast(new HistoryEntry(m.now(), "Status " + status));
        m.evacuation.tell(u);
        m.rules.flowAgain();
        String extra = status == UnitStatus.AVAILABLE ? m.dispatchWaiting() : "";
        m.changed();
        return Result.ok("Unit " + u.id + " is now " + status + "." + extra);
    }

    /** See {@link CrowdMonitor#moveUnit}. */
    Result move(String unitId, String areaId, String approvedBy) {
        boolean approved = approvedBy != null && !approvedBy.isBlank();
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (a == u.area) return Result.fail("Unit " + u.id + " is already at " + a.id + ".");
        if (a.restricted && !approved) return Result.fail(a.name + " is restricted: supervisor approval is required.");
        if (m.map().shortestPaths(u.area.id).distanceTo(a.id) >= Graph.INF)
            return Result.fail(a.id + " cannot be reached from " + u.area.id + ".");
        String from = u.area.id;
        u.area = a;
        m.onTheWay.ended(u);
        u.history.addLast(new HistoryEntry(
                m.now(), "Moved " + from + " -> " + a.id + (a.restricted ? " (approved by " + approvedBy + ")" : "")));
        isSomewhereElse(u);
        m.changed();
        String out = getOut(u);
        return Result.ok("Unit " + u.id + " moved from " + from + " to " + a.id
                + (a.restricted ? " (approved by " + approvedBy + ")" : "") + "."
                + (out.isEmpty() ? "" : " It was told:" + out));
    }

    /** See {@link CrowdMonitor#acknowledge(String, String)}. */
    Result acknowledge(String unitId, String read) {
        Unit u = m.findUnit(unitId);
        if (u == null) return Result.fail("No unit " + unitId + ".");
        m.phones.contact(u);
        Incident i = m.activeIncident(u.id);
        if (i == null) {
            m.changed();
            return Result.ok(u.id + " has no open task.");
        }
        if (i.acknowledged != null) return Result.ok(i + " was already acknowledged.");
        if (read != null && !read.isBlank() && !read.equals(m.orderSign(i)))
            return Result.fail("NOT ACKNOWLEDGED: there is a newer order. Read it, then press again.");
        i.acknowledged = m.now();
        i.history.addLast(new HistoryEntry(m.now(), u.id + " acknowledged the task"));
        m.changed();
        return Result.ok(u.id + " acknowledged " + i + ".");
    }

    /** Adds a unit; whatever waits for one like it is dispatched to it at once ({@link CrowdMonitor#addUnit}). */
    Result add(String id, String name, String areaId, String... skills) {
        if (id == null || id.isBlank() || name == null || name.isBlank())
            return Result.fail("Unit ID and name are required.");
        if (CrowdMonitor.tooLong("Unit ID", id, 20) != null) return CrowdMonitor.tooLong("Unit ID", id, 20);
        if (m.findUnit(id) != null) return Result.fail("Unit " + CrowdMonitor.norm(id) + " already exists.");
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        Unit u = new Unit(CrowdMonitor.norm(id), name.trim(), a);
        for (String s : skills) if (s != null && !s.isBlank()) u.skills.addLast(s.trim());
        u.history.addLast(new HistoryEntry(m.now(), "Unit created at " + a.id));
        m.units.insert(u.id, u);
        String extra = m.dispatchWaiting();
        m.changed();
        return Result.ok("Unit " + u.id + " added at " + a.name + "." + extra);
    }
}

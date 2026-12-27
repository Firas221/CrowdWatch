package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.Area;
import crowdwatch.model.Enums.AlertKind;
import crowdwatch.model.Enums.CrowdLevel;
import crowdwatch.model.HistoryEntry;
import crowdwatch.model.Incident;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;
import java.util.Locale;

/**
 * Evacuations the system proposes and an officer decides on: for an area that stays CRITICAL and keeps filling, and for
 * a fire or other alarm. Nothing starts by itself. Every zone has its own proposal, so a second alarm never takes the
 * place of the first, and an alarm somewhere else during an evacuation is proposed as well (starting it extends the
 * evacuation). The monitor holds its lock around every call.
 */
final class Proposals {
    /** One proposed evacuation. */
    private static final class Proposal {
        final String zone;
        String reason;
        final LocalDateTime at;
        // made because of the crowd: withdrawn when the area is no longer CRITICAL; one made by an alarm stays
        boolean crowd;

        Proposal(String zone, String reason, LocalDateTime at, boolean crowd) {
            this.zone = zone;
            this.reason = reason;
            this.at = at;
            this.crowd = crowd;
        }
    }

    private final CrowdMonitor m;
    // not decided yet, oldest first
    private final LinkedList<Proposal> open = new LinkedList<>();
    // area -> when an officer dismissed the proposal its crowd made: not proposed again for the venue's propose: time
    private final AVLTree<String, LocalDateTime> dismissed = new AVLTree<>();

    Proposals(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        open.clear();
        dismissed.clear();
    }

    /** Proposes the evacuation of areas that stay CRITICAL and keep filling; withdraws it once they have calmed. */
    void tick(LocalDateTime t, StringBuilder done) {
        withdrawCalmed();
        if (m.venue().exits.isEmpty()) return;
        for (Area a : m.areaTree().inOrder()) {
            if (a.criticalSince == null || a.restricted || a.evacuating || find(a.id) != null) continue;
            long min = WallTime.between(a.criticalSince, t).toMinutes();
            if (min < m.venue().proposeMinutes || m.ratePerMinute(a) <= 0) continue;
            LocalDateTime no = dismissed.search(a.id);
            if (no != null && WallTime.between(no, t).toMinutes() < m.venue().proposeMinutes) continue;
            propose(a.id, "CRITICAL for " + min + " min and still rising (" + a.percent() + "%)", true);
            done.append("PROPOSED ").append(a.id).append(' ');
        }
    }

    private void withdrawCalmed() {
        for (Proposal p : copy()) {
            Area a = p.crowd ? m.findArea(p.zone) : null;
            if (a == null || a.level == CrowdLevel.CRITICAL) continue;
            open.remove(p);
            m.alert(
                    AlertKind.PROPOSAL,
                    p.zone,
                    "Evacuation proposal for " + p.zone + " withdrawn: it is " + a.level + " now");
        }
    }

    /** Records a proposal and tells the control room; another reason for the same zone joins the first. */
    private void propose(String zone, String reason, boolean crowd) {
        Proposal p = find(zone);
        if (p == null) {
            p = new Proposal(zone, reason, m.now(), crowd);
            open.addLast(p);
        } else {
            if (!p.reason.contains(reason)) p.reason += "; " + reason;
            p.crowd &= crowd;
        }
        m.alert(
                AlertKind.PROPOSAL,
                zone,
                "EVACUATION PROPOSED for " + zone + ": " + p.reason
                        + ". An officer must decide: start it or dismiss it."
                        + (open.size() > 1 ? " " + open.size() + " proposals await a decision." : ""));
        m.changed();
    }

    /** @return true if there was an alarm in the zone of this area and nobody has decided yet whether it is evacuated */
    boolean alarmIn(Area a) {
        for (Proposal p : open) if (!p.crowd && m.zoneAreas(p.zone).contains(a)) return true;
        return false;
    }

    /** @return true if the evacuation of this zone is proposed because it is too full: there the danger is the crowd itself */
    boolean becauseOfCrowd(String zone) {
        Proposal p = find(zone);
        return p != null && p.crowd;
    }

    private static final String CHECK = " - check and report";

    /** @return true if nobody has asked for help there, but a unit was sent to look because of an alarm ({@link #alarm}) */
    static boolean checksAlarm(Incident i) {
        return i.details.endsWith(CHECK);
    }

    /**
     * A fire or other alarm: an SOS-level check is sent at once, and the evacuation of the fire zone the area is in, or
     * of its sector, is proposed.
     */
    Result alarm(String areaId, String what) {
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (CrowdMonitor.tooLong("Alarm text", what, 120) != null) return CrowdMonitor.tooLong("Alarm text", what, 120);
        String kind = what == null || what.isBlank() ? "Fire alarm" : what.trim();
        m.alert(AlertKind.ALARM, a.id, kind.toUpperCase(Locale.ROOT) + " at " + a.id + " (" + a.name + ")");
        boolean more = m.dangers.alarm(a, kind); // from now on nobody is led through, whatever is decided
        if (more) m.onTheWay.turnBack(); // so that the nearest unit is looked for where they are
        Result r = m.sos(a.id, null, kind + CHECK);
        if (more) m.lookAgain(a.id + " (" + kind + ")");
        String zone = m.fireZoneOf(a.id) != null ? m.fireZoneOf(a.id) : a.sector, then = "";
        if (evacuating(zone)) then = " " + zone + " is being evacuated already.";
        else if (!m.venue().exits.isEmpty()) {
            propose(zone, kind + " at " + a.id, false);
            m.rules.flowAgain(); // from now on people may leave the whole zone, not only the place of the alarm
            then = " Evacuation of " + zone + " proposed.";
        }
        return Result.ok(kind + " at " + a.id + ": " + r.message + then);
    }

    private boolean evacuating(String zone) {
        LinkedList<Area> areas = m.zoneAreas(zone);
        for (Area a : areas) if (!a.evacuating) return false;
        return !areas.isEmpty();
    }

    /**
     * The officer starts or dismisses a proposed evacuation.
     *
     * @param zone which one; may be left out while there is only one, so nobody starts another than they read
     */
    Result decide(boolean start, String by, String zone) {
        if (open.isEmpty()) return Result.fail("No evacuation is proposed.");
        boolean any = zone == null || zone.isBlank();
        if (any && open.size() > 1)
            return Result.fail("Several evacuations are proposed (" + zones() + "): say which zone.");
        Proposal p = any ? open.getFirst() : find(zone.trim());
        if (p == null) return Result.fail("No evacuation of " + zone.trim() + " is proposed (any more).");
        if (start) return m.evacuate(p.zone, by); // which settles the proposal
        Result in = m.officerCheckIn(by);
        if (!in.ok) return in;
        open.remove(p);
        if (p.crowd) dismissed.insert(p.zone, m.now());
        // the officer decided about the alarm; one about a crowd says nothing about a fire
        LinkedList<String> opened = p.crowd ? new LinkedList<>() : m.dangers.over(m.zoneAreas(p.zone));
        String through = opened.isEmpty()
                ? ""
                : ". Routes lead through " + AutoRules.join(opened) + " again: mark it as dangerous if it is not safe";
        m.alert(
                AlertKind.PROPOSAL,
                p.zone,
                "Evacuation proposal for " + p.zone + " dismissed by " + m.officer() + through);
        if (!opened.isEmpty()) m.lookAgain(AutoRules.join(opened) + " is open again");
        else {
            m.dispatch.lookAgain(); // where a person has marked the place as well no route leads through it, but whoever waits may go on
            m.rules.flowAgain(); // the zone is not about to be evacuated any more
        }
        m.changed();
        return Result.ok("Evacuation proposal for " + p.zone + " dismissed" + through + ".");
    }

    /** An evacuation started or grew: proposals for zones that are now being evacuated are settled. */
    void settle() {
        for (Proposal p : copy()) if (evacuating(p.zone)) open.remove(p);
    }

    private Proposal find(String zone) {
        for (Proposal p : open) if (p.zone.equalsIgnoreCase(zone)) return p;
        return null;
    }

    private Proposal[] copy() {
        return open.toArray(new Proposal[0]);
    }

    private String zones() {
        LinkedList<String> z = new LinkedList<>();
        for (Proposal p : open) z.addLast(p.zone);
        return AutoRules.join(z);
    }

    /** @return the proposals not decided yet, oldest first: {zone, reason, time, what it means to dismiss it} */
    LinkedList<String[]> all() {
        LinkedList<String[]> out = new LinkedList<>();
        for (Proposal p : open) {
            LinkedList<Area> zone = m.zoneAreas(p.zone);
            out.addLast(new String[] {
                p.zone,
                p.reason,
                p.at.format(HistoryEntry.FORMAT),
                p.crowd
                        ? "It is not proposed again for " + m.venue().proposeMinutes + " min."
                        : (m.dangers.ifOver(zone) + " " + m.dispatch.goOnInto(m.dangers.safeIfOver(zone))).trim()
            });
        }
        return out;
    }

    /** @return the proposals as they are saved: {zone, reason, "crowd" or "alarm"} and the time */
    LinkedList<Object[]> saved() {
        LinkedList<Object[]> out = new LinkedList<>();
        for (Proposal p : open)
            out.addLast(new Object[] {p.zone + "|" + (p.crowd ? "crowd" : "alarm") + "|" + p.reason, p.at});
        return out;
    }

    /** Puts back a proposal loaded from the database: nobody has decided on it yet. */
    void restore(String saved, LocalDateTime at) {
        String[] f = saved.split("\\|", 3);
        if (f.length == 3 && find(f[0]) == null && !m.zoneAreas(f[0]).isEmpty())
            open.addLast(new Proposal(f[0], f[2], at, f[1].equals("crowd")));
    }
}

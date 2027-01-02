package crowdwatch.core;

import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;
import crowdwatch.util.WallTime;
import java.time.LocalDateTime;

/**
 * Keeping units where the crowd is: reinforcements for areas at HIGH or CRITICAL (and their release once the area
 * has calmed), free units sent ahead of time to areas expected to reach CRITICAL soon, and at least one free unit
 * in every sector. Acts only while automatic dispatch is on. The monitor holds its lock around every call.
 */
final class Staffing {
    private final CrowdMonitor m;
    // sector -> last time a unit was sent to cover it
    private final AVLTree<String, LocalDateTime> covered = new AVLTree<>();

    Staffing(CrowdMonitor m) {
        this.m = m;
    }

    /** Forgets when sectors were covered (a new venue was loaded). */
    void reset() {
        covered.clear();
    }

    /**
     * The time-driven part, in this order: release, reinforce, send ahead, cover sectors. In an evacuation the units have
     * their orders: they are not sent elsewhere for a crowd that is expected or for a sector without a free unit. Nobody is
     * ever sent into a zone that is being evacuated or an area that is not safe, nor back into one.
     */
    void tick(LocalDateTime t, StringBuilder done) {
        releaseReinforcements(t, done);
        for (Area a : m.areaTree().inOrder())
            if (target(a) > 0) {
                String r = reinforce(a);
                if (!r.isEmpty()) done.append("REINFORCED ").append(a.id).append(' ');
            }
        preposition(t, done);
        coverSectors(t, done);
    }

    /** @return how many units a crowded area should have: the venue's number for HIGH or CRITICAL, 0 below HIGH */
    int target(Area a) {
        if (m.venue() == null || a.restricted || a.evacuating || a.keepOut || m.rules.proposals.alarmIn(a)) return 0;
        return a.level == CrowdLevel.CRITICAL
                ? m.venue().reinforceCritical
                : a.level == CrowdLevel.HIGH ? m.venue().reinforceHigh : 0;
    }

    /** @return units on duty at the area, sent there, or busy with a task there, without those who called for help themselves */
    int unitsAt(Area a) {
        int n = 0;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status != UnitStatus.AVAILABLE && u.status != UnitStatus.BUSY || u.call() != null) continue;
            Incident task = u.status == UnitStatus.BUSY ? m.activeIncident(u.id) : null;
            if (task != null) {
                if (task.place() == a) n++;
                continue;
            } // a busy unit counts where its task is
            if (u.area == a || a.id.equals(u.stagedFor) || a.id.equals(u.reinforcing)) n++;
        }
        return n;
    }

    /** @return true if the unit has one of the skills preferred for reinforcement (crowd-control or security by default) */
    private boolean reinforcer(Unit u) {
        if (m.venue().reinforceSkills.isEmpty()) return u.has("crowd-control") || u.has("security");
        for (String s : m.venue().reinforceSkills) if (u.has(s)) return true;
        return false;
    }

    /**
     * Reinforcement: brings a crowded area up to the venue's number of units (2 at HIGH, 4 at
     * CRITICAL by default). The nearest free units with a preferred skill are sent first; at CRITICAL
     * other free units are sent too if no skilled one is left (never a first-aid unit, which stays free
     * for injuries), and a sector's last free unit may be taken. At HIGH only units within the venue's
     * {@code reinforcemax:} walk (10 minutes) are sent; at CRITICAL any distance. Each unit is told to go there and remembers its own post, to return to later.
     *
     * @return text for the result, or "" if nothing was sent
     */
    String reinforce(Area a) {
        if (!m.automation() || m.venue() == null) return "";
        int want = target(a), have = unitsAt(a);
        if (want <= have) return "";
        boolean critical = a.level == CrowdLevel.CRITICAL;
        LinkedList<String> sent = new LinkedList<>();
        boolean[] tooFar = {false};
        for (int k = have; k < want; k++) {
            Unit best = nearestReinforcement(a, critical, tooFar);
            if (best == null) break;
            sendReinforcement(best, a);
            sent.addLast(best.id);
        }
        int now = unitsAt(a);
        String shortBy = now >= want
                ? ""
                : tooFar[0]
                        ? "; no other suitable unit within " + m.venue().reinforceMax
                                + " min walk - send one from further away if needed, or call units back on duty"
                        : "; no more free units: call units back on duty";
        if (sent.isEmpty()) {
            // say once per level that the area is short, so the officer can decide
            String key = a.id + "|" + a.level;
            if (!key.equals(a.reinforceShortNoted)) {
                a.reinforceShortNoted = key;
                m.alert(
                        AlertKind.REPOSITION,
                        a.id,
                        a.id + " (" + a.level + ") has " + now + " of " + want + " units" + shortBy);
            }
            return "";
        }
        a.reinforceShortNoted = now < want ? a.id + "|" + a.level : null;
        m.alert(
                AlertKind.REPOSITION,
                a.id,
                "Reinforcement for " + a.id + " (" + a.level + ", " + a.percent() + "%): " + AutoRules.join(sent)
                        + " sent - " + now + " of " + want + " units there" + shortBy);
        m.changed();
        return " REINFORCE: " + AutoRules.join(sent) + " sent to " + a.id + " (" + now + " of " + want + ").";
    }

    /**
     * @return the free unit that should reinforce the area: the nearest one with a preferred skill (others only at
     *         CRITICAL), or null if none can be sent; sets tooFar[0] if one was left out for being too far at HIGH
     */
    private Unit nearestReinforcement(Area a, boolean critical, boolean[] tooFar) {
        Unit best = null;
        long bestScore = Long.MAX_VALUE;
        for (Unit u : m.unitTree().inOrder()) {
            if (!u.free() || u.reinforcing != null || u.stagedFor != null || u.area == a)
                continue;
            if (u.area.evacuating) continue;
            if (m.evacuation.affects(u.area) && m.venue().exits.contains(u.area.id)) continue; // it keeps the exit clear
            boolean skilled = reinforcer(u);
            if (!skilled && !critical) continue;
            if (!skilled && u.has("first-aid")) continue; // medical units stay free for injuries
            if (!critical && !u.area.sector.equals(a.sector) && freeIn(u.area.sector) <= 1) continue;
            // walking minutes on the route the unit is actually given (never through staff-only areas)
            CrowdMonitor.Route way = m.route(u.area.id, a.id, false, true);
            if (!way.found()) continue;
            int d = way.walk;
            // at HIGH a unit further away would arrive after the peak and leave its own area uncovered
            if (!critical && m.venue().reinforceMax > 0 && d > m.venue().reinforceMax) {
                tooFar[0] = true;
                continue;
            }
            long score = (d + m.phones.delay(u)) * 10L + (skilled ? 0 : 1000);
            if (score < bestScore) {
                bestScore = score;
                best = u;
            }
        }
        return best;
    }

    // tells the unit to go, and moves it there; it remembers its own post to return to
    private void sendReinforcement(Unit best, Area a) {
        CrowdMonitor.Route r = m.route(best.area.id, a.id, false, true);
        m.delivery.tell(
                best,
                MessageKind.MOVE,
                null,
                "REINFORCE " + a.id + " (" + a.name + ", " + a.percent() + "% " + a.level + "): go there now"
                        + (r.found() ? " via " + r.path + " (" + r.walk + " min)" : "")
                        + ". Help keep people moving and safe; report to the unit in charge there. You will be told when to return to "
                        + best.area.id + ".");
        best.history.addLast(new HistoryEntry(
                m.now(), "Sent as reinforcement " + best.area.id + " -> " + a.id + " (" + a.level + ")"));
        if (best.home == null) best.home = best.area.id;
        m.onTheWay.sent(best, a);
        best.area = a;
        best.reinforcing = a.id;
    }

    /** Sends reinforcements back to their own posts once their area has stayed below HIGH long enough. */
    private void releaseReinforcements(LocalDateTime t, StringBuilder done) {
        for (Unit u : m.unitTree().inOrder()) {
            if (u.reinforcing == null) continue;
            Area a = m.findArea(u.reinforcing);
            boolean calm = a == null
                    || a.level.compareTo(CrowdMonitor.ALERT_LEVEL) < 0
                            && a.belowHighSince != null
                            && WallTime.between(a.belowHighSince, t).toMinutes() >= m.venue().reinforceHold;
            // a unit busy with a task is released when it is free, and one that called for help when that is over
            if (!calm || u.status == UnitStatus.BUSY || u.call() != null) continue;
            Area post = u.home == null ? null : m.findArea(u.home);
            if (u.area.evacuating || post != null && (post.evacuating || post.danger != null)) continue; // not now
            String home = u.home;
            u.reinforcing = null;
            u.home = null;
            if (u.status != UnitStatus.AVAILABLE) continue;
            Area back = home == null ? null : m.findArea(home);
            m.delivery.tell(
                    u,
                    MessageKind.MOVE,
                    null,
                    "STAND DOWN reinforcement at " + (a == null ? "?" : a.id) + ": it has been calm for "
                            + m.venue().reinforceHold + " min. "
                            + (back != null && back != u.area
                                    ? "Return to your post at " + back.id + "."
                                    : "Stay where you are."));
            u.history.addLast(new HistoryEntry(
                    t,
                    "Reinforcement at " + (a == null ? "?" : a.id) + " over"
                            + (back != null ? ": back to " + back.id : "")));
            if (back != null) u.area = back;
            m.alert(
                    AlertKind.REPOSITION,
                    u.id,
                    u.id + " released from reinforcement at " + (a == null ? "?" : a.id)
                            + (back != null ? ", back to " + back.id : ""));
            done.append("RELEASED ").append(u.id).append(' ');
        }
    }

    /** Sends free units ahead of time to areas expected to reach CRITICAL soon. */
    private void preposition(LocalDateTime t, StringBuilder done) {
        int horizon = m.venue().prepositionMinutes;
        if (horizon <= 0) return;
        for (Unit u : m.unitTree().inOrder())
            if (u.stagedFor != null
                    && u.stagedAt != null
                    && WallTime.between(u.stagedAt, t).toMinutes() >= AutoRules.STAGE_MINUTES) u.stagedFor = null;
        for (Area a : m.areaTree().inOrder()) {
            if (a.restricted || a.level == CrowdLevel.CRITICAL || a.danger != null || m.dangers.leaving(a)) continue;
            int eta = m.minutesToCritical(a);
            if (eta <= 0 || eta > horizon) continue;
            if (hasUnit(a)) continue;
            Unit u = freeUnitFor(a);
            if (u == null) continue;
            stage(
                    u,
                    a,
                    "MOVE TO " + a.id + " (" + a.name + "): crowd expected to reach CRITICAL in about " + eta
                            + " min. Be there before it does; no task yet.");
            m.alert(
                    AlertKind.REPOSITION,
                    a.id,
                    u.id + " sent ahead to " + a.id + ": CRITICAL expected in about " + eta + " min");
            done.append("STAGED ").append(u.id).append(' ');
        }
    }

    /** @return true if a unit on duty is at, or on its way to, the area */
    boolean hasUnit(Area a) {
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status == UnitStatus.OFF_DUTY || u.status == UnitStatus.UNREACHABLE) continue;
            if (u.area == a || a.id.equals(u.stagedFor) || a.id.equals(u.reinforcing)) return true;
            Incident task = u.status == UnitStatus.BUSY ? m.activeIncident(u.id) : null;
            if (task != null && task.place() == a) return true; // already on its way there with a task
        }
        return false;
    }

    /** @return the nearest free unit that is not staged and not the last free unit of its own sector, or null */
    Unit freeUnitFor(Area a) {
        return freeUnitFor(a, null);
    }

    /** {@link #freeUnitFor(Area)} that also leaves alone units standing in one of {@code keep} (may be null) */
    Unit freeUnitFor(Area a, LinkedList<Area> keep) {
        Graph.Paths p = m.distancesFrom(a.id);
        Unit best = null;
        int bestD = Graph.INF;
        for (Unit u : m.unitTree().inOrder()) {
            if (!u.free() || u.stagedFor != null || u.reinforcing != null) continue;
            if (u.area.evacuating || keep != null && keep.contains(u.area)) continue;
            if (!u.area.sector.equals(a.sector) && freeIn(u.area.sector) <= 1) continue;
            int d = p.distanceTo(u.area.id);
            if (d < bestD) {
                bestD = d;
                best = u;
            }
        }
        return best;
    }

    /** @return free units standing in a sector */
    private int freeIn(String sector) {
        int n = 0;
        for (Unit u : m.unitTree().inOrder()) if (u.free() && u.area.sector.equals(sector)) n++;
        return n;
    }

    /** Moves a unit to an area and tells its device; it counts as being there from now on. */
    void stage(Unit u, Area a, String text) {
        m.delivery.tell(u, MessageKind.MOVE, null, text);
        u.history.addLast(new HistoryEntry(m.now(), "Sent ahead " + u.area.id + " -> " + a.id + " (automatic)"));
        m.onTheWay.sent(u, a);
        u.area = a;
        u.stagedFor = a.id;
        u.stagedAt = m.now();
    }

    /** Keeps at least one free unit in every sector that has public areas. */
    private void coverSectors(LocalDateTime t, StringBuilder done) {
        if (!m.venue().coverSectors) return;
        LinkedList<String> sectors = new LinkedList<>();
        for (Area a : m.areaTree().inOrder())
            if (!a.restricted && !sectors.contains(a.sector)) sectors.addLast(a.sector);
        for (String s : sectors) {
            if (freeIn(s) > 0) continue;
            LocalDateTime last = covered.search(s);
            if (last != null && WallTime.between(last, t).toMinutes() < AutoRules.COVER_COOLDOWN_MINUTES) continue;
            // the sector's busiest public area is where a covering unit is most useful
            Area target = null;
            for (Area a : m.areaTree().inOrder())
                if (a.sector.equals(s)
                        && !a.restricted
                        && !m.dangers.leaving(a)
                        && a.danger == null
                        && (target == null || a.percent() > target.percent())) target = a;
            if (target == null) continue;
            Graph.Paths p = m.distancesFrom(target.id);
            Unit best = null;
            int bestD = Graph.INF;
            for (Unit u : m.unitTree().inOrder()) {
                if (!u.free()
                        || u.stagedFor != null
                        || u.reinforcing != null
                        || freeIn(u.area.sector) < 2) continue;
                int d = p.distanceTo(u.area.id);
                if (d < bestD) {
                    bestD = d;
                    best = u;
                }
            }
            if (best == null) continue;
            covered.insert(s, t);
            String from = best.area.sector;
            stage(
                    best,
                    target,
                    "MOVE TO " + target.id + " (" + target.name + "): " + s
                            + " has no free unit. Cover it until told otherwise.");
            m.alert(
                    AlertKind.REPOSITION,
                    target.id,
                    best.id + " moved from " + from + " to cover " + s + " (no free unit there)");
            done.append("COVER ").append(s).append(' ');
        }
    }
}

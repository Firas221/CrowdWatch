package crowdwatch.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import crowdwatch.ds.AVLTree;
import crowdwatch.ds.Graph;
import crowdwatch.ds.LinkedList;
import crowdwatch.model.*;
import crowdwatch.model.Enums.*;

/**
 * The further automatic rules of {@link CrowdMonitor}, kept in their own class so each rule is
 * easy to find. Every method is called by the monitor while it holds its lock.
 * <ol>
 * <li><b>Sensor health</b>: an area whose sensor has been silent for the venue's {@code stale:} time is
 *     marked stale; a count that jumps by more than {@code jump:} percent of capacity within a minute is
 *     marked suspect. Both raise a SENSOR alert and (with automation on) ask the nearest free unit to count.</li>
 * <li><b>Follow-through</b>: a unit that acknowledged but has not arrived after {@code onscene:} minutes is
 *     reminded, then the incident is escalated and a backup unit is sent; an automatic crowd incident is
 *     closed once its area has stayed below HIGH for {@code autoclose:} minutes; an incident that has
 *     waited {@code maxwait:} minutes for a qualified unit gets the nearest free unit as a stand-in.</li>
 * <li><b>Crowd flow</b>: when an area turns HIGH, units in the areas that lead into it are told to hold
 *     people back; free units are sent ahead of time to areas expected to reach CRITICAL soon; every
 *     sector keeps at least one free unit.</li>
 * <li><b>Scheduled events</b>: before a peak from the venue's {@code event:} lines, the zone's thresholds are
 *     lowered and units are positioned.</li>
 * <li><b>Evacuation proposal</b>: an area that stays CRITICAL and keeps rising, or a fire alarm, makes the
 *     system <i>propose</i> an evacuation; only an officer can start it.</li>
 * <li><b>Lost persons</b>: a lookout goes to every unit, the search area widens with time, the case is
 *     escalated at 15 and 30 minutes, and a found person is brought to the meeting point.</li>
 * <li><b>Shifts</b>: units go off and on duty with their working hours, and a handover report is written
 *     at every shift change.</li>
 * <li><b>Public signs</b>: messages for screens and the PA are drafted and sent only after an officer approves.</li>
 * </ol>
 * Rules that send or move units only act while automatic dispatch is ON; sensor health, shifts and
 * handover reports always run. Rules 1 to 5 are here; lost persons are in {@link LostPersons}, shifts in
 * {@link Shifts}, the handover report in {@link HandoverReport} and public signs in {@link PublicSigns}, and this
 * class passes the monitor's calls on to them.
 */
public final class AutoRules {
    /** A message for public screens or the PA, drafted by the system or written by an officer. */
    public static final class Announcement {
        public final int id;
        public final LocalDateTime time;
        // what it is about: an area, a zone or an incident
        public final String ref;
        public final String text;
        // PROPOSED, SENT, REJECTED or EXPIRED
        public String status = "PROPOSED";
        public String decidedBy;
        public LocalDateTime decided;

        Announcement(int id, LocalDateTime time, String ref, String text) {
            this.id = id;
            this.time = time;
            this.ref = ref;
            this.text = text;
        }
    }

    /** A drafted announcement that nobody decides on expires after this many minutes. */
    public static final int ANNOUNCEMENT_MINUTES = 15;
    /** A unit sent ahead of time is free for other staging after this many minutes. */
    public static final int STAGE_MINUTES = 30;
    /** A sector gets a covering unit at most this often. */
    public static final int COVER_COOLDOWN_MINUTES = 10;
    /** Two counts closer together than this many seconds can make a suspect jump. */
    public static final int JUMP_SECONDS = 60;
    /** Minutes after which a lost-person case is escalated, and after which authorities are suggested. */
    public static final int LOST_ESCALATE_MINUTES = 15, LOST_AUTHORITIES_MINUTES = 30;
    /** Announcements kept in memory. */
    public static final int MAX_ANNOUNCEMENTS = 100;

    private final CrowdMonitor m;
    final PublicSigns signs;
    final LostPersons lost;
    final HandoverReport handover;
    private final Shifts shifts;
    private String proposedZone, proposalReason;
    private LocalDateTime proposedAt;
    // sector -> last time a unit was sent to cover it
    private final AVLTree<String, LocalDateTime> covered = new AVLTree<>();
    // "event index|date|phase" -> done, so each event phase acts once a day
    private final AVLTree<String, String> eventsDone = new AVLTree<>();

    AutoRules(CrowdMonitor m) {
        this.m = m;
        signs = new PublicSigns(m);
        lost = new LostPersons(m, signs);
        handover = new HandoverReport(m, this);
        shifts = new Shifts(m, handover);
    }

    /** Forgets everything (a new venue was loaded). */
    void reset() {
        signs.reset();
        proposedZone = null;
        proposalReason = null;
        proposedAt = null;
        covered.clear();
        eventsDone.clear();
        shifts.reset();
        handover.reset();
    }

    private VenueProfile v() {
        return m.venue();
    }

    private LocalDateTime now() {
        return m.now();
    }

    private boolean auto() {
        return m.automation();
    }

    // ================================================================ 1. sensor health

    /** Called after every count: notes fresh sensor data, and checks for an impossible jump. */
    void onReading(Area a, int before, LocalDateTime previous, int count, Source source) {
        boolean sensor = source == Source.SENSOR || source == Source.SIMULATION || source == Source.IMPORT;
        if (!sensor) {
            // a count by a person is trusted: it settles a suspect reading
            if (a.suspect != null) {
                a.suspect = null;
                m.alert(AlertKind.SENSOR, a.id, a.id + " count confirmed by " + source + ": " + count + " people");
            }
            return;
        }
        a.lastSensor = now();
        if (a.staleSince != null) {
            a.staleSince = null;
            m.alert(AlertKind.SENSOR, a.id, "Sensor data from " + a.id + " is coming in again");
        }
        if (previous == null || a.capacity <= 0) return;
        long secs = Duration.between(previous, now()).getSeconds();
        int change = Math.abs(count - before);
        if (secs <= JUMP_SECONDS && change * 100 > v().jumpPercent * a.capacity && a.suspect == null) {
            a.suspect = "count jumped from " + before + " to " + count + " in " + secs + " s";
            String asked =
                    askToCount(a, "the sensor count jumped from " + before + " to " + count + " in " + secs + " s");
            m.alert(AlertKind.SENSOR, a.id, a.id + " sensor count looks wrong: " + a.suspect + "." + asked);
        }
    }

    /** Asks the nearest free unit to count an area by eye (automation only). @return text for the alert */
    private String askToCount(Area a, String why) {
        if (!auto()) return " Send staff to count.";
        Unit u = m.bestUnit(a, null, null, null);
        if (u == null) return " No free unit to count it: check the cameras.";
        m.notifyUnit(
                u,
                MessageKind.CHECK,
                null,
                "COUNT CHECK at " + a.id + " (" + a.name + "): " + why
                        + ". Count the people there and send the number to the control room.");
        u.history.addLast(new HistoryEntry(now(), "Asked to count " + a.id));
        return " " + u.id + " asked to count.";
    }

    /** Marks areas whose sensors went silent. */
    private void checkSensors(LocalDateTime t, StringBuilder done) {
        for (Area a : m.areaTree().inOrder()) {
            if (a.lastSensor == null || a.staleSince != null) continue;
            long min = Duration.between(a.lastSensor, t).toMinutes();
            if (min < v().staleMinutes) continue;
            a.staleSince = t;
            String asked = askToCount(a, "no sensor data for " + min + " min");
            m.alert(
                    AlertKind.SENSOR,
                    a.id,
                    "No sensor data from " + a.id + " for " + min + " min: the count (" + a.occupancy
                            + ") may be out of date." + asked);
            done.append("STALE ").append(a.id).append(' ');
        }
    }

    // ================================================================ 2. follow-through

    /** Unit acknowledged but did not arrive; automatic crowd incidents that can close; long waits. */
    private void followThrough(LocalDateTime t, StringBuilder done) {
        chaseArrivals(t, done);
        closeCalmedIncidents(t, done);
        handleLongWaits(t, done);
    }

    /** Units that acknowledged but are not on scene: a reminder first, then backup and a higher priority. */
    private void chaseArrivals(LocalDateTime t, StringBuilder done) {
        long arrive = v().onSceneMinutes * 60L;
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.ASSIGNED || i.acknowledged == null || i.followUps >= 2) continue;
            if (Duration.between(i.acknowledged, t).getSeconds() < arrive * (i.followUps + 1)) continue;
            Unit u = m.findUnit(i.unitId);
            if (u == null) continue;
            if (i.followUps == 0) remindNotArrived(i, u, t, done);
            else sendBackup(i, u, t, done);
        }
    }

    /** First follow-up: reminds the unit that it is not on scene yet. */
    private void remindNotArrived(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        i.followUps = 1;
        m.notifyUnit(
                u,
                MessageKind.REMINDER,
                i,
                "Not on scene yet for " + i + " at " + i.area.id
                        + ": tell the control room where you are, or press On scene when you arrive.");
        i.history.addLast(new HistoryEntry(
                t, u.id + " not on scene " + v().onSceneMinutes + " min after acknowledging: reminder sent"));
        m.alert(
                AlertKind.FOLLOW_UP,
                i.toString(),
                u.id + " acknowledged " + i + " but is not on scene after " + v().onSceneMinutes
                        + " min - reminder sent");
        done.append("NOT_ARRIVED ").append(i).append(' ');
    }

    /** Second follow-up: raises the priority and sends the best free unit as backup. */
    private void sendBackup(Incident i, Unit u, LocalDateTime t, StringBuilder done) {
        i.followUps = 2;
        if (i.priority != Priority.CRITICAL)
            m.raise(i, Priority.values()[i.priority.ordinal() - 1], u.id + " still not on scene");
        Unit b = m.bestUnit(i.area, i.category.skill, i.language, u);
        if (b == null) b = m.bestUnit(i.area, null, i.language, u);
        String extra;
        if (b != null) {
            CrowdMonitor.Route r = m.route(b.area.id, i.area.id, false, false);
            m.notifyUnit(
                    b,
                    MessageKind.BACKUP,
                    i,
                    "BACKUP for " + i + " " + i.category.label + " at " + i.area.id + ": " + u.id
                            + " has not arrived. Route: "
                            + (b.area == i.area
                                    ? "you are there"
                                    : r.found() ? r.path + " (" + r.walk + " min)" : "ask the control room")
                            + ". Tell the control room when you are there.");
            b.history.addLast(new HistoryEntry(t, "Sent as backup for " + i));
            extra = "; " + b.id + " sent as backup";
        } else extra = "; no unit free for backup";
        i.history.addLast(new HistoryEntry(t, u.id + " still not on scene: escalated" + extra));
        m.alert(
                AlertKind.FOLLOW_UP,
                i.toString(),
                u.id + " still not on scene at " + i + " after " + 2 * v().onSceneMinutes + " min: escalated" + extra);
        done.append("BACKUP ").append(i).append(' ');
    }

    /** Closes automatic crowd incidents whose area has stayed below HIGH long enough. */
    private void closeCalmedIncidents(LocalDateTime t, StringBuilder done) {
        for (Area a : m.areaTree().inOrder()) {
            if (a.autoIncident == 0 || a.belowHighSince == null) continue;
            Incident i = m.findIncident(a.autoIncident);
            if (i == null || !i.open() || !i.automatic) continue;
            long min = Duration.between(a.belowHighSince, t).toMinutes();
            if (min < v().autoCloseMinutes) continue;
            m.resolve(
                    i.id,
                    "Closed automatically: " + a.id + " below HIGH for " + min + " min"
                            + (i.reviewedBy == null ? " (no officer review)" : ""));
            a.autoIncident = 0;
            m.alert(
                    AlertKind.CLEARED,
                    i.toString(),
                    i + " closed automatically: " + a.id + " has been below HIGH for " + min + " min");
            done.append("AUTOCLOSED ").append(i).append(' ');
        }
    }

    /** Incidents that waited too long for a qualified unit: a stand-in, or a higher priority. */
    private void handleLongWaits(LocalDateTime t, StringBuilder done) {
        for (Incident i : m.incidentTree().inOrder()) {
            if (i.status != IncidentStatus.WAITING || i.waitHandled) continue;
            if (Duration.between(i.reported, t).toMinutes() < v().maxWaitMinutes) continue;
            i.waitHandled = true;
            Unit u = m.bestUnit(i.area, null, i.language, null);
            if (u != null && i.category.skill != null && !i.category.skill.isBlank()) {
                m.queue(i.priority).remove(i);
                m.assign(i, u);
                i.history.addLast(new HistoryEntry(
                        t,
                        "Waited " + v().maxWaitMinutes + " min with no unit with '" + i.category.skill + "' free: "
                                + u.id + " sent as a stand-in"));
                m.alert(
                        AlertKind.NO_UNIT,
                        i.toString(),
                        i + " waited " + v().maxWaitMinutes + " min: " + u.id + " sent as a stand-in (no '"
                                + i.category.skill + "' unit free)");
                done.append("STANDIN ").append(i).append(' ');
            } else {
                if (i.priority != Priority.CRITICAL)
                    m.raise(i, Priority.values()[i.priority.ordinal() - 1], "waited " + v().maxWaitMinutes + " min");
                m.alert(
                        AlertKind.NO_UNIT,
                        i.toString(),
                        i + " has waited " + v().maxWaitMinutes
                                + " min and no unit at all is free: call units back on duty");
                done.append("LONGWAIT ").append(i).append(' ');
            }
        }
    }

    // ================================================================ 3. crowd flow

    /** Called when an area's level changes: holds or releases the flow into it, drafts a sign. @return text for the result */
    String onLevel(Area a, CrowdLevel before, CrowdLevel level) {
        if (v() == null) return "";
        String flow = flow(a, before, level);
        return level.compareTo(before) > 0 ? flow + reinforce(a) : flow;
    }

    /** Holds or releases the flow into an area when it crosses HIGH, and drafts a sign. */
    private String flow(Area a, CrowdLevel before, CrowdLevel level) {
        boolean high = level.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0,
                wasHigh = before.compareTo(CrowdMonitor.ALERT_LEVEL) >= 0;
        if (high && !wasHigh && !a.flowHeld && auto() && v().holdFlow && !a.restricted) {
            LinkedList<String> told = new LinkedList<>();
            for (Unit u : unitsNextTo(a)) {
                m.notifyUnit(
                        u,
                        MessageKind.HOLD,
                        null,
                        "HOLD FLOW into " + a.id + " (" + a.name + ", " + a.percent() + "% " + level
                                + "): slow people going from " + u.area.id + " towards " + a.id
                                + " - queue them or offer another way. You will be told when it is normal again.");
                told.addLast(u.id);
            }
            a.flowHeld = true;
            if (!told.isEmpty())
                m.alert(
                        AlertKind.FLOW,
                        a.id,
                        "Flow into " + a.id + " held: " + join(told) + " told to slow people coming in");
            if (v().signs)
                signs.draft(
                        a.id,
                        a.name + " is very busy. Please wait here or follow staff directions" + alternative(a) + ".");
            return told.isEmpty() ? "" : " FLOW: " + told.size() + " unit(s) told to hold people back.";
        }
        if (!high && a.flowHeld) {
            a.flowHeld = false;
            for (Unit u : unitsNextTo(a))
                m.notifyUnit(
                        u,
                        MessageKind.HOLD,
                        null,
                        "FLOW NORMAL into " + a.id + ": it is back to " + level + ". Let people through as usual.");
            m.alert(AlertKind.FLOW, a.id, "Flow into " + a.id + " back to normal (" + level + ")");
            signs.expireAbout(a.id);
        }
        return "";
    }

    /**
     * @return ", or use X" for another access point (gate, entrance or checkpoint) of the same type in the
     *         same sector that is LOW: a real alternative, such as another gate; "" for halls, stands and
     *         other areas, where a neighbour of the same type is not something people can switch to
     */
    private String alternative(Area a) {
        if (!a.type.equals("GATE") && !a.type.equals("ENTRANCE") && !a.type.equals("CHECKPOINT")) return "";
        for (Area b : m.areaTree().inOrder())
            if (b != a
                    && !b.restricted
                    && !b.evacuating
                    && b.type.equals(a.type)
                    && b.sector.equals(a.sector)
                    && b.level == CrowdLevel.LOW
                    && m.distancesFrom(a.id).distanceTo(b.id) <= 10) return ", or use " + b.name;
        return "";
    }

    /** @return units on duty standing in areas with a walking link to {@code a} */
    private LinkedList<Unit> unitsNextTo(Area a) {
        LinkedList<Unit> out = new LinkedList<>();
        Graph g = m.map();
        for (Graph.Edge e : g.neighbours(g.indexOf(a.id))) {
            String n = g.name(e.to);
            for (Unit u : m.unitTree().inOrder())
                if (u.area.id.equals(n) && (u.status == UnitStatus.AVAILABLE || u.status == UnitStatus.BUSY))
                    out.addLast(u);
        }
        return out;
    }

    // ================================================================ 3b. reinforcement

    /** @return how many units a crowded area should have: the venue's number for HIGH or CRITICAL, 0 below HIGH */
    int target(Area a) {
        if (v() == null || a.restricted || a.evacuating) return 0;
        return a.level == CrowdLevel.CRITICAL
                ? v().reinforceCritical
                : a.level == CrowdLevel.HIGH ? v().reinforceHigh : 0;
    }

    /** @return units on duty at the area, sent there, or busy with a task there */
    int unitsAt(Area a) {
        int n = 0;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status != UnitStatus.AVAILABLE && u.status != UnitStatus.BUSY) continue;
            Incident task = u.status == UnitStatus.BUSY ? m.activeIncident(u.id) : null;
            if (task != null) {
                if (task.area == a) n++;
                continue;
            } // a busy unit counts where its task is
            if (u.area == a || a.id.equals(u.stagedFor) || a.id.equals(u.reinforcing)) n++;
        }
        return n;
    }

    /** @return true if the unit has one of the skills preferred for reinforcement (crowd-control or security by default) */
    private boolean reinforcer(Unit u) {
        if (v().reinforceSkills.isEmpty()) return u.has("crowd-control") || u.has("security");
        for (String s : v().reinforceSkills) if (u.has(s)) return true;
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
        if (!auto() || v() == null) return "";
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
                        ? "; no other suitable unit within " + v().reinforceMax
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
                "Reinforcement for " + a.id + " (" + a.level + ", " + a.percent() + "%): " + join(sent) + " sent - "
                        + now + " of " + want + " units there" + shortBy);
        m.changed();
        return " REINFORCE: " + join(sent) + " sent to " + a.id + " (" + now + " of " + want + ").";
    }

    /**
     * @return the free unit that should reinforce the area: the nearest one with a preferred skill (others only at
     *         CRITICAL), or null if none can be sent; sets tooFar[0] if one was left out for being too far at HIGH
     */
    private Unit nearestReinforcement(Area a, boolean critical, boolean[] tooFar) {
        Unit best = null;
        long bestScore = Long.MAX_VALUE;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status != UnitStatus.AVAILABLE || u.reinforcing != null || u.stagedFor != null || u.area == a)
                continue;
            if (u.area.evacuating) continue;
            boolean skilled = reinforcer(u);
            if (!skilled && !critical) continue;
            if (!skilled && u.has("first-aid")) continue; // medical units stay free for injuries
            if (!critical && !u.area.sector.equals(a.sector) && freeIn(u.area.sector) <= 1) continue;
            // walking minutes on the route the unit is actually given (never through staff-only areas)
            CrowdMonitor.Route way = m.route(u.area.id, a.id, false, false);
            if (!way.found()) continue;
            int d = way.walk;
            // at HIGH a unit further away would arrive after the peak and leave its own area uncovered
            if (!critical && v().reinforceMax > 0 && d > v().reinforceMax) {
                tooFar[0] = true;
                continue;
            }
            long score = d * 10L + (skilled ? 0 : 1000);
            if (score < bestScore) {
                bestScore = score;
                best = u;
            }
        }
        return best;
    }

    // tells the unit to go, and moves it there; it remembers its own post to return to
    private void sendReinforcement(Unit best, Area a) {
        CrowdMonitor.Route r = m.route(best.area.id, a.id, false, false);
        m.notifyUnit(
                best,
                MessageKind.MOVE,
                null,
                "REINFORCE " + a.id + " (" + a.name + ", " + a.percent() + "% " + a.level + "): go there now"
                        + (r.found() ? " via " + r.path + " (" + r.walk + " min)" : "")
                        + ". Help keep people moving and safe; report to the unit in charge there. You will be told when to return to "
                        + best.area.id + ".");
        best.history.addLast(new HistoryEntry(
                now(), "Sent as reinforcement " + best.area.id + " -> " + a.id + " (" + a.level + ")"));
        if (best.home == null) best.home = best.area.id;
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
                            && Duration.between(a.belowHighSince, t).toMinutes() >= v().reinforceHold;
            if (!calm || u.status == UnitStatus.BUSY) continue; // a unit busy with a task is released when it is free
            String home = u.home;
            u.reinforcing = null;
            u.home = null;
            if (u.status != UnitStatus.AVAILABLE) continue;
            Area back = home == null ? null : m.findArea(home);
            m.notifyUnit(
                    u,
                    MessageKind.MOVE,
                    null,
                    "STAND DOWN reinforcement at " + (a == null ? "?" : a.id) + ": it has been calm for "
                            + v().reinforceHold + " min. "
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
        int horizon = v().prepositionMinutes;
        if (horizon <= 0) return;
        for (Unit u : m.unitTree().inOrder())
            if (u.stagedFor != null
                    && u.stagedAt != null
                    && Duration.between(u.stagedAt, t).toMinutes() >= STAGE_MINUTES) u.stagedFor = null;
        for (Area a : m.areaTree().inOrder()) {
            if (a.restricted || a.level == CrowdLevel.CRITICAL || a.evacuating) continue;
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
    private boolean hasUnit(Area a) {
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status == UnitStatus.OFF_DUTY || u.status == UnitStatus.UNREACHABLE) continue;
            if (u.area == a || a.id.equals(u.stagedFor) || a.id.equals(u.reinforcing)) return true;
            Incident task = u.status == UnitStatus.BUSY ? m.activeIncident(u.id) : null;
            if (task != null && task.area == a) return true; // already on its way there with a task
        }
        return false;
    }

    /** @return the nearest free unit that is not staged and not the last free unit of its own sector, or null */
    private Unit freeUnitFor(Area a) {
        Graph.Paths p = m.distancesFrom(a.id);
        Unit best = null;
        int bestD = Graph.INF;
        for (Unit u : m.unitTree().inOrder()) {
            if (u.status != UnitStatus.AVAILABLE || u.stagedFor != null || u.reinforcing != null) continue;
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
        for (Unit u : m.unitTree().inOrder()) if (u.status == UnitStatus.AVAILABLE && u.area.sector.equals(sector)) n++;
        return n;
    }

    /** Moves a unit to an area and tells its device; it counts as being there from now on. */
    private void stage(Unit u, Area a, String text) {
        m.notifyUnit(u, MessageKind.MOVE, null, text);
        u.history.addLast(new HistoryEntry(now(), "Sent ahead " + u.area.id + " -> " + a.id + " (automatic)"));
        u.area = a;
        u.stagedFor = a.id;
        u.stagedAt = now();
    }

    /** Keeps at least one free unit in every sector that has public areas. */
    private void coverSectors(LocalDateTime t, StringBuilder done) {
        if (!v().coverSectors) return;
        LinkedList<String> sectors = new LinkedList<>();
        for (Area a : m.areaTree().inOrder())
            if (!a.restricted && !sectors.contains(a.sector)) sectors.addLast(a.sector);
        for (String s : sectors) {
            if (freeIn(s) > 0) continue;
            LocalDateTime last = covered.search(s);
            if (last != null && Duration.between(last, t).toMinutes() < COVER_COOLDOWN_MINUTES) continue;
            // the sector's busiest public area is where a covering unit is most useful
            Area target = null;
            for (Area a : m.areaTree().inOrder())
                if (a.sector.equals(s)
                        && !a.restricted
                        && !a.evacuating
                        && (target == null || a.percent() > target.percent())) target = a;
            if (target == null) continue;
            Graph.Paths p = m.distancesFrom(target.id);
            Unit best = null;
            int bestD = Graph.INF;
            for (Unit u : m.unitTree().inOrder()) {
                if (u.status != UnitStatus.AVAILABLE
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

    // ================================================================ 4. scheduled events

    /** Prepares for scheduled peaks and ends them. */
    private void events(LocalDateTime t, StringBuilder done) {
        int k = 0;
        for (String[] ev : v().events) {
            int idx = k++;
            LocalDateTime start = LocalDateTime.of(t.toLocalDate(), LocalTime.parse(ev[0]));
            LocalDateTime prep = start.minusMinutes(v().eventLead), end = start.plusMinutes(Integer.parseInt(ev[1]));
            String day = t.toLocalDate().toString();
            LinkedList<Area> zone = m.zoneAreas(ev[2]);
            if (!t.isBefore(prep) && t.isBefore(end) && eventsDone.search(idx + "|" + day + "|start") == null) {
                eventsDone.insert(idx + "|" + day + "|start", "done");
                int placed = 0;
                for (Area a : zone) {
                    a.thresholdOffset = v().eventOffset;
                    m.applyLevel(
                            a, levelNow(a), a.source == null ? Source.OFFICIAL : a.source, a.id + " event thresholds");
                }
                if (auto()) {
                    for (Area a : zone) {
                        if (a.restricted || hasUnit(a)) continue;
                        Unit u = freeUnitFor(a);
                        if (u == null) break;
                        stage(
                                u,
                                a,
                                "MOVE TO " + a.id + " for " + ev[3] + " at " + ev[0]
                                        + ": be in position before the peak.");
                        placed++;
                    }
                }
                m.alert(
                        AlertKind.EVENT,
                        ev[2],
                        "Peak expected: " + ev[3] + " at " + ev[0] + " in " + ev[2] + ". Levels there start "
                                + v().eventOffset + " points earlier until " + end.toLocalTime()
                                + (auto() ? "; " + placed + " unit(s) sent ahead" : ""));
                done.append("EVENT ").append(ev[3]).append(' ');
            }
            if (!t.isBefore(end)
                    && eventsDone.search(idx + "|" + day + "|start") != null
                    && eventsDone.search(idx + "|" + day + "|end") == null) {
                eventsDone.insert(idx + "|" + day + "|end", "done");
                for (Area a : zone) {
                    a.thresholdOffset = 0;
                    m.applyLevel(
                            a, levelNow(a), a.source == null ? Source.OFFICIAL : a.source, a.id + " normal thresholds");
                }
                m.alert(AlertKind.EVENT, ev[2], ev[3] + " over: normal levels again in " + ev[2]);
                done.append("EVENT_END ").append(ev[3]).append(' ');
            }
        }
    }

    /** @return the level the area should have now (thresholds and event offset applied, no hysteresis) */
    private CrowdLevel levelNow(Area a) {
        CrowdLevel byPercent = m.levelFor(a.percent() + a.thresholdOffset), byDensity = m.densityLevel(a);
        return byDensity.compareTo(byPercent) > 0 ? byDensity : byPercent;
    }

    /** @return names of events whose preparation or peak is running */
    LinkedList<String> activeEvents() {
        LinkedList<String> out = new LinkedList<>();
        if (v() == null) return out;
        LocalDateTime t = now();
        for (String[] ev : v().events) {
            LocalDateTime start = LocalDateTime.of(t.toLocalDate(), LocalTime.parse(ev[0]));
            if (!t.isBefore(start.minusMinutes(v().eventLead))
                    && t.isBefore(start.plusMinutes(Integer.parseInt(ev[1]))))
                out.addLast(ev[3] + " at " + ev[0] + " (" + ev[2] + ")");
        }
        return out;
    }

    // ================================================================ 5. evacuation proposal and alarms

    /** Proposes an evacuation for an area that stays CRITICAL and keeps rising. */
    private void propose(LocalDateTime t, StringBuilder done) {
        if (proposedZone != null) {
            // withdraw a crowd-based proposal once the area is no longer CRITICAL
            Area a = m.findArea(proposedZone);
            if (a != null && a.level != CrowdLevel.CRITICAL && proposalReason.startsWith("CRITICAL")) {
                m.alert(
                        AlertKind.PROPOSAL,
                        proposedZone,
                        "Evacuation proposal for " + proposedZone + " withdrawn: it is " + a.level + " now");
                proposedZone = null;
                proposalReason = null;
                proposedAt = null;
            }
            return;
        }
        if (m.evacuationZone() != null || v().exits.isEmpty()) return;
        for (Area a : m.areaTree().inOrder()) {
            if (a.criticalSince == null || a.restricted) continue;
            long min = Duration.between(a.criticalSince, t).toMinutes();
            if (min < v().proposeMinutes || m.ratePerMinute(a) <= 0) continue;
            setProposal(a.id, "CRITICAL for " + min + " min and still rising (" + a.percent() + "%)");
            done.append("PROPOSED ").append(a.id).append(' ');
            return;
        }
    }

    /** Records an evacuation proposal for a zone and tells the control room. */
    private void setProposal(String zone, String reason) {
        proposedZone = zone;
        proposalReason = reason;
        proposedAt = now();
        m.alert(
                AlertKind.PROPOSAL,
                zone,
                "EVACUATION PROPOSED for " + zone + ": " + reason
                        + ". An officer must decide: start it or dismiss it.");
        m.changed();
    }

    /** A fire or other alarm: an SOS-level check is sent at once and an evacuation of the area's sector is proposed. */
    Result alarm(String areaId, String what) {
        Area a = m.findArea(areaId);
        if (a == null) return Result.fail("Unknown area: " + areaId);
        if (CrowdMonitor.tooLong("Alarm text", what, 120) != null) return CrowdMonitor.tooLong("Alarm text", what, 120);
        String kind = what == null || what.isBlank() ? "Fire alarm" : what.trim();
        m.alert(AlertKind.ALARM, a.id, kind.toUpperCase() + " at " + a.id + " (" + a.name + ")");
        Result r = m.sos(a.id, null, kind + " - check and report");
        // the fire zone (compartment) the alarm is in, if the layout defines one; otherwise the whole sector
        String zone = m.fireZoneOf(a.id) != null ? m.fireZoneOf(a.id) : a.sector;
        if (m.evacuationZone() == null && !v().exits.isEmpty()) setProposal(zone, kind + " at " + a.id);
        return Result.ok(kind + " at " + a.id + ": " + r.message
                + (proposedZone != null ? " Evacuation of " + proposedZone + " proposed." : ""));
    }

    /** The officer starts or dismisses the proposed evacuation. */
    Result decideProposal(boolean start, String by) {
        if (proposedZone == null) return Result.fail("No evacuation is proposed.");
        String zone = proposedZone;
        if (start) {
            Result r = m.evacuate(zone, by);
            if (r.ok) {
                proposedZone = null;
                proposalReason = null;
                proposedAt = null;
            }
            return r;
        }
        Result in = m.officerCheckIn(by);
        if (!in.ok) return in;
        proposedZone = null;
        proposalReason = null;
        proposedAt = null;
        m.alert(AlertKind.PROPOSAL, zone, "Evacuation proposal for " + zone + " dismissed by " + m.officer());
        m.changed();
        return Result.ok("Evacuation proposal for " + zone + " dismissed.");
    }

    /** @return {zone, reason, time} of the current proposal, or null */
    String[] proposal() {
        return proposedZone == null
                ? null
                : new String[] {proposedZone, proposalReason, proposedAt.format(HistoryEntry.FORMAT)};
    }

    /** An evacuation started: the proposal is settled and a public message is drafted. */
    void onEvacuation(String zone) {
        proposedZone = null;
        proposalReason = null;
        proposedAt = null;
        if (v().signs)
            signs.draft(
                    zone,
                    "Attention please. For your safety, please leave " + zone + " calmly by the nearest exit ("
                            + m.exits() + "). Follow staff directions. Do not use lifts.");
    }

    // ================================================================ 6-8. lost persons, handover, public signs

    /** See {@link LostPersons#onReported}. */
    String onReported(Incident i) {
        return lost.onReported(i);
    }

    /** See {@link LostPersons#searchAreas}. */
    LinkedList<String> searchAreas(Incident i) {
        return lost.searchAreas(i);
    }

    /** See {@link LostPersons#found}. */
    Result found(int id, String areaId, String by) {
        return lost.found(id, areaId, by);
    }

    /** See {@link LostPersons#foundPerson}. */
    Result foundPerson(String areaId, String details, String contact, String by) {
        return lost.foundPerson(areaId, details, contact, by);
    }

    /** @return open lost-person cases, oldest first */
    Incident[] lostCases() {
        return lost.cases();
    }

    /**
     * @return true if a description mentions a child or a vulnerable adult: words such as child, boy,
     *         girl, baby, elderly, dementia or wheelchair, or an age of 12 or under or 75 or over
     */
    public static boolean vulnerable(String text) {
        return LostPersons.vulnerable(text);
    }

    /** @return true if a time is inside "HH:MM-HH:MM" (a shift may run past midnight) */
    static boolean inShift(String shift, LocalTime t) {
        return Shifts.inShift(shift, t);
    }

    /** @return the handover report for now */
    String handoverReport() {
        return handover.text();
    }

    /** @return handover reports written at shift changes, newest first */
    LinkedList<String[]> handovers() {
        return handover.all();
    }

    /** See {@link PublicSigns#decide}. */
    Result decideAnnouncement(int id, boolean approve, String by) {
        return signs.decide(id, approve, by);
    }

    /** See {@link PublicSigns#announce}. */
    Result announce(String text, String by) {
        return signs.announce(text, by);
    }

    /** @return drafts waiting for a decision, oldest first */
    Announcement[] pending() {
        return signs.pending();
    }

    /** @return all announcements in memory, newest first */
    LinkedList<Announcement> announcements() {
        return signs.all();
    }

    // ================================================================ the 15-second check

    /** Runs every rule that depends on time. Called by {@link CrowdMonitor#tick}. */
    void tick(LocalDateTime t, StringBuilder done) {
        if (v() == null) return;
        checkSensors(t, done);
        shifts.tick(t, done);
        signs.expire(t);
        if (!auto()) return;
        followThrough(t, done);
        lost.tick(t, done);
        events(t, done);
        releaseReinforcements(t, done);
        for (Area a : m.areaTree().inOrder())
            if (target(a) > 0) {
                String r = reinforce(a);
                if (!r.isEmpty()) done.append("REINFORCED ").append(a.id).append(' ');
            }
        preposition(t, done);
        coverSectors(t, done);
        propose(t, done);
    }

    /** @return the items separated by commas, or "none" for an empty list */
    static String join(LinkedList<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) sb.append(sb.length() == 0 ? "" : ", ").append(s);
        return sb.length() == 0 ? "none" : sb.toString();
    }

    /** @return today's date (for tests) */
    static LocalDate today(LocalDateTime t) {
        return t.toLocalDate();
    }
}
